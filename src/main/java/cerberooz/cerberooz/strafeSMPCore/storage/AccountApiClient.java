package cerberooz.cerberooz.strafeSMPCore.storage;

import com.google.gson.JsonElement;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Flow;

/** Read-only client for verified account state and account-owned skin appearances. */
public final class AccountApiClient implements AutoCloseable {
    private static final int MAX_RESPONSE_BYTES = 256 * 1024;
    private final URI baseUri;
    private final String apiKey;
    private final String moderationKey;
    private final Duration requestTimeout;
    private final ThreadPoolExecutor httpExecutor;
    private final ScheduledExecutorService timeoutExecutor;
    private final HttpClient client;
    private final AsyncApiExecutor requests = new AsyncApiExecutor("StrafeSMPCore-Accounts-Requests");

    public AccountApiClient(String baseUrl, String apiKey, String moderationKey, int timeoutSeconds) {
        this.baseUri = validateBaseUri(baseUrl);
        this.apiKey = apiKey;
        this.moderationKey = moderationKey == null ? "" : moderationKey;
        this.requestTimeout = Duration.ofSeconds(Math.max(2, Math.min(20, timeoutSeconds)));
        this.httpExecutor = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(16), runnable -> daemon(runnable, "StrafeSMPCore-Accounts-HTTP"),
            new ThreadPoolExecutor.AbortPolicy());
        this.timeoutExecutor = Executors.newSingleThreadScheduledExecutor(
            runnable -> daemon(runnable, "StrafeSMPCore-Accounts-Timeout"));
        this.client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(4))
            .followRedirects(HttpClient.Redirect.NEVER)
            .executor(httpExecutor)
            .build();
    }

    public CompletableFuture<AccountSnapshot> getAccount(UUID playerId) {
        return get("/v1/accounts/" + playerId.toString().toLowerCase(Locale.ROOT)).thenApply(body -> {
            String responseId = requiredString(body, "playerId");
            if (!UUID.fromString(responseId).equals(playerId)) {
                throw new IllegalStateException("Accounts API returned a different player UUID");
            }
            Boolean premium = nullableBoolean(body, "premium");
            boolean linked = requiredBoolean(body, "linked");
            boolean sessionAvailable = requiredBoolean(body, "sessionAvailable");
            boolean tiersBanned = requiredBoolean(body, "tiersBanned");
            Instant sessionExpiresAt = optionalInstant(body, "sessionExpiresAt");
            SkinAppearance skin = parseAccountSkin(body);
            return new AccountSnapshot(playerId, premium, linked, sessionAvailable, tiersBanned, sessionExpiresAt, skin);
        });
    }

    public CompletableFuture<TierPlayerLookup> findTierPlayer(String exactName) {
        if (moderationKey.isBlank()) return CompletableFuture.failedFuture(new IllegalStateException("account.api.moderation-key is not configured"));
        if (exactName == null || exactName.isBlank() || exactName.length() > 64) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Player name must contain 1 to 64 characters"));
        }
        String encoded = URLEncoder.encode(exactName, StandardCharsets.UTF_8);
        return request("GET", "/v1/tiers/players?name=" + encoded, moderationKey, null, 200, 404, 409)
            .thenApply(response -> parseTierLookup(response.statusCode(), response.body()));
    }

    public CompletableFuture<TierModerationResult> setTierBanned(UUID playerId, String actor, boolean banned) {
        if (moderationKey.isBlank()) return CompletableFuture.failedFuture(new IllegalStateException("account.api.moderation-key is not configured"));
        JsonObject body = new JsonObject();
        body.addProperty("playerId", playerId.toString().toLowerCase(Locale.ROOT));
        body.addProperty("actor", actor);
        String path = banned ? "/v1/tiers/ban" : "/v1/tiers/unban";
        return request("POST", path, moderationKey, body.toString(), 200).thenApply(response -> {
            JsonObject result = response.body();
            UUID responseId = UUID.fromString(requiredString(result, "playerId"));
            if (!responseId.equals(playerId)) throw new IllegalStateException("Tiers API returned a different player UUID");
            boolean resultBanned = requiredBoolean(result, "banned");
            if (resultBanned != banned) throw new IllegalStateException("Tiers API returned the wrong ban state");
            return new TierModerationResult(responseId, optionalString(result, "playerName"), resultBanned,
                requiredBoolean(result, "tiersBanned"), requiredBoolean(result, "changed"));
        });
    }

    public CompletableFuture<Set<UUID>> getTierBanned(List<UUID> playerIds) {
        if (playerIds == null || playerIds.isEmpty() || playerIds.size() > 100) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Tier ban status lookup must contain 1 to 100 UUIDs"));
        }
        List<UUID> ids = playerIds.stream().distinct().toList();
        String encoded = URLEncoder.encode(ids.stream().map(id -> id.toString().toLowerCase(Locale.ROOT))
            .reduce((left, right) -> left + "," + right).orElseThrow(), StandardCharsets.UTF_8);
        return get("/v1/tiers/status?ids=" + encoded).thenApply(body -> {
            if (!body.has("bans") || !body.get("bans").isJsonObject()) throw new IllegalStateException("Tiers API status response is missing its bans object");
            JsonObject bans = body.getAsJsonObject("bans");
            Set<UUID> banned = new java.util.HashSet<>();
            for (UUID id : ids) {
                String key = id.toString().toLowerCase(Locale.ROOT);
                if (!bans.has(key) || !bans.get(key).isJsonPrimitive() || !bans.getAsJsonPrimitive(key).isBoolean()) {
                    throw new IllegalStateException("Tiers API status response is missing a boolean for " + key);
                }
                if (bans.get(key).getAsBoolean()) banned.add(id);
            }
            return Set.copyOf(banned);
        });
    }

    private static TierPlayerLookup parseTierLookup(int status, JsonObject body) {
        List<TierPlayerRef> matches = new ArrayList<>();
        if (status == 404) return new TierPlayerLookup(List.of(), false);
        if (!body.has("matches") || !body.get("matches").isJsonArray()) {
            throw new IllegalStateException("Tiers API player lookup response is missing its matches list");
        }
        JsonArray rows = body.getAsJsonArray("matches");
        for (JsonElement element : rows) {
            if (!element.isJsonObject()) throw new IllegalStateException("Tiers API returned a malformed player match");
            JsonObject row = element.getAsJsonObject();
            matches.add(new TierPlayerRef(UUID.fromString(requiredString(row, "playerId")), requiredString(row, "playerName")));
        }
        if (status == 409 && matches.isEmpty()) throw new IllegalStateException("Tiers API ambiguity response did not contain safe player matches");
        return new TierPlayerLookup(List.copyOf(matches), status == 409);
    }

    /** The appearance endpoint is intentionally independent of live player profiles and SkinsRestorer selection. */
    public CompletableFuture<Map<UUID, SkinAppearance>> getSkins(List<UUID> playerIds) {
        if (playerIds == null || playerIds.isEmpty() || playerIds.size() > 100) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Account skin lookup must contain 1 to 100 UUIDs"));
        }
        String ids = playerIds.stream().distinct().map(id -> id.toString().toLowerCase(Locale.ROOT))
            .reduce((left, right) -> left + "," + right).orElseThrow();
        String encoded = URLEncoder.encode(ids, StandardCharsets.UTF_8);
        return get("/v1/accounts/skins?ids=" + encoded).thenApply(body -> {
            if (!body.has("skins") || !body.get("skins").isJsonObject()) {
                throw new IllegalStateException("Accounts API skin response is missing its skins object");
            }
            Map<UUID, SkinAppearance> result = new LinkedHashMap<>();
            JsonObject skins = body.getAsJsonObject("skins");
            for (Map.Entry<String, JsonElement> entry : skins.entrySet()) {
                UUID id = UUID.fromString(entry.getKey());
                if (!entry.getValue().isJsonObject()) throw new IllegalStateException("Accounts API returned a malformed skin appearance");
                JsonObject row = entry.getValue().getAsJsonObject();
                result.put(id, new SkinAppearance(optionalString(row, "textureUrl"), optionalString(row, "portraitUrl"), optionalString(row, "model")));
            }
            return Map.copyOf(result);
        });
    }

    private CompletableFuture<JsonObject> get(String path) {
        return request("GET", path, apiKey, null, 200).thenApply(ApiResponse::body);
    }

    private CompletableFuture<ApiResponse> request(String method, String path, String key, String jsonBody, int... acceptedStatuses) {
        return requests.submit(() -> requestOnWorker(method, path, key, jsonBody, acceptedStatuses));
    }

    private CompletableFuture<ApiResponse> requestOnWorker(String method, String path, String key, String jsonBody, int... acceptedStatuses) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint(path))
            .timeout(requestTimeout)
            .header("Authorization", "Bearer " + key)
            .header("Accept", "application/json");
        if (jsonBody == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
        else builder.header("Content-Type", "application/json; charset=utf-8")
            .method(method, HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
        HttpRequest request = builder.build();
        final CompletableFuture<HttpResponse<byte[]>> responseFuture;
        try {
            responseFuture = client.sendAsync(request, responseInfo -> new LimitedBodySubscriber(MAX_RESPONSE_BYTES));
        } catch (RuntimeException rejected) {
            return CompletableFuture.failedFuture(rejected);
        }
        CompletableFuture<ApiResponse> result = new CompletableFuture<>();
        final ScheduledFuture<?> deadline;
        try {
            deadline = timeoutExecutor.schedule(() -> {
                if (result.completeExceptionally(new java.net.http.HttpTimeoutException("Accounts API response exceeded its deadline"))) {
                    responseFuture.cancel(true);
                }
            }, requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RuntimeException closed) {
            responseFuture.cancel(true);
            return CompletableFuture.failedFuture(closed);
        }
        responseFuture.whenComplete((response, error) -> {
            deadline.cancel(false);
            if (error != null) { result.completeExceptionally(error); return; }
            try {
                JsonElement parsed = JsonParser.parseString(new String(response.body(), StandardCharsets.UTF_8));
                if (!parsed.isJsonObject()) throw new IllegalStateException("Accounts API returned a non-object response");
                JsonObject body = parsed.getAsJsonObject();
                boolean accepted = false;
                for (int status : acceptedStatuses) if (response.statusCode() == status) accepted = true;
                if (!accepted) {
                    String code = null;
                    if (body.has("error") && body.get("error").isJsonPrimitive()
                        && body.getAsJsonPrimitive("error").isString()) {
                        code = body.get("error").getAsString();
                    } else if (body.has("error") && body.get("error").isJsonObject()) {
                        code = optionalString(body.getAsJsonObject("error"), "code");
                    }
                    throw new ApiException(response.statusCode(), code == null ? "API request failed" : code);
                }
                result.complete(new ApiResponse(response.statusCode(), body));
            } catch (RuntimeException parseError) {
                result.completeExceptionally(parseError);
            }
        });
        result.whenComplete((ignored, error) -> {
            if (result.isCancelled()) responseFuture.cancel(true);
        });
        return result;
    }

    private URI endpoint(String path) {
        if (!path.startsWith("/v1/") || path.contains("..")) throw new IllegalArgumentException("Invalid accounts API path");
        String root = baseUri.toString();
        while (root.endsWith("/")) root = root.substring(0, root.length() - 1);
        return URI.create(root + path);
    }

    private static URI validateBaseUri(String baseUrl) {
        URI uri;
        try { uri = URI.create(baseUrl.trim()); }
        catch (RuntimeException error) { throw new IllegalArgumentException("account.api.base-url is not a valid URL", error); }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        boolean loopback = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1") || host.equals("[::1]");
        if ((!scheme.equals("https") && !(scheme.equals("http") && loopback)) || host.isBlank()
            || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("account.api.base-url must use HTTPS (HTTP is allowed only for localhost)");
        }
        return uri;
    }

    private static SkinAppearance parseAccountSkin(JsonObject body) {
        if (!body.has("skin") || body.get("skin").isJsonNull()) return SkinAppearance.NONE;
        if (!body.get("skin").isJsonObject()) throw new IllegalStateException("Accounts API returned malformed skin data");
        JsonObject skin = body.getAsJsonObject("skin");
        return new SkinAppearance(optionalString(skin, "textureUrl"), optionalString(skin, "portraitUrl"), optionalString(skin, "model"));
    }

    private static String requiredString(JsonObject object, String key) {
        if (!object.has(key) || object.get(key).isJsonNull() || !object.get(key).isJsonPrimitive()
            || !object.getAsJsonPrimitive(key).isString()) throw new IllegalStateException("Accounts API response is missing " + key);
        return object.get(key).getAsString();
    }

    private static String optionalString(JsonObject object, String key) {
        if (!object.has(key) || object.get(key).isJsonNull()) return null;
        if (!object.get(key).isJsonPrimitive() || !object.getAsJsonPrimitive(key).isString()) throw new IllegalStateException("Accounts API returned malformed " + key);
        return object.get(key).getAsString();
    }

    private static Boolean nullableBoolean(JsonObject object, String key) {
        if (!object.has(key) || object.get(key).isJsonNull()) return null;
        if (!object.get(key).isJsonPrimitive() || !object.getAsJsonPrimitive(key).isBoolean()) throw new IllegalStateException("Accounts API returned malformed " + key);
        return object.get(key).getAsBoolean();
    }

    private static boolean requiredBoolean(JsonObject object, String key) {
        Boolean value = nullableBoolean(object, key);
        if (value == null) throw new IllegalStateException("Accounts API response is missing " + key);
        return value;
    }

    private static Instant optionalInstant(JsonObject object, String key) {
        String value = optionalString(object, key);
        if (value == null || value.isBlank()) return null;
        try { return Instant.parse(value); }
        catch (RuntimeException error) { throw new IllegalStateException("Accounts API returned malformed " + key, error); }
    }

    private static Thread daemon(Runnable runnable, String name) {
        Thread thread = new Thread(runnable, name);
        thread.setDaemon(true);
        return thread;
    }

    @Override public void close() {
        requests.close(() -> {
            client.shutdownNow();
            httpExecutor.shutdownNow();
            timeoutExecutor.shutdownNow();
        });
    }

    public record AccountSnapshot(UUID playerId, Boolean premium, boolean linked, boolean sessionAvailable,
                                  boolean tiersBanned,
                                  Instant sessionExpiresAt, SkinAppearance skin) { }
    public record TierPlayerRef(UUID playerId, String playerName) { }
    public record TierPlayerLookup(List<TierPlayerRef> matches, boolean ambiguous) { }
    public record TierModerationResult(UUID playerId, String playerName, boolean banned, boolean tiersBanned, boolean changed) { }
    public record SkinAppearance(String textureUrl, String portraitUrl, String model) {
        public static final SkinAppearance NONE = new SkinAppearance(null, null, null);
    }

    private record ApiResponse(int statusCode, JsonObject body) { }

    public static final class ApiException extends IllegalStateException {
        private final int statusCode;
        private final String apiCode;
        private ApiException(int statusCode, String apiCode) {
            super("API HTTP " + statusCode + " (" + apiCode + ")");
            this.statusCode = statusCode;
            this.apiCode = apiCode;
        }
        public int statusCode() { return statusCode; }
        public String apiCode() { return apiCode; }
    }

    private static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private int received;

        private LimitedBodySubscriber(int maxBytes) { this.maxBytes = maxBytes; }
        @Override public java.util.concurrent.CompletionStage<byte[]> getBody() { return body; }
        @Override public void onSubscribe(Flow.Subscription subscription) {
            if (this.subscription != null) { subscription.cancel(); return; }
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }
        @Override public void onNext(List<ByteBuffer> buffers) {
            if (body.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                int length = buffer.remaining();
                if (length > maxBytes - received) {
                    subscription.cancel();
                    body.completeExceptionally(new IllegalStateException("Accounts API response exceeded the 256 KiB limit"));
                    return;
                }
                byte[] chunk = new byte[length];
                buffer.get(chunk);
                output.write(chunk, 0, chunk.length);
                received += length;
            }
        }
        @Override public void onError(Throwable error) { body.completeExceptionally(error); }
        @Override public void onComplete() { body.complete(output.toByteArray()); }
    }
}
