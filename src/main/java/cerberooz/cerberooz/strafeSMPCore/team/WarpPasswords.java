package cerberooz.cerberooz.strafeSMPCore.team;

import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/** Bounded CPU work; no passwords, Bukkit objects or database connections are retained. */
final class WarpPasswords implements AutoCloseable {
    private final ThreadPoolExecutor worker = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), task -> {
                Thread thread = new Thread(task, "Strafe-WarpPasswords");
                thread.setDaemon(true);
                return thread;
            });

    <T> CompletableFuture<T> submit(Supplier<T> operation) {
        try { return CompletableFuture.supplyAsync(operation, worker); }
        catch (RejectedExecutionException full) { return CompletableFuture.failedFuture(full); }
    }

    static String hash(String password) {
        if (password == null || password.isEmpty()) return "";
        if (password.length() > 64) throw new IllegalArgumentException("password-length");
        byte[] salt = new byte[16];
        new SecureRandom().nextBytes(salt);
        return "pbkdf2$120000$" + Base64.getEncoder().encodeToString(salt) + "$"
                + Base64.getEncoder().encodeToString(derive(password, salt));
    }

    static boolean matches(String encoded, String password) {
        if (encoded == null || encoded.isEmpty()) return true;
        if (password == null || password.isEmpty() || password.length() > 64) return false;
        try {
            String[] fields = encoded.split("\\$");
            if (fields.length != 4 || !fields[0].equals("pbkdf2") || !fields[1].equals("120000")) return false;
            byte[] salt = Base64.getDecoder().decode(fields[2]), expected = Base64.getDecoder().decode(fields[3]);
            return salt.length == 16 && expected.length == 32 && MessageDigest.isEqual(expected, derive(password, salt));
        } catch (IllegalArgumentException invalid) { return false; }
    }

    private static byte[] derive(String password, byte[] salt) {
        PBEKeySpec key = new PBEKeySpec(password.toCharArray(), salt, 120000, 256);
        try { return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(key).getEncoded(); }
        catch (GeneralSecurityException unavailable) { throw new IllegalStateException("Password hashing unavailable", unavailable); }
        finally { key.clearPassword(); }
    }

    @Override public void close() { worker.shutdown(); }
}
