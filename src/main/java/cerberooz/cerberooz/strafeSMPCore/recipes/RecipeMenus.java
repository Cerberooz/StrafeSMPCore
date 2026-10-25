package cerberooz.cerberooz.strafeSMPCore.recipes;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.*;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.AsyncPlayerChatEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.CompletableFuture;

/** Recipe previews are tagged ghosts; items placed into editor slots are returned when the editor closes. */
public final class RecipeMenus implements Listener, CommandExecutor, TabCompleter {
    private static final int[] GRID = RecipeGui.GRID;
    private final JavaPlugin plugin;
    private boolean closed;
    private final RecipesModule module;
    private final Map<UUID, Draft> drafts = new HashMap<>();
    private final Map<UUID, PendingInput> pendingInputs = new java.util.concurrent.ConcurrentHashMap<>();
    private final org.bukkit.NamespacedKey editorPreviewKey;

    public RecipeMenus(JavaPlugin plugin, RecipesModule module) { this.plugin=plugin; this.module=module; this.editorPreviewKey=new org.bukkit.NamespacedKey(plugin,"recipe_editor_preview"); }

    private static boolean admin(Player player) {
        return player.hasPermission("strafesmpcore.recipes.admin") || player.hasPermission("strafesmpcore.admin");
    }
    private static boolean use(Player player) { return admin(player) || player.hasPermission("strafesmpcore.recipes.use"); }
    private void message(Player player, String text) { player.sendMessage(Component.text(text, NamedTextColor.AQUA)); }
    private boolean available(Player player) {
        if (!module.enabled()) { message(player,"Recipes are disabled."); return false; }
        if (!module.ready()) { message(player,"Recipes are loading. Please try again shortly."); return false; }
        return true;
    }

