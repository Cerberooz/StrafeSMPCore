package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.DyeColor;
import org.bukkit.Material;
import org.bukkit.OfflinePlayer;
import org.bukkit.block.banner.Pattern;
import org.bukkit.block.banner.PatternType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.BannerMeta;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.plugin.java.JavaPlugin;

/** All buttons are view-only items; services and commands recheck permissions on execution. */
public final class TeamMenus implements Listener {
    private static final String ACCENT = "&#6FE7FF";
    private final JavaPlugin plugin;
    private final TeamService teams;
    private final Messages messages;
    private final BattleService battles;
    private final BiConsumer<Player, String[]> command;
    private final TeamTextInput input;
    private final TeamInvitePrompt inviteInput;
    private final TeamBenefits benefits;

    public TeamMenus(JavaPlugin plugin, TeamService teams, Messages messages, BattleService battles,
                     BiConsumer<Player, String[]> command) {
        this.plugin = plugin; this.teams = teams; this.messages = messages; this.battles = battles; this.command = command;
        input = new TeamTextInput(plugin);
        inviteInput = new TeamInvitePrompt(plugin);
        benefits = plugin instanceof cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore core ? core.getTeamBenefits() : null;
        if (benefits != null) benefits.menuRefresh(player -> {
            if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu && menu.page.equals("benefits")) {
                Team team = teams.byPlayer(player.getUniqueId()); if (team != null) benefits(player, team); else open(player);
            }
        });
        Bukkit.getPluginManager().registerEvents(this, plugin);
    }

    public void open(Player player) {
        Team team = teams.byPlayer(player.getUniqueId());
        if (team == null) { noTeam(player); return; }
        Menu menu = menu(player, team, 54, "Team", "main");
        put(menu, 4, teamSummary(player, team), click -> {
            if (manage(player, team)) bannerEditor(player, team, team.banner());
        });
        put(menu, 11, head(player.getUniqueId(), "Members", "&7Members: &f" + team.members().size() + "/" + teams.memberCap(team),
            "&7Unlock more member slots by upgrading the team", "➜ &fClick to view"), click -> members(player, team, 0));
        put(menu, 13, item(team.rank().icon(), "Team Tiers", "▸ &f" + team.rank().display(), "➜ &fClick to view"), click -> ranks(player, team));
        put(menu, 15, benefitsItem(player, team), click -> benefits(player, team));
        put(menu, 29, item(Material.WHITE_BED, "Team Home", "▸ &fLeft click to teleport", "▸ &fRight click to set"), click -> {
            if (click.isRightClick()) run(player, "sethome"); else if (click.isLeftClick()) { player.closeInventory(); run(player, "home"); }
        });
        put(menu, 31, item(Material.LECTERN, "Team Warps", "&7Warps: &f" + team.warps().size() + "/" + teams.warpCap(team),
            "&7Unlock more warps by upgrading the team", "➜ &fClick to view"), click -> warps(player, team, 0));
        int position = teams.ranked().indexOf(team) + 1;
        put(menu, 33, item(Material.DIAMOND_SWORD, "Team Battles", "▸ &fRanking &8» " + (position > 0 ? "&e#" + position : "&7Unranked"),
            "▸ &fElo &8» &b" + team.points(), "➜ &fClick to view"), click -> run(player, "battles"));
        put(menu, 45, item(Material.BEDROCK, "Leave Team", "➜ &fClick to leave"), click -> confirm(player, team, "Leave Team", "Leave " + TeamFormatting.plain(team.name()) + "?",
            () -> { player.closeInventory(); run(player, "leave"); }, () -> open(player)));
        put(menu, 49, item(Material.BOOK, "Team Guide", "➜ &fClick to view"), click -> guide(player, team));
        close(menu, 53, player);
        show(player, menu);
    }

    private void noTeam(Player player) {
        Menu menu = menu(player, null, 27, "Teams", "no-team");
        put(menu, 11, item(Material.WHITE_BANNER, "Create Team", "➜ &fClick to name your team"), click ->
            input.open(player, "Team Name", "", value -> { open(player); run(player, "create", value); }, () -> open(player)));
        List<Team> invitations = teams.invitedTeams(player.getUniqueId());
        put(menu, 15, item(Material.WRITABLE_BOOK, "Invitations", "▸ &f" + invitations.size() + " pending"), click -> invitations(player, 0));
        close(menu, 26, player); show(player, menu);
    }

    private void invitations(Player player, int page) {
        Menu menu = menu(player, null, 54, "Team Invitations", "invitations");
        List<Team> pending = teams.invitedTeams(player.getUniqueId());
        for (int index = page * 45; index < Math.min(pending.size(), (page + 1) * 45); index++) {
            Team target = pending.get(index);
            put(menu, index - page * 45, banner(target, target.name(), "▸ &fLeft click to accept", "▸ &fRight click to decline"),
                click -> { run(player, click.isRightClick() ? "decline" : "accept", target.id().toString()); });
        }
        navigation(menu, player, page, pending.size(), next -> invitations(player, next), () -> open(player));
        show(player, menu);
    }

    private void info(Player player, Team team) {
        Menu menu = menu(player, team, 27, "Team Info", "info");
        put(menu, 11, item(Material.ANVIL, "Team Name", "▸ &fName: " + team.name(), "➜ &fRight click to change"), click -> {
            if (click.isRightClick() && owner(player, team))
                ask(player, team, "Team Name", TeamFormatting.plain(team.name()), value -> run(player, "name", value), () -> info(player, team));
        });
        put(menu, 15, item(Material.NAME_TAG, "Team Prefix", "▸ &fPrefix: " + team.prefix(), "➜ &fRight click to change"), click -> {
            if (click.isRightClick() && owner(player, team))
                ask(player, team, "Team Prefix", TeamFormatting.plain(team.prefix()), value -> run(player, "prefix", value), () -> info(player, team));
        });
        back(menu, 26, () -> open(player)); show(player, menu);
    }

    private TeamBenefits.View benefitView(Team team) {
        return benefits == null ? new TeamBenefits.View(false,0,1,0,0,-1,"1 Rare Key per eligible member",false) : benefits.view(team);
    }
    private TeamRank moneyTier(){return benefits==null?TeamRank.DIAMOND:benefits.moneyTier();}
    private TeamRank keyTier(){return benefits==null?TeamRank.GOLD:benefits.keyTier();}
    private boolean moneyUnlocked(Team team){return team.rank().ordinal()>=moneyTier().ordinal();}
    private boolean keyUnlocked(Team team){return team.rank().ordinal()>=keyTier().ordinal();}
    private Map<String,String> benefitValues(Player player,Team team) {
        var state=benefitView(team);
        return Map.of("online",Integer.toString(state.online()),"money_multiplier",String.format(Locale.ROOT,"%.2f",state.money()),
            "money_step",String.format(Locale.ROOT,"%.2f",benefits==null?.02:benefits.moneyStep()),
            "progress_bar",keyUnlocked(team)?bar(state.percent()):"&cUnlocks at "+keyTier().display(),"time_remaining",duration(state.remainingSeconds()),
            "claim_count",Integer.toString(benefits==null?0:benefits.claimCount(player.getUniqueId())),
            "completed",Long.toString(benefits==null?0:benefits.completed(team)),
            "reward_name",plugin.getConfig().getString("teams.benefits.key-all.reward-name","Mythic Keys"),
            "money_tier",moneyTier().display(),"key_all_tier",keyTier().display());
    }
    private String benefitText(String value,Map<String,String> values) {
        for(var entry:values.entrySet())value=value.replace("%"+entry.getKey()+"%",entry.getValue());return value;
    }
    private String[] benefitLore(String path,List<String> fallback,Map<String,String> values) {
        String key="teams.benefits."+path;
        return (plugin.getConfig().isList(key)?plugin.getConfig().getStringList(key):fallback).stream().map(line->benefitText(line,values)).toArray(String[]::new);
    }
    private ItemStack benefitsItem(Player player,Team team) {
        return display(new ItemStack(Material.EMERALD),ACCENT+"&lTeam Benefits",benefitLore("overview-lore",List.of(
            "&8Grow stronger together","","&d&lINFORMATION","&7Online Members: &f%online%","&7Money Boost: &a×%money_multiplier%","",
            "&d&lTEAM KEY ALL","%progress_bar%","&7Stored Rewards: &f%claim_count% %reward_name%","","&e➜ Click to view benefits"),benefitValues(player,team)));
    }
    public void benefits(Player player, Team team) {
        Menu menu=menu(player,team,27,"Team Benefits","benefits");
        Map<String,String> values=benefitValues(player,team);
        String[] moneyLore=moneyUnlocked(team)?benefitLore("money.lore",List.of(
            "&8Grind harder together","","&d&lINFORMATION","&7Online Members: &f%online%","&7Current Team Multiplier: &a×%money_multiplier%","",
            "&7Gain &a+%money_step% &7money multiplier","&7for every other online team member."),values):benefitLore("money.locked-lore",List.of(
            "&8Grind harder together","","&d&lINFORMATION","&cLocked","&7Unlocks at &b%money_tier% &7team tier."),values);
        put(menu,15,display(new ItemStack(Material.EMERALD),ACCENT+"&lMoney Boost",moneyLore),null);
        List<String> keyLore=new ArrayList<>(Arrays.asList(benefitLore("key-all.lore",List.of(
            "&8Earn rewards together","","&d&lINFORMATION","%progress_bar%","&7Next Key All: &f%time_remaining%",""),values)));
        boolean canClaim=keyUnlocked(team)&&benefits!=null&&benefits.claimCount(player.getUniqueId())>0;
        keyLore.addAll(Arrays.asList(benefitLore(canClaim?"key-all.claim-lore":"key-all.empty-lore",canClaim?List.of(
            "&7Your team has completed &f%completed% &7team key alls!","&e➜ Click to claim x%claim_count% %reward_name%"):
            List.of("&7Your team has completed &f%completed% &7team key alls!","&7No rewards to claim yet."),values)));
        if(!keyUnlocked(team))keyLore=new ArrayList<>(Arrays.asList(benefitLore("key-all.locked-lore",List.of(
            "&8Earn rewards together","","&d&lINFORMATION","&cLocked","&7Unlocks at &6%key_all_tier% &7team tier.",
            "&7Stored Rewards: &f%claim_count% %reward_name%"),values)));
        put(menu,11,display(new ItemStack(Material.CYAN_CANDLE),ACCENT+"&lTeam Key All",keyLore.toArray(String[]::new)),click->{
            if(!canClaim||menu.submitted)return;menu.submitted=true;
            benefits.claim(player).whenComplete((count,error)->main(()->{
                menu.submitted=false;if(!player.isOnline())return;
                if(error!=null)notice(player,"Could not claim rewards. Please try again.");
                else if(count>0){var claimed=new HashMap<>(values);claimed.put("claim_count",count.toString());player.sendMessage(text(benefitText(plugin.getConfig().getString("teams.benefits.key-all.claim-message","&aClaiming x%claim_count% %reward_name%."),claimed)));}
                if(teams.byPlayer(player.getUniqueId())==team&&player.getOpenInventory().getTopInventory()==menu.inventory)benefits(player,team);
            }));
        });
        back(menu,26,()->open(player));show(player,menu);
    }
    private static String bar(double percent) {
        int filled=Math.max(0,Math.min(10,(int)(percent/10)));
        return "&a"+"█".repeat(filled)+"&8"+"█".repeat(10-filled)+" &f"+(int)percent+"%";
    }
    private static String duration(long seconds) {
        if(seconds<0)return "Paused";
        if(seconds>=3600)return seconds/3600+"h "+seconds%3600/60+"m";
        return seconds/60+"m "+seconds%60+"s";
    }

    public void guide(Player player, Team team) {
        Menu menu = menu(player, team, 27, "Team Guide", "guide");
        put(menu, 10, item(Material.ENDER_CHEST, "Team Enderchest", "⟡ &lCOMMAND", "▸ &f/team echest", "➜ &fClick to open"), click -> run(player, "echest"));
        put(menu, 12, item(Material.BELL, "Team Call", "⟡ &lCOMMAND", "▸ &f/team call", "➜ &fClick to call"), click -> run(player, "call"));
        put(menu, 14, display(new ItemStack(Material.IRON_SWORD), (team.friendlyFire() ? "&a" : "&c") + "&lTEAM PVP",
            "&8Friendly combat", "", "&d&lINFORMATION", "&fAllow teammates to fight each other.", "",
            "&7Status: " + (team.friendlyFire() ? "&aEnabled" : "&cDisabled"), "",
            "&e➜ Click to toggle team PvP"), click -> run(player, "pvp"));
        put(menu, 16, item(Material.CAMPFIRE, "Team Allies", "⟡ &lCOMMANDS", "▸ &f/team ally <team>",
            "▸ &f/team ally accept <team>", "➜ &fClick to view"), click -> allies(player, team, 0));
        back(menu, 26, () -> open(player)); show(player, menu);
    }

    private void allies(Player player, Team team, int page) {
        Menu menu = menu(player, team, 54, "Team Allies", "allies");
        List<Team> list = teams.alliances().allies(team);
        for (int index = page * 45; index < Math.min(list.size(), (page + 1) * 45); index++) {
            Team ally = list.get(index);
            put(menu, index - page * 45, banner(ally, ally.name(), "▸ &f[" + ally.prefix() + "]", "➜ &fRight click to neutral"), click -> {
                if (click.isRightClick() && manage(player, team)) confirm(player, team, "Remove Ally", "Neutral with " + TeamFormatting.plain(ally.name()) + "?",
                    () -> { allies(player, team, page); run(player, "neutral", ally.id().toString()); }, () -> allies(player, team, page));
            });
        }
        put(menu, 4 + 45, item(Material.BOOK, "Alliances", "▸ &f/team ally <team>", "▸ &f/team ally accept <team>"), null);
        navigation(menu, player, page, list.size(), next -> allies(player, team, next), () -> guide(player, team));
        show(player, menu);
    }

    private void ranks(Player player, Team team) {
        Menu menu = menu(player, team, 54, "Team Tiers", "ranks");
        String balance;
        try { balance = money(TeamEconomy.resolve(plugin.getConfig()).balance(player)); }
        catch (Exception error) { balance = "Unavailable"; }
        put(menu, 0, display(head(player.getUniqueId(), player.getName()), ACCENT + player.getName(),
            "&7Balance: &a" + balance), null);
        put(menu, 4, rankItem(team.rank(), true, "Current Tier"), null);
        int[] slots = {20, 22, 24, 39, 41};
        for (TeamRank rank : TeamRank.values()) {
            boolean unlocked = rank.ordinal() <= team.rank().ordinal();
            ItemStack icon = rankItem(rank, unlocked, unlocked ? "Unlocked" : "Cost: " + money(rank.price(plugin.getConfig())));
            put(menu, slots[rank.ordinal()], icon, click -> {
                if (unlocked) return;
                if (!team.owner().equals(player.getUniqueId())) { notice(player, "Only the owner can upgrade."); return; }
                if (rank.ordinal() != team.rank().ordinal() + 1) { notice(player, "Unlock the previous tier first."); return; }
                double quoted = rank.price(plugin.getConfig());
                confirm(player, team, "Upgrade Team Tier", rank.display() + " for " + money(quoted) + "?",
                    () -> {
                        if (Double.compare(quoted, rank.price(plugin.getConfig())) != 0) {
                            notice(player, "The price changed. Review the rank again."); ranks(player, team); return;
                        }
                        player.closeInventory();
                        complete(player, team, teams.upgradeRank(player, team, rank), () -> ranks(player, team));
                    }, () -> ranks(player, team));
            });
        }
        back(menu, 53, () -> open(player)); show(player, menu);
    }

    private ItemStack rankItem(TeamRank rank, boolean unlocked, String status) {
        String color = "&" + rank.color();
        ItemStack item = display(new ItemStack(rank.icon()), color + "&l" + rank.display(),
            "&8Team upgrade", "", "&d&lPERKS",
            "&7Members: " + color + rank.members(plugin.getConfig()),
            "&7Warps: " + color + rank.warps(plugin.getConfig()),
            "&7Enderchest rows: " + color + rank.rows(plugin.getConfig()), "",
            (unlocked ? "&a" : "&e") + status);
        var meta = item.getItemMeta();
        meta.setEnchantmentGlintOverride(unlocked); meta.addItemFlags(ItemFlag.HIDE_ENCHANTS);
        item.setItemMeta(meta); return item;
    }

    public void warps(Player player, Team team, int page) {
        Menu menu = menu(player, team, 27, "Team Warps", "warps");
        List<String> names = new ArrayList<>(team.warps().keySet());
        int maximum = Arrays.stream(TeamRank.values()).mapToInt(rank -> rank.warps(plugin.getConfig())).max().orElse(4);
        int total = Math.max(maximum, names.size());
        int[] slots = {10, 12, 14, 16};
        for (int offset = 0; offset < slots.length && page * slots.length + offset < total; offset++) {
            int position = page * slots.length + offset;
            int slot = slots[offset];
            String name = position < names.size() ? names.get(position) : null;
            if (name != null) {
                ItemStack book = item(Material.ENCHANTED_BOOK, name, "▸ &fLeft click to warp", "▸ &fRight click to remove");
                var meta = book.getItemMeta(); meta.addItemFlags(ItemFlag.HIDE_ENCHANTS); book.setItemMeta(meta);
                put(menu, slot, book, click -> {
                    if (click.isRightClick() && manage(player, team)) confirm(player, team, "Remove Warp", "Remove " + name + "?",
                        () -> complete(player, team, teams.deleteWarp(team, name), () -> warps(player, team, page)),
                        () -> warps(player, team, page));
                    else if (click.isLeftClick()) {
                        player.closeInventory();
                        if (!team.warpPassword(name).isEmpty() && !team.hasPermission(player.getUniqueId()))
                            ask(player, team, "Warp Password", "", value -> { player.closeInventory(); run(player, "warp", name, value); }, () -> warps(player, team, page));
                        else run(player, "warp", name);
                    }
                });
            } else if (position < teams.warpCap(team)) {
                put(menu, slot, item(Material.WRITABLE_BOOK, "Empty Warp", "➜ &fRight click to set"), click -> {
                    if (click.isRightClick() && manage(player, team))
                        ask(player, team, "Warp Name", "", value -> run(player, "setwarp", value), () -> warps(player, team, page));
                });
            } else {
                TeamRank unlock = Arrays.stream(TeamRank.values()).filter(rank -> rank.warps(plugin.getConfig()) > position).findFirst().orElse(TeamRank.NETHERITE);
                ItemStack locked = new ItemStack(Material.BARRIER);
                var meta = locked.getItemMeta(); meta.displayName(text("&c&lLocked"));
                meta.lore(List.of(text("&7🔒 Unlocks at &b" + unlock.display() + " &7team tier")));
                locked.setItemMeta(meta); put(menu, slot, locked, null);
            }
        }
        if (page > 0) put(menu, 18, item(Material.ARROW, "Previous"), click -> warps(player, team, page - 1));
        if ((page + 1) * slots.length < total) put(menu, 22, item(Material.ARROW, "Next"), click -> warps(player, team, page + 1));
        back(menu, 26, () -> open(player)); show(player, menu);
    }

    private void members(Player player, Team team, int page) {
        Menu menu = menu(player, team, 54, "Team Members", "members");
        for (int slot = 0; slot < 54; slot++) {
            if (slot < 9 || slot >= 45 || slot % 9 == 0 || slot % 9 == 8)
                menu.inventory.setItem(slot, item(Material.GRAY_STAINED_GLASS_PANE, " "));
        }
        boolean owner = team.owner().equals(player.getUniqueId());
        put(menu, 4, item(Material.BOOK, "Controls", owner ? new String[] {"▸ &fLeft click &8» &fPromote", "▸ &fRight click &8» &fDemote",
            "▸ &fShift left click &8» &fKick"} : new String[] {"▸ &fView team members"}), null);
        List<Map.Entry<UUID, Team.Role>> members = team.members().entrySet().stream()
            .sorted(Comparator.comparingInt(entry -> entry.getValue().ordinal())).toList();
        List<Integer> content = new ArrayList<>();
        for (int slot = 9; slot < 45; slot++) if (slot % 9 != 0 && slot % 9 != 8) content.add(slot);
        for (int index = page * content.size(); index < Math.min(members.size(), (page + 1) * content.size()); index++) {
            var member = members.get(index);
            UUID target = member.getKey();
            String name = playerName(target);
            List<String> lore = new ArrayList<>();
            lore.add("&7Role: &f" + title(member.getValue().name()));
            lore.add("&7Status: " + (Bukkit.getPlayer(target) == null ? "&8Offline" : "&aOnline"));
            if (owner && !target.equals(player.getUniqueId())) {
                lore.add("");
                if (member.getValue() == Team.Role.MEMBER || member.getValue() == Team.Role.MANAGER)
                    lore.add("&7Left click: &fPromote");
                if (member.getValue() == Team.Role.MANAGER) lore.add("&7Right click: &fDemote");
                if (battles == null || battles.canChangeTeamMember(team, target))
                    lore.add("&7Shift left click: &cKick");
            }
            ItemStack card = head(target, name);
            card = display(card, ACCENT + name, lore.toArray(String[]::new));
            put(menu, content.get(index - page * content.size()), card, click -> {
                if (!team.owner().equals(player.getUniqueId())) return;
                if (target.equals(player.getUniqueId())) return;
                if (click == ClickType.SHIFT_LEFT) {
                    confirm(player, team, "Kick Member", "Kick " + name + "?",
                        () -> { members(player, team, page); run(player, "kick", target.toString()); }, () -> members(player, team, page));
                } else if (click == ClickType.LEFT) {
                    if (team.role(target) == Team.Role.MANAGER) confirm(player, team, "Transfer Ownership", "Make " + name + " owner?",
                        () -> { members(player, team, page); run(player, "promote", target.toString()); }, () -> members(player, team, page));
                    else run(player, "promote", target.toString());
                } else if (click == ClickType.RIGHT && team.role(target) == Team.Role.MANAGER) run(player, "demote", target.toString());
            });
        }
        if (page > 0) put(menu, 48, item(Material.ARROW, "Previous"), click -> members(player, team, page - 1));
        if ((page + 1) * content.size() < members.size()) put(menu, 50, item(Material.ARROW, "Next"), click -> members(player, team, page + 1));
        put(menu, 45, item(Material.WRITABLE_BOOK, "Invite Member", "➜ &fClick to invite"), click -> {
            if (!manage(player, team)) return;
            Runnable back = () -> {
                if (teams.byPlayer(player.getUniqueId()) == team) members(player, team, page); else open(player);
            };
            inviteInput.open(player, value -> {
                if (teams.byPlayer(player.getUniqueId()) != team) { open(player); return; }
                members(player, team, page); run(player, "invite", value);
            }, back);
        });
        back(menu, 49, () -> open(player)); show(player, menu);
    }

    private void bannerEditor(Player player, Team team, ItemStack draft) {
        Menu menu = menu(player, team, 27, "Banner Editor", "banner");
        DyeColor base = DyeColor.valueOf(draft.getType().name().replace("_BANNER", ""));
        List<String> details = new ArrayList<>();
        details.add("&7Base Color: &f" + title(base.name()));
        List<Pattern> layers = ((BannerMeta) draft.getItemMeta()).getPatterns();
        if (layers.isEmpty()) details.add("&7Patterns: &fNone");
        else {
            details.add("&7Patterns (bottom to top):");
            for (int index = 0; index < layers.size(); index++) {
                Pattern layer = layers.get(index);
                details.add("&7" + (index + 1) + ". &f" + title(layer.getPattern().getKey().getKey())
                    + " &8— &f" + title(layer.getColor().name()));
            }
        }
        put(menu, 4, named(draft, "Team Banner", details.toArray(String[]::new)), null);
        put(menu, 10, item(Material.valueOf(base.name() + "_WOOL"), "Base Color", "➜ &fClick to choose"), click -> colors(player, team, draft, null, false));
        put(menu, 12, item(Material.FLOW_BANNER_PATTERN, "Add Pattern", "➜ &fClick to choose"), click -> patterns(player, team, draft, 0));
        put(menu, 14, item(Material.SHEARS, "Remove Layer", "➜ &fClick to remove latest"), click -> editBanner(player, team, menu, changed -> {
            BannerMeta meta = (BannerMeta) changed.getItemMeta();
            if (meta.numberOfPatterns() > 0) meta.removePattern(meta.numberOfPatterns() - 1);
            changed.setItemMeta(meta);
        }));
        put(menu, 16, item(Material.RED_DYE, "Reset Banner", "➜ &fClick to reset to white"), click -> editBanner(player, team, menu, changed -> {
            changed.setType(Material.WHITE_BANNER);
            BannerMeta meta = (BannerMeta) changed.getItemMeta(); meta.setPatterns(List.of()); changed.setItemMeta(meta);
        }));
        put(menu, 22, item(Material.EMERALD, "Get Team Banner", "&7Design changes save automatically.",
            "➜ &fClick to receive your team banner"), click -> {
            if (menu.submitted || !manage(player, team)) return;
            menu.submitted = true;
            ItemStack copy = team.banner(); copy.setAmount(1);
            var meta = copy.getItemMeta();
            meta.displayName(text("&r" + TeamFormatting.withDefaultGold(team.name()) + " &r&6["
                + TeamFormatting.withDefaultGold(team.prefix()) + "&r&6]"));
            meta.lore(null);
            copy.setItemMeta(meta);
            Map<Integer, ItemStack> overflow = player.getInventory().addItem(copy);
            for (ItemStack remainder : overflow.values()) player.getWorld().dropItemNaturally(player.getLocation(), remainder);
            if (!overflow.isEmpty()) player.sendMessage(text("&eYour inventory is full. Your team banner was dropped at your feet."));
            open(player);
        });
        back(menu, 26, () -> open(player)); show(player, menu);
    }

    /** Persist each edit before displaying it, and edit the latest committed design. */
    private void editBanner(Player player, Team team, Menu menu, Consumer<ItemStack> edit) {
        if (menu.submitted || !manage(player, team)) return;
        ItemStack changed = team.banner();
        edit.accept(changed);
        if (((BannerMeta) changed.getItemMeta()).numberOfPatterns() > 16) {
            notice(player, "The banner has 16 layers."); return;
        }
        menu.submitted = true;
        teams.setBanner(player.getUniqueId(), team, changed).whenComplete((unused, error) -> main(() -> {
            menu.submitted = false;
            if (!player.isOnline() || teams.byPlayer(player.getUniqueId()) != team) return;
            if (error != null) notice(player, "Could not save the banner change. Please try again.");
            if (player.getOpenInventory().getTopInventory() == menu.inventory) bannerEditor(player, team, team.banner());
        }));
    }

    private void patterns(Player player, Team team, ItemStack draft, int page) {
        Menu menu = menu(player, team, 54, "Banner Patterns", "patterns");
        List<PatternType> patterns = Arrays.asList(PatternType.values());
        for (int index = page * 45; index < Math.min(patterns.size(), (page + 1) * 45); index++) {
            PatternType pattern = patterns.get(index);
            ItemStack icon = TeamBanners.plain(DyeColor.WHITE);
            BannerMeta meta = (BannerMeta) icon.getItemMeta();
            meta.addPattern(new Pattern(DyeColor.BLACK, pattern)); icon.setItemMeta(meta);
            put(menu, index - page * 45, named(icon, title(pattern.getKey().getKey()), "➜ &fClick to choose"), click -> {
                if (((BannerMeta) draft.getItemMeta()).numberOfPatterns() >= 16) { notice(player, "The banner has 16 layers."); return; }
                colors(player, team, draft, pattern, true);
            });
        }
        navigation(menu, player, page, patterns.size(), next -> patterns(player, team, draft, next),
            () -> bannerEditor(player, team, draft)); show(player, menu);
    }

    private void colors(Player player, Team team, ItemStack draft, PatternType pattern, boolean dye) {
        Menu menu = menu(player, team, 27, dye ? "Pattern Color" : "Banner Base Color", dye ? "dyes" : "wool");
        for (DyeColor color : DyeColor.values()) {
            ItemStack icon = new ItemStack(Material.valueOf(color.name() + (dye ? "_DYE" : "_WOOL")));
            put(menu, color.ordinal(), named(icon, title(color.name()), "➜ &fClick to choose"), click -> editBanner(player, team, menu, changed -> {
                BannerMeta meta = (BannerMeta) changed.getItemMeta();
                if (dye) meta.addPattern(new Pattern(color, pattern));
                else changed.setType(Material.valueOf(color.name() + "_BANNER"));
                changed.setItemMeta(meta);
            }));
        }
        back(menu, 26, () -> bannerEditor(player, team, draft)); show(player, menu);
    }

    private void confirm(Player player, Team team, String title, String question, Runnable yes, Runnable no) {
        Menu menu = menu(player, team, 27, title, "confirm");
        put(menu, 11, item(Material.LIME_CONCRETE, "Confirm", "▸ &f" + question), click -> {
            if (menu.submitted) return; menu.submitted = true; yes.run();
        });
        put(menu, 13, banner(team, team.name(), "▸ &f" + question), null);
        put(menu, 15, item(Material.RED_CONCRETE, "Cancel"), click -> no.run());
        back(menu, 26, no); show(player, menu);
    }

    public void refresh(Player player) {
        if (!player.isOnline() || player.getOpenInventory() == null) return;
        if (player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu) {
            Team team = teams.byPlayer(player.getUniqueId());
            if (team == null) { open(player); return; }
            switch (menu.page) {
                case "ranks" -> ranks(player, team);
                case "warps" -> warps(player, team, 0);
                case "members" -> members(player, team, 0);
                case "info" -> info(player, team);
                case "benefits" -> benefits(player, team);
                case "guide" -> guide(player, team);
                case "allies" -> allies(player, team, 0);
                case "main", "no-team", "invitations" -> open(player);
                default -> { }
            }
        }
    }

    private void ask(Player player, Team team, String title, String initial, Consumer<String> submit, Runnable back) {
        input.open(player, title, initial, value -> {
            if (teams.byPlayer(player.getUniqueId()) != team) { open(player); return; }
            back.run(); submit.accept(value);
        }, () -> {
            if (teams.byPlayer(player.getUniqueId()) == team) back.run(); else open(player);
        });
    }

    private boolean owner(Player player, Team team) {
        if (teams.byPlayer(player.getUniqueId()) == team && team.owner().equals(player.getUniqueId())) return true;
        messages.send(player, "team.owner-required"); return false;
    }

    private boolean manage(Player player, Team team) {
        if (teams.byPlayer(player.getUniqueId()) == team && team.hasPermission(player.getUniqueId())) return true;
        messages.send(player, "team.manager-required"); return false;
    }
    private void run(Player player, String... args) { command.accept(player, args); }
    private void complete(Player player, Team team, CompletableFuture<?> operation, Runnable next) {
        operation.whenComplete((ignored, error) -> main(() -> {
            if (!player.isOnline()) return;
            if (error != null) {
                Throwable root = error; boolean review = false;
                for (Throwable cause = error; cause != null; cause = cause.getCause())
                    if (cause.getMessage() != null && cause.getMessage().contains("staff review")) review = true;
                while (root.getCause() != null) root = root.getCause();
                notice(player, review ? "Payment needs staff review." : root instanceof IllegalArgumentException ? root.getMessage()
                    : root.getMessage() != null && root.getMessage().contains("Economy unavailable") ? "Economy unavailable." : "Could not save. Please try again.");
            }
            if (teams.byPlayer(player.getUniqueId()) == team) next.run();
        }));
    }
    private void main(Runnable action) {
        if (!plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) action.run(); else Bukkit.getScheduler().runTask(plugin, action);
    }
    private void notice(Player player, String message) { player.sendMessage(text("&c" + message)); }
    private Menu menu(Player player, Team team, int size, String title, String page) {
        Menu menu = new Menu(player.getUniqueId(), team == null ? null : team.id(), page);
        menu.inventory = Bukkit.createInventory(menu, size, text("&8" + title)); return menu;
    }
    private void show(Player player, Menu menu) { inviteInput.cancel(player); player.openInventory(menu.inventory); }
    private void put(Menu menu, int slot, ItemStack item, Consumer<ClickType> action) {
        menu.inventory.setItem(slot, item); if (action != null) menu.actions.put(slot, action);
    }
    private void back(Menu menu, int slot, Runnable action) {
        put(menu, slot, item(Material.BARRIER, "Back", "➜ &fReturn to previous menu"), click -> action.run());
    }
    private void close(Menu menu, int slot, Player player) {
        put(menu, slot, item(Material.BARRIER, "Close"), click -> player.closeInventory());
    }
    private void navigation(Menu menu, Player player, int page, int count, Consumer<Integer> navigate, Runnable previous) {
        if (page > 0) put(menu, 48, item(Material.ARROW, "Previous"), click -> navigate.accept(page - 1));
        if ((page + 1) * 45 < count) put(menu, 50, item(Material.ARROW, "Next"), click -> navigate.accept(page + 1));
        back(menu, 53, previous);
    }
    private static Component text(String value) {
        return LegacyComponentSerializer.legacyAmpersand().deserialize(value.replace('§', '&'))
            .decoration(TextDecoration.ITALIC, false);
    }
    private static ItemStack item(Material type, String title, String... lore) { return named(new ItemStack(type), title, lore); }
    private static ItemStack named(ItemStack source, String title, String... body) {
        List<String> lore = new ArrayList<>();
        List<String> lines = Arrays.stream(body).filter(line -> !line.isBlank()).toList();
        if (!lines.isEmpty()) {
            lore.add("&8" + subtitle(title));
            List<String> information = lines.stream().filter(line -> !menuAction(line) && !line.contains("⟡ &lCOMMAND")).toList();
            if (!information.isEmpty()) {
                lore.add(""); lore.add("&d&lINFORMATION");
                for (String line : information) lore.add(ACCENT + line.replaceFirst("^▸\\s*", ""));
            }
            List<String> actions = lines.stream().filter(TeamMenus::menuAction).toList();
            if (!actions.isEmpty()) {
                lore.add("");
                for (String line : actions) lore.add("&e➜ " + TeamFormatting.plain(line.replaceFirst("^[➜▸]\\s*", "")).trim());
            }
        }
        return display(source, ACCENT + "&l" + title, lore.toArray(String[]::new));
    }
    private static boolean menuAction(String line) {
        return line.startsWith("➜") || TeamFormatting.plain(line).toLowerCase(Locale.ROOT).contains("click");
    }
    /** Informational cards use plain fields; option cards add sections and an action footer. */
    private static ItemStack display(ItemStack source, String title, String... body) {
        ItemStack item = source.clone(); item.setAmount(1);
        var meta = item.getItemMeta(); meta.displayName(text(title));
        meta.lore(Arrays.stream(body).map(TeamMenus::text).toList());
        meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ADDITIONAL_TOOLTIP);
        item.setItemMeta(meta); return item;
    }

    private ItemStack teamSummary(Player viewer, Team team) {
        boolean ranked = plugin.getConfig().getBoolean("competitive.enabled", true)
                && plugin.getConfig().getBoolean("competitive.team-points", true);
        int position = ranked ? teams.ranked().indexOf(team) + 1 : 0;
        String standing = !ranked ? "&8Disabled" : (position > 0 ? "&e#" + position : "&7Unranked")
                + " &8[&b" + team.points() + " Elo&8]";
        List<String> lore = new ArrayList<>(List.of("&8Team overview", "", "&d&lINFORMATION",
                "&7Rank: " + standing,
                "&7Tier: &" + team.rank().color() + team.rank().display(),
                "&7Members: &f" + team.members().size() + "&7/&f" + teams.memberCap(team)));
        if (team.hasPermission(viewer.getUniqueId())) { lore.add(""); lore.add("&e➜ Click to edit banner"); }
        return display(team.banner(), TeamFormatting.withDefaultGold(team.name()) + " &7[" + team.prefix() + "&7]", lore.toArray(String[]::new));
    }

    private static String subtitle(String title) {
        return switch (TeamFormatting.plain(title).toLowerCase(Locale.ROOT)) {
            case "members" -> "Team roster";
            case "team tiers" -> "Upgrades and perks";
            case "team info", "team name", "team prefix" -> "Team identity";
            case "team home", "team warps", "empty warp", "locked warp" -> "Team destinations";
            case "team battles" -> "Competitive matches";
            case "team enderchest" -> "Shared storage";
            case "team call" -> "Rally your teammates";
            case "team allies" -> "Team relationships";
            case "back", "previous", "next", "close" -> "Navigation";
            default -> "Team management";
        };
    }
    private static ItemStack head(UUID player, String title, String... lore) {
        ItemStack item = item(Material.PLAYER_HEAD, title, lore);
        SkullMeta meta = (SkullMeta) item.getItemMeta();
        Player online = Bukkit.getPlayer(player);
        if (online != null && online.getPlayerProfile().getTextures().getSkin() != null)
            meta.setPlayerProfile(online.getPlayerProfile());
        item.setItemMeta(meta); return item;
    }
    public static ItemStack style(ItemStack item) {
        var meta = item.getItemMeta();
        String title = meta.hasDisplayName() ? meta.getDisplayName() : item.getType().name();
        List<String> body = new ArrayList<>();
        if (meta.hasLore()) for (String line : meta.getLore()) {
            String plain = org.bukkit.ChatColor.stripColor(line);
            if (plain == null || plain.isBlank()) continue;
            body.add((plain.toLowerCase(Locale.ROOT).contains("click") ? "➜ " : "▸ ") + line);
        }
        return named(item, title, body.toArray(String[]::new));
    }
    private static ItemStack banner(Team team, String title, String... lore) { return named(team.banner(), title, lore); }
    private String playerName(UUID id) {
        String known = teams.cachedPlayerName(id);
        if (known != null && !known.isBlank()) return known;
        OfflinePlayer player = Bukkit.getOfflinePlayer(id);
        return player.getName() == null ? id.toString().substring(0, 8) : player.getName();
    }
    private static String title(String input) {
        StringBuilder result = new StringBuilder();
        for (String word : input.toLowerCase(Locale.ROOT).split("_")) {
            if (!result.isEmpty()) result.append(' ');
            result.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
        }
        return result.toString();
    }
    public static String money(double value) {
        if (value >= 1_000_000) return "$" + compact(value / 1_000_000) + "m";
        if (value >= 1_000) return "$" + compact(value / 1_000) + "k";
        return "$" + compact(value);
    }
    private static String compact(double value) { return java.math.BigDecimal.valueOf(value).stripTrailingZeros().toPlainString(); }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void click(InventoryClickEvent event) {
        if (!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        event.setCancelled(true);
        if (!(event.getWhoClicked() instanceof Player player) || !menu.viewer.equals(player.getUniqueId())) return;
        if (menu.teamId != null) {
            Team team = teams.byPlayer(player.getUniqueId());
            if (team == null || !team.id().equals(menu.teamId)) { player.closeInventory(); return; }
        } else if (teams.byPlayer(player.getUniqueId()) != null) { open(player); return; }
        if (event.getRawSlot() < 0 || event.getRawSlot() >= menu.inventory.getSize()) return;
        Consumer<ClickType> action = menu.actions.get(event.getRawSlot());
        if (action != null && (event.isLeftClick() || event.isRightClick())) {
            ClickType click = event.getClick();
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline() || player.getOpenInventory().getTopInventory() != menu.inventory) return;
                Team current = teams.byPlayer(player.getUniqueId());
                if (menu.teamId != null && (current == null || !menu.teamId.equals(current.id()))) { player.closeInventory(); return; }
                action.accept(click);
            });
        }
    }
    @EventHandler(priority = EventPriority.HIGHEST)
    public void drag(InventoryDragEvent event) {
        if (event.getView().getTopInventory().getHolder() instanceof Menu) event.setCancelled(true);
    }
    private static final class Menu implements InventoryHolder {
        private final UUID viewer, teamId;
        private final String page;
        private final Map<Integer, Consumer<ClickType>> actions = new HashMap<>();
        private Inventory inventory;
        private boolean submitted;
        private Menu(UUID viewer, UUID teamId, String page) { this.viewer = viewer; this.teamId = teamId; this.page = page; }
        @Override public Inventory getInventory() { return inventory; }
    }
}
