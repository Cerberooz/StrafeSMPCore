package cerberooz.cerberooz.strafeSMPCore.module;

import static org.mockito.Mockito.*;

import cerberooz.cerberooz.strafeSMPCore.team.BlacklistWordMask;
import cerberooz.cerberooz.strafeSMPCore.team.BlacklistWordsConfig;
import cerberooz.cerberooz.strafeSMPCore.team.TeamBlacklist;

import io.papermc.paper.event.player.AsyncChatEvent;

import net.kyori.adventure.text.Component;

import org.bukkit.Bukkit;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.plugin.PluginManager;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

public final class ChatFilterVerification {
    private static int checks;

    public static void main(String[] args) {
        BlacklistWordMask mask = new BlacklistWordMask(List.of("fuck", "=ass", "nigger"));
        expect(mask.mask("Hi FUCK, friend").equals("Hi ****, friend"), "mask only matched word");
        expect(
                mask.mask("Class assignment").equals("Class assignment"),
                "whole-word false positives");
        expect(mask.mask("ass ass").equals("*** ***"), "multiple whole-word matches");
        expect(mask.mask("hello f.u.c.k!").equals("hello *******!"), "punctuation offsets");
        expect(mask.mask("hello f u c k!").equals("hello *******!"), "space offsets");
        expect(mask.mask("fuuck").equals("*****"), "stretched letters");
        expect(mask.mask("nigggger").equals("********"), "stretched doubled letter");
        expect(mask.mask("nig.g.g.er").equals("**********"), "stretched and separated doubled letter");
        expect(mask.mask("hi NIGGERS!").equals("hi *******!"), "singular rule also covers the whole plural");
        expect(mask.mask("nig.g.er.s").equals("**********"), "disguised plural includes the final letter");
        expect(mask.mask("niggers123").equals("niggers123"), "plural keeps the word boundary");
        expect(mask.mask("niger").equals("niger"), "required doubled letters retained");
        expect(mask.mask("ass same").equals("*** same"), "mask does not consume the following word");
        BlacklistWordMask shortRule = new BlacklistWordMask(List.of("ish"));
        expect(shortRule.mask("niggers").equals("niggers"), "plural is only enabled by the configured singular");
        expect(shortRule.mask("Finish and Finnish").equals("Finish and Finnish"), "short terms cannot mask word suffixes");
        expect(shortRule.mask("1.5.h").equals("*****"), "short terms still catch disguised whole words");
        expect(shortRule.mask("åishß").equals("åishß"), "Unicode letters keep a word together");
        expect(mask.mask("fUck f00d").equals("**** f00d"), "case folding preserves other words");
        expect(mask.mask("4ss").equals("***"), "common number substitutions");
        expect(
                mask.mask("İ ass 😀").equals("İ *** 😀"),
                "Unicode lowercase expansion keeps source offsets");
        expect(mask.mask("f&auck").equals("******"), "format codes between matched letters");

        var defaults =
                YamlConfiguration.loadConfiguration(
                        new File("src/main/resources/blacklist_words.yml"));
        BlacklistWordMask defaultMask = new BlacklistWordMask(defaults.getStringList("name-blacklist"));
        expect(defaultMask.mask("Finish it").equals("Finish it"), "do not match across ordinary words");
        expect(defaultMask.mask("Dickson finished it").equals("Dickson finished it"), "do not mask names containing a term");
        for (String entry : defaults.getStringList("name-blacklist")) {
            String term = entry.startsWith("=") ? entry.substring(1) : entry;
            for (String variant :
                    List.of(
                            term,
                            term.toUpperCase(Locale.ROOT),
                            String.join(".", term.split("")))) {
                String text = "hello " + variant + " friend";
                expect(
                        TeamBlacklist.blocks(text, List.of(entry)),
                        "existing blacklist recognizes variant");
                expect(
                        !new BlacklistWordMask(List.of(entry)).mask(text).equals(text),
                        "mask covers existing blacklist variant");
            }
        }
        eventAndReload();
        System.out.println("Chat filter verification passed: " + checks + " assertions");
    }

    private static void eventAndReload() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        BlacklistWordsConfig blacklist = mock(BlacklistWordsConfig.class);
        YamlConfiguration config = new YamlConfiguration();
        when(plugin.getConfig()).thenReturn(config);
        when(blacklist.names()).thenReturn(List.of("fuck"));
        try (var bukkit = mockStatic(Bukkit.class)) {
            bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
            ChatFilterModule module = new ChatFilterModule(plugin, blacklist);
            var legacy =
                    new AsyncPlayerChatEvent(true, mock(Player.class), "hi fuck", new HashSet<>());
            module.legacyChat(legacy);
            expect(
                    legacy.getMessage().equals("hi ****") && !legacy.isCancelled(),
                    "legacy chat delivers masked message");
            AsyncChatEvent paper = mock(AsyncChatEvent.class);
            when(paper.message()).thenReturn(Component.text("hi f u c k"));
            module.paperChat(paper);
            verify(paper).message(Component.text("hi *******"));
            checks++;
            config.set("modules.chat-filter.enabled", false);
            module.reload();
            expect(module.filter("fuck").equals("fuck"), "independent module toggle");
            config.set("modules.chat-filter.enabled", true);
            when(blacklist.names()).thenReturn(List.of("newterm"));
            module.reload();
            expect(
                    module.filter("fuck newterm").equals("fuck *******"),
                    "reload replaces stale blacklist");
            module.close();
            expect(module.filter("newterm").equals("newterm"), "shutdown releases filter");
        }
    }

    private static void expect(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
        checks++;
    }
}
