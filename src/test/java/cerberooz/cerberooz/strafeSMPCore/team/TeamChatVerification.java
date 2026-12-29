package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.command.TeamCommand;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.module.ChatFunctionsModule;
import cerberooz.cerberooz.strafeSMPCore.module.ChatFilterModule;
import cerberooz.cerberooz.strafeSMPCore.module.DiscordChatBridge;
import github.scarsz.discordsrv.api.events.GameChatMessagePreProcessEvent;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.audience.Audience;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import org.bukkit.scheduler.BukkitTask;
import org.mockito.MockedStatic;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.mockito.Mockito.*;
import static cerberooz.cerberooz.strafeSMPCore.team.TeamChatService.Channel.*;

/** Real channel routing and Bukkit-event cancellation with mocked server/Discord boundaries. */
public final class TeamChatVerification {
    private static int checks;
    private static final class Fixture implements AutoCloseable {
        final StrafeSMPCore plugin = mock(StrafeSMPCore.class);
        final TeamService teams = mock(TeamService.class);
        final TeamAllianceService alliances = mock(TeamAllianceService.class);
        final Messages messages = mock(Messages.class);
        final YamlConfiguration config = new YamlConfiguration();
        final Map<UUID, Player> online = new HashMap<>();
        final Map<UUID, Team> membership = new HashMap<>();
        final Map<UUID, List<Team>> allied = new HashMap<>();
        final Map<UUID, List<Component>> received = new HashMap<>();
        final Deque<Runnable> queued = new ArrayDeque<>();
        final AtomicBoolean primary = new AtomicBoolean(true);
        final MockedStatic<Bukkit> bukkit = mockStatic(Bukkit.class);
        final TeamChatService chat;
        final Player sender, mate, allyOwner, allyMate, stranger, offline;
        final Team own, ally, other;

