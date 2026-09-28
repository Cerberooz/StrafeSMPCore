package cerberooz.cerberooz.strafeSMPCore;

import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.command.TeamAdminCommand;
import cerberooz.cerberooz.strafeSMPCore.command.TeamCommand;
import cerberooz.cerberooz.strafeSMPCore.command.DuelCommand;
import cerberooz.cerberooz.strafeSMPCore.command.MatchCommand;
import cerberooz.cerberooz.strafeSMPCore.command.StrafeSMPCoreCommand;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.module.DeathEffectModule;
import cerberooz.cerberooz.strafeSMPCore.placeholder.TeamPlaceholderExpansion;
import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import cerberooz.cerberooz.strafeSMPCore.team.BlacklistWordsConfig;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.configuration.file.YamlConfiguration;

import java.util.logging.Level;
import java.io.File;
import java.io.IOException;

public final class StrafeSMPCore extends JavaPlugin {
    private Database database;
    private TeamService teams;
    private BattleService battles;
    private Messages messages;
    private BlacklistWordsConfig blacklistWords;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        saveResource("messages.yml", false);
        messages = new Messages(this);
        try {
            prepareDatabaseConfig();
            blacklistWords = new BlacklistWordsConfig(this);
            database = new Database(this);
            database.connect();
            teams = new TeamService(this, database, blacklistWords);
            teams.load();
        } catch (Exception exception) {
            getLogger().log(Level.SEVERE, "Could not initialize StrafeSMPCore storage; disabling plugin.", exception);
            if (database != null) database.close();
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        battles = new BattleService(this, teams, messages);
        if (getConfig().getBoolean("modules.death-effect.enabled", true)) Bukkit.getPluginManager().registerEvents(new DeathEffectModule(this), this);
        if (getConfig().getBoolean("teams.enabled", true)) {
            TeamCommand teamCommand = new TeamCommand(this, teams, messages);
            getCommand("team").setExecutor(teamCommand);
            getCommand("team").setTabCompleter(teamCommand);
            getCommand("teama").setExecutor(new TeamAdminCommand(this, teams, messages));
        }
        StrafeSMPCoreCommand adminCommand = new StrafeSMPCoreCommand(this, database, messages);
        getCommand("strafe").setExecutor(adminCommand);
        getCommand("strafe").setTabCompleter(adminCommand);
        DuelCommand duelCommand = new DuelCommand(battles, messages);
        getCommand("duels").setExecutor(duelCommand);
        getCommand("duels").setTabCompleter(duelCommand);
        MatchCommand matchCommand = new MatchCommand(battles, messages);
        getCommand("match").setExecutor(matchCommand);
        getCommand("match").setTabCompleter(matchCommand);
        if (getConfig().getBoolean("battles.enabled", true)) battles.start();
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            new TeamPlaceholderExpansion(this, teams).register();
            getLogger().info("Registered PlaceholderAPI team placeholders.");
        }
        getLogger().info("StrafeSMPCore enabled with " + teams.all().size() + " teams.");
    }

    @Override
    public void onDisable() {
        if (battles != null) battles.shutdown();
        if (database != null) database.close();
    }

    public TeamService getTeams() { return teams; }
    public BattleService getBattles() { return battles; }

    public void reloadUserConfiguration() throws Exception {
        blacklistWords.reload();
        reloadConfig();
        messages.reload();
    }

    private void prepareDatabaseConfig() {
        File file = new File(getDataFolder(), "database.yml");
        boolean existed = file.exists();
        if (!existed) saveResource("database.yml", false);
        if (existed || !getConfig().isConfigurationSection("database")) return;
        YamlConfiguration databaseConfig = YamlConfiguration.loadConfiguration(file);
        for (String key : getConfig().getConfigurationSection("database").getKeys(true)) {
            Object value = getConfig().get("database." + key);
            if (value != null) databaseConfig.set("storage." + key, value);
        }
        try { databaseConfig.save(file); }
        catch (IOException exception) { throw new IllegalStateException("Could not migrate database settings to database.yml", exception); }
        getLogger().info("Migrated primary storage settings from config.yml to database.yml.");
    }
}
