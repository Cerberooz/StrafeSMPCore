package cerberooz.cerberooz.strafeSMPCore.team;

import cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore;
import cerberooz.cerberooz.strafeSMPCore.message.Messages;
import com.google.gson.*;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.gson.GsonComponentSerializer;
import org.bukkit.*;
import org.bukkit.block.banner.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.*;
import org.bukkit.plugin.PluginManager;
import org.bukkit.scheduler.BukkitScheduler;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

/** Captures real menu construction for the preview and checks its command/navigation wiring. */
public final class TeamMenuVerification {
    public static void main(String[] args) throws Exception { run(); }
    @SuppressWarnings({"unchecked", "removal"})
    public static void run() throws Exception {
        try (var registries = mockStatic(RegistryAccess.class);
             var bukkit = mockStatic(Bukkit.class);
             var economies = mockStatic(TeamEconomy.class)) {
            RegistryAccess access = mock(RegistryAccess.class, RETURNS_DEEP_STUBS);
            registries.when(RegistryAccess::registryAccess).thenReturn(access);
            Registry<PatternType> registry = mock(Registry.class);
            doReturn(registry).when(access).getRegistry(RegistryKey.BANNER_PATTERN);
            String[] keys = "base,border,bricks,circle,creeper,cross,curly_border,diagonal_left,diagonal_right,diagonal_up_left,diagonal_up_right,flow,flower,globe,gradient,gradient_up,guster,half_horizontal,half_horizontal_bottom,half_vertical,half_vertical_right,mojang,piglin,rhombus,skull,small_stripes,square_bottom_left,square_bottom_right,square_top_left,square_top_right,straight_cross,stripe_bottom,stripe_center,stripe_downleft,stripe_downright,stripe_left,stripe_middle,stripe_right,stripe_top,triangle_bottom,triangle_top,triangles_bottom,triangles_top".split(",");
            Map<String,PatternType> patterns = new LinkedHashMap<>();
            when(registry.get(any(NamespacedKey.class))).thenAnswer(call -> patterns.get(((NamespacedKey) call.getArgument(0)).getKey()));
            for (String key : keys) {
                PatternType pattern = mock(PatternType.class);
                when(pattern.getKey()).thenReturn(NamespacedKey.minecraft(key)); patterns.put(key, pattern);
            }
            when(registry.iterator()).thenAnswer(call -> patterns.values().iterator());
            when(registry.stream()).thenAnswer(call -> patterns.values().stream());
            try (var items = mockConstruction(ItemStack.class, (item, context) -> {
                AtomicReference<Material> material = new AtomicReference<>((Material) context.arguments().getFirst());
                ItemMeta meta = mock(ItemMeta.class, withSettings().extraInterfaces(BannerMeta.class, SkullMeta.class));
                AtomicReference<Component> name = new AtomicReference<>(); AtomicReference<List<Component>> lore = new AtomicReference<>(List.of());
                AtomicReference<Boolean> glint = new AtomicReference<>();
                List<Pattern> layers = new ArrayList<>();
                when(item.getItemMeta()).thenReturn(meta); when(item.getType()).thenAnswer(call -> material.get());
                when(item.clone()).thenAnswer(call -> {
                    ItemStack copy = new ItemStack(material.get());
                    ItemMeta copyMeta = copy.getItemMeta();
                    copyMeta.displayName(name.get()); copyMeta.lore(lore.get());
                    copyMeta.setEnchantmentGlintOverride(glint.get());
                    ((BannerMeta) copyMeta).setPatterns(new ArrayList<>(layers));
                    copy.setItemMeta(copyMeta);
                    return copy;
                });
                doAnswer(call -> { material.set(call.getArgument(0)); return null; }).when(item).setType(any());
                doAnswer(call -> { name.set(call.getArgument(0)); return null; }).when(meta).displayName(any(Component.class));
                when(meta.displayName()).thenAnswer(call -> name.get());
                doAnswer(call -> { lore.set(call.getArgument(0)); return null; }).when(meta).lore(anyList());
                when(meta.lore()).thenAnswer(call -> lore.get());
                doAnswer(call -> { glint.set(call.getArgument(0)); return null; }).when(meta).setEnchantmentGlintOverride(any());
                when(meta.getEnchantmentGlintOverride()).thenAnswer(call -> glint.get());
                when(((BannerMeta) meta).getPatterns()).thenAnswer(call -> new ArrayList<>(layers));
                when(((BannerMeta) meta).numberOfPatterns()).thenAnswer(call -> layers.size());
                doAnswer(call -> { layers.add(call.getArgument(0)); return null; }).when((BannerMeta) meta).addPattern(any());
                doAnswer(call -> { layers.remove((int)call.getArgument(0)); return null; }).when((BannerMeta) meta).removePattern(anyInt());
                doAnswer(call -> { layers.clear(); layers.addAll(call.getArgument(0)); return null; }).when((BannerMeta) meta).setPatterns(anyList());
            })) {
                StrafeSMPCore plugin = mock(StrafeSMPCore.class); TeamService teams = mock(TeamService.class);
                YamlConfiguration config = YamlConfiguration.loadConfiguration(new java.io.File("src/main/resources/config.yml"));
                when(plugin.getConfig()).thenReturn(config); when(plugin.isEnabled()).thenReturn(true);
                TeamBenefits benefits=mock(TeamBenefits.class);when(plugin.getTeamBenefits()).thenReturn(benefits);
                when(benefits.view(any())).thenAnswer(call->{Team selected=call.getArgument(0);boolean gold=selected.rank().ordinal()>=TeamRank.GOLD.ordinal();return new TeamBenefits.View(true,3,selected.rank().ordinal()>=TeamRank.DIAMOND.ordinal()?1.04:1,gold?1.20:0,gold?60:0,gold?7200:-1,"1 Mythic Key per completion",false);});
                when(benefits.moneyTier()).thenReturn(TeamRank.DIAMOND);when(benefits.keyTier()).thenReturn(TeamRank.GOLD);
                when(benefits.moneyStep()).thenReturn(.02);when(benefits.claimCount(any())).thenReturn(3);when(benefits.completed(any())).thenReturn(3L);
                when(benefits.claim(any())).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(3));
                Player player = mock(Player.class, RETURNS_DEEP_STUBS); UUID id = UUID.randomUUID();
                when(player.getUniqueId()).thenReturn(id); when(player.getName()).thenReturn("Cerberooz"); when(player.isOnline()).thenReturn(true);
                bukkit.when(Bukkit::getPluginManager).thenReturn(mock(PluginManager.class));
                BukkitScheduler scheduler = mock(BukkitScheduler.class); bukkit.when(Bukkit::getScheduler).thenReturn(scheduler);
                Server server = mock(Server.class); when(plugin.getServer()).thenReturn(server); when(server.getScheduler()).thenReturn(scheduler);
                List<Runnable> ticks = new ArrayList<>();
                when(scheduler.runTask(eq(plugin), any(Runnable.class))).thenAnswer(call -> { ticks.add(call.getArgument(1)); return null; });
                bukkit.when(() -> Bukkit.getPlayer(any(UUID.class))).thenReturn(player);
                Team team = new Team(UUID.randomUUID(), "Strafe", "STRF", id, 1240, 15, 7, false);
                team.addMember(UUID.randomUUID(), Team.Role.MANAGER); team.addMember(UUID.randomUUID(), Team.Role.MEMBER);
                Team ally = new Team(UUID.randomUUID(), "Aurora", "AURA", UUID.randomUUID(), 1180, 9, 3, false);
                ally.setBanner(TeamBanners.plain(DyeColor.LIGHT_BLUE));
                when(teams.byPlayer(id)).thenReturn(team); when(teams.ranked()).thenReturn(List.of(team,ally));
                when(teams.memberCap(any())).thenAnswer(call -> ((Team) call.getArgument(0)).rank().members(config));
                when(teams.warpCap(any())).thenAnswer(call -> ((Team) call.getArgument(0)).rank().warps(config));
                TeamAllianceService alliances = mock(TeamAllianceService.class); when(teams.alliances()).thenReturn(alliances);
                when(alliances.allies(team)).thenReturn(List.of(ally));
                when(teams.invitedTeams(id)).thenReturn(List.of(ally));
                when(teams.cachedPlayerName(any())).thenAnswer(call -> id.equals(call.getArgument(0)) ? "Cerberooz" : "Teammate");
                TeamEconomy economy = mock(TeamEconomy.class); economies.when(() -> TeamEconomy.resolve(config)).thenReturn(economy);
                when(economy.balance(player)).thenReturn(5_000_000d);
                AtomicReference<Inventory> current = new AtomicReference<>();
                Map<Inventory,ItemStack[]> contents = new IdentityHashMap<>(); Map<Inventory,Component> titles = new IdentityHashMap<>();
                bukkit.when(() -> Bukkit.createInventory(any(InventoryHolder.class), anyInt(), any(Component.class))).thenAnswer(call -> {
                    Inventory inventory = mock(Inventory.class); InventoryHolder holder = call.getArgument(0); int size = call.getArgument(1);
                    ItemStack[] slots = new ItemStack[size]; contents.put(inventory, slots); titles.put(inventory, call.getArgument(2));
                    when(inventory.getHolder()).thenReturn(holder); when(inventory.getSize()).thenReturn(size);
                    when(inventory.getItem(anyInt())).thenAnswer(get -> slots[(int)get.getArgument(0)]);
                    doAnswer(set -> { slots[(int)set.getArgument(0)] = set.getArgument(1); return null; }).when(inventory).setItem(anyInt(), any(ItemStack.class));
                    return inventory;
                });
                InventoryView view = mock(InventoryView.class); when(player.getOpenInventory()).thenReturn(view);
                when(view.getTopInventory()).thenAnswer(call -> current.get());
                when(player.openInventory(any(Inventory.class))).thenAnswer(call -> { current.set(call.getArgument(0)); return view; });
                List<List<String>> commands = new ArrayList<>();
                TeamMenus menus = new TeamMenus(plugin, teams, mock(Messages.class), null, (who, command) -> commands.add(List.of(command)));
                JsonObject pages = new JsonObject();
                Runnable main = () -> menus.open(player);
                main.run(); capture(pages,"main",current.get(),contents,titles);
                require(contents.get(current.get())[4].getType() == Material.WHITE_BANNER, "Main menu shows the team's banner");
                require(lore(contents.get(current.get())[11]).contains("Members: 3/6\nUnlock more member slots by upgrading the team"),
                        "Member count has a label and upgrade hint");
                require(lore(contents.get(current.get())[31]).contains("Warps: 0/0\nUnlock more warps by upgrading the team"),
                        "Warp count has a label and upgrade hint");
                require(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                        .serialize(contents.get(current.get())[13].getItemMeta().displayName()).equals("Team Tiers"), "Main menu calls upgrades Team Tiers");
                ItemStack summary = contents.get(current.get())[4];
                String summaryName = net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(summary.getItemMeta().displayName());
                require(summaryName.equals("Strafe [STRF]"), "Banner title combines the team name and prefix");
                require(lore(summary).contains("Rank: #1 [1240 Elo]") && lore(summary).contains("Tier: Copper")
                        && lore(summary).contains("Members: 3/6"), "Banner summarizes live standing, Elo, tier and capacity");
                config.set("competitive.team-points", false); main.run();
                require(lore(contents.get(current.get())[4]).contains("Rank: Disabled"), "Banner respects disabled competitive points");
                config.set("competitive.team-points", true); main.run();
                String infoLore = lore(contents.get(current.get())[15]);
                require(contents.get(current.get())[15].getType()==Material.EMERALD&&infoLore.contains("Money Boost")&&infoLore.contains("TEAM KEY ALL"), "Team Benefits emerald replaces Team Info");
                menus.benefits(player,team);capture(pages,"benefits-locked",current.get(),contents,titles);
                require(lore(contents.get(current.get())[11]).contains("Unlocks at Gold team tier.")&&lore(contents.get(current.get())[15]).contains("Unlocks at Diamond team tier."),"Copper sees both unlock requirements");
                require(contents.get(current.get())[11].getType()==Material.CYAN_CANDLE&&contents.get(current.get())[15].getType()==Material.EMERALD,"Key All candle is on the left and Money Boost emerald on the right");
                team.setRank(TeamRank.GOLD);menus.benefits(player,team);capture(pages,"benefits-gold",current.get(),contents,titles);
                require(lore(contents.get(current.get())[11]).contains("Click to claim x3 Mythic Keys")&&lore(contents.get(current.get())[15]).contains("Locked"),"Gold unlocks only Key All");
                when(benefits.claimCount(any())).thenReturn(0);menus.benefits(player,team);capture(pages,"benefits-gold-empty",current.get(),contents,titles);
                when(benefits.claimCount(any())).thenReturn(3);
                team.setRank(TeamRank.DIAMOND);menus.benefits(player,team);capture(pages,"benefits",current.get(),contents,titles);
                require(lore(contents.get(current.get())[11]).contains("Your team has completed 3 team key alls!")
                    &&lore(contents.get(current.get())[11]).endsWith("Click to claim x3 Mythic Keys"),"Key All shows stored claims in concise lore");
                require(lore(contents.get(current.get())[15]).contains("Current Team Multiplier: ×1.04")
                    &&lore(contents.get(current.get())[15]).contains("Gain +0.02 money multiplier"),"Money boost uses the requested simple wording");
                InventoryClickEvent claimClick=mock(InventoryClickEvent.class);
                when(claimClick.getView()).thenReturn(view);when(claimClick.getWhoClicked()).thenReturn(player);
                when(claimClick.getRawSlot()).thenReturn(11);when(claimClick.isLeftClick()).thenReturn(true);when(claimClick.getClick()).thenReturn(ClickType.LEFT);
                menus.click(claimClick);ticks.removeFirst().run();ticks.removeFirst().run();verify(benefits).claim(player);
                when(benefits.claimCount(any())).thenReturn(0);menus.benefits(player,team);capture(pages,"benefits-empty",current.get(),contents,titles);
                require(lore(contents.get(current.get())[11]).endsWith("No rewards to claim yet."),"Empty reward bank omits claim action");
                when(benefits.claimCount(any())).thenReturn(3);
                Object moneyLore=config.get("teams.benefits.money.lore");config.set("teams.benefits.money.lore",List.of("&7Team: %online% online, x%money_multiplier%"));
                menus.benefits(player,team);require(lore(contents.get(current.get())[15]).equals("Team: 3 online, x1.04"),"Configured lore resolves placeholders");
                config.set("teams.benefits.money.lore",moneyLore);
                team.setRank(TeamRank.COPPER);
                menus.guide(player,team); capture(pages,"guide",current.get(),contents,titles);
                String pvpLore = lore(contents.get(current.get())[14]);
                require(pvpLore.contains("Friendly combat") && pvpLore.contains("INFORMATION")
                        && pvpLore.contains("Status: Disabled") && pvpLore.endsWith("Click to toggle team PvP")
                        && !pvpLore.contains("▬"), "Option lore follows the subtitle, information, status and action reference");
                for (int slot : new int[] {10,12,14}) {
                    InventoryClickEvent event = mock(InventoryClickEvent.class);
                    when(event.getView()).thenReturn(view); when(event.getWhoClicked()).thenReturn(player);
                    when(event.getRawSlot()).thenReturn(slot); when(event.isLeftClick()).thenReturn(true); when(event.getClick()).thenReturn(ClickType.LEFT);
                    menus.click(event); verify(event).setCancelled(true); require(commands.size() == (slot-10)/2, "Menu transitions wait for the next tick");
                    ticks.removeFirst().run();
                }
                require(commands.equals(List.of(List.of("echest"),List.of("call"),List.of("pvp"))), "Guide buttons execute the existing commands");
                invoke(menus,"info",player,team); capture(pages,"info",current.get(),contents,titles);
                team.setPrefix(TeamFormatting.prefix(TeamFormattingVerification.CERB,4));
                invoke(menus,"info",player,team);
                TeamFormattingVerification.checkGradient(contents.get(current.get())[15].getItemMeta().lore().stream()
                    .filter(line -> net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(line).contains("Cerb"))
                    .findFirst().orElseThrow());
                team.setPrefix("STRF");
                invoke(menus,"ranks",player,team); capture(pages,"ranks",current.get(),contents,titles);
                require(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                        .serialize(titles.get(current.get())).equals("Team Tiers"), "Upgrade screen is named Team Tiers");
                require(lore(contents.get(current.get())[20]).contains("Enderchest rows: 3")
                        && lore(contents.get(current.get())[22]).contains("Enderchest rows: 4")
                        && lore(contents.get(current.get())[24]).contains("Enderchest rows: 5")
                        && lore(contents.get(current.get())[39]).contains("Enderchest rows: 6")
                        && lore(contents.get(current.get())[41]).contains("Enderchest rows: 6"), "Tier cards show the enlarged chest progression");
                require(contents.get(current.get())[24].getType() == Material.GOLDEN_NAUTILUS_ARMOR, "Gold uses the actual Golden Nautilus Armor material");
                require(lore(contents.get(current.get())[20]).endsWith("Unlocked")
                        && lore(contents.get(current.get())[22]).endsWith("Cost: $5k")
                        && lore(contents.get(current.get())[24]).endsWith("Cost: $10k"),
                        "Rank status and labeled cost follow the perk section as the final footer");
                menus.warps(player,team,0); capture(pages,"warps-copper",current.get(),contents,titles);
                require(contents.get(current.get())[10].getType() == Material.BARRIER, "Copper has no unlocked warps");
                team.setRank(TeamRank.GOLD); team.setWarp("base",new Location(null,0,64,0));
                menus.warps(player,team,0); capture(pages,"warps-gold",current.get(),contents,titles);
                require(contents.get(current.get())[10].getType() == Material.ENCHANTED_BOOK && contents.get(current.get())[12].getType() == Material.WRITABLE_BOOK, "Warps distinguish set, empty and locked slots");
                invoke(menus,"members",player,team,0); capture(pages,"members",current.get(),contents,titles);
                ItemStack[] memberSlots = contents.get(current.get());
                require(!lore(memberSlots[10]).contains("click"), "Own head never advertises self-management actions");
                require(lore(memberSlots[10]).equals("Role: Owner\nStatus: Online"), "Own member card uses only simple labeled fields");
                require(!lore(memberSlots[11]).contains("INFORMATION") && !lore(memberSlots[11]).contains("CONTROLS")
                        && !lore(memberSlots[11]).contains("▬") && !lore(memberSlots[11]).contains("▸"),
                        "Member cards omit option headings, dividers and bullet styling");
                require(lore(memberSlots[11]).contains("Promote") && lore(memberSlots[11]).contains("Demote") && lore(memberSlots[11]).contains("Kick"), "Owner can promote, demote or kick a manager");
                require(lore(memberSlots[12]).contains("Promote") && !lore(memberSlots[12]).contains("Demote") && lore(memberSlots[12]).contains("Kick"), "A member cannot be demoted");
                UUID manager = team.members().entrySet().stream().filter(entry -> entry.getValue()==Team.Role.MANAGER).findFirst().orElseThrow().getKey();
                team.setOwner(manager);
                invoke(menus,"members",player,team,0); capture(pages,"members-manager",current.get(),contents,titles);
                for(int slot=10;slot<=12;slot++) require(!lore(contents.get(current.get())[slot]).contains("click"), "Managers cannot manage other members' roles");
                team.setRole(id,Team.Role.MEMBER);
                invoke(menus,"members",player,team,0); capture(pages,"members-member",current.get(),contents,titles);
                for(int slot=10;slot<=12;slot++) require(!lore(contents.get(current.get())[slot]).contains("click"), "Members have no management controls");
                team.setOwner(id);
                invoke(menus,"members",player,team,0);
                InventoryClickEvent invite = mock(InventoryClickEvent.class);
                when(invite.getView()).thenReturn(view); when(invite.getWhoClicked()).thenReturn(player);
                when(invite.getRawSlot()).thenReturn(45); when(invite.isLeftClick()).thenReturn(true); when(invite.getClick()).thenReturn(ClickType.LEFT);
                menus.click(invite); ticks.removeFirst().run();
                var conversation = org.mockito.ArgumentCaptor.forClass(org.bukkit.conversations.Conversation.class);
                verify(player).beginConversation(conversation.capture());
                require(conversation.getValue().isModal() && !conversation.getValue().isLocalEchoEnabled(), "Invite opens a private chat prompt");
                conversation.getValue().acceptInput("BreezeVik"); ticks.removeFirst().run();
                require(commands.getLast().equals(List.of("invite","BreezeVik")), "Chat reply uses the permission-checked invite command");
                menus.click(invite); ticks.removeFirst().run();
                var conversations = org.mockito.ArgumentCaptor.forClass(org.bukkit.conversations.Conversation.class);
                verify(player,times(2)).beginConversation(conversations.capture());
                int sent = commands.size(); when(teams.byPlayer(id)).thenReturn(null);
                conversations.getAllValues().getLast().acceptInput("DifferentTeam"); ticks.removeFirst().run();
                require(commands.size()==sent, "Changing teams during a prompt cannot invite into the new team");
                when(teams.byPlayer(id)).thenReturn(team);
                invoke(menus,"allies",player,team,0); capture(pages,"allies",current.get(),contents,titles);
                ItemStack draft = TeamBanners.plain(DyeColor.WHITE);
                invoke(menus,"bannerEditor",player,team,draft); capture(pages,"banner",current.get(),contents,titles);
                require(lore(contents.get(current.get())[4]).contains("INFORMATION\nBase Color: White\nPatterns: None"),
                    "Plain banner preview shows its base and empty pattern list under Information");
                BannerMeta draftMeta = (BannerMeta) draft.getItemMeta();
                draftMeta.addPattern(new Pattern(DyeColor.RED, patterns.get("stripe_center")));
                draftMeta.addPattern(new Pattern(DyeColor.LIGHT_BLUE, patterns.get("border")));
                draft.setItemMeta(draftMeta);
                invoke(menus,"bannerEditor",player,team,draft);
                String designLore = lore(contents.get(current.get())[4]);
                require(designLore.contains("1. Stripe Center — Red\n2. Border — Light Blue") && !designLore.contains("STRF"),
                    "Preview lists every layer and color in order instead of team identity");
                capture(pages,"banner-patterned",current.get(),contents,titles);
                List<ItemStack> received = new ArrayList<>();
                when(player.getInventory().addItem(any(ItemStack.class))).thenAnswer(call -> {
                    received.add(call.getArgument(0)); return new HashMap<Integer,ItemStack>();
                });
                team.setBanner(draft);
                InventoryClickEvent saveClick = mock(InventoryClickEvent.class);
                when(saveClick.getView()).thenReturn(view); when(saveClick.getWhoClicked()).thenReturn(player);
                when(saveClick.getRawSlot()).thenReturn(22); when(saveClick.isLeftClick()).thenReturn(true);
                when(saveClick.getClick()).thenReturn(ClickType.LEFT);
                menus.click(saveClick); menus.click(saveClick);
                ticks.removeFirst().run(); ticks.removeFirst().run();
                verify(teams,never()).setBanner(eq(id),eq(team),any());
                require(received.size()==1, "Emerald gives one banner without saving or waiting on SQL");
                Component bannerName = received.getFirst().getItemMeta().displayName();
                require(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(bannerName).equals("Strafe [STRF]"),
                    "Received banner is named with the team name and prefix");
                String encodedName = net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacyAmpersand().serialize(bannerName);
                require(encodedName.contains("&6Strafe") && encodedName.contains("[STRF"), "Uncolored names use gold");
                verify(received.getFirst().getItemMeta()).lore((List<Component>)null);
                require(((BannerMeta)received.getFirst().getItemMeta()).getPatterns().size()==2, "Received banner preserves its pattern layers");
                team.setName("&bAzure_Island"); team.setPrefix(TeamFormatting.prefix(TeamFormattingVerification.CERB,4));
                invoke(menus,"bannerEditor",player,team,draft);
                menus.click(saveClick); ticks.removeFirst().run();
                bannerName = received.getLast().getItemMeta().displayName();
                TeamFormattingVerification.checkGradient(bannerName);
                require(net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer.legacyAmpersand().serialize(bannerName).contains("&bAzure_Island"),
                    "Received banner preserves the team name color");
                team.setName("Strafe"); team.setPrefix("STRF");
                var overflow = new HashMap<Integer,ItemStack>(); overflow.put(0,draft);
                when(player.getInventory().addItem(any(ItemStack.class))).thenReturn(overflow);
                invoke(menus,"bannerEditor",player,team,draft);
                menus.click(saveClick); ticks.removeFirst().run();
                verify(player.getWorld()).dropItemNaturally(eq(player.getLocation()),eq(draft));
                var save = new java.util.concurrent.CompletableFuture<Void>();
                AtomicReference<ItemStack> pendingBanner = new AtomicReference<>();
                when(teams.setBanner(eq(id),eq(team),any())).thenAnswer(call -> {
                    pendingBanner.set(call.getArgument(2)); return save;
                });
                invoke(menus,"colors",player,team,draft,patterns.get("stripe_top"),true);
                InventoryClickEvent editClick = mock(InventoryClickEvent.class);
                when(editClick.getView()).thenReturn(view); when(editClick.getWhoClicked()).thenReturn(player);
                when(editClick.getRawSlot()).thenReturn(DyeColor.YELLOW.ordinal()); when(editClick.isLeftClick()).thenReturn(true);
                when(editClick.getClick()).thenReturn(ClickType.LEFT);
                int beforeEdits = received.size();
                menus.click(editClick); menus.click(editClick); ticks.removeFirst().run(); ticks.removeFirst().run();
                verify(teams,times(1)).setBanner(eq(id),eq(team),any());
                require(received.size()==beforeEdits && pendingBanner.get()!=null, "Adding a pattern saves automatically without giving an item");
                team.setBanner(pendingBanner.get()); save.complete(null); ticks.removeFirst().run();
                require(lore(contents.get(current.get())[4]).contains("3. Stripe Top — Yellow"), "Saved pattern appears immediately in editor");
                when(teams.setBanner(eq(id),eq(team),any())).thenAnswer(call -> {
                    team.setBanner(call.getArgument(2)); return java.util.concurrent.CompletableFuture.completedFuture(null);
                });
                invoke(menus,"colors",player,team,team.banner(),null,false);
                menus.click(editClick); ticks.removeFirst().run(); ticks.removeFirst().run();
                require(team.banner().getType()==Material.YELLOW_BANNER, "Base color changes auto-save");
                when(editClick.getRawSlot()).thenReturn(14);
                menus.click(editClick); ticks.removeFirst().run(); ticks.removeFirst().run();
                require(((BannerMeta)team.banner().getItemMeta()).numberOfPatterns()==2, "Removing the latest layer auto-saves");
                when(editClick.getRawSlot()).thenReturn(16);
                menus.click(editClick); ticks.removeFirst().run(); ticks.removeFirst().run();
                require(team.banner().getType()==Material.WHITE_BANNER && ((BannerMeta)team.banner().getItemMeta()).numberOfPatterns()==0,
                    "Reset auto-saves a plain white banner");
                when(teams.setBanner(eq(id),eq(team),any())).thenReturn(java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("SQL unavailable")));
                menus.click(editClick); ticks.removeFirst().run(); ticks.removeFirst().run();
                require(received.size()==beforeEdits, "Failed edits never grant a banner");
                invoke(menus,"colors",player,team,draft,null,false); capture(pages,"wool",current.get(),contents,titles);
                invoke(menus,"patterns",player,team,draft,0); capture(pages,"patterns",current.get(),contents,titles);
                require(Arrays.stream(contents.get(current.get())).filter(Objects::nonNull).count() == 44, "All 43 vanilla patterns plus Back are present");
                invoke(menus,"colors",player,team,draft,patterns.get("stripe_center"),true); capture(pages,"dyes",current.get(),contents,titles);
                for (String[] confirm : new String[][] {{"upgrade-confirm","Upgrade Team Tier","Iron for $5k?"},{"kick-confirm","Kick Member","Kick Teammate?"},{"leave-confirm","Leave Team","Leave Strafe?"},{"owner-confirm","Transfer Ownership","Make Teammate owner?"},{"neutral-confirm","Remove Ally","Neutral with Aurora?"},{"warp-confirm","Remove Warp","Remove base?"}}) {
                    invoke(menus,"confirm",player,team,confirm[1],confirm[2],(Runnable)()->{},main);
                    capture(pages,confirm[0],current.get(),contents,titles);
                }
                var teamCommand = mock(cerberooz.cerberooz.strafeSMPCore.command.TeamCommand.class, CALLS_REAL_METHODS);
                Messages commandMessages = mock(Messages.class);
                for (var fieldValue : Map.of("teams", teams, "menus", menus, "messages", commandMessages).entrySet()) {
                    var field = teamCommand.getClass().getDeclaredField(fieldValue.getKey());
                    field.setAccessible(true); field.set(teamCommand, fieldValue.getValue());
                }
                for (String alias : List.of("warp", "warps")) {
                    teamCommand.onCommand(player, null, "team", new String[]{alias});
                    require(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()
                            .serialize(titles.get(current.get())).equals("Team Warps"), "Bare /team " + alias + " opens the warps GUI");
                }
                when(teams.byPlayer(id)).thenReturn(null);
                for (String alias : List.of("warp", "warps")) teamCommand.onCommand(player, null, "team", new String[]{alias});
                verify(commandMessages, times(2)).send(player, "team.no-team");
                main.run(); capture(pages,"no-team",current.get(),contents,titles);
                invoke(menus,"invitations",player,0); capture(pages,"invitations",current.get(),contents,titles);
                Path output = Path.of("build/reports/team-menus.json"); Files.createDirectories(output.getParent());
                Files.writeString(output,new GsonBuilder().setPrettyPrinting().create().toJson(pages));
                var battleMessages = YamlConfiguration.loadConfiguration(new java.io.File("src/main/resources/messages.yml")).getConfigurationSection("battle.gui");
                Files.writeString(output.resolveSibling("team-menu-battle-messages.json"),new Gson().toJson(battleMessages.getValues(false)));
                Files.writeString(output.resolveSibling("team-menu-invite-prompt.json"),new Gson().toJson(org.bukkit.ChatColor.stripColor(TeamInvitePrompt.PROMPT_TEXT)));
                System.out.println("Team menu verification passed: " + pages.size() + " menu captures, deferred clicks, guide commands and warp/rank icons");
            }
        }
    }
    private static void invoke(Object instance, String name, Object... args) throws Exception {
        var method = Arrays.stream(instance.getClass().getDeclaredMethods()).filter(candidate -> candidate.getName().equals(name) && candidate.getParameterCount() == args.length).findFirst().orElseThrow();
        method.setAccessible(true); method.invoke(instance,args);
    }
    private static void capture(JsonObject pages, String key, Inventory inventory, Map<Inventory,ItemStack[]> contents, Map<Inventory,Component> titles) {
        JsonObject page = new JsonObject(); page.add("title", GsonComponentSerializer.gson().serializeToTree(titles.get(inventory))); page.addProperty("size",inventory.getSize());
        JsonObject slots = new JsonObject(); ItemStack[] items = contents.get(inventory);
        for (int slot=0;slot<items.length;slot++) if (items[slot]!=null) {
            ItemStack icon=items[slot]; ItemMeta meta=icon.getItemMeta(); JsonObject item=new JsonObject(); item.addProperty("material",icon.getType().name().toLowerCase(Locale.ROOT));
            item.add("name",GsonComponentSerializer.gson().serializeToTree(meta.displayName())); JsonArray lore=new JsonArray();
            for (Component line : meta.lore()) {
                require(!net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText().serialize(line).contains("▬"), "Updated menu lore omits option dividers: " + key);
                lore.add(GsonComponentSerializer.gson().serializeToTree(line));
            }
            item.add("lore",lore);
            JsonArray layers=new JsonArray(); for(Pattern pattern:((BannerMeta)meta).getPatterns()) { JsonObject layer=new JsonObject(); layer.addProperty("pattern",pattern.getPattern().getKey().getKey()); layer.addProperty("color",pattern.getColor().name()); layers.add(layer); }
            item.add("patterns",layers); item.addProperty("glint",Boolean.TRUE.equals(meta.getEnchantmentGlintOverride())); slots.add(Integer.toString(slot),item);
        }
        page.add("slots",slots); pages.add(key,page);
    }
    private static void require(boolean success,String reason) { if (!success) throw new AssertionError(reason); }
    private static String lore(ItemStack item) {
        return String.join("\n",item.getItemMeta().lore().stream().map(net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer.plainText()::serialize).toList());
    }
}
