package cerberooz.cerberooz.strafeSMPCore.battle;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.IntFunction;

/** Owns only the temporary per-viewer match override. TAB remains responsible for packets. */
public final class MatchTabs implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final IntFunction<Map<UUID, MatchTabView>> views;
    private final File file;
    private Settings settings;
    private BackendTabBridge bridge;
    private BukkitTask ticker;
    private BukkitTask refreshTask;
    private boolean started, closed;
    private String lastWarning;
    private long nextConnectionAttemptAt;

    public MatchTabs(JavaPlugin plugin, IntFunction<Map<UUID, MatchTabView>> views) {
        this.plugin = plugin;
        this.views = views;
        file = new File(plugin.getDataFolder(), "matches/tabs.yml");
        if (!file.exists()) plugin.saveResource("matches/tabs.yml", false);
        try { settings = readSettings(); }
        catch (Exception error) {
            plugin.getLogger().warning("Invalid matches/tabs.yml; using the bundled match tab design: " + error.getMessage());
            settings = new Settings(defaults());
        }
    }

    public void start() {
        if (started || closed) return;
        started = true;
        Bukkit.getPluginManager().registerEvents(this, plugin);
        scheduleTicker();
        refreshSoon();
    }

    public void reload() throws Exception {
        Settings next = readSettings(); // Keep the working design if validation fails.
        releaseBridge();
        settings = next;
        lastWarning = null;
        nextConnectionAttemptAt = 0;
        if (started) { scheduleTicker(); refreshSoon(); }
    }

    private Settings readSettings() throws Exception {
        YamlConfiguration yaml = new YamlConfiguration();
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.update(plugin, "matches/tabs.yml");
        yaml.load(file);
        yaml.setDefaults(defaults());
        return new Settings(yaml);
    }

    private YamlConfiguration defaults() {
        try (var stream = plugin.getResource("matches/tabs.yml")) {
            if (stream == null) throw new IllegalStateException("Bundled matches/tabs.yml is missing");
            return YamlConfiguration.loadConfiguration(new InputStreamReader(stream, StandardCharsets.UTF_8));
        } catch (java.io.IOException error) { throw new IllegalStateException(error); }
    }

    private void scheduleTicker() {
        if (ticker != null) ticker.cancel();
        ticker = Bukkit.getScheduler().runTaskTimer(plugin, this::refresh, 1L, settings.refreshTicks);
    }

    public void refreshSoon() {
        if (!started || closed || refreshTask != null || !plugin.isEnabled()) return;
        refreshTask = Bukkit.getScheduler().runTask(plugin, () -> { refreshTask = null; refresh(); });
    }

    /** Release before starting a return; a later callback cannot display an old match frame. */
    public void remove(UUID playerId) {
        if (bridge != null) {
            try { bridge.remove(playerId); }
            catch (RuntimeException | LinkageError error) {
                releaseBridge();
                warn("Could not release a match tab: " + error.getMessage());
            }
        }
        refreshSoon();
    }

    private void refresh() {
        if (closed) return;
        if (bridge != null && bridge.isClosing()) {
            releaseBridge();
            if (bridge != null) return;
        }
        if (!plugin.getConfig().getBoolean("battles.enabled", true)
            || !plugin.getConfig().getBoolean("battles.custom-match-tab", true)) {
            releaseBridge();
            return;
        }
        if (!Bukkit.getPluginManager().isPluginEnabled("TAB")) {
            releaseBridge();
            warn("Match tab requires TAB on this Minecraft backend; the normal tab remains in use.");
            return;
        }
        if (System.currentTimeMillis() < nextConnectionAttemptAt) return;
        try {
            if (bridge == null) bridge = new BackendTabBridge(plugin, this::refreshSoon);
            if (!bridge.ready()) { warn(bridge.unavailableReason()); return; }
            Map<UUID, Frame> frames = new HashMap<>();
            views.apply(settings.rankingRefreshSeconds).forEach((id, view) -> frames.put(id, settings.render(view)));
            bridge.sync(Map.copyOf(frames));
            lastWarning = null;
        } catch (RuntimeException | LinkageError error) {
            releaseBridge();
            nextConnectionAttemptAt = System.currentTimeMillis() + 10_000L;
            warn("Could not apply the match tab; normal TAB settings restored: " + error.getClass().getSimpleName() + ": " + error.getMessage());
        }
    }

    private void warn(String message) {
        if (!Objects.equals(lastWarning, message)) { lastWarning = message; plugin.getLogger().warning(message); }
    }

    private void releaseBridge() {
        if (bridge == null) return;
        bridge.close();
        if (!bridge.hasPendingResets()) bridge = null;
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onQuit(PlayerQuitEvent event) { remove(event.getPlayer().getUniqueId()); }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onEnable(PluginEnableEvent event) {
        if (event.getPlugin().getName().equals("TAB")) { lastWarning = null; nextConnectionAttemptAt = 0; refreshSoon(); }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onDisable(PluginDisableEvent event) {
        if (event.getPlugin().getName().equals("TAB")) releaseBridge();
    }

    @Override public void close() {
        closed = true;
        if (ticker != null) ticker.cancel();
        if (refreshTask != null) refreshTask.cancel();
        for (int attempt = 0; bridge != null && attempt < 3; attempt++) releaseBridge();
        if (bridge != null) { bridge.disposeAtShutdown(); bridge = null; }
        org.bukkit.event.HandlerList.unregisterAll(this);
    }

    public record Frame(UUID matchId, String header, String footer, List<String> slots) {
        public Frame { slots = List.copyOf(slots); }
    }

    private static final class Settings {
        private static final java.util.regex.Pattern PLACEHOLDER = java.util.regex.Pattern.compile("%([a-z_]+)%");
        private static final java.util.regex.Pattern CONTROL = java.util.regex.Pattern.compile("[\\p{Cntrl}]");
        private final YamlConfiguration yaml;
        private final int refreshTicks, rankingRefreshSeconds, firstRow, secondRow, spectatorRow, playerRowWidth;
        private final List<String> header, footer;

        Settings(YamlConfiguration yaml) {
            this.yaml = yaml;
            refreshTicks = yaml.getInt("refresh-interval-ticks", 20);
            rankingRefreshSeconds = yaml.getInt("ranking-refresh-seconds", 5);
            firstRow = yaml.getInt("layout.first-side-header-row", 1);
            secondRow = yaml.getInt("layout.second-side-header-row", 11);
            spectatorRow = yaml.getInt("layout.spectators-header-row", 1);
            playerRowWidth = yaml.getInt("layout.player-row-width-pixels", 160);
            if (playerRowWidth < 128 || playerRowWidth > 512) throw new IllegalArgumentException("Player row width must be 128–512 pixels");
            if (refreshTicks < 10 || refreshTicks > 100 || rankingRefreshSeconds < 1 || rankingRefreshSeconds > 60)
                throw new IllegalArgumentException("Refresh must be 10–100 ticks; ranking refresh must be 1–60 seconds");
            if (firstRow < 1 || secondRow < firstRow + 2 || secondRow > 19 || spectatorRow < 1 || spectatorRow > 19)
                throw new IllegalArgumentException("Each side/spectator heading must leave room for player rows within 20 rows");
            if (!yaml.isList("header") || !yaml.isList("footer")) throw new IllegalArgumentException("Header and footer must be lists");
            header = List.copyOf(yaml.getStringList("header"));
            footer = List.copyOf(yaml.getStringList("footer"));
            if (header.size() > 32 || footer.size() > 32) throw new IllegalArgumentException("Header/footer may have at most 32 lines each");
            for (String key : yaml.getKeys(true)) {
                Object value = yaml.get(key);
                if (value instanceof String text && (text.length() > 1024 || text.contains("\n") || text.contains("\r")))
                    throw new IllegalArgumentException("Tab text must be a single line of at most 1024 characters: " + key);
            }
            for (String text : header) validateLine(text);
            for (String text : footer) validateLine(text);
        }

        private void validateLine(String text) {
            if (text.length() > 1024 || text.contains("\n") || text.contains("\r"))
                throw new IllegalArgumentException("Each header/footer item must be a single line of at most 1024 characters");
        }

        Frame render(MatchTabView view) {
            List<String> slots = new ArrayList<>(Collections.nCopies(40, text("layout.blank", Map.of())));
            MatchTabView.Side first = view.first(), second = view.second();
            // Duels are relative only for participants; spectators see the two named sides.
            if (view.solo() && !view.spectator() && view.firstSide()) { first = view.second(); second = view.first(); }
            drawSide(slots, first, firstRow, secondRow - 1, view, false);
            drawSide(slots, second, secondRow, 20, view, true);
            slots.set(20 + spectatorRow - 1, text("layout.spectators-header", Map.of("count", view.spectators().size())));
            List<String> spectators = view.spectators().stream().map(member -> replace(playerRowTemplate("layout.spectator"),
                Map.of("name", safeName(member.name()), "ping", playerPing(member)))).toList();
            fill(slots, 20 + spectatorRow, 40, spectators);
            alignPlayerPings(slots);

            String phase = view.phase().name().toLowerCase(Locale.ROOT);
            Map<String, Object> values = new HashMap<>();
            values.put("duration", duration(view.durationSeconds()));
            values.put("remaining", view.remainingSeconds());
            values.put("status", text("status." + phase, values));
            values.put("online", view.online());
            values.put("ping", pingColor(Math.max(0, view.ping())) + Math.max(0, view.ping()));
            values.put("tps", String.format(Locale.ROOT, "%.1f", Math.max(0, Math.min(20, view.tps()))));
            values.put("leave_hint", text(view.spectator() ? "hints.spectator-leave"
                : view.phase() == MatchTabView.Phase.LOOT ? "hints.loot-leave"
                : view.phase() == MatchTabView.Phase.PREPARING ? "layout.blank" : "hints.participant-leave", Map.of()));
            values.put("draw_hint", view.spectator() || view.phase() == MatchTabView.Phase.LOOT || view.phase() == MatchTabView.Phase.PREPARING
                ? "" : text("hints.participant-draw", Map.of()));
            return new Frame(view.matchId(), join(header, values), join(footer, values), slots);
        }

        private void drawSide(List<String> slots, MatchTabView.Side side, int row, int endRow, MatchTabView view, boolean second) {
            String key = !view.solo() ? "layout.team-header" : view.spectator() ? "layout.duel-spectator-header"
                : second ? "layout.duel-you-header" : "layout.duel-opponent-header";
            if (view.solo() && view.spectator() && side.members().isEmpty()) key = "layout.duel-hidden-header";
            String teamName = side.name();
            slots.set(row - 1, rankedText(key, side.rank(), Map.of("team", safeName(teamName), "name", safeName(side.name()),
                "rank", rank(side.rank()), "points", side.points())));
            // Compare side IDs because duel layout ordering changes with the viewer.
            boolean friendly = side.id().equals(view.firstSide() ? view.first().id() : view.second().id());
            String nameColor = view.spectator() ? yaml.getString("team-colors.spectator", "&f")
                : yaml.getString(friendly ? "team-colors.friendly" : "team-colors.opponent", friendly ? "&a" : "&c");
            List<String> members = side.members().stream().map(member -> rankedText("layout.participant", member.rank(), Map.of(
                "name", safeName(member.name()), "name_color", nameColor, "rank", rank(member.rank()), "points", member.points(), "ping", playerPing(member),
                "marker", text(member.eliminated() ? "layout.eliminated-marker" : member.disconnected()
                    ? "layout.disconnected-marker" : "layout.blank", Map.of())))).toList();
            int firstPlayerRow = row;
            if (!view.solo() && row + 1 < endRow) {
                String divider = yaml.getString("layout.team-divider", "========================================");
                if (divider.equals("////////////////////////////////////////////")) divider = "========================================";
                slots.set(row, "&6" + divider + "&r");
                firstPlayerRow++;
            }
            fill(slots, firstPlayerRow, endRow, members);
        }

        private void fill(List<String> slots, int start, int end, List<String> entries) {
            int capacity = end - start;
            int shown = entries.size() > capacity ? capacity - 1 : entries.size();
            for (int i = 0; i < shown; i++) slots.set(start + i, entries.get(i));
            if (entries.size() > capacity) slots.set(end - 1, text("layout.overflow", Map.of("count", entries.size() - shown)));
        }

        private String rank(int rank) { return rank > 0 ? Integer.toString(rank) : yaml.getString("layout.unranked", "-"); }
        private String playerPing(MatchTabView.Member member) {
            if (member.disconnected() && !member.eliminated() && member.disconnectSeconds() >= 0)
                return "\u0001" + replace(yaml.getString("layout.disconnect-countdown", "&c%seconds%s"),
                    Map.of("seconds", member.disconnectSeconds()));
            return "\u0001" + (member.disconnected() || member.ping() < 0 ? "&8" + yaml.getString("layout.offline-ping", "Offline") : pingColor(member.ping()) + member.ping() + "ms");
        }
        private static String pingColor(int ping) {
            // Green -> yellow -> red, with every value above 200 fully red.
            double ratio = Math.max(0, Math.min(1, ping / 200.0));
            int red = (int) Math.round(85 + 170 * Math.min(1, ratio * 2));
            int green = (int) Math.round(255 - 170 * Math.max(0, ratio * 2 - 1));
            return String.format(Locale.ROOT, "&#%02X%02X55", red, green);
        }
        private String playerRowTemplate(String key) {
            String template = yaml.getString(key, "").replace(" &8| &7%ping%", " &7%ping%");
            return template.contains("%ping%") ? template : template + " &7%ping%";
        }
        private void alignPlayerPings(List<String> slots) {
            for (int column = 0; column < 2; column++) {
                int start = column * 20, end = start + 20, width = playerRowWidth;
                for (int i = start; i < end; i++) width = Math.max(width, pixelWidth(slots.get(i).replace("\u0001", "        ")));
                for (int i = start; i < end; i++) {
                    String row = slots.get(i);
                    int separator = row.indexOf('\u0001');
                    if (separator < 0) continue;
                    String left = row.substring(0, separator), right = row.substring(separator + 1);
                    int spaces = Math.max(2, (width - pixelWidth(left) - pixelWidth(right) + 2) / 4);
                    slots.set(i, left + " ".repeat(spaces) + right);
                }
            }
        }
        /** Default Minecraft font advance, excluding TAB color/component markup. */
        private static int pixelWidth(String formatted) {
            String plain = formatted.replaceAll("(?i)[&§]#[0-9a-f]{6}|[&§]x(?:[&§][0-9a-f]){6}|[&§][0-9a-fk-or]|<[^>]*>", "");
            int width = 0;
            for (int i = 0; i < plain.length(); i++) width += switch (plain.charAt(i)) {
                case ' ' -> 4;
                case '!', '.', ',', ':', ';', 'i', '|' -> 2;
                case '\'', '`', 'l' -> 3;
                case 'I', '[', ']', 't' -> 4;
                case 'f', 'k', '(', ')', '{', '}', '"', '<', '>' -> 5;
                case '@', '~' -> 7;
                default -> 6;
            };
            return width;
        }
        private String rankedText(String key, int rank, Map<String, ?> values) {
            String color = switch (rank) {
                case 1 -> yaml.getString("rank-colors.first", "&#FFD700");
                case 2 -> yaml.getString("rank-colors.second", "&#C0C0C0");
                case 3 -> yaml.getString("rank-colors.third", "&#CD7F32");
                default -> "";
            };
            String template = key.equals("layout.participant") ? playerRowTemplate(key) : yaml.getString(key, "");
            // Gold/bold is the base style; the team's own legacy formatting can override it.
            if (key.equals("layout.team-header")) template = template.replace("%team%", "&r&6&l%team%&r");
            // Normalize existing templates too, without replacing the server's configured layout.
            if (template.contains("%points%")) {
                template = template.replaceAll("(?i)\\[(?:&[0-9a-fk-or]|&#[0-9a-f]{6})*%points%(?:&[0-9a-fk-or]|&#[0-9a-f]{6})*\\]", "%points%");
                template = template.replace("%points%", "&b[%points%]&r");
            }
            if (key.equals("layout.participant") && !template.contains("%name_color%"))
                template = template.replace("%name%", "%name_color%%name%");
            // Existing server templates receive podium colors without needing to be replaced.
            if (!template.contains("%rank_color%")) template = template.replace("#%rank%", "%rank_color%#%rank%");
            Map<String, Object> replacements = new HashMap<>(values);
            replacements.put("rank_color", color);
            return replace(template, replacements);
        }
        private String text(String key, Map<String, ?> values) { return replace(yaml.getString(key, ""), values); }
        private String join(List<String> lines, Map<String, ?> values) { return replace(String.join("\n", lines), values); }

        private static String replace(String template, Map<String, ?> values) {
            // One pass: inserted names/text cannot create new placeholders for another replacement.
            var matcher = PLACEHOLDER.matcher(template);
            StringBuilder out = new StringBuilder();
            while (matcher.find()) {
                Object value = values.get(matcher.group(1));
                matcher.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(value == null ? matcher.group() : value.toString()));
            }
            matcher.appendTail(out);
            return out.toString();
        }

        private static String safeName(String name) {
            // Names may carry legacy team colours; exclude TAB placeholders, components and control characters.
            return CONTROL.matcher(name.replace('%', '％').replace('<', '‹').replace('>', '›')).replaceAll("");
        }
        private static String duration(long seconds) { return (seconds / 60) + ":" + String.format(Locale.ROOT, "%02d", seconds % 60); }
    }
}
