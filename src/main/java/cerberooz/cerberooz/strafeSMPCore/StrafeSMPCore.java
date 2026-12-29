package cerberooz.cerberooz.strafeSMPCore;

import cerberooz.cerberooz.strafeSMPCore.combatbody.CombatBodies;
import cerberooz.cerberooz.strafeSMPCore.claimables.Claimables;
import org.bukkit.entity.Player;
import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.bridge.AccountBridge;
import cerberooz.cerberooz.strafeSMPCore.command.TeamAdminCommand;
import cerberooz.cerberooz.strafeSMPCore.command.TeamCommand;
import cerberooz.cerberooz.strafeSMPCore.command.DuelCommand;
import cerberooz.cerberooz.strafeSMPCore.command.MatchCommand;
import cerberooz.cerberooz.strafeSMPCore.command.StrafeSMPCoreCommand;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import cerberooz.cerberooz.strafeSMPCore.module.DeathEffectModule;
import cerberooz.cerberooz.strafeSMPCore.module.ChatFunctionsModule;
import cerberooz.cerberooz.strafeSMPCore.module.ChatFilterModule;
import cerberooz.cerberooz.strafeSMPCore.module.CustomItemsModule;
import cerberooz.cerberooz.strafeSMPCore.module.ResourcePackMenu;
import cerberooz.cerberooz.strafeSMPCore.module.VoteModule;
import cerberooz.cerberooz.strafeSMPCore.recipes.RecipesModule;
import cerberooz.cerberooz.strafeSMPCore.recipes.RecipeMenus;
import cerberooz.cerberooz.strafeSMPCore.recipes.RecipeTables;
import cerberooz.cerberooz.strafeSMPCore.placeholder.TeamPlaceholderExpansion;
import cerberooz.cerberooz.strafeSMPCore.placeholder.RankedSkinProvider;
import cerberooz.cerberooz.strafeSMPCore.storage.Database;
import cerberooz.cerberooz.strafeSMPCore.storage.AccountService;
import cerberooz.cerberooz.strafeSMPCore.team.TeamService;
import cerberooz.cerberooz.strafeSMPCore.team.TeamChatService;
import cerberooz.cerberooz.strafeSMPCore.team.FriendlyFireRegions;
import cerberooz.cerberooz.strafeSMPCore.team.BlacklistWordsConfig;
import org.bukkit.Bukkit;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.logging.Level;

public final class StrafeSMPCore extends JavaPlugin {
    private Database database;
    private TeamService teams;
    private cerberooz.cerberooz.strafeSMPCore.rtpq.RtpqModule rtpq;
    private cerberooz.cerberooz.strafeSMPCore.team.TeamBenefits teamBenefits;
    private CombatBodies combatBodies;
    private Claimables claimables;
    private cerberooz.cerberooz.strafeSMPCore.team.LunarTeamView lunarTeamView;
    private BattleService battles;
    private Messages messages;
    private BlacklistWordsConfig blacklistWords;
    private ChatFunctionsModule chatFunctions;
    private ChatFilterModule chatFilter;
    private volatile TeamChatService teamChat;
    private CustomItemsModule customItems;
    private ResourcePackMenu resourcePackMenu;
    private cerberooz.cerberooz.strafeSMPCore.region.RegionPlus regionPlus;
    private cerberooz.cerberooz.strafeSMPCore.region.RegionFlags regionFlags;
    private cerberooz.cerberooz.strafeSMPCore.pack.PackEditor packEditor;
    private VoteModule voteModule;
    private cerberooz.cerberooz.strafeSMPCore.module.BanItemsModule banItems;
    private cerberooz.cerberooz.strafeSMPCore.module.CommandPortals commandPortals;
    private cerberooz.cerberooz.strafeSMPCore.media.MediaModule media;
    private RecipesModule recipes;
    private RecipeMenus recipeMenus;
    private RecipeTables recipeTables;
    private AccountService accountService;
    private AccountBridge accountBridge;
    private FriendlyFireRegions friendlyFireRegions = FriendlyFireRegions.disabled();
    private cerberooz.cerberooz.strafeSMPCore.axir.AxirModule axir;

