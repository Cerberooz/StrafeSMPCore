package cerberooz.cerberooz.strafeSMPCore.media;

import github.scarsz.discordsrv.DiscordSRV;
import github.scarsz.discordsrv.dependencies.jda.api.EmbedBuilder;
import github.scarsz.discordsrv.dependencies.jda.api.JDA;
import github.scarsz.discordsrv.dependencies.jda.api.entities.MessageEmbed;
import github.scarsz.discordsrv.dependencies.jda.api.entities.Role;
import github.scarsz.discordsrv.dependencies.jda.api.entities.TextChannel;
import github.scarsz.discordsrv.dependencies.jda.api.events.interaction.ButtonClickEvent;
import github.scarsz.discordsrv.dependencies.jda.api.events.message.MessageReceivedEvent;
import github.scarsz.discordsrv.dependencies.jda.api.hooks.ListenerAdapter;
import github.scarsz.discordsrv.dependencies.jda.api.interactions.components.Button;

import java.awt.Color;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.BiConsumer;

/** Optional class loaded only when DiscordSRV is enabled. REST calls always use queue(). */
final class MediaDiscord extends ListenerAdapter implements AutoCloseable {
    private final MediaModule module;
    private final Set<String> sending = ConcurrentHashMap.newKeySet();
    private final Set<String> updating = ConcurrentHashMap.newKeySet();
    private JDA attached;
    private boolean loading;
    private volatile boolean closed;
    private record Rejection(String id, String channel, String message, long expires) {}
    // Accessed on the server thread, including event callbacks marshalled through module.main.
    private final Map<String, Rejection> rejections = new HashMap<>();

    MediaDiscord(MediaModule module) {
        this.module = module;
        attach();
    }

    private <T> void complete(CompletableFuture<T> future, BiConsumer<T, Throwable> handler) {
        future.whenComplete(
                (value, error) ->
                        module.main(
                                () -> {
                                    if (!closed) handler.accept(value, error);
                                }));
    }

    private void attach() {
        JDA jda = DiscordSRV.getPlugin().getJda();
        if (jda == attached) return;
        if (attached != null) attached.removeEventListener(this);
        attached = jda;
        if (jda != null) jda.addEventListener(this);
    }

    void flush() {
        rejections.values().removeIf(r -> r.expires() <= System.currentTimeMillis());
        if (closed || module.channel().isBlank() || loading) return;
        attach();
        if (attached == null) return;
        TextChannel channel = attached.getTextChannelById(module.channel());
        if (channel == null) return;
        loading = true;
        complete(
                module.store.discordPending(),
                (rows, error) -> {
                    loading = false;
                    if (error != null) {
                        warn("Could not load Media Discord outbox", error);
                        return;
                    }
                    for (MediaStore.Row row : rows) {
                        if (row.message().isEmpty()) send(channel, row);
                        else
                            complete(
                                    module.store.get(row.id()),
                                    (current, getError) -> {
                                        if (current != null) update(current);
                                    });
                    }
                });
    }

    private void send(TextChannel channel, MediaStore.Row row) {
        if (closed || sending.size() + updating.size() >= 20 || !sending.add(row.id())) return;
        complete(
                module.store.claimDiscord(row.id()),
                (claimed, error) -> {
                    if (error != null || !claimed) {
                        sending.remove(row.id());
                        return;
                    }
                    complete(
                            module.store.get(row.id()),
                            (latest, loadError) -> {
                                if (loadError != null || latest == null) {
                                    sending.remove(row.id());
                                    return;
                                }
                                if (!latest.message().isEmpty()) {
                                    sending.remove(row.id());
                                    TextChannel existing =
                                            attached == null
                                                    ? null
                                                    : attached.getTextChannelById(latest.channel());
                                    if (existing != null && updating.add(latest.id()))
                                        edit(existing, latest);
                                    else
                                        failed(
                                                latest.id(),
                                                "Existing review channel unavailable",
                                                new IllegalStateException());
                                    return;
                                }
                                post(channel, latest);
                            });
                });
    }

    private void post(TextChannel channel, MediaStore.Row row) {
        try {
            channel.sendMessageEmbeds(embed(row))
                    .allowedMentions(Collections.emptyList())
                    .setActionRow(buttons(row))
                    .queue(
                            message ->
                                    complete(
                                            module.store.message(
                                                    row.id(), channel.getId(), message.getId()),
                                            (ignored, error) -> {
                                                sending.remove(row.id());
                                                if (error != null)
                                                    warn(
                                                            "Could not save Discord message ID",
                                                            error);
                                                else
                                                    complete(
                                                            module.store.get(row.id()),
                                                            (current, getError) -> {
                                                                if (current != null)
                                                                    update(current);
                                                            });
                                            }),
                            error -> {
                                sending.remove(row.id());
                                failed(row.id(), "Could not send Media submission", error);
                            });
        } catch (RuntimeException error) {
            sending.remove(row.id());
            failed(row.id(), "Could not send Media submission", error);
        }
    }

