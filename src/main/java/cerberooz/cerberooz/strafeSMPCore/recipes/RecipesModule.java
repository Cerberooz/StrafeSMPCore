package cerberooz.cerberooz.strafeSMPCore.recipes;

import com.google.gson.*;
import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.logging.Level;

/** Main-thread recipe cache and runtime publication; all persistent I/O uses a bounded worker. */
public final class RecipesModule implements AutoCloseable {
    private final JavaPlugin plugin;
    private final RecipeStore store;
    private final RecipeEngine engine;
    private final Map<String,RecipeDefinition> recipes = new LinkedHashMap<>();
    private final Map<String,Long> versions = new HashMap<>();
    private final Set<String> disabledVanilla = new LinkedHashSet<>();
    private Runnable change = () -> {};
    private java.util.function.Consumer<Boolean> commandAvailability = ignored -> {};
    private boolean enabled;
    private boolean ready;
    private volatile boolean closed;
    private boolean loading;
    private CompletableFuture<Integer> loadingResult;
    private int pendingMutations;

    public RecipesModule(JavaPlugin plugin) {
        this.plugin = plugin;
        org.bukkit.configuration.file.YamlConfiguration config = new org.bukkit.configuration.file.YamlConfiguration();
        try { config.load(new java.io.File(plugin.getDataFolder(), "database.yml")); }
        catch (Exception error) { throw new IllegalStateException("Could not read recipe-db settings", error); }
        store = new RecipeStore(plugin.getDataFolder().toPath(), config.getConfigurationSection("recipe-db"),
                () -> plugin.getResource("recipes.db"));
        engine = new RecipeEngine(plugin);
    }
    public void start() { reload(); }
    public boolean enabled() { return enabled && !closed; }
    public boolean ready() { return enabled() && ready; }
    public List<RecipeDefinition> list() { mainThread(); return List.copyOf(recipes.values()); }
    public List<RecipeDefinition> definitions() { return list(); }
    public boolean matches(RecipeDefinition recipe, ItemStack wanted, ItemStack actual) { mainThread(); return engine.matches(recipe, wanted, actual); }
    public boolean allowed(RecipeDefinition recipe, org.bukkit.entity.Player player) { mainThread(); return engine.allowed(recipe, player); }
    public Optional<RecipeDefinition> find(String id) { mainThread(); return Optional.ofNullable(recipes.get(id)); }
    public long version(String id) { mainThread(); return versions.getOrDefault(id,0L); }
    public Set<String> disabledVanillaKeys() { mainThread(); return Set.copyOf(disabledVanilla); }
    public void onChange(Runnable change) { mainThread(); this.change = Objects.requireNonNull(change); }
    public void onCommandAvailability(java.util.function.Consumer<Boolean> listener) {
        mainThread(); commandAvailability = Objects.requireNonNull(listener);
    }

    public void reload() {
        mainThread();
        if (closed) return;
        if (pendingMutations > 0) throw new IllegalStateException("Recipes are saving; retry reload shortly");
        enabled = plugin.getConfig().getBoolean("modules.recipes.enabled",false);
        commandAvailability.accept(enabled());
        if (!enabled) { engine.replace(List.of()); engine.setVanillaDisabled(Set.of()); ready = false; return; }
        if (loading) return;
        importRecipes().exceptionally(error -> null); // Detailed failures are logged by the loader.
    }

    public CompletableFuture<Integer> importRecipes() {
        mainThread();
        if (!enabled()) return CompletableFuture.failedFuture(new IllegalStateException("Recipes are disabled"));
        if (loading || pendingMutations > 0) return CompletableFuture.failedFuture(new IllegalStateException("Recipes are saving or importing; try again shortly"));
        loading = true;
        CompletableFuture<Integer> result = new CompletableFuture<>();
        loadingResult = result;
        store.snapshot().whenComplete((snapshot,error) -> dispatch(() -> {
            if (error != null) {
                loadFailed(error);
                return;
            }
            decodeBatch(new Loaded(snapshot.rows(), snapshot.disabledVanilla()), 0, new LinkedHashMap<>(), new HashMap<>());
        },result));
        return result;
    }