    @Override
    public void onLoad() {
        friendlyFireRegions = FriendlyFireRegions.register(this);
        if (Bukkit.getPluginManager().getPlugin("WorldGuard") != null) {
            try { regionFlags = cerberooz.cerberooz.strafeSMPCore.region.RegionFlags.register(this); }
            catch (RuntimeException | LinkageError error) {
                getLogger().log(Level.WARNING, "Could not register RegionPlus WorldGuard flags. Use a full server restart.", error);
            }
        }
    }

    @Override
    public void onEnable() {
        try {
            cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.update(this, "config.yml");
            reloadConfig();
            prepareDatabaseConfig();
            cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.updateAll(this);
            reloadConfig();
        } catch (Exception error) {
            getLogger().log(Level.SEVERE, "Configuration upgrade failed; correct the YAML before restarting. Existing settings retained.", error);
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }
        messages = new Messages(this);
        try {
            accountService = new AccountService(this);
            blacklistWords = new BlacklistWordsConfig(this);
            database = new Database(this);
            database.connect();
            teams = new TeamService(this, database, blacklistWords);
            teams.load();
            teams.startTierRankingRefresh();
            chatFunctions = new ChatFunctionsModule(this, database, messages, blacklistWords);
        } catch (Exception exception) {
            getLogger().log(Level.SEVERE, "Could not initialize StrafeSMPCore storage; disabling plugin.", exception);
            if (database != null) database.close();
            Bukkit.getPluginManager().disablePlugin(this);
            return;
        }

        battles = new BattleService(this, teams, messages);
        try {
            teamBenefits = new cerberooz.cerberooz.strafeSMPCore.team.TeamBenefits(this, teams, database);
            teamBenefits.start();
        } catch (Exception failure) {
            getLogger().log(Level.SEVERE, "Could not initialize Team Benefits; benefits are unavailable.", failure);
            if (teamBenefits != null) teamBenefits.close();
            teamBenefits = null;
        }
        combatBodies = new CombatBodies(this);
        try { claimables = new Claimables(this); }
        catch (Exception | LinkageError failure) {
            getLogger().log(Level.SEVERE, "Could not initialize Claimables; check vouchers and claimables.yml.", failure);
        }
        Bukkit.getPluginManager().registerEvents(new cerberooz.cerberooz.strafeSMPCore.battle.ArenaAdminMenu(this, battles), this);
        accountBridge = new AccountBridge(this, accountService, battles);
        lunarTeamView = cerberooz.cerberooz.strafeSMPCore.team.LunarTeamView.start(this, battles);
        try {
            customItems = new CustomItemsModule(this, messages, teams);
            Bukkit.getPluginManager().registerEvents(customItems, this);
        } catch (Exception exception) {
            getLogger().log(Level.SEVERE, "Could not initialize the custom survival items module; other modules will continue.", exception);
        }
        if (getConfig().getBoolean("modules.vote.enabled", true)) {
            if (Bukkit.getPluginManager().isPluginEnabled("VotingPlugin")) {
                try {
                    voteModule = new VoteModule(this, database, messages);
                    Bukkit.getPluginManager().registerEvents(voteModule, this);
                } catch (Exception | LinkageError exception) {
                    getLogger().log(Level.SEVERE, "Could not initialize the voting module; other modules will continue.", exception);
                }
            } else {
                getLogger().warning("The voting module is enabled, but VotingPlugin is not installed or enabled; /vote will not be overridden.");
            }
        }
        try { media = new cerberooz.cerberooz.strafeSMPCore.media.MediaModule(this, messages); }
        catch (Exception | LinkageError e) { getLogger().log(Level.SEVERE, "Could not initialize Media module", e); }
        try { axir = new cerberooz.cerberooz.strafeSMPCore.axir.AxirModule(this); }
        catch (Exception | LinkageError e) { getLogger().log(Level.SEVERE, "Could not initialize AXIR Discord module", e); }
        recipes = new RecipesModule(this);
        recipeTables = new RecipeTables(this, recipes);
        Bukkit.getPluginManager().registerEvents(recipeTables, this);
        recipeMenus = new RecipeMenus(this, recipes);
        Bukkit.getPluginManager().registerEvents(recipeMenus, this);
        getCommand("recipes").setExecutor(recipeMenus);
        getCommand("recipes").setTabCompleter(recipeMenus);
        var recipeCommand = new cerberooz.cerberooz.strafeSMPCore.recipes.RecipeCommandRegistration(this, getCommand("recipes"));
        recipes.onCommandAvailability(recipeCommand::update);
        recipes.start();
        banItems = new cerberooz.cerberooz.strafeSMPCore.module.BanItemsModule(this);
        commandPortals = new cerberooz.cerberooz.strafeSMPCore.module.CommandPortals(this);
        try {
            rtpq = new cerberooz.cerberooz.strafeSMPCore.rtpq.RtpqModule(this);
            getCommand("rtpq").setExecutor(rtpq);getCommand("rtpq").setTabCompleter(rtpq);
        } catch(Exception failure) {getLogger().log(Level.SEVERE,"Could not initialize RTPQ",failure);}
        packEditor = new cerberooz.cerberooz.strafeSMPCore.pack.PackEditor(this);
        if (regionFlags != null) regionFlags.start();
        if (Bukkit.getPluginManager().isPluginEnabled("WorldGuard"))
            regionPlus = cerberooz.cerberooz.strafeSMPCore.region.RegionPlus.start(this, messages);
        chatFilter = new ChatFilterModule(this, blacklistWords);
        resourcePackMenu = new ResourcePackMenu(this, commandPortals, database);
        getCommand("pack").setExecutor(resourcePackMenu);
        getCommand("pack").setTabCompleter(resourcePackMenu);
        Bukkit.getPluginManager().registerEvents(resourcePackMenu, this);
        Bukkit.getPluginManager().registerEvents(teams, this);
        Bukkit.getOnlinePlayers().forEach(player -> teams.rememberPlayerName(player.getUniqueId(), player.getName()));
        if (getConfig().getBoolean("modules.death-effect.enabled", true)) Bukkit.getPluginManager().registerEvents(new DeathEffectModule(this), this);
        if (getConfig().getBoolean("teams.enabled", true)) {
            teamChat = new TeamChatService(this, teams, messages);
            Bukkit.getPluginManager().registerEvents(teamChat, this);
        }
        chatFunctions.start();
        if (getConfig().getBoolean("teams.enabled", true)) {
            TeamCommand teamCommand = new TeamCommand(this, teams, messages);
            getCommand("team").setExecutor(teamCommand);
            getCommand("team").setTabCompleter(teamCommand);
            TeamAdminCommand teamAdminCommand = new TeamAdminCommand(this, teams, messages);
            getCommand("teama").setExecutor(teamAdminCommand);
            getCommand("teama").setTabCompleter(teamAdminCommand);
        }
        StrafeSMPCoreCommand adminCommand = new StrafeSMPCoreCommand(this, database, teams, messages, customItems);
        getCommand("strafe").setExecutor(adminCommand);
        getCommand("strafe").setTabCompleter(adminCommand);
        DuelCommand duelCommand = new DuelCommand(battles, messages);
        getCommand("duel").setExecutor(duelCommand);
        getCommand("duel").setTabCompleter(duelCommand);
        getCommand("duels").setExecutor(duelCommand);
        getCommand("duels").setTabCompleter(duelCommand);
        MatchCommand matchCommand = new MatchCommand(battles, messages);
        getCommand("match").setExecutor(matchCommand);
        getCommand("match").setTabCompleter(matchCommand);
        if (getConfig().getBoolean("battles.enabled", true)) battles.start();
        if (Bukkit.getPluginManager().getPlugin("PlaceholderAPI") != null) {
            RankedSkinProvider skinProvider = new RankedSkinProvider(accountService);
            if (skinProvider.hasAccountApi()) getLogger().info("Enabled ranked account-skin placeholders using the Accounts API.");
            new TeamPlaceholderExpansion(this, teams, skinProvider).register();
            getLogger().info("Registered PlaceholderAPI team placeholders.");
        }
        getLogger().info("StrafeSMPCore enabled with " + teams.all().size() + " teams.");
    }