        Fixture() {
            when(plugin.isEnabled()).thenReturn(true); when(plugin.getConfig()).thenReturn(config);
            config.set("teams.enabled", true);
            bukkit.when(Bukkit::isPrimaryThread).thenAnswer(call -> primary.get());
            bukkit.when(() -> Bukkit.getPlayer(any(UUID.class))).thenAnswer(call -> online.get(call.getArgument(0)));
            PluginManager manager = mock(PluginManager.class); bukkit.when(Bukkit::getPluginManager).thenReturn(manager);
            BukkitScheduler scheduler = mock(BukkitScheduler.class); bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
            when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> { queued.add(call.getArgument(1)); return mock(BukkitTask.class); });
            when(teams.byPlayer(any(UUID.class))).thenAnswer(call -> { check(primary.get(), "team lookups stay on server thread"); return membership.get(call.getArgument(0)); });
            when(teams.alliances()).thenAnswer(call -> { check(primary.get(), "alliance lookups stay on server thread"); return alliances; });
            when(alliances.allies(any(Team.class))).thenAnswer(call -> allied.getOrDefault(((Team)call.getArgument(0)).id(), List.of()));
            when(messages.componentWithoutPrefix(anyString(), anyMap())).thenAnswer(call -> {
                Map<String, ?> values = call.getArgument(1);
                return Component.text(call.<String>getArgument(0) + ":").append((Component)values.get("message"));
            });
            sender = player("Sender"); mate = player("Mate"); allyOwner = player("AllyOwner"); allyMate = player("AllyMate"); stranger = player("Stranger"); offline = player("Offline");
            when(offline.isOnline()).thenReturn(false);
            own = team("Own", sender, mate, offline); ally = team("Ally", allyOwner, allyMate); other = team("Other", stranger);
            allied.put(own.id(), List.of(ally)); allied.put(ally.id(), List.of(own, other));
            chat = new TeamChatService(plugin, teams, messages); when(plugin.getTeamChat()).thenReturn(chat);
        }
        Player player(String name) {
            Player player = mock(Player.class); UUID id = UUID.randomUUID();
            when(player.getUniqueId()).thenReturn(id); when(player.getName()).thenReturn(name); when(player.isOnline()).thenReturn(true);
            when(player.getLocation()).thenReturn(new Location(mock(World.class),0,64,0));
            received.put(id, new ArrayList<>()); online.put(id, player);
            doAnswer(call -> { received.get(id).add(call.getArgument(0)); return null; }).when(player).sendMessage(any(Component.class));
            return player;
        }
        Team team(String name, Player owner, Player... members) {
            Team team = new Team(UUID.randomUUID(), name, name, owner.getUniqueId(), 1000, 0, 0, false);
            membership.put(owner.getUniqueId(), team);
            for (Player player : members) { team.addMember(player.getUniqueId(), Team.Role.MEMBER); membership.put(player.getUniqueId(), team); }
            return team;
        }
        void command(TeamChatService.Channel channel, String... arguments) {
            chat.command(sender, channel, java.util.stream.Stream.concat(java.util.stream.Stream.of(channel == TEAM ? "chat" : "allychat"), Arrays.stream(arguments)).toArray(String[]::new));
        }
        AsyncPlayerChatEvent legacy(String text) {
            return new AsyncPlayerChatEvent(true, sender, text, new HashSet<>(online.values()));
        }
        AsyncChatEvent paper(String text) {
            AsyncChatEvent event = mock(AsyncChatEvent.class); AtomicBoolean cancelled = new AtomicBoolean();
            Set<Audience> viewers = new HashSet<>(online.values());
            when(event.getPlayer()).thenReturn(sender); when(event.originalMessage()).thenReturn(Component.text(text));
            when(event.viewers()).thenReturn(viewers); when(event.isCancelled()).thenAnswer(call -> cancelled.get());
            doAnswer(call -> { cancelled.set(call.getArgument(0)); return null; }).when(event).setCancelled(anyBoolean());
            return event;
        }
        int count(Player player) { return received.get(player.getUniqueId()).size(); }
        void pump() { primary.set(true); Runnable job; while ((job = queued.poll()) != null) job.run(); }
        @Override public void close() { chat.close(); bukkit.close(); }
    }

    public static void main(String[] args) throws Exception {
        commands(); routing(); staleState(); discordPrivacy(); formattingAndPings(); exclusiveSequences(); sameTeamRejoin(); filteredChannels();
        System.out.println("Team chat verification passed: " + checks + " assertions (mocked server/Discord boundaries)");
    }

    private static void commands() {
        try (Fixture f = new Fixture()) {
            f.command(TEAM); check(f.chat.privateChat(f.sender, null), "no arguments toggles team mode on");
            var event = f.legacy("hello"); f.chat.onLegacyChat(event);
            check(event.isCancelled() && event.getRecipients().isEmpty(), "team chat is removed from public delivery");
            check(f.count(f.sender) == 1 && f.count(f.mate) == 1 && f.count(f.allyOwner) == 0 && f.count(f.stranger) == 0 && f.count(f.offline) == 0, "team message reaches online own members only");
            f.command(TEAM); check(!f.chat.privateChat(f.sender, null), "second no-argument command toggles off");
            event = f.legacy("public"); f.chat.onLegacyChat(event); check(!event.isCancelled(), "off restores ordinary public chat");
            f.command(TEAM, "one", "off"); check(!f.chat.privateChat(f.sender, null) && f.count(f.mate) == 2, "one-off message sends without changing mode");
            f.command(TEAM, "ON"); f.command(ALLIES, "on"); f.command(TEAM, "off");
            var paper = f.paper("alliance"); f.chat.onPaperChat(paper);
            check(f.count(f.mate) == 3 && f.count(f.allyOwner) == 1 && f.count(f.allyMate) == 1 && f.count(f.stranger) == 0, "ally mode replaces team mode and includes only own/direct allied teams");
            check(paper.isCancelled() && paper.viewers().isEmpty(), "private Paper event has no public or console viewers");
            f.command(TEAM, "one-off-team"); check(f.count(f.allyOwner) == 1, "team one-off does not reach allies");
            paper = f.paper("still-allies"); f.chat.onPaperChat(paper); check(f.count(f.allyOwner) == 2, "one-off team message preserves ally mode");
            f.command(ALLIES, "toggle"); check(!f.chat.privateChat(f.sender, null), "explicit toggle turns ally mode off");
            f.command(ALLIES, "on", "everyone"); check(!f.chat.privateChat(f.sender, null) && f.count(f.allyOwner) == 3, "on followed by more words is a message, not a control");
            var command = new TeamCommand(f.plugin, f.teams, f.messages);
            check(command.onTabComplete(f.sender, null, "team", new String[]{"al"}).contains("allychat"), "allychat appears in subcommand completion");
            check(new HashSet<>(command.onTabComplete(f.sender, null, "team", new String[]{"chat", "o"})).equals(Set.of("on", "off")), "channel controls tab-complete");
            command.onCommand(f.sender, null, "team", new String[]{"chat", "on"}); check(f.chat.privateChat(f.sender, null), "actual /team command delegates to chat service");
            f.command(TEAM, "<click:run_command:/op Sender>&cHello</click>");
            Component last = f.received.get(f.mate.getUniqueId()).getLast();
            check(PlainTextComponentSerializer.plainText().serialize(last).contains("<click:run_command:/op Sender>&cHello</click>"), "message tags/color codes stay literal");
            int before = f.count(f.mate); f.command(TEAM, "x".repeat(257)); check(f.count(f.mate) == before, "oversized command messages are rejected");
        }
    }

    private static void filteredChannels() {
        try (Fixture f = new Fixture()) {
            BlacklistWordsConfig blacklist = mock(BlacklistWordsConfig.class);
            when(blacklist.names()).thenReturn(List.of("badword"));
            try (ChatFilterModule filter = new ChatFilterModule(f.plugin, blacklist)) {
                when(f.plugin.getChatFilter()).thenReturn(filter);
                f.command(TEAM, "hello", "badword");
                check(PlainTextComponentSerializer.plainText().serialize(f.received.get(f.mate.getUniqueId()).getLast())
                    .endsWith("hello *******"), "direct team command masks blacklisted words");
                f.command(ALLIES, "hello", "b.a.d.w.o.r.d");
                check(PlainTextComponentSerializer.plainText().serialize(f.received.get(f.allyOwner.getUniqueId()).getLast())
                    .endsWith("hello *************"), "direct ally command masks split words");
                f.command(TEAM, "on");
                f.chat.onLegacyChat(f.legacy("badword"));
                check(PlainTextComponentSerializer.plainText().serialize(f.received.get(f.mate.getUniqueId()).getLast())
                    .endsWith("*******"), "toggled team chat masks blacklisted words");
            }
        }
    }

    private static void routing() {
        try (Fixture f = new Fixture()) {
            f.command(ALLIES, "on"); f.primary.set(false); var event = f.paper("queued"); f.chat.onPaperChat(event);
            check(f.queued.size() == 1 && f.count(f.mate) == 0, "async chat only schedules main-thread delivery");
            f.allied.put(f.own.id(), List.of()); f.pump();
            check(f.count(f.mate) == 1 && f.count(f.allyOwner) == 0, "revoked allies cannot receive messages queued before revocation");
            event.setCancelled(false); event.viewers().add(f.stranger); f.chat.keepPaperPrivate(event);
            check(event.isCancelled() && event.viewers().isEmpty(), "late renderer changes cannot restore private viewers");
        }
        try (Fixture f = new Fixture()) {
            f.allied.put(f.own.id(), List.of(f.own, f.ally, f.ally)); f.command(ALLIES, "hello");
            check(f.count(f.sender) == 1 && f.count(f.mate) == 1 && f.count(f.allyOwner) == 1, "overlapping recipient lists are deduplicated");
            f.command(TEAM, "on"); f.primary.set(false); var event = f.legacy("member gone"); f.chat.onLegacyChat(event);
            f.membership.remove(f.mate.getUniqueId()); f.pump(); check(f.count(f.mate) == 1, "removed members do not receive queued private chat");
            event.setCancelled(false); event.getRecipients().add(f.stranger); f.chat.keepLegacyPrivate(event);
            check(event.isCancelled() && event.getRecipients().isEmpty(), "legacy event remains private after another listener changes it");
        }
    }

    private static void staleState() {
        try (Fixture f = new Fixture()) {
            f.command(TEAM, "on"); f.primary.set(false); var event = f.legacy("old team secret"); f.chat.onLegacyChat(event);
            f.membership.put(f.sender.getUniqueId(), f.other); f.pump();
            check(f.count(f.mate) == 0 && f.count(f.stranger) == 0 && !f.chat.privateChat(f.sender, null), "team change discards queued message and resets mode");
            check(event.isCancelled() && f.chat.privateChat(f.sender, event), "discarded message remains stamped private for Discord");
        }
        try (Fixture f = new Fixture()) {
            f.command(TEAM, "on"); f.primary.set(false); f.chat.onLegacyChat(f.legacy("old session"));
            var quit = mock(PlayerQuitEvent.class); when(quit.getPlayer()).thenReturn(f.sender); f.chat.onQuit(quit);
            var join = mock(PlayerJoinEvent.class); when(join.getPlayer()).thenReturn(f.sender); f.chat.onJoin(join); f.pump();
            check(f.count(f.mate) == 0 && !f.chat.privateChat(f.sender, null), "quit/rejoin clears modes and drops old queued messages");
            f.membership.remove(f.sender.getUniqueId()); f.command(ALLIES, "on"); check(!f.chat.privateChat(f.sender, null), "players without a team cannot enable channels");
        }
        try (Fixture f = new Fixture()) {
            f.command(TEAM, "on"); f.primary.set(false); var event = f.legacy("shutdown"); f.chat.onLegacyChat(event); f.chat.close(); f.pump();
            check(f.count(f.mate) == 0 && !f.chat.privateChat(f.sender, null) && f.chat.privateChat(f.sender, event), "shutdown drops delivery but retains weak event privacy stamp");
        }
        try (Fixture f = new Fixture()) {
            f.command(ALLIES, "on"); f.primary.set(false); var event = f.legacy("pending reload"); f.chat.onLegacyChat(event);
            f.primary.set(true); f.config.set("teams.enabled", false); f.chat.reload(); f.pump();
            check(!f.chat.privateChat(f.sender, null) && f.count(f.mate) == 0, "disabling teams on reload clears channel mode and discards queued messages");
            var normal = f.legacy("public after reload"); f.chat.onLegacyChat(normal);
            check(!normal.isCancelled(), "disabled team module cannot trap players in a private chat mode");
            verify(f.messages).sendWithoutPrefix(f.sender, "team.chat.disabled"); checks++;
        }
    }

    private static String plain(Component component) { return PlainTextComponentSerializer.plainText().serialize(component); }
    private static String colored(Component component, TextColor wanted, TextColor inherited) {
        TextColor color=component.color()==null?inherited:component.color();
        StringBuilder result=new StringBuilder();
        if(component instanceof TextComponent text && wanted.equals(color)) result.append(text.content());
        for(Component child:component.children()) result.append(colored(child,wanted,color));
        return result.toString();
    }
    private static Messages actualRenderer(Fixture f) throws Exception {
        Messages renderer=mock(Messages.class,CALLS_REAL_METHODS);
        var data=YamlConfiguration.loadConfiguration(new java.io.File("src/main/resources/messages.yml"));
        var field=Messages.class.getDeclaredField("messages");field.setAccessible(true);field.set(renderer,data);
        doAnswer(call -> renderer.componentWithoutPrefix(call.getArgument(0),call.getArgument(1)))
            .when(f.messages).componentWithoutPrefix(anyString(),anyMap());
        return renderer;
    }
    private static void formattingAndPings() throws Exception {
        try(Fixture f=new Fixture()) {
            Messages renderer=actualRenderer(f);
            f.command(TEAM,"hello"); Component received=f.received.get(f.mate.getUniqueId()).getLast();
            check(plain(received).equals("[Team] <Sender> hello"),"team header is literal Team and username uses angle brackets");
            check(colored(received,NamedTextColor.GOLD,null).contains("[Team]"),"literal Team label is gold");
            check(colored(received,NamedTextColor.GREEN,null).equals("<Sender>"),"team sender name is lime green");
            check(colored(received,NamedTextColor.WHITE,null).contains("hello"),"message body remains white");
            verify(f.mate,times(1)).playSound(any(Location.class),eq("minecraft:entity.experience_orb.pickup"),eq(SoundCategory.PLAYERS),eq(0.45f),eq(1.2f));checks++;
            verify(f.sender,never()).playSound(any(Location.class),anyString(),any(SoundCategory.class),anyFloat(),anyFloat());
            verify(f.stranger,never()).playSound(any(Location.class),anyString(),any(SoundCategory.class),anyFloat(),anyFloat());
            verify(f.offline,never()).playSound(any(Location.class),anyString(),any(SoundCategory.class),anyFloat(),anyFloat());checks+=3;
            f.command(ALLIES,"hello-allies");
            Component sameTeam=f.received.get(f.mate.getUniqueId()).getLast(),otherTeam=f.received.get(f.allyMate.getUniqueId()).getLast();
            check(plain(sameTeam).equals("[Ally] [Own] <Sender> hello-allies") && plain(otherTeam).equals(plain(sameTeam)),"Ally label and sender prefix have the requested text");
            check(colored(sameTeam,NamedTextColor.BLUE,null).contains("[Ally]"),"Ally label is blue");
            check(colored(sameTeam,NamedTextColor.GOLD,null).contains("[Own]"),"unstyled sender prefix defaults to gold");
            check(colored(sameTeam,NamedTextColor.GREEN,null).equals("<Sender>"),"same-team ally-chat viewers see lime green sender name");
            check(colored(otherTeam,NamedTextColor.AQUA,null).equals("<Sender>"),"allied-team viewers see aqua sender name");
            for(Player recipient:List.of(f.mate,f.allyOwner,f.allyMate)) {
                verify(recipient,times(1)).playSound(any(Location.class),eq("minecraft:block.note_block.pling"),eq(SoundCategory.PLAYERS),eq(0.45f),eq(1.4f));checks++;
            }
            f.own.setPrefix("&c&lRED"); f.command(ALLIES,"custom-prefix");
            Component styled=f.received.get(f.allyMate.getUniqueId()).getLast();
            check(plain(styled).contains("[RED]") && colored(styled,NamedTextColor.RED,null).contains("RED"),"custom team-prefix styling survives ally format");
            f.own.setPrefix(TeamFormatting.prefix(TeamFormattingVerification.CERB,4));f.command(ALLIES,"gradient-prefix");
            TeamFormattingVerification.checkGradient(f.received.get(f.allyMate.getUniqueId()).getLast());
            f.own.setPrefix("&rRESET");f.command(ALLIES,"reset-prefix");
            styled=f.received.get(f.allyMate.getUniqueId()).getLast();
            check(colored(styled,NamedTextColor.GOLD,null).contains("RESET"),"reset-only prefix styling retains the default gold fallback");
            var old=YamlConfiguration.loadConfiguration(new java.io.File("src/main/resources/messages.yml"));
            old.set("team.chat.format","<dark_gray>[<aqua>Team<dark_gray>] <white>%player% <dark_gray>» <white>%message%");
            old.set("team.chat.ally-format","<dark_gray>[<aqua>Allies<dark_gray>] <white>[%prefix%<white>] %player% <dark_gray>» <white>%message%");
            var pluginField=Messages.class.getDeclaredField("plugin");pluginField.setAccessible(true);pluginField.set(renderer,f.plugin);
            when(f.plugin.getResource("messages.yml")).thenAnswer(call -> java.nio.file.Files.newInputStream(java.nio.file.Path.of("src/main/resources/messages.yml")));
            var defaults=Messages.class.getDeclaredMethod("applyDefaults",YamlConfiguration.class);defaults.setAccessible(true);defaults.invoke(renderer,old);
            check(old.getString("team.chat.format").equals("<gold>[Team] %player% <white>%message%"),"previous shipped Team format migrates automatically");
            check(old.getString("team.chat.ally-format").contains("<blue>[Ally]"),"previous shipped Ally format migrates automatically");
        }
        try(Fixture f=new Fixture()) {
            f.allied.put(f.own.id(),List.of(f.own,f.ally,f.ally));f.command(ALLIES,"on");
            var legacy=f.legacy("one-ping");f.chat.onLegacyChat(legacy);
            var modern=f.paper("one-ping");modern.setCancelled(true);f.chat.onPaperChat(modern);
            verify(f.mate,times(1)).playSound(any(Location.class),eq("minecraft:block.note_block.pling"),any(SoundCategory.class),anyFloat(),anyFloat());checks++;
            verify(f.allyMate,times(1)).playSound(any(Location.class),eq("minecraft:block.note_block.pling"),any(SoundCategory.class),anyFloat(),anyFloat());checks++;
        }
    }
    private static void exclusiveSequences() {
        try(Fixture f=new Fixture()) {
            f.command(TEAM,"on");f.command(ALLIES,"on");f.command(ALLIES,"off");
            var normal=f.legacy("public");f.chat.onLegacyChat(normal);
            check(!normal.isCancelled() && !f.chat.privateChat(f.sender,null),"Team on -> Ally on -> Ally off returns to Public without resuming Team");
            f.command(TEAM,"on");f.command(ALLIES,"on");f.chat.onPaperChat(f.paper("allies"));
            check(f.count(f.mate)==1 && f.count(f.allyMate)==1,"Team on -> Ally on routes subsequent chat to allies");
            f.command(TEAM,"on");f.chat.onPaperChat(f.paper("team"));
            check(f.count(f.mate)==2 && f.count(f.allyMate)==1,"turning Team on disables Ally rather than retaining two modes");
            f.command(TEAM,"off");normal=f.legacy("public again");f.chat.onLegacyChat(normal);
            check(!normal.isCancelled(),"turning Team off after switching from Ally returns to Public");
        }
    }

    private static void sameTeamRejoin() {
        try(Fixture f=new Fixture()) {
            f.command(TEAM,"on");f.primary.set(false);var queued=f.legacy("before leave");f.chat.onLegacyChat(queued);
            f.primary.set(true);f.membership.remove(f.sender.getUniqueId());f.chat.onMembershipChanged(f.sender.getUniqueId());
            f.membership.put(f.sender.getUniqueId(),f.own);f.chat.onMembershipChanged(f.sender.getUniqueId());
            check(!f.chat.privateChat(f.sender,null),"leaving and rejoining the exact same team UUID never revives the old mode");
            f.command(TEAM,"on");f.pump();
            check(f.count(f.mate)==0 && queued.isCancelled(),"a fresh selection for the same channel/team cannot revive old queued messages");
            verify(f.messages,times(1)).sendWithoutPrefix(f.sender,"team.chat.mode-reset");checks++;
            f.chat.onLegacyChat(f.legacy("new session"));check(f.count(f.mate)==1,"newly enabled same-team mode still sends normally");
        }
    }
    private static void discordPrivacy() throws Exception {
        try (Fixture f = new Fixture()) {
            f.command(TEAM, "on"); var source = f.legacy("secret"); f.chat.onLegacyChat(source); f.command(TEAM, "off");
            ChatFunctionsModule publicChat = mock(ChatFunctionsModule.class);
            when(publicChat.isPrivateTeamChat(eq(f.sender), any())).thenAnswer(call -> f.chat.privateChat(f.sender, call.getArgument(1)));
            DiscordChatBridge bridge = mock(DiscordChatBridge.class, CALLS_REAL_METHODS);
            var field = DiscordChatBridge.class.getDeclaredField("chat"); field.setAccessible(true); field.set(bridge, publicChat);
            GameChatMessagePreProcessEvent discord = mock(GameChatMessagePreProcessEvent.class);
            when(discord.getPlayer()).thenReturn(f.sender); when(discord.getTriggeringBukkitEvent()).thenReturn(source);
            bridge.onMinecraftToDiscord(discord); verify(discord).setCancelled(true); checks++;
            AsyncChatEvent modern = f.paper("secret"); modern.setCancelled(true); f.chat.onPaperChat(modern);
            check(f.count(f.mate) == 1, "legacy-to-Paper cancellation handoff never sends a duplicate private message");
            GameChatMessagePreProcessEvent relayed = mock(GameChatMessagePreProcessEvent.class);
            when(relayed.getPlayer()).thenReturn(f.sender); when(relayed.getTriggeringBukkitEvent()).thenReturn(modern);
            bridge.onMinecraftToDiscord(relayed); verify(relayed).setCancelled(true); checks++;
        }
    }

    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
}
