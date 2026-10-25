package cerberooz.cerberooz.strafeSMPCore.bridge;

import cerberooz.cerberooz.strafeSMPCore.battle.BattleService;
import cerberooz.cerberooz.strafeSMPCore.storage.AccountApiClient.AccountSnapshot;
import cerberooz.cerberooz.strafeSMPCore.storage.AccountService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Base64;
import java.util.HexFormat;
import java.util.UUID;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

/** Signed plugin-message bridge for Velocity account actions. */
public final class AccountBridge implements PluginMessageListener, AutoCloseable {
    public static final String CHANNEL = "strafe:account";
    private static final int MAX_MESSAGE_BYTES = 32_767;
    private static final int MAX_PAYLOAD_BYTES = 24_000;
    private final JavaPlugin plugin;
    private final AccountService accounts;
    private final BattleService battles;
    private final byte[] secret;
    private final Map<UUID, Long> seenRequests = new ConcurrentHashMap<>();

    public AccountBridge(JavaPlugin plugin, AccountService accounts, BattleService battles) {
        this.plugin = plugin;
        this.accounts = accounts;
        this.battles = battles;
        String configuredSecret = accounts.bridgeSecret();
        this.secret = configuredSecret.getBytes(StandardCharsets.UTF_8);
        if (secret.length < 32) {
            plugin.getLogger().warning("Account bridge is disabled because database.yml account.bridge-secret must contain at least 32 UTF-8 bytes and match Velocity's secret.");
        }
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, CHANNEL);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, CHANNEL, this);
    }

    @Override public void onPluginMessageReceived(String channel, Player transport, byte[] message) {
        if (!Bukkit.isPrimaryThread()) {
            if (message == null || message.length > MAX_MESSAGE_BYTES) return;
            byte[] copy = message.clone();
            try { Bukkit.getScheduler().runTask(plugin, () -> onPluginMessageReceived(channel, transport, copy)); }
            catch (RuntimeException pluginStopping) { }
            return;
        }
        if (!CHANNEL.equals(channel) || transport == null || message == null || message.length == 0
            || message.length > MAX_MESSAGE_BYTES || secret.length < 32) return;
        final JsonObject request;
        try { request = verifyAndParse(message); }
        catch (RuntimeException rejected) { return; }
        String type = string(request, "type");
        String rawPlayerId = string(request, "playerId");
        String rawRequestId = string(request, "requestId");
        if (type == null || rawPlayerId == null || rawRequestId == null) return;
        final UUID playerId;
        final UUID requestId;
        try {
            playerId = UUID.fromString(rawPlayerId);
            requestId = UUID.fromString(rawRequestId);
        } catch (IllegalArgumentException malformed) { return; }
        // A valid signature alone is insufficient: the proxy must deliver the request over the
        // exact authenticated player's current backend connection.
        if (!transport.getUniqueId().equals(playerId)) return;
        long now = System.currentTimeMillis();
        Long sentAt = longValue(request, "timestamp");
        if (sentAt == null || sentAt < now - TimeUnit.SECONDS.toMillis(30) || sentAt > now + TimeUnit.SECONDS.toMillis(30)) return;
        if (seenRequests.size() >= 8_192) seenRequests.entrySet().removeIf(entry -> now - entry.getValue() > TimeUnit.SECONDS.toMillis(30));
        if (seenRequests.size() >= 8_192 || seenRequests.putIfAbsent(requestId, sentAt) != null) return;

        if (type.equals("activity-query")) {
            JsonElement lock = request.get("lock");
            if (lock != null && !lock.isJsonNull() && (!lock.isJsonPrimitive() || !lock.getAsJsonPrimitive().isBoolean())) return;
            boolean busy;
            if (lock != null && lock.isJsonPrimitive() && lock.getAsBoolean()) busy = !battles.tryLockAccountChange(playerId);
            else busy = battles.accountChangeBusy(playerId);
            send(transport, json("activity", requestId, playerId, "busy", busy));
        } else if (type.equals("activity-release")) {
            if (!accounts.enabled()) {
                battles.releaseAccountChange(playerId);
                send(transport, json("activity", requestId, playerId, "busy", false));
                return;
            }
            accounts.refresh(playerId).whenComplete((snapshot, error) -> runMain(() -> {
                boolean trusted = error == null && snapshot != null && snapshot.premium() != null
                    && snapshot.sessionAvailable() && snapshot.sessionExpiresAt() != null
                    && snapshot.sessionExpiresAt().isAfter(java.time.Instant.now());
                if (trusted) battles.releaseAccountChange(playerId);
                send(transport, json("activity", requestId, playerId, "busy", !trusted || battles.accountChangeBusy(playerId)));
            }));
        } else if (type.equals("skin-resolve")) {
            send(transport, error("skin-resolved", requestId, playerId, "skin-resolution-moved-to-proxy"));
        }
    }

    private JsonObject verifyAndParse(byte[] envelopeBytes) {
        JsonElement parsed = JsonParser.parseString(new String(envelopeBytes, StandardCharsets.UTF_8));
        if (!parsed.isJsonObject()) throw new IllegalArgumentException("Invalid account envelope");
        JsonObject envelope = parsed.getAsJsonObject();
        String payload = string(envelope, "payload");
        String mac = string(envelope, "mac");
        if (payload == null || mac == null || mac.length() != 64) throw new IllegalArgumentException("Malformed account envelope");
        byte[] payloadBytes = Base64.getDecoder().decode(payload);
        if (payloadBytes.length == 0 || payloadBytes.length > MAX_PAYLOAD_BYTES) throw new IllegalArgumentException("Account payload is too large");
        byte[] expected = hmac(payload.getBytes(StandardCharsets.UTF_8));
        byte[] supplied;
        try { supplied = HexFormat.of().parseHex(mac); }
        catch (IllegalArgumentException malformed) { throw new IllegalArgumentException("Malformed account signature", malformed); }
        if (!MessageDigest.isEqual(expected, supplied)) throw new IllegalArgumentException("Invalid account signature");
        JsonElement payloadJson = JsonParser.parseString(new String(payloadBytes, StandardCharsets.UTF_8));
        if (!payloadJson.isJsonObject()) throw new IllegalArgumentException("Invalid account payload");
        return payloadJson.getAsJsonObject();
    }

    private JsonObject json(String type, UUID requestId, UUID playerId, String booleanKey, Boolean booleanValue) {
        JsonObject body = new JsonObject();
        body.addProperty("type", type);
        body.addProperty("requestId", requestId.toString());
        body.addProperty("playerId", playerId.toString());
        if (booleanKey != null) body.addProperty(booleanKey, Boolean.TRUE.equals(booleanValue));
        return body;
    }

    private JsonObject error(String type, UUID requestId, UUID playerId, String error) {
        JsonObject body = json(type, requestId, playerId, null, null);
        body.addProperty("error", error);
        return body;
    }

    private void sendOnMain(Player player, JsonObject body) {
        runMain(() -> send(player, body));
    }

    private void runMain(Runnable action) {
        if (Bukkit.isPrimaryThread()) { action.run(); return; }
        try { Bukkit.getScheduler().runTask(plugin, action); }
        catch (RuntimeException pluginStopping) { }
    }

    private void send(Player player, JsonObject body) {
        if (!player.isOnline() || secret.length < 32) return;
        try {
            String payload = new com.google.gson.Gson().toJson(body);
            byte[] payloadBytes = payload.getBytes(StandardCharsets.UTF_8);
            if (payloadBytes.length == 0 || payloadBytes.length > MAX_PAYLOAD_BYTES) return;
            String encoded = Base64.getEncoder().encodeToString(payloadBytes);
            JsonObject envelope = new JsonObject();
            envelope.addProperty("payload", encoded);
            envelope.addProperty("mac", HexFormat.of().formatHex(hmac(encoded.getBytes(StandardCharsets.UTF_8))));
            byte[] message = new com.google.gson.Gson().toJson(envelope).getBytes(StandardCharsets.UTF_8);
            if (message.length <= MAX_MESSAGE_BYTES) player.sendPluginMessage(plugin, CHANNEL, message);
        } catch (RuntimeException failure) {
            plugin.getLogger().log(Level.FINE, "Could not send a signed account response to Velocity.", failure);
        }
    }

    private byte[] hmac(byte[] bytes) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return mac.doFinal(bytes);
        } catch (java.security.GeneralSecurityException impossible) {
            throw new IllegalStateException("HMAC-SHA256 is unavailable", impossible);
        }
    }

    private static String string(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull() || !object.get(key).isJsonPrimitive()
            || !object.getAsJsonPrimitive(key).isString()) return null;
        return object.get(key).getAsString();
    }

    private static Long longValue(JsonObject object, String key) {
        if (object == null || !object.has(key) || object.get(key).isJsonNull() || !object.get(key).isJsonPrimitive()
            || !object.getAsJsonPrimitive(key).isNumber()) return null;
        try { return object.get(key).getAsLong(); }
        catch (RuntimeException malformed) { return null; }
    }

    @Override public void close() {
        plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, CHANNEL, this);
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, CHANNEL);
    }
}