    @Override
    public void onDisable() {
        if(rtpq!=null)rtpq.close();
        if (teamBenefits != null) teamBenefits.close();
        if (regionFlags != null) regionFlags.close();
        if (regionPlus != null) regionPlus.close();
        if (packEditor != null) packEditor.close();
        if (claimables != null) claimables.close();
        if (chatFilter != null) chatFilter.close();
        if (resourcePackMenu != null) resourcePackMenu.close();
        if (commandPortals != null) commandPortals.close();
        if(combatBodies!=null)combatBodies.close();
        if (lunarTeamView != null) lunarTeamView.close();
        if (axir != null) axir.close();
        if (teamChat != null) teamChat.close();
        if (banItems != null) banItems.close();
        if (customItems != null) customItems.close();
        if (media != null) media.close();
        if (recipeMenus != null) recipeMenus.close();
        if (recipeTables != null) recipeTables.close();
        if (recipes != null) recipes.close();
        if (chatFunctions != null) chatFunctions.close();
        if (battles != null) battles.shutdown();
        if (accountBridge != null) accountBridge.close();
        if (accountService != null) accountService.close();
        if (voteModule != null) voteModule.close();
        if (teams != null) teams.flushStorageOnShutdown();
        if (database != null) database.close();
    }

    public CombatBodies getCombatBodies() { return combatBodies; }
    public Claimables getClaimables() { return claimables; }

