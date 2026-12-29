package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.placeholder.TeamPlaceholderExpansion;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.TextComponent;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;
import static org.mockito.Mockito.*;

/** Prefix validation and RGB round-trips through the actual message and placeholder renderers. */
final class TeamFormattingVerification {
    private static int checks;
    static final String CERB = "<gradient:#7DF9FF:#007BFF>Cerb</gradient>";

    static void run() throws Exception {
        String saved = TeamFormatting.prefix(CERB, 4);
        check(saved.length() <= 64 && !saved.contains("<"), "gradient fits existing database/API prefix fields");
        check(TeamFormatting.prefix(saved, 4).equals(saved), "command and service validation are idempotent");
        check(TeamFormatting.plain(saved).equals("Cerb") && TeamFormatting.key(saved).equals("cerb"), "RGB codes do not affect team lookup or visible length");
        check(TeamBlacklist.blocks(saved, List.of("cerb")), "gradient styling cannot bypass the prefix blacklist");
        check(TeamFormatting.prefix("&bC&3e&9r&1b", 4).equals("&bC&3e&9r&1b"), "existing legacy prefixes retain their formatting");
        check(TeamFormatting.prefix("Cerb", 4).equals("&6Cerb"), "plain prefixes retain default gold");
        check(TeamFormatting.plain(TeamFormatting.prefix("<bold>Ce</bold><italic>rb</italic>",4)).equals("Cerb"), "MiniMessage decorations do not count as visible characters");
        check(TeamFormatting.plain(TeamFormatting.prefix("<rainbow>Cerb</rainbow>",4)).equals("Cerb"), "rainbow prefixes are supported");
        check(TeamFormatting.prefix("<#007BFF>Cerb",4).equals("&#007bffCerb"), "MiniMessage hex colors retain full RGB precision");
        for(String invalid:List.of("<gradient:#7DF9FF:#007BFF>Cerbs</gradient>", "<red>Ce rb</red>",
            "<click:run_command:'/op me'>Cerb</click>", "<hover:show_text:'test'>Cerb</hover>",
            "<obfuscated>Cerb</obfuscated>", "<newline>Cerb", "<unknown>Cerb</unknown>", "<red>&kCerb", "&#12345ZCerb", "<red>")) {
            try { TeamFormatting.prefix(invalid,4); throw new AssertionError("Accepted invalid prefix: " + invalid); }
            catch(IllegalArgumentException expected) { checks++; }
        }
        Component decoded = LegacyComponentSerializer.legacyAmpersand().deserialize(saved);
        checkGradient(decoded);
        checkGradient(LegacyComponentSerializer.legacySection().deserialize(Messages.color(saved)));

        Messages messages=mock(Messages.class,CALLS_REAL_METHODS);
        var configField=Messages.class.getDeclaredField("messages");configField.setAccessible(true);
        var config=new YamlConfiguration();configField.set(messages,config);
        for(String template:List.of("<white>[%prefix%]", "&f[%prefix%]", "§f[%prefix%]")) {
            config.set("check",template);
            checkGradient(messages.componentWithoutPrefix("check",Map.of("prefix",saved)));
            checkGradient(LegacyComponentSerializer.legacySection().deserialize(messages.text("check",Map.of("prefix",saved))));
        }
        TeamService teams=mock(TeamService.class);OfflinePlayer player=mock(OfflinePlayer.class);UUID id=UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(id);
        Team team=new Team(UUID.randomUUID(),"Cerberus",saved,id,1000,0,0,false);
        when(teams.byPlayer(id)).thenReturn(team);when(teams.ranked()).thenReturn(List.of(team));
        JavaPlugin plugin=mock(JavaPlugin.class);when(plugin.getConfig()).thenReturn(new YamlConfiguration());
        var placeholders=new TeamPlaceholderExpansion(plugin,teams,null);
        checkGradient(LegacyComponentSerializer.legacySection().deserialize(placeholders.onRequest(player,"team_prefix")));
        checkGradient(LegacyComponentSerializer.legacySection().deserialize(placeholders.onRequest(player,"team_prefix_rank_1")));
        System.out.println("Team prefix MiniMessage verification passed: " + checks + " assertions");
    }

    static void checkGradient(Component component) {
        List<Integer> colors=new ArrayList<>();StringBuilder visible=new StringBuilder();
        collect(component,null,visible,colors);
        int start=visible.indexOf("Cerb");
        check(start>=0,"rendered prefix contains Cerb without markup");
        List<Integer> prefixColors=colors.subList(start,start+4);
        check(Objects.equals(prefixColors.getFirst(),0x7DF9FF) && Objects.equals(prefixColors.getLast(),0x007BFF)
            && new HashSet<>(prefixColors).size()==4,"all gradient colors survive the renderer");
    }
    private static void collect(Component component,TextColor inherited,StringBuilder visible,List<Integer> colors) {
        TextColor color=component.color()==null?inherited:component.color();
        if(component instanceof TextComponent text)for(char character:text.content().toCharArray()) {
            visible.append(character);colors.add(color==null?null:color.value());
        }
        for(Component child:component.children())collect(child,color,visible,colors);
    }
    private static void check(boolean result,String message) { if(!result)throw new AssertionError(message);checks++; }
}
