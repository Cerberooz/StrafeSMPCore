package cerberooz.cerberooz.strafeSMPCore.recipes;

import org.bukkit.*;
import org.bukkit.block.Block;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.block.BlockCookEvent;
import org.bukkit.event.block.CrafterCraftEvent;
import org.bukkit.event.inventory.*;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.*;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import java.util.*;
import static cerberooz.cerberooz.strafeSMPCore.recipes.RecipeDefinition.Type;

/** Craft checks use immutable memory snapshots; no database or network work occurs here. */
public final class RecipeEngine implements Listener, AutoCloseable {
    private final JavaPlugin plugin;
    private final NamespacedKey customId;
    private final Map<NamespacedKey, RecipeDefinition> nativeRecipes = new HashMap<>();
    private Map<Type, List<RecipeDefinition>> byType = Map.of();
    private Map<Type,Map<Material,List<RecipeDefinition>>> byMaterial = Map.of();
    private final Map<NamespacedKey,Recipe> disabledVanilla = new HashMap<>();
    private Set<NamespacedKey> disabledKeys=Set.of();
    private final Map<Inventory,String> customOutputs = new WeakHashMap<>();
    private final Map<CraftingInventory,String> craftOutputs=new WeakHashMap<>();
    private final Map<SmithingInventory,String> smithOutputs=new WeakHashMap<>();
    private final RecipeBrewing brewing;
    public RecipeEngine(JavaPlugin plugin) {
        this.plugin = plugin; customId = new NamespacedKey(plugin, "custom_item_id");
        Bukkit.getPluginManager().registerEvents(this, plugin);
        brewing=new RecipeBrewing(plugin,this);
    }
    public void replace(Collection<RecipeDefinition> definitions) {
        if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Recipes must be published on the server thread.");
        for (RecipeDefinition definition : definitions) definition.validate();
        EnumMap<Type,List<RecipeDefinition>> next = new EnumMap<>(Type.class);
        Map<NamespacedKey,RecipeDefinition> desired=new LinkedHashMap<>();
        Map<NamespacedKey,Recipe> replacements=new LinkedHashMap<>();
        for (RecipeDefinition definition : definitions) {
            if (!definition.enabled()) continue;
            next.computeIfAbsent(definition.type(), ignored -> new ArrayList<>()).add(definition);
            NamespacedKey key = new NamespacedKey(plugin, "recipes/" + definition.id());
            boolean nativeType=switch(definition.type()){case SHAPED,SHAPELESS,FURNACE,BLAST_FURNACE,SMOKER,CAMPFIRE,STONECUTTER,SMITHING->true;default->false;};
            if(!nativeType)continue;
            if(desired.put(key,definition)!=null)throw new IllegalArgumentException("Duplicate recipe ID: "+definition.id());
            if(!definition.equals(nativeRecipes.get(key)))replacements.put(key,nativeRecipe(key,definition));
        }
        Map<NamespacedKey,Recipe> restore=new LinkedHashMap<>();
        for(var entry:nativeRecipes.entrySet())if(!entry.getValue().equals(desired.get(entry.getKey()))){Recipe old=Bukkit.getRecipe(entry.getKey());if(old!=null)restore.put(entry.getKey(),old);}
        List<NamespacedKey> added=new ArrayList<>();
        try {
            for(NamespacedKey key:restore.keySet())Bukkit.removeRecipe(key);
            for(var entry:replacements.entrySet()){if(!Bukkit.addRecipe(entry.getValue()))throw new IllegalStateException("Recipe registration failed: "+entry.getKey());added.add(entry.getKey());}
        } catch(RuntimeException error){for(NamespacedKey key:added)Bukkit.removeRecipe(key);for(Recipe recipe:restore.values())Bukkit.addRecipe(recipe);throw error;}
        nativeRecipes.clear();nativeRecipes.putAll(desired);
        boolean brewingChanged=!Objects.equals(byType.get(Type.BREWING),next.get(Type.BREWING));
        next.replaceAll((type, list) -> List.copyOf(list)); byType = Collections.unmodifiableMap(next);
        EnumMap<Type,Map<Material,List<RecipeDefinition>>> indexes=new EnumMap<>(Type.class);
        next.forEach((type,list)-> {EnumMap<Material,List<RecipeDefinition>> index=new EnumMap<>(Material.class);for(RecipeDefinition d:list){ItemStack first=d.ingredients().stream().filter(Objects::nonNull).findFirst().orElseThrow();index.computeIfAbsent(first.getType(),ignored->new ArrayList<>()).add(d);}index.replaceAll((material,values)->List.copyOf(values));indexes.put(type,Collections.unmodifiableMap(index));});
        byMaterial=Collections.unmodifiableMap(indexes);
        invalidateCustomOutputs();if(brewingChanged)brewing.changed();
    }
    private RecipeChoice choice(RecipeDefinition definition, ItemStack ingredient) {
        if(definition.matchMode()==RecipeDefinition.MatchMode.CUSTOM_ID&&(definition.type()==Type.SHAPED||definition.type()==Type.SHAPELESS||definition.type()==Type.STONECUTTER||definition.type()==Type.SMITHING))return new RecipeChoice.MaterialChoice(ingredient.getType());
        return definition.matchMode() == RecipeDefinition.MatchMode.EXACT || id(ingredient)!=null
                ? new RecipeChoice.ExactChoice(ingredient) : new RecipeChoice.MaterialChoice(ingredient.getType());
    }
    private Recipe nativeRecipe(NamespacedKey key, RecipeDefinition d) {
        List<ItemStack> items = d.ingredients(); ItemStack result = d.result();
        return switch(d.type()) {
            case SHAPED -> {
                int minX=3, maxX=-1, minY=3, maxY=-1;
                for(int i=0;i<9;i++) if(items.get(i)!=null) { minX=Math.min(minX,i%3); maxX=Math.max(maxX,i%3); minY=Math.min(minY,i/3); maxY=Math.max(maxY,i/3); }
                String[] shape = new String[maxY-minY+1];
                for(int y=minY;y<=maxY;y++) { StringBuilder row = new StringBuilder(); for(int x=minX;x<=maxX;x++) row.append(items.get(y*3+x)==null?' ':(char)('a'+y*3+x)); shape[y-minY]=row.toString(); }
                ShapedRecipe shaped = new ShapedRecipe(key,result).shape(shape);
                for(int i=0;i<9;i++) if(items.get(i)!=null) shaped.setIngredient((char)('a'+i),choice(d,items.get(i)));
                yield shaped;
            }
            case SHAPELESS -> { ShapelessRecipe recipe = new ShapelessRecipe(key,result); for(ItemStack item:items) recipe.addIngredient(choice(d,item)); yield recipe; }
            case FURNACE -> new FurnaceRecipe(key,result,choice(d,items.getFirst()),d.experience(),d.cookingTicks());
            case BLAST_FURNACE -> new BlastingRecipe(key,result,choice(d,items.getFirst()),d.experience(),d.cookingTicks());
            case SMOKER -> new SmokingRecipe(key,result,choice(d,items.getFirst()),d.experience(),d.cookingTicks());
            case CAMPFIRE -> new CampfireRecipe(key,result,choice(d,items.getFirst()),d.experience(),d.cookingTicks());
            case STONECUTTER -> new StonecuttingRecipe(key,result,choice(d,items.getFirst()));
            case SMITHING -> new SmithingTransformRecipe(key,result,choice(d,items.get(0)),choice(d,items.get(1)),choice(d,items.get(2)),false);
            default -> null;
        };
    }
    private void clearNative() { for(NamespacedKey key:nativeRecipes.keySet()) Bukkit.removeRecipe(key); nativeRecipes.clear(); }
    public void setVanillaDisabled(Set<String> keys) {
        if(!Bukkit.isPrimaryThread())throw new IllegalStateException("Recipe changes require the server thread.");
        Set<NamespacedKey> denied=new HashSet<>();for(String text:keys){NamespacedKey key=NamespacedKey.fromString(text);if(key!=null&&key.getNamespace().equals("minecraft"))denied.add(key);}disabledKeys=Set.copyOf(denied);
        for(var entry:new HashMap<>(disabledVanilla).entrySet())if(!keys.contains(entry.getKey().toString())) {Bukkit.addRecipe(entry.getValue());disabledVanilla.remove(entry.getKey());}
        for(String text:keys) {NamespacedKey key=NamespacedKey.fromString(text);if(key==null||!key.getNamespace().equals("minecraft"))continue;Recipe recipe=Bukkit.getRecipe(key);if(recipe!=null){disabledVanilla.putIfAbsent(key,recipe);Bukkit.removeRecipe(key);}}
    }
    private void invalidateCustomOutputs(){for(Inventory inventory:new ArrayList<>(customOutputs.keySet()))inventory.setItem(2,null);customOutputs.clear();for(CraftingInventory inventory:new ArrayList<>(craftOutputs.keySet()))inventory.setResult(null);craftOutputs.clear();for(SmithingInventory inventory:new ArrayList<>(smithOutputs.keySet()))inventory.setItem(3,null);smithOutputs.clear();}
    @Override public void close() { brewing.close();clearNative(); setVanillaDisabled(Set.of()); byType=Map.of(); byMaterial=Map.of(); invalidateCustomOutputs(); HandlerList.unregisterAll(this); }
    private RecipeDefinition nativeDefinition(Recipe recipe) { return recipe instanceof Keyed keyed ? nativeRecipes.get(keyed.getKey()) : null; }
    private boolean bannedResult(RecipeDefinition definition) {
        var bans = ((cerberooz.cerberooz.strafeSMPCore.StrafeSMPCore) plugin).getBanItems();
        return bans != null && bans.isBanned(definition.result());
    }
    public boolean allowed(RecipeDefinition d, Player player) { return !bannedResult(d) && (d.permission().isEmpty() || player.hasPermission(d.permission())) && worldAllowed(d,player.getWorld())&&(d.levelCost()==0||player.getGameMode()==GameMode.CREATIVE||player.getLevel()>=d.levelCost()); }
    private boolean worldAllowed(RecipeDefinition d, World world) { return d.worlds().isEmpty() || d.worlds().stream().anyMatch(name -> name.equalsIgnoreCase(world.getName())); }
    public boolean matches(RecipeDefinition d, ItemStack wanted, ItemStack actual) {
        if(wanted==null || wanted.getType().isAir()) return actual==null || actual.getType().isAir();
        if(actual==null || actual.getType()!=wanted.getType() || actual.getAmount()<1) return false;
        String wantedId = id(wanted), actualId=id(actual);
        return switch(d.matchMode()) {
            case EXACT -> wanted.isSimilar(actual);
            case MATERIAL -> actualId==null && wantedId==null;
            case CUSTOM_ID -> Objects.equals(wantedId,actualId) && (wantedId!=null || !actual.hasItemMeta());
        };
    }
    private String id(ItemStack item) { return item==null || !item.hasItemMeta() ? null : item.getItemMeta().getPersistentDataContainer().get(customId,PersistentDataType.STRING); }
    boolean isCustomItem(ItemStack item){return id(item)!=null;}
    boolean hasBrewing(){return byType.containsKey(Type.BREWING);}
    List<RecipeDefinition> brewingResults(World world,BrewerInventory inventory) {
        if(!hasBrewing())return Collections.nCopies(3,null);
        List<RecipeDefinition> results=new ArrayList<>(3);
        for(int slot=0;slot<3;slot++){RecipeDefinition found=null;ItemStack input=inventory.getItem(slot);if(input!=null&&input.getAmount()==1)for(RecipeDefinition d:candidates(Type.BREWING,input)){List<ItemStack> items=d.ingredients();if(worldAllowed(d,world)&&matches(d,items.get(0),input)&&matches(d,items.get(1),inventory.getIngredient())){found=d;break;}}results.add(found);}return results;
    }
    private boolean owned(Recipe recipe){return recipe instanceof Keyed key&&key.getKey().getNamespace().equals(plugin.getName().toLowerCase(Locale.ROOT))&&key.getKey().getKey().startsWith("recipes/");}
    private boolean prohibited(Recipe recipe){return recipe instanceof Keyed key&&(disabledKeys.contains(key.getKey())||(owned(recipe)&&!nativeRecipes.containsKey(key.getKey())));}
    private boolean outputMatches(RecipeDefinition d,ItemStack actual){ItemStack expected=d.result();return actual!=null&&expected.isSimilar(actual)&&expected.getAmount()==actual.getAmount();}
    private List<RecipeDefinition> candidates(Type type,ItemStack first) {return first==null?List.of():byMaterial.getOrDefault(type,Map.of()).getOrDefault(first.getType(),List.of());}
    private boolean vanilla(Recipe recipe) {return recipe instanceof Keyed key&&key.getKey().getNamespace().equals("minecraft");}
    private boolean craftingMatches(RecipeDefinition d, ItemStack[] matrix) {
        List<ItemStack> wanted=d.ingredients();
        if(d.type()==Type.SHAPELESS) {
            List<ItemStack> actual=Arrays.stream(matrix).filter(i->i!=null&&!i.getType().isAir()).toList();
            if(wanted.size()!=actual.size())return false;
            boolean[][] compatible=new boolean[wanted.size()][actual.size()];int[] capacity=new int[actual.size()];Arrays.fill(capacity,1);
            for(int i=0;i<wanted.size();i++)for(int j=0;j<actual.size();j++)compatible[i][j]=matches(d,wanted.get(i),actual.get(j));
            return RecipeAllocation.assign(compatible,capacity)!=null;
        }
        int size=matrix.length==4?2:3;
        int minX=3,maxX=-1,minY=3,maxY=-1;
        for(int i=0;i<9;i++)if(wanted.get(i)!=null){minX=Math.min(minX,i%3);maxX=Math.max(maxX,i%3);minY=Math.min(minY,i/3);maxY=Math.max(maxY,i/3);}
        int width=maxX-minX+1,height=maxY-minY+1;
        for(int oy=0;oy<=size-height;oy++)for(int ox=0;ox<=size-width;ox++)for(boolean mirror:new boolean[]{false,true}) {
            boolean valid=true;
            for(int y=0;y<size&&valid;y++)for(int x=0;x<size;x++) {
                ItemStack target=x>=ox&&x<ox+width&&y>=oy&&y<oy+height ? wanted.get((minY+y-oy)*3+minX+(mirror?width-1-(x-ox):x-ox)) : null;
                if(!matches(d,target,matrix[y*size+x])) {valid=false;break;}
            }
            if(valid)return true;
        }
        return false;
    }
    private RecipeDefinition resolveCraft(Player player,ItemStack[] matrix) {
        RecipeDefinition found=null;
        for(RecipeDefinition d:craftCandidates(matrix))if(allowed(d,player)&&craftingMatches(d,matrix)) {
            if(found==null||specificity(d)<specificity(found))found=d;
        }
        return found;
    }
    private List<RecipeDefinition> craftCandidates(ItemStack[] matrix){Set<Material> materials=EnumSet.noneOf(Material.class);for(ItemStack item:matrix)if(item!=null&&!item.getType().isAir())materials.add(item.getType());List<RecipeDefinition> found=new ArrayList<>();for(Type type:List.of(Type.SHAPED,Type.SHAPELESS))for(Material material:materials)found.addAll(byMaterial.getOrDefault(type,Map.of()).getOrDefault(material,List.of()));return found;}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void automatedCraft(CrafterCraftEvent event) {
        if(prohibited(event.getRecipe())){event.setCancelled(true);return;}
        if(!owned(event.getRecipe())&&!vanilla(event.getRecipe()))return;
        if(!(event.getBlock().getState(false) instanceof org.bukkit.block.Crafter crafter)){if(owned(event.getRecipe()))event.setCancelled(true);return;}
        ItemStack[] matrix=crafter.getInventory().getContents();RecipeDefinition found=null;
        for(RecipeDefinition d:craftCandidates(matrix))if(d.permission().isEmpty()&&d.levelCost()==0&&worldAllowed(d,event.getBlock().getWorld())&&craftingMatches(d,matrix)&&(found==null||specificity(d)<specificity(found)))found=d;
        if(found!=null)event.setResult(found.result());
        else if(owned(event.getRecipe())||Arrays.stream(matrix).anyMatch(item->id(item)!=null))event.setCancelled(true);
    }
    private int specificity(RecipeDefinition d){return switch(d.matchMode()){case EXACT->0;case CUSTOM_ID->1;case MATERIAL->2;};}
    @EventHandler(priority=EventPriority.HIGHEST)
    public void prepareCraft(PrepareItemCraftEvent event) {
        CraftingInventory inventory=event.getInventory();boolean previous=craftOutputs.remove(inventory)!=null;
        if(prohibited(event.getRecipe())){inventory.setResult(null);return;}
        if(!(event.getView().getPlayer() instanceof Player player))return;
        if(!owned(event.getRecipe())&&!vanilla(event.getRecipe())){if(previous)inventory.setResult(null);return;}
        RecipeDefinition d=resolveCraft(player,inventory.getMatrix());
        if(d!=null){craftOutputs.put(inventory,d.id());inventory.setResult(d.result());}
        else if(owned(event.getRecipe())||previous||Arrays.stream(inventory.getMatrix()).anyMatch(item->id(item)!=null))inventory.setResult(null);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void craft(CraftItemEvent event) {
        if(prohibited(event.getRecipe())){event.setCancelled(true);return;}
        if(!(event.getWhoClicked() instanceof Player player))return;
        CraftingInventory inventory=event.getInventory();
        if(!owned(event.getRecipe())&&!vanilla(event.getRecipe()))return;
        RecipeDefinition d=resolveCraft(player,inventory.getMatrix());
        if(d==null){if(owned(event.getRecipe())||craftOutputs.containsKey(inventory)||Arrays.stream(inventory.getMatrix()).anyMatch(item->id(item)!=null))event.setCancelled(true);return;}
        event.setCancelled(true);
        if(!outputMatches(d,event.getCurrentItem())||(event.getClick()!=ClickType.LEFT&&event.getClick()!=ClickType.RIGHT&&!event.isShiftClick()))return;
        ItemStack result=d.result();ItemStack cursor=event.getCursor();
        if(!event.isShiftClick()&&cursor!=null&&!cursor.getType().isAir()&&(!cursor.isSimilar(result)||cursor.getAmount()+result.getAmount()>result.getMaxStackSize()))return;
        ItemStack[] matrix=cloneItems(inventory.getMatrix()),storage=cloneItems(player.getInventory().getStorageContents());
        int completed=0;
        for(int craft=0;craft<(event.isShiftClick()?64:1);craft++) {
            if(player.getGameMode()!=GameMode.CREATIVE&&d.levelCost()>0&&(completed+1)*d.levelCost()>player.getLevel())break;
            if(!craftingMatches(d,matrix))break;
            ItemStack[] nextMatrix=cloneItems(matrix),nextStorage=cloneItems(storage);
            if(!consumeCraft(nextMatrix,nextStorage)||(event.isShiftClick()&&!addStorage(nextStorage,result)))break;
            matrix=nextMatrix;storage=nextStorage;completed++;
        }
        if(completed==0)return;
        // One atomic commit; shift-click simulates at most 64 crafts before any real inventory mutation.
        inventory.setMatrix(matrix);inventory.setResult(null);
        if(player.getGameMode()!=GameMode.CREATIVE&&d.levelCost()>0)player.setLevel(player.getLevel()-completed*d.levelCost());
        player.getInventory().setStorageContents(storage);
        if(!event.isShiftClick()){if(cursor!=null&&!cursor.getType().isAir())result.setAmount(result.getAmount()+cursor.getAmount());player.setItemOnCursor(result);}
        RecipeDefinition next=resolveCraft(player,inventory.getMatrix());if(next==null)craftOutputs.remove(inventory);else {craftOutputs.put(inventory,next.id());inventory.setResult(next.result());}
        player.updateInventory();
    }
    private ItemStack[] cloneItems(ItemStack[] items){ItemStack[] copy=items.clone();for(int i=0;i<copy.length;i++)if(copy[i]!=null)copy[i]=copy[i].clone();return copy;}
    private boolean consumeCraft(ItemStack[] matrix,ItemStack[] storage){for(int slot=0;slot<matrix.length;slot++){ItemStack item=matrix[slot];if(item==null||item.getType().isAir())continue;ItemStack next=item.clone();next.setAmount(next.getAmount()-1);Material remainder=item.getType().getCraftingRemainingItem();if(next.getAmount()==0)matrix[slot]=remainder==null?null:new ItemStack(remainder);else{matrix[slot]=next;if(remainder!=null&&!addStorage(storage,new ItemStack(remainder)))return false;}}return true;}
    private boolean addStorage(ItemStack[] storage,ItemStack offered) {
        int remaining=offered.getAmount();
        for(ItemStack item:storage)if(item!=null&&item.isSimilar(offered)){int add=Math.min(remaining,Math.max(0,item.getMaxStackSize()-item.getAmount()));item.setAmount(item.getAmount()+add);remaining-=add;if(remaining==0)return true;}
        for(int i=0;i<storage.length;i++)if(storage[i]==null||storage[i].getType().isAir()){int add=Math.min(remaining,offered.getMaxStackSize());storage[i]=offered.clone();storage[i].setAmount(add);remaining-=add;if(remaining==0)return true;}
        return false;
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void cook(BlockCookEvent event) {
        if(prohibited(event.getRecipe())){event.setCancelled(true);return;}
        RecipeDefinition d=nativeDefinition(event.getRecipe());
        if(d==null){if(owned(event.getRecipe())||(vanilla(event.getRecipe())&&id(event.getSource())!=null))event.setCancelled(true);return;}
        if(!worldAllowed(d,event.getBlock().getWorld())||!matches(d,d.ingredients().getFirst(),event.getSource())||!outputMatches(d,event.getResult()))event.setCancelled(true);
    }
    @EventHandler(priority=EventPriority.HIGHEST)
    public void smithing(PrepareSmithingEvent event) {
        if(prohibited(event.getInventory().getRecipe())){event.setResult(null);return;}
        SmithingInventory inventory=event.getInventory();boolean previous=smithOutputs.remove(inventory)!=null;
        if(!(event.getView().getPlayer() instanceof Player player))return;
        if(!owned(inventory.getRecipe())&&!vanilla(inventory.getRecipe())){if(previous)event.setResult(null);return;}
        RecipeDefinition d=resolveSmithing(inventory,player);
        if(d!=null){smithOutputs.put(inventory,d.id());event.setResult(d.result());}
        else if(owned(inventory.getRecipe())||previous||Arrays.stream(inventory.getContents()).limit(3).anyMatch(item->id(item)!=null))event.setResult(null);
    }
    private RecipeDefinition resolveSmithing(SmithingInventory inventory,Player player){RecipeDefinition found=null;for(RecipeDefinition d:candidates(Type.SMITHING,inventory.getItem(0)))if(allowed(d,player)&&linearMatches(d,inventory,3)&&(found==null||specificity(d)<specificity(found)))found=d;return found;}
    private boolean linearMatches(RecipeDefinition d,Inventory inventory,int count) {List<ItemStack> items=d.ingredients();for(int i=0;i<count;i++)if(!matches(d,items.get(i),inventory.getItem(i)))return false;return true;}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void selectStone(io.papermc.paper.event.player.PlayerStonecutterRecipeSelectEvent event){Recipe recipe=event.getStonecuttingRecipe();RecipeDefinition d=nativeDefinition(recipe);ItemStack input=event.getStonecutterInventory().getItem(0);if(prohibited(recipe)||(d!=null&&(!allowed(d,event.getPlayer())||!matches(d,d.ingredients().getFirst(),input)))||(d==null&&vanilla(recipe)&&id(input)!=null)){event.setCancelled(true);event.getStonecutterInventory().setItem(1,null);}}
    private RecipeDefinition customResult(Type type,Inventory inv,Player player) {for(RecipeDefinition d:candidates(type,inv.getItem(0)))if(linearMatches(d,inv,2))return d;return null;}
    @EventHandler(priority=EventPriority.HIGHEST)
    public void anvil(PrepareAnvilEvent event) {
        if(!(event.getView().getPlayer() instanceof Player player))return;
        boolean previous=customOutputs.remove(event.getInventory())!=null;
        RecipeDefinition d=customResult(Type.ANVIL,event.getInventory(),player);if(d==null){if(previous)event.setResult(null);return;}
        customOutputs.put(event.getInventory(),d.id());if(!allowed(d,player)){event.setResult(null);return;}
        event.setResult(d.result()); event.getView().setRepairCost(d.levelCost());event.getView().setMaximumRepairCost(Math.max(40,d.levelCost()+1));event.getView().setRepairItemCountCost(1);
    }
    @EventHandler(priority=EventPriority.HIGHEST)
    public void grindstone(PrepareGrindstoneEvent event) {
        if(!(event.getView().getPlayer() instanceof Player player))return;
        boolean previous=customOutputs.remove(event.getInventory())!=null;
        RecipeDefinition d=customResult(Type.GRINDSTONE,event.getInventory(),player);if(d!=null){customOutputs.put(event.getInventory(),d.id());event.setResult(allowed(d,player)?d.result():null);}else if(previous)event.setResult(null);
    }
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void outputClick(InventoryClickEvent event) {
        Inventory top=event.getView().getTopInventory(); if(!(event.getWhoClicked() instanceof Player player))return;
        if(top instanceof StonecutterInventory stone && event.getRawSlot()==1) {
            org.bukkit.inventory.view.StonecutterView view=(org.bukkit.inventory.view.StonecutterView)event.getView();
            int selected=view.getSelectedRecipeIndex();List<StonecuttingRecipe> choices=view.getRecipes();
            if(selected>=0&&selected<choices.size()&&prohibited(choices.get(selected))){event.setCancelled(true);return;}
            RecipeDefinition d=selected>=0&&selected<choices.size()?nativeDefinition(choices.get(selected)):null;
            if(d!=null&&(!allowed(d,player)||!matches(d,d.ingredients().getFirst(),top.getItem(0))||!outputMatches(d,event.getCurrentItem())))event.setCancelled(true);
            if(d==null&&selected>=0&&selected<choices.size()&&owned(choices.get(selected)))event.setCancelled(true);
            if(d==null&&selected>=0&&selected<choices.size()&&vanilla(choices.get(selected))&&id(top.getItem(0))!=null)event.setCancelled(true);
            return;
        }
        if(top instanceof SmithingInventory smith && event.getRawSlot()==3) {
            if(prohibited(smith.getRecipe())){event.setCancelled(true);return;}
            if(!owned(smith.getRecipe())&&!vanilla(smith.getRecipe()))return;
            RecipeDefinition d=resolveSmithing(smith,player);
            if(d==null){if(owned(smith.getRecipe())||smithOutputs.containsKey(smith)||Arrays.stream(smith.getContents()).limit(3).anyMatch(item->id(item)!=null))event.setCancelled(true);return;}
            event.setCancelled(true);
            if(!outputMatches(d,event.getCurrentItem())||(event.getClick()!=ClickType.LEFT&&event.getClick()!=ClickType.RIGHT&&!event.isShiftClick()))return;
            ItemStack output=d.result(),cursor=event.getCursor();ItemStack[] storage=cloneItems(player.getInventory().getStorageContents());
            if(event.isShiftClick()){if(!addStorage(storage,output))return;}
            else if(cursor!=null&&!cursor.getType().isAir()&&(!cursor.isSimilar(output)||cursor.getAmount()+output.getAmount()>output.getMaxStackSize()))return;
            for(int slot=0;slot<3;slot++)decrement(smith,slot);smith.setItem(3,null);
            if(player.getGameMode()!=GameMode.CREATIVE&&d.levelCost()>0)player.setLevel(player.getLevel()-d.levelCost());
            if(event.isShiftClick())player.getInventory().setStorageContents(storage);
            else{if(cursor!=null&&!cursor.getType().isAir())output.setAmount(output.getAmount()+cursor.getAmount());player.setItemOnCursor(output);}
            RecipeDefinition next=resolveSmithing(smith,player);if(next==null)smithOutputs.remove(smith);else{smithOutputs.put(smith,next.id());smith.setItem(3,next.result());}player.updateInventory();
            return;
        }
        Type type=top instanceof AnvilInventory?Type.ANVIL:top instanceof GrindstoneInventory?Type.GRINDSTONE:null;
        if(type==null||event.getRawSlot()!=2)return;
        RecipeDefinition d=customResult(type,top,player);if(d==null){if(customOutputs.containsKey(top)){event.setCancelled(true);top.setItem(2,null);}return;}
        event.setCancelled(true);
        if(!allowed(d,player)||!d.result().isSimilar(top.getItem(2)))return;
        // One atomic craft per click. Reject hotbar, creative-clone, drop and double-click actions.
        if(event.getClick()!=ClickType.LEFT && event.getClick()!=ClickType.RIGHT && !event.isShiftClick())return;
        ItemStack result=d.result();
        if(player.getGameMode()!=GameMode.CREATIVE&&player.getLevel()<d.levelCost())return;
        if(event.isShiftClick()) {if(!fits(player.getInventory(),result))return;}
        else {ItemStack cursor=event.getCursor();if(cursor!=null&&!cursor.getType().isAir()&&(!cursor.isSimilar(result)||cursor.getAmount()+result.getAmount()>result.getMaxStackSize()))return;}
        // Consume before exposing the result; future clicks re-match the remaining stacks.
        decrement(top,0);decrement(top,1);top.setItem(2,null);
        if(player.getGameMode()!=GameMode.CREATIVE)player.setLevel(player.getLevel()-d.levelCost());
        if(event.isShiftClick())player.getInventory().addItem(result);
        else {ItemStack cursor=event.getCursor();if(cursor!=null&&!cursor.getType().isAir())result.setAmount(result.getAmount()+cursor.getAmount());player.setItemOnCursor(result);}
        RecipeDefinition next=customResult(type,top,player);if(next!=null&&allowed(next,player)){top.setItem(2,next.result());customOutputs.put(top,next.id());if(type==Type.ANVIL&&event.getView() instanceof org.bukkit.inventory.view.AnvilView view){view.setRepairCost(next.levelCost());view.setMaximumRepairCost(Math.max(40,next.levelCost()+1));view.setRepairItemCountCost(1);}}else customOutputs.remove(top);
        player.updateInventory();
    }
    private boolean fits(PlayerInventory inventory,ItemStack result) {int remaining=result.getAmount();for(ItemStack item:inventory.getStorageContents()){if(item==null||item.getType().isAir())remaining-=result.getMaxStackSize();else if(item.isSimilar(result))remaining-=Math.max(0,item.getMaxStackSize()-item.getAmount());if(remaining<=0)return true;}return false;}
    private void decrement(Inventory inventory,int slot) {ItemStack item=inventory.getItem(slot);if(item==null)return;if(item.getAmount()<=1)inventory.setItem(slot,null);else{item.setAmount(item.getAmount()-1);inventory.setItem(slot,item);}}
    @EventHandler(priority=EventPriority.HIGHEST,ignoreCancelled=true)
    public void cauldron(PlayerInteractEvent event) {
        if(event.getAction()!=org.bukkit.event.block.Action.RIGHT_CLICK_BLOCK||event.getHand()!=org.bukkit.inventory.EquipmentSlot.HAND)return;
        if(event.useInteractedBlock()==Event.Result.DENY||event.useItemInHand()==Event.Result.DENY)return;
        Block block=event.getClickedBlock();if(block==null||block.getType()!=Material.WATER_CAULDRON)return;
        Player player=event.getPlayer();ItemStack held=event.getItem();
        for(RecipeDefinition d:candidates(Type.CAULDRON,held))if(allowed(d,player)&&matches(d,d.ingredients().getFirst(),held)) {
            event.setCancelled(true);ItemStack output=d.result();if(!fits(player.getInventory(),output))return;
            ItemStack current=player.getInventory().getItemInMainHand();if(current==null||!current.equals(held)||!matches(d,d.ingredients().getFirst(),current))return;
            org.bukkit.block.data.Levelled water=(org.bukkit.block.data.Levelled)block.getBlockData();
            if(water.getLevel()<=1)block.setType(Material.CAULDRON);else {water.setLevel(water.getLevel()-1);block.setBlockData(water);}
            ItemStack next=current.clone();next.setAmount(next.getAmount()-1);player.getInventory().setItemInMainHand(next.getAmount()==0?null:next);
            if(player.getGameMode()!=GameMode.CREATIVE&&d.levelCost()>0)player.setLevel(player.getLevel()-d.levelCost());
            player.getInventory().addItem(output);return;
        }
    }
}