    public boolean combatRecoveryPending(Player player) {
        return combatBodies != null && combatBodies.restorePending(player.getUniqueId());
    }

    public void resumeAfterCombatRecovery(Player player) {
        if (customItems != null) customItems.refreshPackAwareModels(player);
        if (banItems != null) banItems.queueCleanup(player);
        battles.resumeJoin(player);
    }
    public TeamService getTeams() { return teams; }
    public cerberooz.cerberooz.strafeSMPCore.rtpq.RtpqModule getRtpq() { return rtpq; }
    public cerberooz.cerberooz.strafeSMPCore.team.TeamBenefits getTeamBenefits() { return teamBenefits; }
    public cerberooz.cerberooz.strafeSMPCore.region.RegionPlus getRegionPlus() { return regionPlus; }
    public cerberooz.cerberooz.strafeSMPCore.region.RegionFlags getRegionFlags() { return regionFlags; }
    public cerberooz.cerberooz.strafeSMPCore.pack.PackEditor getPackEditor() { return packEditor; }
    public boolean isResourcePackLoaded(java.util.UUID playerId) {
        return resourcePackMenu != null && resourcePackMenu.isLoaded(playerId);
    }
    public FriendlyFireRegions getFriendlyFireRegions() { return friendlyFireRegions; }
    public TeamChatService getTeamChat() { return teamChat; }
    public ChatFilterModule getChatFilter() { return chatFilter; }
    public Database getDatabase() { return database; }
    public BattleService getBattles() { return battles; }
    public AccountService getAccountService() { return accountService; }
    public CustomItemsModule getCustomItems() { return customItems; }
    public RecipesModule getRecipes() { return recipes; }
    public RecipeMenus getRecipeMenus() { return recipeMenus; }
    public RecipeTables getRecipeTables() { return recipeTables; }
    public cerberooz.cerberooz.strafeSMPCore.module.BanItemsModule getBanItems() { return banItems; }
    public cerberooz.cerberooz.strafeSMPCore.module.CommandPortals getCommandPortals() { return commandPortals; }

