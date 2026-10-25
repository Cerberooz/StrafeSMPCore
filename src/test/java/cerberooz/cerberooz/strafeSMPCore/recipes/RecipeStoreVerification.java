package cerberooz.cerberooz.strafeSMPCore.recipes;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** Standalone SQLite regression harness; no Bukkit server or test framework required. */
public final class RecipeStoreVerification {
    private static int checks;
    public static void main(String[] args) throws Exception {
        Path directory = Files.createTempDirectory("strafe-recipes-verification");
        Path database = directory.resolve("recipes.db");
        try {
            RecipeStore store = new RecipeStore(database);
            check(await(store.load()).isEmpty(),"new store starts empty");
            long first = await(store.save("test","{\"example\":1}",0));
            check(first > 0,"created recipe gets revision");
            conflict(store.save("test","wrong",0));
            long second = await(store.save("test","{\"example\":2}",first));
            check(second > first,"update increases revision");
            conflict(store.save("test","wrong",first));
            conflict(store.delete("test",first));
            await(store.setVanillaDisabled("minecraft:diamond_sword",true));
            await(store.setVanillaDisabled("minecraft:diamond_sword",true));
            check(await(store.disabledVanilla()).size() == 1,"vanilla disable is idempotent");
            long started = System.nanoTime(); store.close();
            check(TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-started) < 1000,"close returns without worker wait");
            conflict(store.load());

            RecipeStore reopened = new RecipeStore(database);
            var rows = await(reopened.load());
            check(rows.size()==1 && rows.getFirst().version()==second && rows.getFirst().payload().contains("2"),"payload and revision survive reopen");
            check(await(reopened.disabledVanilla()).contains("minecraft:diamond_sword"),"vanilla state survives reopen");
            await(reopened.delete("test",second));
            long recreated = await(reopened.save("test","recreated",0));
            check(recreated > second,"recreated recipe cannot reuse a stale revision");
            conflict(reopened.save("test","wrong",second));
            await(reopened.setVanillaDisabled("minecraft:diamond_sword",false));
            check(await(reopened.disabledVanilla()).isEmpty(),"vanilla restore persists");
            await(reopened.delete("test",recreated));
            check(await(reopened.load()).isEmpty(),"delete removes recipe");
            conflict(reopened.save("large","x".repeat(RecipeStore.MAX_PAYLOAD+1),0));
            conflict(reopened.setVanillaDisabled("other:bad",true));
            reopened.close();
            System.out.println("RecipeStore verification passed: " + checks + " checks");
        } finally {
            // SQLite worker close is intentionally asynchronous; Windows may still hold the file briefly.
            directory.toFile().deleteOnExit();
            for (Path file : Files.list(directory).toList()) file.toFile().deleteOnExit();
        }
    }
    private static <T> T await(CompletableFuture<T> future) throws Exception { return future.get(10,TimeUnit.SECONDS); }
    private static void conflict(CompletableFuture<?> future) throws Exception {
        try { await(future); throw new AssertionError("Expected rejected mutation"); }
        catch (ExecutionException expected) { checks++; }
    }
    private static void check(boolean condition,String message) { if (!condition) throw new AssertionError(message); checks++; }
}
