package cerberooz.cerberooz.strafeSMPCore.recipes;

import java.nio.file.Files;
import java.sql.DriverManager;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** A rejected schema must stay rejected on retry, and release its failed connection. */
public final class RecipeSchemaVerification {
    public static void main(String[] args) throws Exception {
        var directory = Files.createTempDirectory("strafe-recipe-schema");
        var database = directory.resolve("recipes.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
             var statement = connection.createStatement()) {
            statement.execute("CREATE TABLE recipes (id TEXT PRIMARY KEY, payload TEXT NOT NULL, version INTEGER NOT NULL, updated_at INTEGER NOT NULL)");
            statement.execute("PRAGMA user_version=2");
        }
        RecipeStore store = new RecipeStore(database);
        try {
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    store.load().get(10, TimeUnit.SECONDS);
                    throw new AssertionError("Unsupported schema accepted on attempt " + attempt);
                } catch (ExecutionException rejected) {
                    if (!rejected.getCause().getMessage().contains("newer")) throw rejected;
                }
            }
            try (var connection = DriverManager.getConnection("jdbc:sqlite:" + database);
                 var statement = connection.createStatement()) {
                statement.execute("PRAGMA user_version=1");
            }
            if (!store.load().get(10, TimeUnit.SECONDS).isEmpty()) throw new AssertionError("Expected empty repaired database");
            System.out.println("Recipe schema verification passed: three rejected retries and successful repair");
        } finally {
            store.close();
            directory.toFile().deleteOnExit();
            try (var files = Files.list(directory)) {
                files.forEach(file -> file.toFile().deleteOnExit());
            }
        }
    }
}