    public void reloadUserConfiguration() throws Exception {
        // Both entry points run on main; do not race an asynchronous config.yml replacement.
        if (battles != null && battles.configurationSavePending())
            throw new IllegalStateException("A queue setting is saving. Retry configuration reload shortly.");
        cerberooz.cerberooz.strafeSMPCore.config.ConfigDefaults.updateAll(this);
        blacklistWords.reload();
        reloadConfig();
        chatFilter.reload();
        if (teamBenefits != null) teamBenefits.reload();
        if (claimables != null) claimables.reload();
        database.points().reloadLeaderboardRegion();
        if (teams != null) teams.syncLeaderboardProfiles().exceptionally(error -> {
            getLogger().warning("Could not queue leaderboard profile and region refresh: " + error.getMessage());
            return null;
        });
        messages.reload();
        if (teamChat != null) teamChat.reload();
        chatFunctions.reload();
        if (battles != null) battles.reloadConfiguration();
        if (customItems != null) customItems.reload();
        if (media != null) media.reload();
        if (axir != null) axir.close();
        axir = new cerberooz.cerberooz.strafeSMPCore.axir.AxirModule(this);
        if (recipes != null) recipes.reload();
        if (banItems != null) banItems.reload(null);
        if (commandPortals != null) commandPortals.reloadConfiguration();
        if (rtpq != null) rtpq.reload();
        if (packEditor != null) packEditor.reload();
        if (regionPlus != null) regionPlus.reload();
        if (voteModule != null) voteModule.reload();
        else if (getConfig().getBoolean("modules.vote.enabled", true)
            && Bukkit.getPluginManager().isPluginEnabled("VotingPlugin")) {
            voteModule = new VoteModule(this, database, messages);
            Bukkit.getPluginManager().registerEvents(voteModule, this);
        }
    }

    private void prepareDatabaseConfig() {
        File file = new File(getDataFolder(), "database.yml");
        boolean existed = file.exists();
        if (!existed) saveResource("database.yml", false);
        YamlConfiguration databaseConfig = new YamlConfiguration();
        try { databaseConfig.load(file); }
        catch (IOException | org.bukkit.configuration.InvalidConfigurationException invalid) {
            throw new IllegalStateException("Could not load database.yml; existing settings were not migrated", invalid);
        }
        boolean changed = false;
        if (!databaseConfig.isConfigurationSection("recipe-db")) {
            // Explicit safe defaults also cover private builds with an older bundled database.yml.
            java.util.Map<String,Object> defaults = java.util.Map.of(
                    "type", "sqlite", "sqlite-file", "recipes.db", "mysql.host", "127.0.0.1",
                    "mysql.port", 3306, "mysql.database", "strafe_recipes", "mysql.username", "root",
                    "mysql.password", "", "mysql.ssl-mode", "auto");
            defaults.forEach((key,value) -> databaseConfig.set("recipe-db." + key,value));
            changed = true;
        }
        if (!existed && getConfig().isConfigurationSection("database")) {
            for (String key : getConfig().getConfigurationSection("database").getKeys(true)) {
                Object value = getConfig().get("database." + key);
                if (value != null) databaseConfig.set("storage." + key, value);
            }
            changed = true;
        }
        boolean legacyAccount = getConfig().isConfigurationSection("account");
        if (legacyAccount) {
            for (String key : getConfig().getConfigurationSection("account").getKeys(true)) {
                if (getConfig().isConfigurationSection("account." + key)) continue;
                if (key.startsWith("skin-resolution.")) continue; // Skin resolution now belongs to Velocity.
                if (existed && databaseConfig.contains("account." + key, true)) continue;
                databaseConfig.set("account." + key, getConfig().get("account." + key));
            }
            changed = true;
        }
        if (changed) {
            try { databaseConfig.save(file); }
            catch (IOException exception) { throw new IllegalStateException("Could not migrate settings to database.yml", exception); }
            getLogger().info("Migrated storage/account settings to database.yml.");
        }
    }
}