    public CompletableFuture<Integer> exportLocalRecipes() {
        mainThread();
        if (!enabled()) return CompletableFuture.failedFuture(new IllegalStateException("Recipes are disabled"));
        if (loading || pendingMutations > 0) return CompletableFuture.failedFuture(new IllegalStateException("Recipes are saving or importing; try again shortly"));
        java.nio.file.Path local = plugin.getDataFolder().toPath().resolve("recipes.db");
        if (store.usesLocalFile(local)) return CompletableFuture.failedFuture(new IllegalStateException("recipes.db is already the configured recipe database; no export is needed"));
        loading = true;
        CompletableFuture<Integer> result = new CompletableFuture<>(); loadingResult = result;
        RecipeStore source = new RecipeStore(local);
        // Initialize the destination, then copy the local snapshot as one transaction. Never overwrite.
        store.snapshot().thenCompose(ignored -> source.existingSnapshot())
                .thenCompose(snapshot -> store.seed(snapshot))
                .thenCompose(ignored -> store.snapshot())
                .whenComplete((snapshot,error) -> {
                    source.close();
                    dispatch(() -> {
                        if (error != null) { loadFailed(error); return; }
                        decodeBatch(new Loaded(snapshot.rows(), snapshot.disabledVanilla()), 0, new LinkedHashMap<>(), new HashMap<>());
                    },result);
                });
        return result;
    }

    private void loadFailed(Throwable error) {
        loading = false;
        plugin.getLogger().log(Level.SEVERE, "Recipe import/export failed; existing runtime cache retained", error);
        CompletableFuture<Integer> finished = loadingResult; loadingResult = null;
        if (finished != null) finished.completeExceptionally(error);
    }

    private void decodeBatch(Loaded data, int offset, Map<String,RecipeDefinition> loaded, Map<String,Long> loadedVersions) {
        if (closed) return;
        try {
            long started = System.nanoTime();
            int index = offset;
            // Bukkit ItemStack deserialization stays on main, but a large book loads over several ticks.
            while (index < data.rows().size() && index - offset < 8) {
                RecipeStore.Row row = data.rows().get(index++);
                JsonObject payload = JsonParser.parseString(row.payload()).getAsJsonObject();
                String type = payload.get("type").getAsString();
                if (type.equals("ELITE_SHAPED") || type.equals("ELITE_SHAPELESS")) {
                    plugin.getLogger().warning("Skipped removed 6x6 recipe '" + row.id() + "'; its saved database entry remains unchanged.");
                    continue;
                }
                RecipeDefinition definition = decode(payload);
                definition.validate();
                if (!definition.id().equals(row.id()) || row.version() < 1) throw new IllegalArgumentException("Recipe row identity is inconsistent: " + row.id());
                loaded.put(row.id(),definition); loadedVersions.put(row.id(),row.version());
                if (System.nanoTime() - started >= 2_000_000) break;
            }
            if (index < data.rows().size()) {
                int next = index;
                dispatch(() -> decodeBatch(data,next,loaded,loadedVersions),loadingResult);
                return;
            }
            try {
                engine.replace(enabled ? loaded.values() : List.of());
                engine.setVanillaDisabled(enabled ? Set.copyOf(data.keys()) : Set.of());
                recipes.clear(); recipes.putAll(loaded); versions.clear(); versions.putAll(loadedVersions);
                disabledVanilla.clear(); disabledVanilla.addAll(data.keys());
                ready = enabled;
                loading = false;
                plugin.getLogger().info("Loaded " + loaded.size() + " recipes from the configured recipe database");
                CompletableFuture<Integer> finished = loadingResult; loadingResult = null;
                if (finished != null) finished.complete(loaded.size());
                try { change.run(); } catch (Exception error) { plugin.getLogger().log(Level.WARNING,"Recipe menu refresh failed",error); }
            } catch (Exception invalid) {
                // Registration may fail even after decoding. Restore the previous runtime definitions.
                try { engine.replace(enabled ? recipes.values() : List.of()); engine.setVanillaDisabled(enabled ? Set.copyOf(disabledVanilla) : Set.of()); }
                catch (Exception restore) { invalid.addSuppressed(restore); ready = false; engine.replace(List.of()); }
                loadFailed(invalid);
            }
        } catch (Exception invalid) {
            loadFailed(invalid);
        }
    }