    private List<Button> buttons(MediaStore.Row row) {
        boolean disabled = !row.status().equals("PENDING");
        return List.of(
                Button.success("strafe-media:approve:" + row.id(), "Approve")
                        .withDisabled(disabled),
                Button.danger("strafe-media:deny:" + row.id(), "Reject").withDisabled(disabled));
    }

    private MessageEmbed embed(MediaStore.Row row) {
        String rewards =
                row.rewards().isEmpty()
                        ? "No rewards configured"
                        : String.join(
                                "\n", row.rewards().stream().map(s -> "- " + escape(s)).toList());
        if (rewards.length() > 1000) rewards = rewards.substring(0, 997) + "...";
        Color color =
                switch (row.status()) {
                    case "APPROVED", "CLAIMED" -> Color.GREEN;
                    case "DENIED", "REVIEW" -> Color.RED;
                    default -> Color.BLUE;
                };
        EmbedBuilder builder = new EmbedBuilder()
                .setTitle(escape(row.title()), row.link())
                .setColor(color)
                .addField("Requestor", escape(row.name()), true)
                .addField("Platform", escape(module.platformName(row.platform())), true)
                .addField("Link", row.link(), false)
                .addField("Submitted", module.submittedTime(row.submitted()), false)
                .addField("Status", row.status(), true)
                .addField("APPROVED REWARDS", rewards, false)
                .setFooter("Submission " + row.id())
                .setTimestamp(Instant.ofEpochMilli(row.submitted()));
        if (!row.rejectionReason().isBlank())
            builder.addField("Rejection reason", escape(row.rejectionReason()), false);
        return builder.build();
    }

    private String escape(String value) {
        return value.replace("@", "＠").replace("*", "\\*").replace("_", "\\_").replace("`", "\\`");
    }

    void update(MediaStore.Row row) {
        if (closed
                || row.message().isEmpty()
                || attached == null
                || sending.size() + updating.size() >= 20
                || !updating.add(row.id())) return;
        TextChannel channel = attached.getTextChannelById(row.channel());
        if (channel == null) {
            updating.remove(row.id());
            failed(
                    row.id(),
                    "Discord review channel is unavailable",
                    new IllegalStateException(row.channel()));
            return;
        }
        complete(
                module.store.claimDiscord(row.id()),
                (claimed, error) -> {
                    if (error != null || !claimed) {
                        updating.remove(row.id());
                        return;
                    }
                    complete(
                            module.store.get(row.id()),
                            (latest, loadError) -> {
                                if (loadError != null || latest == null) {
                                    updating.remove(row.id());
                                    return;
                                }
                                edit(channel, latest);
                            });
                });
    }

    private void edit(TextChannel channel, MediaStore.Row row) {
        try {
            channel.editMessageEmbedsById(row.message(), embed(row))
                    .setActionRow(buttons(row))
                    .allowedMentions(Collections.emptyList())
                    .queue(
                            ignored ->
                                    complete(
                                            module.store.discordSynced(row.id(), row.status()),
                                            (v, error) -> {
                                                updating.remove(row.id());
                                                if (error != null)
                                                    warn("Could not save Discord status", error);
                                                // A concurrent claim/decision remains dirty and
                                                // will also be retried by flush.
                                                complete(
                                                        module.store.get(row.id()),
                                                        (current, getError) -> {
                                                            if (current != null
                                                                    && !current.status()
                                                                            .equals(row.status()))
                                                                update(current);
                                                        });
                                            }),
                            error -> {
                                updating.remove(row.id());
                                failed(row.id(), "Could not update Media embed", error);
                            });
        } catch (RuntimeException error) {
            updating.remove(row.id());
            failed(row.id(), "Could not update Media embed", error);
        }
    }