    @Override public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        return execute(sender, args, false);
    }

    public boolean manage(CommandSender sender, String[] args) {
        return execute(sender, args, true);
    }

    private boolean execute(CommandSender sender, String[] args, boolean management) {
        if (!(sender instanceof Player player)) {
            if (management) return console(sender, args);
            sender.sendMessage("Open the recipe book in game with /recipes.");
            return true;
        }
        if (management && args.length == 1 && (args[0].equalsIgnoreCase("import") || args[0].equalsIgnoreCase("export"))) {
            if (!admin(player)) { message(player, "You do not have permission."); return true; }
            transfer(player, args[0]); return true;
        }
        if (management && args.length == 1 && args[0].equalsIgnoreCase("reload")) {
            if (!admin(player)) { message(player, "You do not have permission."); return true; }
            try { module.reload(); message(player, "Recipe reload started. Check the server log for completion."); }
            catch (IllegalStateException error) { message(player, error.getMessage()); }
            return true;
        }
        if (!available(player)) return true;
        if (!(management ? admin(player) : use(player))) { message(player,"You do not have permission to use this command."); return true; }
        try {
            if (!management) {
                if (args.length > 0) { message(player,"Usage: /recipes"); return true; }
                browse(player,0,"",null,false); return true;
            }
            if (args.length==0 || args[0].equalsIgnoreCase("list")) { browse(player,0,"",null,true); return true; }
            String action=args[0].toLowerCase(Locale.ROOT);
            if (action.equals("reload")) { module.reload(); message(player,"Recipe reload started. Check the server log for completion."); return true; }
            if (action.equals("vanilla")) {
                if(args.length<2) throw new IllegalArgumentException("/strafe recipes vanilla <disable|restore|list> [namespace:key]");
                if(args[1].equalsIgnoreCase("list")) { message(player,"Disabled vanilla recipes: "+String.join(", ",module.disabledVanillaKeys())); return true; }
                if(args.length!=3 || !(args[1].equalsIgnoreCase("disable")||args[1].equalsIgnoreCase("restore"))) throw new IllegalArgumentException("/strafe recipes vanilla <disable|restore> <namespace:key>");
                completion(player,module.setVanillaDisabled(args[2],args[1].equalsIgnoreCase("disable")),"Vanilla recipe setting saved."); return true;
            }
            if (action.equals("set")) { set(player,args); return true; }
            if (args.length<2) throw new IllegalArgumentException("Specify a recipe ID.");
            String id=args[1].toLowerCase(Locale.ROOT);
            if (action.equals("create")) {
                if (args.length<3) throw new IllegalArgumentException("Usage: /strafe recipes create <id> <type>");
                if (module.find(id).isPresent()) throw new IllegalArgumentException("That recipe already exists. Use /strafe recipes edit "+id);
                Draft existing=drafts.get(player.getUniqueId());
                if (existing!=null && (existing.dirty||existing.saving)) throw new IllegalArgumentException("You have an editor draft. Use /strafe recipes edit "+existing.id+" to resume, or discard it in the editor.");
                RecipeDefinition.Type type=RecipeDefinition.Type.valueOf(args[2].toUpperCase(Locale.ROOT).replace('-','_'));
                Draft draft=new Draft(id,type); drafts.put(player.getUniqueId(),draft); editor(player,draft); return true;
            }
            if (action.equals("edit")) {
                Draft draft=drafts.get(player.getUniqueId());
                if (draft!=null && !draft.id.equals(id)) {
                    if(draft.dirty||draft.saving) throw new IllegalArgumentException("Save or discard your current draft before editing another recipe.");
                    draft=null;
                }
                if (draft==null) { RecipeDefinition def=module.find(id).orElseThrow(()->new IllegalArgumentException("Unknown recipe: "+id)); draft=new Draft(def,module.version(id)); drafts.put(player.getUniqueId(),draft); }
                editor(player,draft); return true;
            }
            RecipeDefinition def=module.find(id).orElseThrow(()->new IllegalArgumentException("Unknown recipe: "+id));
            if (action.equals("delete")) { Menu menu=new Menu(Kind.DELETE,id,true);menu.version=module.version(id);confirmation(player,menu,"Delete "+id+"?"); return true; }
            if (action.equals("enable") || action.equals("disable")) {
                Draft draft=new Draft(def,module.version(id)); draft.enabled=action.equals("enable"); completion(player,module.save(draft.definition(),draft.version),"Recipe "+id+" "+(draft.enabled?"enabled.":"disabled.")); return true;
            }
            throw new IllegalArgumentException("/strafe recipes create, edit, list, delete, enable, disable, import, export, reload or set");
        } catch (IllegalArgumentException | IllegalStateException error) { message(player,error.getMessage()==null?"Invalid recipe setting.":error.getMessage()); }
        return true;
    }

    private void set(Player player,String[] args) {
        Draft draft=drafts.get(player.getUniqueId());
        if (draft==null) throw new IllegalArgumentException("Open a recipe editor first.");
        if (draft.saving) throw new IllegalArgumentException("Wait for the current save to finish.");
        if (args.length<3) throw new IllegalArgumentException("/strafe recipes set <title|category|permission|worlds|ticks|experience|cost> <value>; use - to clear.");
        String value=String.join(" ",Arrays.copyOfRange(args,2,args.length));
        switch(args[1].toLowerCase(Locale.ROOT)) {
            case "title" -> { if(value.length()>80) throw new IllegalArgumentException("Titles must be at most 80 characters."); draft.title=value; }
            case "category" -> { if(value.length()>40) throw new IllegalArgumentException("Categories must be at most 40 characters."); draft.category=value.equals("-")?"General":value; }
            case "permission" -> { if(value.length()>128) throw new IllegalArgumentException("Permission is too long."); draft.permission=value.equals("-")?"":value; }
            case "worlds" -> draft.worlds=value.equals("-")?Set.of():new LinkedHashSet<>(Arrays.stream(value.split(",")).map(String::trim).filter(world->!world.isEmpty()).toList());
            case "ticks" -> { if (!RecipeDefinition.supportsTicks(draft.type)) throw new IllegalArgumentException("Cooking time does not apply to this recipe type."); draft.ticks=Integer.parseInt(value); }
            case "experience" -> { if (!RecipeDefinition.supportsExperience(draft.type)) throw new IllegalArgumentException("Cooking experience does not apply to this recipe type."); draft.experience=Float.parseFloat(value); }
            case "cost" -> { if (!RecipeDefinition.supportsLevelCost(draft.type)) throw new IllegalArgumentException("Level costs do not apply to this recipe type."); draft.cost=Integer.parseInt(value); }
            default -> throw new IllegalArgumentException("Unknown setting. Use title, category, permission, worlds, ticks, experience or cost.");
        }
        draft.dirty=true; editor(player,draft);
    }

    private boolean console(CommandSender sender,String[] args) {
        if(!sender.hasPermission("strafesmpcore.recipes.admin")&&!sender.hasPermission("strafesmpcore.admin")) { sender.sendMessage("You do not have permission."); return true; }
        try {
            String action=args.length==0?"list":args[0].toLowerCase(Locale.ROOT);
            if (args.length == 1 && (action.equals("import") || action.equals("export"))) { transfer(sender,action); return true; }
            if(action.equals("reload")) { module.reload();sender.sendMessage("Recipe reload started; check the log for completion.");return true; }
            if(!module.ready()) throw new IllegalStateException("Recipes are disabled or loading.");
            if(action.equals("list")) { sender.sendMessage("Recipes: "+String.join(", ",module.list().stream().map(RecipeDefinition::id).toList()));return true; }
            CompletableFuture<?> operation;
            if(action.equals("vanilla")) {
                if(args.length==2&&args[1].equalsIgnoreCase("list")) { sender.sendMessage("Disabled vanilla recipes: "+String.join(", ",module.disabledVanillaKeys()));return true; }
                if(args.length!=3||!(args[1].equalsIgnoreCase("disable")||args[1].equalsIgnoreCase("restore"))) throw new IllegalArgumentException("/strafe recipes vanilla <disable|restore|list> [namespace:key]");
                operation=module.setVanillaDisabled(args[2],args[1].equalsIgnoreCase("disable"));
            } else {
                if(args.length<2) throw new IllegalArgumentException("Specify a recipe ID.");
                RecipeDefinition def=module.find(args[1]).orElseThrow(()->new IllegalArgumentException("Unknown recipe: "+args[1]));long version=module.version(def.id());
                if(action.equals("delete")) {
                    if(args.length!=3||!args[2].equalsIgnoreCase("confirm")) throw new IllegalArgumentException("Deletion is permanent. Repeat: /strafe recipes delete "+def.id()+" confirm");
                    operation=module.delete(def.id(),version);
                } else if(action.equals("enable")||action.equals("disable")) {
                    Draft draft=new Draft(def,version);draft.enabled=action.equals("enable");operation=module.save(draft.definition(),version);
                } else throw new IllegalArgumentException("Console commands: list, reload, enable, disable, delete <id> confirm, vanilla. Editors require an in-game player.");
            }
            sender.sendMessage("Saving recipe data…");operation.whenComplete((ignored,error)->dispatch(()->sender.sendMessage(error==null?"Recipe update completed.":"Recipe update failed: "+reason(error))));
        } catch(IllegalArgumentException|IllegalStateException error) { sender.sendMessage(error.getMessage()); }
        return true;
    }

    private void transfer(CommandSender sender, String action) {
        CompletableFuture<Integer> operation = action.equalsIgnoreCase("export")
                ? module.exportLocalRecipes() : module.importRecipes();
        sender.sendMessage("Recipe " + action + " started…");
        operation.whenComplete((count,error) -> dispatch(() -> sender.sendMessage(error == null
                ? "Recipe " + action + " completed: " + count + " recipes cached."
                : "Recipe " + action + " failed: " + reason(error))));
    }

    private void categories(Player player,int requestedPage,boolean management) {
        List<String> names=new ArrayList<>(); names.add("");visible(player,"",null).stream().map(RecipeDefinition::category).distinct().sorted().forEach(names::add);
        int capacity=RecipeGui.CONTENT.length;
        int pages=Math.max(1,(names.size()+capacity-1)/capacity),page=Math.max(0,Math.min(requestedPage,pages-1));
        Menu menu=new Menu(Kind.CATEGORIES,"",management);menu.page=page;menu.pages=pages;Inventory inv=inventory(menu,"Recipe categories · "+(page+1)+"/"+pages);
        inv.setItem(4,icon(Material.BOOKSHELF,"Categories","Choose a category"));
        for(int slot:RecipeGui.CONTENT)inv.setItem(slot,null);
        for(int i=0;i<capacity&&page*capacity+i<names.size();i++) {
            String category=names.get(page*capacity+i);int slot=RecipeGui.CONTENT[i];
            menu.entries.put(slot,category);inv.setItem(slot,icon(Material.BOOK,category.isEmpty()?"All recipes":category,"View recipes"));
        }
        if(page>0) inv.setItem(45,icon(Material.ARROW,"Previous page"));if(page+1<pages) inv.setItem(53,icon(Material.ARROW,"Next page"));
        inv.setItem(49,icon(Material.ARROW,"Back to recipes"));player.openInventory(inv);
    }

    private void completion(Player player,CompletableFuture<?> future,String success) {
        message(player,"Saving recipe data…");
        future.whenComplete((ignored,error)->dispatch(()-> {
            if(closed||!player.isOnline()) return;
            message(player,error==null?success:"Could not update recipes. "+reason(error));
        }));
    }
    private void dispatch(Runnable action) { if(!closed&&plugin.isEnabled()) Bukkit.getScheduler().runTask(plugin,()-> { if(!closed&&plugin.isEnabled()) action.run(); }); }
    private static String reason(Throwable error) {
        while(error.getCause()!=null) error=error.getCause();
        return error instanceof IllegalArgumentException || error instanceof IllegalStateException ? Objects.toString(error.getMessage(),"Try again.") : "Please try again; details are in the server log.";
    }

    private List<RecipeDefinition> visible(Player player,String filter,ItemStack lookup) {
        String needle=filter.toLowerCase(Locale.ROOT);
        return module.list().stream().filter(def->admin(player)||def.enabled() && (def.permission().isBlank()||player.hasPermission(def.permission())) && (def.worlds().isEmpty()||def.worlds().stream().anyMatch(world->world.equalsIgnoreCase(player.getWorld().getName()))))
            .filter(def->needle.isBlank()||def.title().toLowerCase(Locale.ROOT).contains(needle)||def.id().contains(needle)||def.category().toLowerCase(Locale.ROOT).equals(needle))
            .filter(def->lookup==null || !lookup.getType().isAir() && def.result().isSimilar(lookup))
            .sorted(Comparator.comparing(RecipeDefinition::category).thenComparing(RecipeDefinition::title).thenComparing(RecipeDefinition::id)).toList();
    }
    private void browse(Player player,int page,String filter,ItemStack lookup,boolean management) {
        List<RecipeDefinition> recipes=visible(player,filter,lookup);
        int capacity=management?RecipeGui.CONTENT.length:45;
        int pages=Math.max(1,(recipes.size()+capacity-1)/capacity); page=Math.max(0,Math.min(page,pages-1));
        Menu menu=new Menu(Kind.BROWSE,"",management);menu.page=page;menu.pages=pages;menu.filter=filter;menu.lookup=lookup==null?null:lookup.clone();
        Inventory inv=inventory(menu,(management?"Manage recipes":"Recipe book")+" · "+(page+1)+"/"+pages);
        if(management) {
            inv.setItem(4,icon(Material.BOOK,filter.isBlank()?"All recipes":filter,"Click: view · Shift-click: edit"));
            for(int slot:RecipeGui.CONTENT)inv.setItem(slot,null);
        } else inv.clear();
        for(int i=0;i<capacity && page*capacity+i<recipes.size();i++) {
            RecipeDefinition def=recipes.get(page*capacity+i);int slot=management?RecipeGui.CONTENT[i]:i;menu.entries.put(slot,def.id());
            inv.setItem(slot,preview(def.result(),def.title(),(def.enabled()?"":"Disabled · ")+(management?"Click: view · Shift-click: edit":typeName(def.type())+" · "+def.category())));
        }
        if(recipes.isEmpty()&&management) inv.setItem(22,icon(Material.PAPER,"No matching recipes"));
        if(!management||page>0) inv.setItem(45,icon(Material.ARROW,"Previous page",page>0?"Go back":"First page"));
        if(management&&admin(player)) {
            inv.setItem(46,icon(Material.CRAFTING_TABLE,"Advanced crafting · 3×3","Open crafting table"));
            inv.setItem(47,icon(Material.BOOKSHELF,"Categories","Filter: "+(filter.isBlank()?"All":filter)));
        }
        inv.setItem(49,icon(Material.BARRIER,"Close"));
        if(!management||page+1<pages) inv.setItem(53,icon(Material.ARROW,"Next page",page+1<pages?"See more recipes":"Last page"));
        if(management&&admin(player)) inv.setItem(51,icon(Material.WRITABLE_BOOK,drafts.containsKey(player.getUniqueId())?"Resume recipe":"Create recipe","Open editor"));
        player.openInventory(inv);
    }
    private void detail(Player player,String id,Menu source) {
        RecipeDefinition def=module.find(id).orElse(null);
        if(def==null || !visible(player,"",null).contains(def)) { browse(player,source.page,source.filter,source.lookup,source.management); return; }
        Menu menu=new Menu(Kind.DETAIL,id,source.management); menu.page=source.page; menu.filter=source.filter; menu.lookup=source.lookup;
        Inventory inv=inventory(menu,def.title(),45);
        List<ItemStack> ingredients=def.ingredients();
        for(int i=0;i<slots(def.type());i++)inv.setItem(GRID[i],null);
        for(int i=0;i<ingredients.size() && i<GRID.length;i++) if(ingredients.get(i)!=null&&!ingredients.get(i).getType().isAir()) inv.setItem(GRID[i],ingredients.get(i).clone());
        inv.setItem(2,icon(Material.CHEST,"Ingredients",description(def.type())));
        inv.setItem(4,icon(station(def.type()),typeName(def.type()),description(def.type())));
        inv.setItem(7,icon(Material.PAPER,"Result"));
        inv.setItem(23,icon(Material.ARROW,"Produces"));inv.setItem(RecipeGui.RESULT,def.result().clone());
        inv.setItem(40,icon(Material.PAPER,"Recipe details",def.category()+" · "+matchName(def.matchMode())+(RecipeDefinition.supportsTicks(def.type())?" · "+def.cookingTicks()+" ticks":"")+(RecipeDefinition.supportsExperience(def.type())?" · "+def.experience()+" XP":"")+(RecipeDefinition.supportsLevelCost(def.type())?" · "+def.levelCost()+" levels":"")));
        if(def.specialTable())inv.setItem(42,icon(Material.CRAFTING_TABLE,"Craft recipe","Open crafting table"));
        inv.setItem(RecipeGui.BACK,icon(Material.ARROW,"Back to recipes"));inv.setItem(RecipeGui.CLOSE,icon(Material.BARRIER,"Close"));
        if(menu.management&&admin(player))inv.setItem(43,icon(Material.WRITABLE_BOOK,"Edit recipe"));
        player.openInventory(inv);
    }

    private void editor(Player player,Draft draft) {
        if(player.getOpenInventory().getTopInventory().getHolder() instanceof Menu previous&&previous.kind==Kind.EDIT)
            returnEditorItems(player,previous,drafts.get(player.getUniqueId()));
        Menu menu=new Menu(Kind.EDIT,draft.id,true);menu.type=draft.type;inventory(menu,"Edit · "+draft.id,45);
        renderEditor(menu,draft,true);
        player.openInventory(menu.inventory);
    }
    private void renderEditor(Menu menu,Draft draft,boolean populateItems) {
        Inventory inv=menu.inventory;
        if(populateItems) {
            int count=slots(draft.type);
            for(int i=0;i<GRID.length;i++) {
                int slot=GRID[i];
                if(i>=count) inv.setItem(slot,icon(Material.GRAY_STAINED_GLASS_PANE,"Unused slot"));
                else {
                    ItemStack ingredient=draft.ingredients.get(i);
                    inv.setItem(slot,ingredient==null?null:editorGhost(ingredient));
                }
            }
            inv.setItem(RecipeGui.RESULT,draft.result==null?null:editorGhost(draft.result));
        }
        inv.setItem(2,icon(Material.CHEST,"Ingredients","Place items below; samples are returned"));
        inv.setItem(4,icon(station(draft.type),typeName(draft.type),(draft.enabled?"Enabled":"Disabled")+" · "+(draft.dirty?"Unsaved changes":"No changes")));
        inv.setItem(7,icon(Material.PAPER,"Result","Place the output item below"));
        inv.setItem(23,icon(Material.ARROW,"Produces"));
        inv.setItem(RecipeGui.BACK,icon(Material.ARROW,"Back to recipes","Draft kept until logout"));
        inv.setItem(37,action(Material.RED_DYE,NamedTextColor.RED,"Discard changes","Confirm before discarding"));
        inv.setItem(40,action(draft.saving?Material.CLOCK:Material.LIME_CONCRETE,NamedTextColor.GREEN,draft.saving?"Saving…":"Save recipe","Save changes"));
        inv.setItem(43,icon(Material.COMPARATOR,"Settings","Edit recipe options"));
        inv.setItem(RecipeGui.CLOSE,icon(Material.BARRIER,"Close editor","Draft kept until logout"));
    }
    private void refreshEditor(Player player,Menu menu,Draft draft) {
        if(player.getOpenInventory().getTopInventory()==menu.inventory)renderEditor(menu,draft,false);
    }
    private ItemStack editorGhost(ItemStack item) {
        ItemStack ghost=item.clone(); ItemMeta meta=ghost.getItemMeta(); meta.getPersistentDataContainer().set(editorPreviewKey,PersistentDataType.BYTE,(byte)1); ghost.setItemMeta(meta); return ghost;
    }
    private boolean isEditorGhost(ItemStack item) {
        return item!=null&&item.hasItemMeta()&&item.getItemMeta().getPersistentDataContainer().has(editorPreviewKey,PersistentDataType.BYTE);
    }
    private ItemStack withoutEditorTag(ItemStack item) {
        if(item==null)return null; ItemStack copy=item.clone();
        if(copy.hasItemMeta()) { ItemMeta meta=copy.getItemMeta(); meta.getPersistentDataContainer().remove(editorPreviewKey); copy.setItemMeta(meta); }
        return copy;
    }
    private void syncDraftFromEditor(Menu menu,Draft draft) {
        boolean changed=false;
        for(int i=0;i<slots(draft.type);i++) {
            int slot=GRID[i];if(slot==menu.ghostCursorSourceSlot)continue;
            ItemStack ingredient=withoutEditorTag(menu.inventory.getItem(slot));
            if(ingredient!=null&&!ingredient.getType().isAir())ingredient.setAmount(1);else ingredient=null;
            if(!Objects.equals(ingredient,draft.ingredients.get(i)))changed=true;
            draft.ingredients.set(i,ingredient);
        }
        int resultSlot=RecipeGui.RESULT;
        if(resultSlot!=menu.ghostCursorSourceSlot) {
            ItemStack output=withoutEditorTag(menu.inventory.getItem(resultSlot));
            if(output!=null&&output.getType().isAir())output=null;
            if(!Objects.equals(output,draft.result))changed=true;
            draft.result=output;
        }
        if(changed)draft.dirty=true;
    }
    private boolean editorDataSlot(Draft draft,int slot) {
        if(slot==RecipeGui.RESULT)return true;
        for(int i=0;i<slots(draft.type);i++)if(slot==GRID[i])return true;
        return false;
    }
    private void replaceEditorGhost(Player player,Menu menu,Draft draft,int slot,ClickType click) {
        ItemStack held=player.getItemOnCursor();
        if(isEditorGhost(held)){player.updateInventory();return;}
        ItemStack placed=null;
        if(held!=null&&!held.getType().isAir()) {
            placed=held.clone();
            if(click==ClickType.RIGHT) {
                placed.setAmount(1); ItemStack rest=held.clone(); rest.setAmount(rest.getAmount()-1); player.setItemOnCursor(rest.getAmount()>0?rest:null);
            } else player.setItemOnCursor(null);
        }
        menu.inventory.setItem(slot,placed);syncDraftFromEditor(menu,draft);refreshEditor(player,menu,draft);player.updateInventory();
    }
    private void moveEditorGhost(Player player,Menu menu,Draft draft,int slot,ClickType click) {
        ItemStack held=player.getItemOnCursor(),target=menu.inventory.getItem(slot);
        if(isEditorGhost(held)) {
            if(target!=null&&!target.getType().isAir()&&!isEditorGhost(target))return;
            if(click==ClickType.RIGHT&&target!=null)return;
            if(click==ClickType.LEFT&&isEditorGhost(target)) {
                menu.inventory.setItem(slot,held.clone());player.setItemOnCursor(target.clone());menu.ghostCursorSourceSlot=slot;
            } else {
                int amount=click==ClickType.RIGHT?1:(slot==RecipeGui.RESULT?held.getAmount():1);
                ItemStack placed=held.clone();placed.setAmount(amount);menu.inventory.setItem(slot,placed);
                int remaining=held.getAmount()-amount;ItemStack cursor=remaining>0?held.clone():null;if(cursor!=null)cursor.setAmount(remaining);
                player.setItemOnCursor(cursor);if(cursor==null)menu.ghostCursorSourceSlot=-1;
            }
            syncDraftFromEditor(menu,draft);refreshEditor(player,menu,draft);player.updateInventory();return;
        }
        if(target==null||target.getType().isAir())return;
        if(click==ClickType.LEFT) {
            player.setItemOnCursor(target.clone());menu.inventory.setItem(slot,null);menu.ghostCursorSourceSlot=slot;
            draft.dirty=true;player.updateInventory();
        } else if(click==ClickType.RIGHT) {
            menu.inventory.setItem(slot,null);syncDraftFromEditor(menu,draft);refreshEditor(player,menu,draft);player.updateInventory();
        }
    }
    private void restoreGhostCursor(Player player,Menu menu) {
        ItemStack cursor=player.getItemOnCursor();if(!isEditorGhost(cursor))return;
        Draft draft=drafts.get(player.getUniqueId());int target=menu.ghostCursorSourceSlot;
        if(draft==null||target<0||!editorDataSlot(draft,target)||!empty(menu.inventory.getItem(target))) {
            target=-1;if(draft!=null) {
                for(int i=0;i<slots(draft.type);i++)if(empty(menu.inventory.getItem(GRID[i]))){target=GRID[i];break;}
                if(target<0&&empty(menu.inventory.getItem(RecipeGui.RESULT)))target=RecipeGui.RESULT;
            }
        }
        if(target>=0) {menu.inventory.setItem(target,cursor.clone());menu.ghostCursorSourceSlot=-1;}
        player.setItemOnCursor(null);player.updateInventory();
    }
    private static boolean empty(ItemStack item) {return item==null||item.getType().isAir();}
    private void shiftItemIntoGrid(Player player,Menu menu,Draft draft,int playerSlot) {
        ItemStack source=player.getInventory().getItem(playerSlot);if(source==null||source.getType().isAir())return;
        for(int i=0;i<slots(draft.type);i++) {
            int slot=GRID[i];ItemStack current=menu.inventory.getItem(slot);
            if(current==null||current.getType().isAir()||isEditorGhost(current)) {
                menu.inventory.setItem(slot,source.clone());player.getInventory().setItem(playerSlot,null);
                syncDraftFromEditor(menu,draft);refreshEditor(player,menu,draft);player.updateInventory();return;
            }
        }
    }
    private void returnEditorItems(Player player,Menu menu,Draft draft) {
        if(menu.itemsReturned)return;menu.itemsReturned=true;
        restoreGhostCursor(player,menu);
        if(draft!=null&&draft.id.equals(menu.id))syncDraftFromEditor(menu,draft);
        List<ItemStack> items=new ArrayList<>();for(int i=0;i<slots(menu.type);i++)collectPhysical(menu.inventory,GRID[i],items);
        collectPhysical(menu.inventory,RecipeGui.RESULT,items);
        for(ItemStack item:items)player.getInventory().addItem(item).values().forEach(leftover->player.getWorld().dropItemNaturally(player.getLocation(),leftover));
    }
    private void collectPhysical(Inventory inventory,int slot,List<ItemStack> items) {
        ItemStack item=inventory.getItem(slot);if(item==null||item.getType().isAir()||isEditorGhost(item))return;
        inventory.setItem(slot,null);items.add(item.clone());
    }
    private void settings(Player player,Draft draft) {
        Menu menu=new Menu(Kind.SETTINGS,draft.id,true);Inventory inv=inventory(menu,"Settings · "+draft.id,45);
        inv.setItem(4,icon(station(draft.type),typeName(draft.type),"Save the recipe to apply changes"));
        inv.setItem(10,icon(Material.NAME_TAG,"Name: "+draft.title,"Enter a name in chat"));
        inv.setItem(12,icon(Material.BOOK,"Category: "+draft.category,"Enter a category in chat"));
        if(!RecipeDefinition.supportsTicks(draft.type))inv.setItem(14,icon(Material.TRIPWIRE_HOOK,"Permission: "+(draft.permission.isBlank()?"None":draft.permission),"Enter permission in chat; - clears"));
        inv.setItem(16,icon(Material.COMPASS,"Worlds: "+(draft.worlds.isEmpty()?"All":String.join(", ",draft.worlds)),"Enter worlds separated by commas; - allows all"));
        if(RecipeDefinition.supportsTicks(draft.type))inv.setItem(28,icon(Material.CLOCK,"Cooking time: "+draft.ticks+" ticks","Enter ticks in chat"));
        if(RecipeDefinition.supportsExperience(draft.type))inv.setItem(30,icon(Material.EXPERIENCE_BOTTLE,"Cooking XP: "+draft.experience,"Enter XP in chat"));
        if(RecipeDefinition.supportsLevelCost(draft.type))inv.setItem(32,icon(Material.ANVIL,"Level cost: "+draft.cost,"Enter levels in chat"));
        inv.setItem(20,icon(Material.COMPARATOR,"Matching: "+matchName(draft.mode),"Click to change matching"));
        inv.setItem(24,icon(draft.enabled?Material.LIME_DYE:Material.GRAY_DYE,draft.enabled?"Recipe enabled":"Recipe disabled","Click to toggle"));
        inv.setItem(RecipeGui.BACK,icon(Material.ARROW,"Back to editor"));
        inv.setItem(RecipeGui.CLOSE,icon(Material.BARRIER,"Close","Draft kept until logout"));player.openInventory(inv);
    }
    private void typePicker(Player player) {
        Menu menu=new Menu(Kind.CREATE_TYPE,"",true);Inventory inv=inventory(menu,"Create a recipe",45);int index=0;
        inv.setItem(4,icon(Material.WRITABLE_BOOK,"Recipe type","Choose a type to begin"));
        for(RecipeDefinition.Type type:RecipeDefinition.Type.values()) {
            int slot=RecipeGui.CONTENT[index++];menu.entries.put(slot,type.name());
            inv.setItem(slot,icon(station(type),typeName(type),description(type)));
        }
        inv.setItem(RecipeGui.BACK,icon(Material.ARROW,"Back to recipes"));
        inv.setItem(RecipeGui.CLOSE,icon(Material.BARRIER,"Close"));player.openInventory(inv);
    }
    private void promptCreateId(Player player,RecipeDefinition.Type type) {
        pendingInputs.put(player.getUniqueId(),new PendingInput(InputKind.CREATE_ID,type,""));player.closeInventory();message(player,"Type a recipe ID in chat (lowercase letters, numbers, _, / or -). Type cancel to stop.");
    }
    private void promptSetting(Player player,Draft draft,InputKind kind) {
        pendingInputs.put(player.getUniqueId(),new PendingInput(kind,draft.type,draft.id));player.closeInventory();message(player,"Enter the new "+kind.label.toLowerCase(Locale.ROOT)+" in chat. Type cancel to leave it unchanged.");
    }
    @EventHandler(priority=EventPriority.HIGHEST)
    public void chatInput(AsyncPlayerChatEvent event) {
        PendingInput pending=pendingInputs.remove(event.getPlayer().getUniqueId());if(pending==null)return;
        event.setCancelled(true);String value=event.getMessage();dispatch(()->applyChatInput(event.getPlayer(),pending,value));
    }
    private void applyChatInput(Player player,PendingInput pending,String input) {
        if(!player.isOnline())return;String value=input.trim();
        if(value.equalsIgnoreCase("cancel")) {if(pending.kind==InputKind.CREATE_ID)browse(player,0,"",null,true);else {Draft draft=drafts.get(player.getUniqueId());if(draft!=null&&draft.id.equals(pending.id))settings(player,draft);}return;}
        if(pending.kind==InputKind.CREATE_ID) {
            try {
                String id=value.toLowerCase(Locale.ROOT);if(!id.matches("[a-z0-9][a-z0-9_/-]{0,63}"))throw new IllegalArgumentException("ID must contain lowercase letters, numbers, _, / or - (maximum 64).");
                if(module.find(id).isPresent())throw new IllegalArgumentException("That recipe already exists. Choose another ID.");
                Draft existing=drafts.get(player.getUniqueId());if(existing!=null&&(existing.dirty||existing.saving))throw new IllegalArgumentException("Save or discard your current draft before creating another.");
                Draft draft=new Draft(id,pending.type);drafts.put(player.getUniqueId(),draft);editor(player,draft);
            } catch(IllegalArgumentException error) {message(player,error.getMessage());promptCreateId(player,pending.type);}return;
        }
        Draft draft=drafts.get(player.getUniqueId());if(draft==null||!draft.id.equals(pending.id)){message(player,"Your recipe draft is no longer open.");return;}
        try {
            switch(pending.kind) {
                case TITLE -> {if(value.length()>80)throw new IllegalArgumentException("Titles must be at most 80 characters.");draft.title=value;}
                case CATEGORY -> {if(value.length()>40)throw new IllegalArgumentException("Categories must be at most 40 characters.");draft.category=value.equals("-")?"General":value;}
                case PERMISSION -> {if(value.length()>128)throw new IllegalArgumentException("Permission is too long.");draft.permission=value.equals("-")?"":value;}
                case WORLDS -> {if(value.equals("-"))draft.worlds=Set.of();else {Set<String> worlds=new LinkedHashSet<>(Arrays.stream(value.split(",")).map(String::trim).filter(s->!s.isEmpty()).toList());if(worlds.size()>100)throw new IllegalArgumentException("World list is too long.");draft.worlds=worlds;}}
                case TICKS -> {int ticks=Integer.parseInt(value);if(!RecipeDefinition.supportsTicks(draft.type)||ticks<1||ticks>72000)throw new IllegalArgumentException("Cooking time must be from 1 to 72000 ticks.");draft.ticks=ticks;}
                case EXPERIENCE -> {float experience=Float.parseFloat(value);if(!RecipeDefinition.supportsExperience(draft.type)||!Float.isFinite(experience)||experience<0||experience>10000)throw new IllegalArgumentException("Cooking experience must be from 0 to 10000.");draft.experience=experience;}
                case COST -> {int cost=Integer.parseInt(value);if(!RecipeDefinition.supportsLevelCost(draft.type)||cost<0||cost>1000)throw new IllegalArgumentException("Level cost must be from 0 to 1000.");draft.cost=cost;}
                default -> throw new IllegalArgumentException("Unknown setting.");
            }
            draft.dirty=true;settings(player,draft);
        } catch(IllegalArgumentException error) {message(player,error.getMessage());settings(player,draft);}
    }

    private void confirmation(Player player,Menu menu,String title) {
        Inventory inv=inventory(menu,title,27);
        boolean deleting=menu.kind==Kind.DELETE;
        inv.setItem(13,icon(Material.PAPER,title,deleting?"Permanently removes this recipe":"Removes unsaved changes"));
        inv.setItem(11,action(Material.RED_CONCRETE,NamedTextColor.RED,deleting?"Delete recipe":"Discard changes","Click to confirm"));
        inv.setItem(15,icon(Material.ARROW,deleting?"Keep recipe":"Keep editing","Go back"));player.openInventory(inv);
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void click(InventoryClickEvent event) {
        if(!(event.getView().getTopInventory().getHolder() instanceof Menu menu)) return;
        if(!(event.getWhoClicked() instanceof Player player)||menu.busy||closed) {event.setCancelled(true);return;}
        int raw=event.getRawSlot();
        if(menu.kind==Kind.EDIT) {
            Draft draft=drafts.get(player.getUniqueId());
            if(draft==null||!draft.id.equals(menu.id)||draft.saving) {event.setCancelled(true);return;}
            if(raw>=menu.inventory.getSize()&&isEditorGhost(event.getCursor())) {event.setCancelled(true);return;}
            if(raw<0&&isEditorGhost(event.getCursor())) {event.setCancelled(true);return;}
            if(raw>=0&&raw<menu.inventory.getSize()&&editorDataSlot(draft,raw)) {
                ItemStack current=event.getCurrentItem();
                if(isEditorGhost(event.getCursor())) {
                    event.setCancelled(true);
                    if(event.getClick()==ClickType.LEFT||event.getClick()==ClickType.RIGHT)moveEditorGhost(player,menu,draft,raw,event.getClick());
                    return;
                }
                if(isEditorGhost(current)) {
                    event.setCancelled(true);
                    if(event.getClick()==ClickType.LEFT&&empty(event.getCursor()))moveEditorGhost(player,menu,draft,raw,event.getClick());
                    else if(event.getClick()==ClickType.LEFT||event.getClick()==ClickType.RIGHT)replaceEditorGhost(player,menu,draft,raw,event.getClick());
                    return;
                }
                if(isEditorGhost(event.getCursor())||event.getClick()==ClickType.DOUBLE_CLICK) {event.setCancelled(true);return;}
                scheduleSync(player,menu,draft);return;
            }
            if(raw>=menu.inventory.getSize()&&event.isShiftClick()) {
                event.setCancelled(true);shiftItemIntoGrid(player,menu,draft,event.getSlot());return;
            }
            if(event.getClick()==ClickType.DOUBLE_CLICK) {event.setCancelled(true);return;}
            if(raw>=0&&raw<menu.inventory.getSize()) {
                event.setCancelled(true);
                if(event.getClick()!=ClickType.LEFT&&event.getClick()!=ClickType.RIGHT&&event.getClick()!=ClickType.SHIFT_LEFT&&event.getClick()!=ClickType.SHIFT_RIGHT)return;
                restoreGhostCursor(player,menu);
                scheduleSync(player,menu,draft);
                boolean right=event.isRightClick(),shift=event.isShiftClick(),ownInventory=event.getClickedInventory()==player.getInventory();
                ItemStack clicked=event.getCurrentItem()==null?null:event.getCurrentItem().clone();
                menu.busy=true;
                dispatch(()->{menu.busy=false;if(player.isOnline()&&player.getOpenInventory().getTopInventory()==menu.inventory){syncDraftFromEditor(menu,draft);processClick(player,menu,raw,right,shift,ownInventory,clicked);}});
                return;
            }
            // Clicking outside the window only affects the player's real cursor item.
            return;
        }
        event.setCancelled(true);
        if(event.getClick()!=ClickType.LEFT&&event.getClick()!=ClickType.RIGHT&&event.getClick()!=ClickType.SHIFT_LEFT&&event.getClick()!=ClickType.SHIFT_RIGHT)return;
        boolean ownInventory=event.getClickedInventory()==player.getInventory();
        ItemStack item=event.getCurrentItem()==null?null:event.getCurrentItem().clone();
        boolean right=event.isRightClick(),shift=event.isShiftClick();
        menu.busy=true;
        dispatch(()->{menu.busy=false;if(player.isOnline()&&player.getOpenInventory().getTopInventory()==menu.inventory)processClick(player,menu,raw,right,shift,ownInventory,item);});
    }
    private void scheduleSync(Player player,Menu menu,Draft draft) {
        Bukkit.getScheduler().runTask(plugin,()->{if(!closed&&player.isOnline()&&player.getOpenInventory().getTopInventory()==menu.inventory&&drafts.get(player.getUniqueId())==draft){syncDraftFromEditor(menu,draft);refreshEditor(player,menu,draft);}});
    }
    @EventHandler(priority=EventPriority.HIGHEST) public void drag(InventoryDragEvent event) {
        if(!(event.getView().getTopInventory().getHolder() instanceof Menu menu))return;
        if(menu.kind!=Kind.EDIT) {event.setCancelled(true);return;}
        if(!(event.getWhoClicked() instanceof Player player)||closed) {event.setCancelled(true);return;}
        Draft draft=drafts.get(player.getUniqueId());if(draft==null||!draft.id.equals(menu.id)||draft.saving) {event.setCancelled(true);return;}
        if(isEditorGhost(event.getOldCursor())) {
            event.setCancelled(true);
            if(event.getRawSlots().size()==1) {
                int target=event.getRawSlots().iterator().next();
                if(target>=0&&target<menu.inventory.getSize()&&editorDataSlot(draft,target)&&(empty(menu.inventory.getItem(target))||isEditorGhost(menu.inventory.getItem(target))))moveEditorGhost(player,menu,draft,target,ClickType.LEFT);
            }
            return;
        }
        boolean touchesRecipe=false;
        for(int raw:event.getRawSlots()) {
            if(raw>=0&&raw<menu.inventory.getSize()) {
                if(!editorDataSlot(draft,raw)||isEditorGhost(menu.inventory.getItem(raw))) {event.setCancelled(true);return;}
                touchesRecipe=true;
            }
        }
        if(touchesRecipe)scheduleSync(player,menu,draft);
    }
    @EventHandler(priority=EventPriority.MONITOR) public void inventoryClose(InventoryCloseEvent event) {
        if(!(event.getView().getTopInventory().getHolder() instanceof Menu menu)||menu.kind!=Kind.EDIT||!(event.getPlayer() instanceof Player player))return;
        returnEditorItems(player,menu,drafts.get(player.getUniqueId()));
    }
    private void processClick(Player player,Menu menu,int slot,boolean right,boolean shift,boolean ownInventory,ItemStack item) {
        if(!available(player)||!use(player)) { player.closeInventory(); return; }
        if(menu.kind!=Kind.BROWSE && menu.kind!=Kind.CATEGORIES && menu.kind!=Kind.DETAIL && !admin(player)) { player.closeInventory(); return; }
        if((menu.kind==Kind.EDIT || menu.kind==Kind.DELETE || menu.kind==Kind.DISCARD) && !menu.management) { player.closeInventory(); return; }
        if(slot<0) return;
        if(menu.kind==Kind.EDIT) { editClick(player,menu,slot,right,ownInventory,item); return; }
        if(slot>=menu.inventory.getSize()) return;
        if(menu.kind==Kind.CREATE_TYPE) {
            String type=menu.entries.get(slot);
            if(type!=null)promptCreateId(player,RecipeDefinition.Type.valueOf(type));
            else if(slot==RecipeGui.BACK)browse(player,0,"",null,true);
            else if(slot==RecipeGui.CLOSE)player.closeInventory();
        } else if(menu.kind==Kind.SETTINGS) {
            Draft draft=drafts.get(player.getUniqueId());if(draft==null||!draft.id.equals(menu.id))return;
            switch(slot) {
                case 10 -> promptSetting(player,draft,InputKind.TITLE);
                case 12 -> promptSetting(player,draft,InputKind.CATEGORY);
                case 14 -> {if(!RecipeDefinition.supportsTicks(draft.type))promptSetting(player,draft,InputKind.PERMISSION);}
                case 16 -> promptSetting(player,draft,InputKind.WORLDS);
                case 28 -> {if(RecipeDefinition.supportsTicks(draft.type))promptSetting(player,draft,InputKind.TICKS);}
                case 30 -> {if(RecipeDefinition.supportsExperience(draft.type))promptSetting(player,draft,InputKind.EXPERIENCE);}
                case 32 -> {if(RecipeDefinition.supportsLevelCost(draft.type))promptSetting(player,draft,InputKind.COST);}
                case 20 -> {draft.mode=RecipeDefinition.MatchMode.values()[(draft.mode.ordinal()+1)%RecipeDefinition.MatchMode.values().length];draft.dirty=true;settings(player,draft);}
                case 24 -> {draft.enabled=!draft.enabled;draft.dirty=true;settings(player,draft);}
                case RecipeGui.BACK -> editor(player,draft);
                case RecipeGui.CLOSE -> player.closeInventory();
                default -> { }
            }
        } else if(menu.kind==Kind.BROWSE) {
            String id=menu.entries.get(slot);
            if(id!=null) { if(shift&&menu.management&&admin(player)) manage(player,new String[]{"edit",id}); else detail(player,id,menu); }
            else if(slot==45&&menu.page>0) browse(player,menu.page-1,menu.filter,menu.lookup,menu.management);
            else if(slot==46&&menu.management&&admin(player)) ((cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore)plugin).getRecipeTables().open(player);
            else if(slot==53&&menu.page+1<menu.pages) browse(player,menu.page+1,menu.filter,menu.lookup,menu.management);
            else if(slot==49) player.closeInventory();
            else if(slot==47&&menu.management&&admin(player)) categories(player,0,menu.management);
            else if(slot==51&&menu.management&&admin(player)) {Draft draft=drafts.get(player.getUniqueId());if(draft!=null)editor(player,draft);else typePicker(player);}
        } else if(menu.kind==Kind.CATEGORIES) {
            if(menu.entries.containsKey(slot)) browse(player,0,menu.entries.get(slot),null,menu.management);
            else if(slot==45&&menu.page>0) categories(player,menu.page-1,menu.management);
            else if(slot==53&&menu.page+1<menu.pages) categories(player,menu.page+1,menu.management);
            else if(slot==49) browse(player,0,"",null,menu.management);
        } else if(menu.kind==Kind.DETAIL) {
            RecipeDefinition viewed = module.find(menu.id).orElse(null);
            if (viewed != null && viewed.specialTable() && slot == 42) {
                ((cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore)plugin).getRecipeTables().openRecipe(player, viewed); return;
            }
            if(slot==RecipeGui.BACK) browse(player,menu.page,menu.filter,menu.lookup,menu.management);
            else if(slot==RecipeGui.CLOSE) player.closeInventory();
            else if(slot==43&&menu.management&&admin(player)) manage(player,new String[]{"edit",menu.id});
        } else if(menu.kind==Kind.DELETE) {
            if(slot==15) { browse(player,0,"",null,true); return; }
            if(slot==11&&!menu.busy) {
                menu.busy=true; player.closeInventory(); completion(player,module.delete(menu.id,menu.version),"Recipe deleted.");
            }
        } else if(menu.kind==Kind.DISCARD) {
            Draft draft=drafts.get(player.getUniqueId()); if(draft==null||draft.saving) return;
            if(slot==11) { drafts.remove(player.getUniqueId()); browse(player,0,"",null,true); }
            else if(slot==15) editor(player,draft);
        }
    }
    private void editClick(Player player,Menu menu,int slot,boolean right,boolean ownInventory,ItemStack item) {
        Draft draft=drafts.get(player.getUniqueId()); if(draft==null||!draft.id.equals(menu.id)||draft.saving) return;
        switch(slot) {
            case RecipeGui.BACK -> browse(player,0,"",null,true);
            case 37 -> confirmation(player,new Menu(Kind.DISCARD,draft.id,true),"Discard "+draft.id+"?");
            case 40 -> save(player,draft);
            case 43 -> settings(player,draft);
            case RecipeGui.CLOSE -> player.closeInventory();
            default -> { return; }
        }
    }
    private void save(Player player,Draft draft) {
        try {
            if(player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu&&menu.kind==Kind.EDIT&&menu.id.equals(draft.id))syncDraftFromEditor(menu,draft);
            RecipeDefinition definition=draft.definition(); definition.validate(); draft.saving=true;
            if(player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu&&menu.kind==Kind.EDIT&&menu.id.equals(draft.id))refreshEditor(player,menu,draft);
            module.save(definition,draft.version).whenComplete((version,error)->dispatch(()-> {
                draft.saving=false;
                if(error==null) { draft.version=version; draft.dirty=false; }
                if(!player.isOnline()||drafts.get(player.getUniqueId())!=draft) return;
                message(player,error==null?"Recipe saved.":"Recipe was not saved. "+reason(error));
                if(player.getOpenInventory().getTopInventory().getHolder() instanceof Menu current&&current.kind==Kind.EDIT&&current.id.equals(draft.id))refreshEditor(player,current,draft);
            }));
        } catch(IllegalArgumentException error) { message(player,"Recipe was not saved. "+error.getMessage()); }
    }
    @EventHandler public void quit(PlayerQuitEvent event) {
        Player player=event.getPlayer();if(player.getOpenInventory().getTopInventory().getHolder() instanceof Menu menu&&menu.kind==Kind.EDIT)returnEditorItems(player,menu,drafts.get(player.getUniqueId()));
        drafts.remove(player.getUniqueId());pendingInputs.remove(player.getUniqueId());
    }
    public void close() { closed=true; for(Player player:Bukkit.getOnlinePlayers()) if(player.getOpenInventory().getTopInventory().getHolder() instanceof Menu) player.closeInventory(); drafts.clear();pendingInputs.clear(); }

    @Override public List<String> onTabComplete(CommandSender sender,Command command,String alias,String[] args) {
        return complete(sender,args,false);
    }

    public List<String> completeManagement(CommandSender sender,String[] args) {
        return complete(sender,args,true);
    }

    private List<String> complete(CommandSender sender,String[] args,boolean management) {
        if(!management) return List.of();
        if(!(sender instanceof Player player)||!use(player)) return List.of();
        List<String> values=new ArrayList<>();
        if(admin(player)) {
            if(args.length==1) values.addAll(List.of("create","edit","list","delete","enable","disable","import","export","reload","set","vanilla"));
            else if(args.length==2&&args[0].equalsIgnoreCase("vanilla")) values.addAll(List.of("disable","restore","list"));
            else if(args.length==3&&args[0].equalsIgnoreCase("vanilla")) values.addAll(module.disabledVanillaKeys());
            else if(args.length==2&&args[0].equalsIgnoreCase("set")) values.addAll(List.of("title","category","permission","worlds","ticks","experience","cost"));
            else if(args.length==2&&!args[0].equalsIgnoreCase("create")) module.list().stream().map(RecipeDefinition::id).forEach(values::add);
            else if(args.length==3&&args[0].equalsIgnoreCase("create")) for(RecipeDefinition.Type type:RecipeDefinition.Type.values()) values.add(type.name().toLowerCase(Locale.ROOT));
        }
        String prefix=args.length==0?"":args[args.length-1].toLowerCase(Locale.ROOT); return values.stream().filter(value->value.toLowerCase(Locale.ROOT).startsWith(prefix)).sorted().limit(100).toList();
    }

    private Inventory inventory(Menu menu,String title) { return inventory(menu,title,54); }
    private Inventory inventory(Menu menu,String title,int size) {
        menu.inventory=Bukkit.createInventory(menu,size,Component.text(RecipeGui.line(title,40),NamedTextColor.DARK_AQUA));
        RecipeGui.frame(menu.inventory);return menu.inventory;
    }
    private static ItemStack icon(Material material,String name) { return icon(material,name,""); }
    private static ItemStack icon(Material material,String name,String description) { return preview(new ItemStack(material),name,description); }
    private static ItemStack action(Material material,NamedTextColor color,String name,String description) {
        ItemStack item=icon(material,name,description);ItemMeta meta=item.getItemMeta();
        meta.displayName(Component.text(RecipeGui.line(name,48),color).decoration(TextDecoration.ITALIC,false));item.setItemMeta(meta);return item;
    }
    private static ItemStack preview(ItemStack item,String name,String description) {
        ItemStack copy=item.clone(); ItemMeta meta=copy.getItemMeta(); meta.displayName(Component.text(RecipeGui.line(name,48),NamedTextColor.AQUA).decoration(TextDecoration.ITALIC,false));
        String hint=RecipeGui.line(description,64);
        meta.lore(hint.isBlank()?List.of():List.of(Component.text(hint,NamedTextColor.GRAY).decoration(TextDecoration.ITALIC,false))); copy.setItemMeta(meta); return copy;
    }
    private static int slots(RecipeDefinition.Type type) { return switch(type) { case SHAPED,SHAPELESS,ADVANCED_SHAPED,ADVANCED_SHAPELESS->9; case SMITHING->3; case ANVIL,GRINDSTONE,BREWING->2; default->1; }; }
    private static Material station(RecipeDefinition.Type type) { return switch(type) { case SHAPED,SHAPELESS->Material.CRAFTING_TABLE; case FURNACE->Material.FURNACE; case BLAST_FURNACE->Material.BLAST_FURNACE; case SMOKER->Material.SMOKER; case CAMPFIRE->Material.CAMPFIRE; case STONECUTTER->Material.STONECUTTER; case SMITHING->Material.SMITHING_TABLE; case ANVIL->Material.ANVIL; case GRINDSTONE->Material.GRINDSTONE; case BREWING->Material.BREWING_STAND; case CAULDRON->Material.CAULDRON; default->Material.CRAFTING_TABLE; }; }
    private static String pretty(String value) { String lower=value.toLowerCase(Locale.ROOT).replace('_',' '); return Character.toUpperCase(lower.charAt(0))+lower.substring(1); }
    private static String typeName(RecipeDefinition.Type type) { return switch(type) { case SHAPED->"Crafting · shaped"; case SHAPELESS->"Crafting · shapeless"; case ADVANCED_SHAPED->"Advanced 3×3 · shaped"; case ADVANCED_SHAPELESS->"Advanced 3×3 · shapeless"; default->pretty(type.name()); }; }
    private static String matchName(RecipeDefinition.MatchMode mode) { return switch(mode) { case MATERIAL->"Material"; case EXACT->"Exact item"; case CUSTOM_ID->"Custom item ID"; }; }
    private static String description(RecipeDefinition.Type type) { return switch(type) { case SHAPED,ADVANCED_SHAPED->"Follow the ingredient pattern"; case SHAPELESS,ADVANCED_SHAPELESS->"Ingredients in any order"; case SMITHING->"Template · Base item · Addition"; case BREWING->"Bottle · Brewing ingredient"; case ANVIL,GRINDSTONE->"First input · Second input"; case CAULDRON->"Use ingredient on a water cauldron"; default->"One ingredient, one result"; }; }
    private enum Kind { BROWSE,CATEGORIES,DETAIL,EDIT,SETTINGS,CREATE_TYPE,DELETE,DISCARD }
    private enum InputKind {
        CREATE_ID("Recipe ID"),TITLE("Title"),CATEGORY("Category"),PERMISSION("Permission"),WORLDS("Worlds"),TICKS("Cooking time"),EXPERIENCE("Cooking experience"),COST("Level cost");
        final String label;InputKind(String label){this.label=label;}
    }
    private record PendingInput(InputKind kind,RecipeDefinition.Type type,String id) {}
    private static final class Menu implements InventoryHolder {
        final Kind kind; final String id; final boolean management; Inventory inventory; int page,pages=1; long version; String filter=""; ItemStack lookup; boolean busy,itemsReturned; int ghostCursorSourceSlot=-1; RecipeDefinition.Type type;
        final Map<Integer,String> entries=new HashMap<>(); Menu(Kind kind,String id,boolean management) { this.kind=kind; this.id=id; this.management=management; }
        @Override public Inventory getInventory() { return inventory; }
    }
    private static final class Draft {
        final String id; final RecipeDefinition.Type type; long version; String title,category="General",permission="";
        List<ItemStack> ingredients=new ArrayList<>(Collections.nCopies(9,null)); ItemStack result;
        boolean enabled=true,dirty=true,saving; RecipeDefinition.MatchMode mode=RecipeDefinition.MatchMode.EXACT;
        Set<String> worlds=Set.of(); int ticks=200,cost; float experience;
        Draft(String id,RecipeDefinition.Type type) { this.id=id; this.type=type; this.title=id; }
        Draft(RecipeDefinition def,long version) { this(def.id(),def.type()); this.version=version; title=def.title();category=def.category();permission=def.permission();enabled=def.enabled();mode=def.matchMode();worlds=def.worlds();ticks=def.cookingTicks();experience=def.experience();cost=def.levelCost();result=def.result();List<ItemStack> source=def.ingredients();for(int i=0;i<source.size()&&i<9;i++) ingredients.set(i,source.get(i));dirty=false; }
        RecipeDefinition definition() {
            List<ItemStack> inputs=new ArrayList<>(ingredients.subList(0,slots(type)));
            if(type.name().endsWith("SHAPELESS")) inputs.removeIf(item->item==null||item.getType().isAir());
            return new RecipeDefinition(id,title,category,type,inputs,result,enabled,mode,permission,worlds,ticks,experience,cost);
        }
    }
}