    public CompletableFuture<Long> save(RecipeDefinition definition,long expectedVersion) {
        mainThread();
        if (!ready() || loading) return CompletableFuture.failedFuture(new IllegalStateException("Recipes are not ready or are importing"));
        try {
            definition.validate();
            if (expectedVersion < 0 || version(definition.id()) != expectedVersion) throw new IllegalStateException("Recipe changed; reopen the editor");
            // Freeze all ItemStacks before worker handoff; callers cannot alter pending writes.
            String payload = encode(definition);
            RecipeDefinition frozen = decode(payload);
            CompletableFuture<Long> result = new CompletableFuture<>();
            pendingMutations++;
            store.save(definition.id(),payload,expectedVersion).whenComplete((version,error) -> dispatch(() -> {
                pendingMutations--;
                if (error != null) { result.completeExceptionally(error); return; }
                recipes.put(frozen.id(),frozen); versions.put(frozen.id(),version);
                try {
                    engine.replace(enabled ? recipes.values() : List.of());
                    change.run(); result.complete(version);
                } catch (Exception failure) {
                    ready = false; engine.replace(List.of());
                    plugin.getLogger().log(Level.SEVERE,"Saved recipe could not be registered; recipes disabled until reload",failure);
                    result.completeExceptionally(failure);
                }
            },result));
            return result;
        } catch (Exception error) { return CompletableFuture.failedFuture(error); }
    }

    public CompletableFuture<Void> delete(String id,long expectedVersion) {
        mainThread();
        if (!ready() || loading) return CompletableFuture.failedFuture(new IllegalStateException("Recipes are not ready or are importing"));
        if (expectedVersion < 1 || version(id) != expectedVersion) return CompletableFuture.failedFuture(new IllegalStateException("Recipe changed; reopen the editor"));
        CompletableFuture<Void> result = new CompletableFuture<>();
        pendingMutations++;
        store.delete(id,expectedVersion).whenComplete((ignored,error) -> dispatch(() -> {
            pendingMutations--;
            if (error != null) { result.completeExceptionally(error); return; }
            recipes.remove(id); versions.remove(id);
            try { engine.replace(enabled ? recipes.values() : List.of()); change.run(); result.complete(null); }
            catch (Exception failure) { ready = false; engine.replace(List.of()); result.completeExceptionally(failure); }
        },result));
        return result;
    }

    public CompletableFuture<Void> setVanillaDisabled(String key,boolean disabled) {
        mainThread();
        if (!ready() || loading) return CompletableFuture.failedFuture(new IllegalStateException("Recipes are not ready or are importing"));
        CompletableFuture<Void> result = new CompletableFuture<>(); pendingMutations++;
        store.setVanillaDisabled(key,disabled).whenComplete((ignored,error) -> dispatch(() -> {
            pendingMutations--;
            if (error != null) { result.completeExceptionally(error); return; }
            if (disabled) disabledVanilla.add(key); else disabledVanilla.remove(key);
            try { engine.setVanillaDisabled(Set.copyOf(disabledVanilla)); change.run(); result.complete(null); }
            catch (Exception failure) { ready = false; result.completeExceptionally(failure); }
        },result));
        return result;
    }