    @Override
    public void onButtonClick(ButtonClickEvent event) {
        String component = event.getComponentId();
        if (!component.startsWith("strafe-media:")) return;
        String[] parts = component.split(":", 3);
        if (parts.length != 3
                || !Set.of("approve", "deny").contains(parts[1])
                || event.getMember() == null) {
            event.reply("Invalid Media review.").setEphemeral(true).queue();
            return;
        }
        String user = event.getUser().getId();
        List<String> roles = event.getMember().getRoles().stream().map(Role::getId).toList();
        event.deferReply(true)
                .queue(
                        hook ->
                                module.main(
                                        () -> {
                                            if (closed
                                                    || !module.enabled()
                                                    || !(module.decisionMembers().contains(user)
                                                            || roles.stream()
                                                                    .anyMatch(
                                                                            module.decisionRoles()
                                                                                    ::contains))) {
                                                hook.sendMessage(
                                                                "You are not authorized to review"
                                                                        + " Media submissions.")
                                                        .queue();
                                                return;
                                            }
                                            complete(
                                                    module.store.get(parts[2]),
                                                    (row, error) -> {
                                                        if (error != null
                                                                || row == null
                                                                || !row.channel()
                                                                        .equals(
                                                                                event.getChannel()
                                                                                        .getId())
                                                                || !row.message()
                                                                        .equals(
                                                                                event.getMessage()
                                                                                        .getId())) {
                                                            hook.sendMessage(
                                                                            "Submission unavailable"
                                                                                + " or this is not"
                                                                                + " its active"
                                                                                + " review"
                                                                                + " message.")
                                                                    .queue();
                                                            return;
                                                        }
                                                        if (parts[1].equals("deny")) {
                                                            if (!row.status().equals("PENDING")) {
                                                                hook.sendMessage("Submission was already decided.").queue();
                                                                return;
                                                            }
                                                            rejections.put(user, new Rejection(row.id(), row.channel(), row.message(),
                                                                    System.currentTimeMillis() + 300000));
                                                            hook.sendMessage("Reply to the submission's review message with a rejection reason (1–500 characters, one line). Reply `cancel` to cancel. You have 5 minutes. The reason will be visible to the submitter and reviewers; no decision is saved until you send it.").queue();
                                                            return;
                                                        }
                                                        module.decide(
                                                                row.id(),
                                                                parts[1].equals("approve")
                                                                        ? "APPROVED"
                                                                        : "DENIED",
                                                                "discord:" + user,
                                                                null,
                                                                saved ->
                                                                        hook.sendMessage(
                                                                                        saved
                                                                                                ? "Decision"
                                                                                                      + " saved."
                                                                                                : "Submission"
                                                                                                      + " was already"
                                                                                                      + " decided"
                                                                                                      + " or storage"
                                                                                                      + " is unavailable.")
                                                                                .queue());
                                                    });
                                        }),
                        error -> warn("Could not acknowledge Media review", error));
    }

    @Override
    public void onMessageReceived(MessageReceivedEvent event) {
        if (!event.isFromGuild() || event.getAuthor().isBot() || event.getMember() == null) return;
        var reference = event.getMessage().getMessageReference();
        if (reference == null) return;
        String user = event.getAuthor().getId();
        String channel = event.getChannel().getId();
        String referenceId = reference.getMessageId();
        String reason = event.getMessage().getContentRaw().trim();
        List<String> roles = event.getMember().getRoles().stream().map(Role::getId).toList();
        module.main(() -> {
            if (closed) return;
            Rejection pending = rejections.get(user);
            if (pending == null || !pending.channel().equals(channel)
                    || !pending.message().equals(referenceId)) return;
            if (pending.expires() <= System.currentTimeMillis() || !module.enabled()
                    || !(module.decisionMembers().contains(user)
                    || roles.stream().anyMatch(module.decisionRoles()::contains))) {
                rejections.remove(user);
                event.getChannel().sendMessage("Rejection expired or you are no longer authorized to review.").queue();
                return;
            }
            if (reason.equalsIgnoreCase("cancel")) {
                rejections.remove(user);
                event.getChannel().sendMessage("Rejection cancelled. No decision was saved.").queue();
                return;
            }
            if (!MediaModule.validRejectionReason(reason)) {
                event.getChannel().sendMessage("Use a rejection reason from 1 to 500 characters on one line.").queue();
                return;
            }
            rejections.remove(user);
            complete(module.store.get(pending.id()), (row, error) -> {
                if (error != null || row == null || !row.channel().equals(channel)
                        || !row.message().equals(referenceId)) {
                    event.getChannel().sendMessage("Submission unavailable or its review message changed.").queue();
                    return;
                }
                module.decide(row.id(), "DENIED", "discord:" + user, null, reason,
                        saved -> event.getChannel().sendMessage(saved
                                ? "Submission rejected with reason."
                                : "Decision could not be saved; it may already have been reviewed.").queue());
            });
        });
    }

    private void failed(String id, String action, Throwable error) {
        if (closed) return;
        module.store
                .discordFailed(id)
                .exceptionally(
                        failure -> {
                            warn("Could not save Media Discord retry", failure);
                            return null;
                        });
        warn(action, error);
    }

    private void warn(String action, Throwable error) {
        module.plugin.getLogger().warning(action + ": " + error.getMessage());
    }

    public void close() {
        closed = true;
        rejections.clear();
        if (attached != null) attached.removeEventListener(this);
    }
}