    private record Loaded(List<RecipeStore.Row> rows,List<String> keys) {}

    private String encode(RecipeDefinition recipe) {
        JsonObject json = new JsonObject();
        json.addProperty("id",recipe.id()); json.addProperty("title",recipe.title()); json.addProperty("category",recipe.category());
        json.addProperty("type",recipe.type().name()); json.addProperty("enabled",recipe.enabled()); json.addProperty("matchMode",recipe.matchMode().name());
        json.addProperty("permission",recipe.permission()); json.addProperty("cookingTicks",recipe.cookingTicks());
        json.addProperty("experience",recipe.experience()); json.addProperty("levelCost",recipe.levelCost());
        JsonArray worlds = new JsonArray(); recipe.worlds().forEach(worlds::add); json.add("worlds",worlds);
        JsonArray ingredients = new JsonArray();
        for (ItemStack item : recipe.ingredients()) ingredients.add(item == null || item.getType().isAir() ? JsonNull.INSTANCE : new JsonPrimitive(Base64.getEncoder().encodeToString(item.serializeAsBytes())));
        json.add("ingredients",ingredients);
        json.addProperty("result",Base64.getEncoder().encodeToString(recipe.result().serializeAsBytes()));
        String payload = json.toString();
        if (payload.length() > RecipeStore.MAX_PAYLOAD) throw new IllegalArgumentException("Recipe item data is too large");
        return payload;
    }
    private RecipeDefinition decode(String payload) {
        return decode(JsonParser.parseString(payload).getAsJsonObject());
    }
    private RecipeDefinition decode(JsonObject json) {
        List<ItemStack> ingredients = new ArrayList<>();
        JsonArray items = json.getAsJsonArray("ingredients");
        if (items.size() > 9) throw new IllegalArgumentException("Too many ingredients");
        for (JsonElement item : items) ingredients.add(item.isJsonNull() ? null : ItemStack.deserializeBytes(Base64.getDecoder().decode(item.getAsString())));
        Set<String> worlds = new LinkedHashSet<>();
        JsonArray values = json.getAsJsonArray("worlds");
        if (values.size() > 100) throw new IllegalArgumentException("Too many recipe worlds");
        values.forEach(world -> worlds.add(world.getAsString()));
        return new RecipeDefinition(json.get("id").getAsString(),json.get("title").getAsString(),json.get("category").getAsString(),
            RecipeDefinition.Type.valueOf(json.get("type").getAsString()),ingredients,
            ItemStack.deserializeBytes(Base64.getDecoder().decode(json.get("result").getAsString())),json.get("enabled").getAsBoolean(),
            RecipeDefinition.MatchMode.valueOf(json.get("matchMode").getAsString()),json.get("permission").getAsString(),worlds,
            json.get("cookingTicks").getAsInt(),json.get("experience").getAsFloat(),json.get("levelCost").getAsInt());
    }
    private void dispatch(Runnable callback) { dispatch(callback,null); }
    private void dispatch(Runnable callback,CompletableFuture<?> result) {
        if (closed || !plugin.isEnabled()) { if (result != null) result.completeExceptionally(new IllegalStateException("Recipes closed; saved data will load on restart")); return; }
        try { Bukkit.getScheduler().runTask(plugin,() -> { if (!closed) callback.run(); else if (result != null) result.completeExceptionally(new IllegalStateException("Recipes closed")); }); }
        catch (RuntimeException error) { if (result != null) result.completeExceptionally(error); }
    }
    private static void mainThread() { if (!Bukkit.isPrimaryThread()) throw new IllegalStateException("Recipe item/cache access must run on the server thread"); }
    @Override public void close() {
        if (loadingResult != null) loadingResult.completeExceptionally(new IllegalStateException("Recipes closed"));
        mainThread(); closed = true; ready = false; engine.close(); store.close(); recipes.clear(); versions.clear();
    }
}
