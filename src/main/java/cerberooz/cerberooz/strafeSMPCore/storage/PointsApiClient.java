package cerberooz.cerberooz.strafeSMPCore.storage;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.Flow;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Authenticated asynchronous HTTP client for the central points API. */
public final class PointsApiClient implements AutoCloseable {
    private static final int SNAPSHOT_PAGE_SIZE = 500;
    private static final int MAX_RESPONSE_BYTES = 4 * 1024 * 1024;
    private static final int MAX_SNAPSHOT_ROWS = 50_000;

    private final URI baseUri;
    private final String apiKey;
    private final Duration requestTimeout;
    private final HttpClient client;
    private final ThreadPoolExecutor httpExecutor;
    private final ScheduledExecutorService timeoutExecutor;
    private final AsyncApiExecutor requests = new AsyncApiExecutor("StrafeSMPCore-Points-Requests");

    public PointsApiClient(String baseUrl, String apiKey, int timeoutSeconds) {
        this.baseUri = validateBaseUri(baseUrl);
        this.apiKey = apiKey;
        this.requestTimeout = Duration.ofSeconds(Math.max(2, Math.min(60, timeoutSeconds)));
        this.httpExecutor = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(8), runnable -> {
            Thread thread = new Thread(runnable, "StrafeSMPCore-Points-HTTP");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        this.timeoutExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "StrafeSMPCore-Points-Timeout");
            thread.setDaemon(true);
            return thread;
        });
        this.client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .followRedirects(HttpClient.Redirect.NEVER)
            .executor(httpExecutor)
            .build();
    }

    public CompletableFuture<JsonObject> post(String path, String idempotencyKey, String json) {
        return requests.submit(() -> postOnWorker(path, idempotencyKey, json));
    }

    private CompletableFuture<JsonObject> postOnWorker(String path, String idempotencyKey, String json) {
        HttpRequest.Builder request = HttpRequest.newBuilder(endpoint(path))
            .timeout(requestTimeout)
            .header("Authorization", "Bearer " + apiKey)
            .header("Accept", "application/json")
            .header("Content-Type", "application/json")
            .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8));
        if (idempotencyKey != null && !idempotencyKey.isBlank()) request.header("Idempotency-Key", idempotencyKey);
        return send(request.build());
    }

    public CompletableFuture<JsonObject> get(String path) {
        return requests.submit(() -> getOnWorker(path));
    }

    private CompletableFuture<JsonObject> getOnWorker(String path) {
        HttpRequest request = HttpRequest.newBuilder(endpoint(path))
            .timeout(requestTimeout)
            .header("Authorization", "Bearer " + apiKey)
            .header("Accept", "application/json")
            .GET()
            .build();
        return send(request);
    }

    public CompletableFuture<Snapshot> fetchSnapshot(String subjectType) {
        if (!subjectType.equals("team") && !subjectType.equals("player")) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("Unsupported points subject type"));
        }
        SnapshotAccumulator snapshot = new SnapshotAccumulator();
        Set<String> cursors = new HashSet<>();
        return fetchSnapshotPage(subjectType, null, cursors, snapshot)
            .thenApplyAsync(ignored -> new Snapshot(snapshot.currentSeason, List.copyOf(snapshot.rows)), requests);
    }

    private CompletableFuture<Void> fetchSnapshotPage(String subjectType, String cursor, Set<String> cursors, SnapshotAccumulator snapshot) {
        String path = "/v1/points/snapshot?subjectType=" + subjectType + "&limit=" + SNAPSHOT_PAGE_SIZE;
        if (cursor != null) path += "&after=" + cursor;
        return get(path).thenComposeAsync(response -> {
            String currentSeason = snapshotSeason(response);
            if (snapshot.seasonKnown && !java.util.Objects.equals(snapshot.currentSeason, currentSeason)) {
                throw new IllegalStateException("Points API snapshot crossed a season boundary; the local mirror was not updated");
            }
            snapshot.currentSeason = currentSeason;
            snapshot.seasonKnown = true;
            if (!response.has("items") || !response.get("items").isJsonArray()) {
                throw new IllegalStateException("Points API snapshot response is missing its items array");
            }
            JsonArray items = response.getAsJsonArray("items");
            for (JsonElement item : items) {
                if (!item.isJsonObject()) throw new IllegalStateException("Points API returned a malformed snapshot row");
                Balance balance = Balance.fromJson(item.getAsJsonObject());
                if (!subjectType.equals(balance.subjectType())) throw new IllegalStateException("Points API returned a row for the wrong subject type");
                if (!snapshot.subjectIds.add(balance.subjectId())) throw new IllegalStateException("Points API repeated a subject in its snapshot");
                snapshot.rows.add(balance);
                if (snapshot.rows.size() > MAX_SNAPSHOT_ROWS) throw new IllegalStateException("Points API snapshot exceeds the configured safety limit");
            }
            if (!response.has("nextCursor")) throw new IllegalStateException("Points API snapshot response is missing nextCursor");
            String next;
            if (response.get("nextCursor").isJsonNull()) next = null;
            else if (response.get("nextCursor").isJsonPrimitive() && response.getAsJsonPrimitive("nextCursor").isString()) next = response.get("nextCursor").getAsString();
            else throw new IllegalStateException("Points API snapshot nextCursor is malformed");
            if (next == null || next.isBlank()) return CompletableFuture.completedFuture(null);
            UUID.fromString(next);
            if (!cursors.add(next)) throw new IllegalStateException("Points API repeated a snapshot cursor");
            return fetchSnapshotPage(subjectType, next, cursors, snapshot);
        }, requests);
    }

    private CompletableFuture<JsonObject> send(HttpRequest request) {
        final CompletableFuture<HttpResponse<byte[]>> responseFuture;
        try {
            responseFuture = client.sendAsync(request, responseInfo -> new LimitedBodySubscriber(MAX_RESPONSE_BYTES));
        } catch (RuntimeException rejected) {
            return CompletableFuture.failedFuture(rejected);
        }

        CompletableFuture<JsonObject> result = new CompletableFuture<>();
        final ScheduledFuture<?> deadline;
        try {
            deadline = timeoutExecutor.schedule(() -> {
                if (result.completeExceptionally(new HttpTimeoutException("Points API response body exceeded the request deadline"))) {
                    responseFuture.cancel(true);
                }
            }, requestTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (RuntimeException closed) {
            responseFuture.cancel(true);
            return CompletableFuture.failedFuture(closed);
        }
        responseFuture.whenComplete((response, error) -> {
            deadline.cancel(false);
            if (error != null) {
                result.completeExceptionally(error);
                return;
            }
            try {
                int statusCode = response.statusCode();
                boolean success = statusCode >= 200 && statusCode < 300;
                JsonObject body = parseObject(new String(response.body(), StandardCharsets.UTF_8), success);
                if (success) result.complete(body);
                else {
                    ErrorDetails details = errorDetails(body);
                    result.completeExceptionally(new ApiException(statusCode, details.code, details.requestId,
                        details.playerId, details.lockedRegion, details.serverRegion));
                }
            } catch (RuntimeException parseError) {
                result.completeExceptionally(parseError);
            }
        });
        result.whenComplete((ignored, error) -> {
            if (result.isCancelled()) responseFuture.cancel(true);
        });
        return result;
    }

    private static String snapshotSeason(JsonObject response) {
        if (!response.has("currentSeason")) throw new IllegalStateException("Points API snapshot response is missing currentSeason");
        JsonElement season = response.get("currentSeason");
        if (season.isJsonNull()) return null;
        if (!season.isJsonPrimitive() || !season.getAsJsonPrimitive().isString()) {
            throw new IllegalStateException("Points API snapshot currentSeason is malformed");
        }
        String value = season.getAsString();
        if (value.isBlank() || value.length() > 128) throw new IllegalStateException("Points API snapshot currentSeason is malformed");
        return value;
    }

    private URI endpoint(String path) {
        if (!path.startsWith("/v1/") || path.contains("..")) throw new IllegalArgumentException("Invalid points API path");
        String root = baseUri.toString();
        while (root.endsWith("/")) root = root.substring(0, root.length() - 1);
        return URI.create(root + path);
    }

    private static URI validateBaseUri(String baseUrl) {
        URI uri;
        try { uri = URI.create(baseUrl.trim()); }
        catch (RuntimeException error) { throw new IllegalArgumentException("points-api.base-url is not a valid URL", error); }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        boolean loopback = host.equals("localhost") || host.equals("127.0.0.1") || host.equals("::1") || host.equals("[::1]");
        if ((!scheme.equals("https") && !(scheme.equals("http") && loopback)) || host.isBlank()
            || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
            throw new IllegalArgumentException("points-api.base-url must be HTTPS (HTTP is allowed only for localhost)");
        }
        return uri;
    }

    private static JsonObject parseObject(String body, boolean requireObject) {
        if (body == null || body.isBlank()) {
            if (requireObject) throw new IllegalStateException("Points API returned an empty success response");
            return new JsonObject();
        }
        try {
            JsonElement parsed = JsonParser.parseString(body);
            if (parsed.isJsonObject()) return parsed.getAsJsonObject();
            if (requireObject) throw new IllegalStateException("Points API returned a non-object success response");
            return new JsonObject();
        } catch (RuntimeException error) {
            if (requireObject) throw new IllegalStateException("Points API returned malformed JSON", error);
            return new JsonObject();
        }
    }

    private static ErrorDetails errorDetails(JsonObject body) {
        JsonObject error = body.has("error") && body.get("error").isJsonObject()
            ? body.getAsJsonObject("error") : new JsonObject();
        String code = error.has("code") && !error.get("code").isJsonNull() ? error.get("code").getAsString() : "http_error";
        String requestId = error.has("requestId") && !error.get("requestId").isJsonNull() ? error.get("requestId").getAsString() : null;
        return new ErrorDetails(code, requestId, optionalString(body, "playerId"),
            optionalString(body, "lockedRegion"), optionalString(body, "serverRegion"));
    }

    private static String optionalString(JsonObject body, String key) {
        return body.has(key) && body.get(key).isJsonPrimitive() && body.getAsJsonPrimitive(key).isString()
            ? body.get(key).getAsString() : null;
    }

    public record Balance(String subjectType, UUID subjectId, int points, int wins, int losses, String displayName, String prefix, Integer memberCount) {
        public static Balance fromJson(JsonObject row) {
            String subjectType = requiredString(row, "subjectType");
            if (!subjectType.equals("team") && !subjectType.equals("player")) throw new IllegalStateException("Points API returned an unknown subject type");
            int points = requiredInt(row, "points");
            int wins = row.has("wins") && !row.get("wins").isJsonNull() ? row.get("wins").getAsInt() : 0;
            int losses = row.has("losses") && !row.get("losses").isJsonNull() ? row.get("losses").getAsInt() : 0;
            Integer memberCount = row.has("memberCount") && !row.get("memberCount").isJsonNull() ? row.get("memberCount").getAsInt() : null;
            if (points < 0 || wins < 0 || losses < 0 || memberCount != null && (memberCount < 0 || memberCount > 1000)) {
                throw new IllegalStateException("Points API returned invalid balance metadata");
            }
            if (subjectType.equals("player") && memberCount != null) throw new IllegalStateException("Points API returned memberCount for a player row");
            return new Balance(subjectType, UUID.fromString(requiredString(row, "subjectId")), points, wins, losses,
                optionalString(row, "displayName"), optionalString(row, "prefix"), memberCount);
        }

        private static String requiredString(JsonObject object, String key) {
            if (!object.has(key) || object.get(key).isJsonNull()) throw new IllegalStateException("Points API response is missing " + key);
            return object.get(key).getAsString();
        }

        private static int requiredInt(JsonObject object, String key) {
            if (!object.has(key) || object.get(key).isJsonNull()) throw new IllegalStateException("Points API response is missing " + key);
            return object.get(key).getAsInt();
        }

        private static String optionalString(JsonObject object, String key) {
            return object.has(key) && !object.get(key).isJsonNull() ? object.get(key).getAsString() : null;
        }
    }

    public static final class ApiException extends RuntimeException {
        private final int statusCode;
        private final String errorCode;
        private final String requestId;
        private final String playerId;
        private final String lockedRegion;
        private final String serverRegion;

        private ApiException(int statusCode, String errorCode, String requestId, String playerId, String lockedRegion, String serverRegion) {
            super("Points API HTTP " + statusCode + " (" + errorCode + ")");
            this.statusCode = statusCode;
            this.errorCode = errorCode;
            this.requestId = requestId;
            this.playerId = playerId;
            this.lockedRegion = lockedRegion;
            this.serverRegion = serverRegion;
        }

        public int statusCode() { return statusCode; }
        public String errorCode() { return errorCode; }
        public String requestId() { return requestId; }
        public String playerId() { return playerId; }
        public String lockedRegion() { return lockedRegion; }
        public String serverRegion() { return serverRegion; }
        public boolean retryable() { return statusCode == 401 || statusCode == 403 || statusCode == 429 || statusCode >= 500; }
    }

    @Override
    public void close() {
        requests.close(() -> {
            client.shutdownNow();
            timeoutExecutor.shutdownNow();
            httpExecutor.shutdownNow();
        });
    }

    private static final class SnapshotAccumulator {
        private final List<Balance> rows = new ArrayList<>();
        private final Set<UUID> subjectIds = new HashSet<>();
        private boolean seasonKnown;
        private String currentSeason;
    }

    public record Snapshot(String currentSeason, List<Balance> items) { }

    private static final class LimitedBodySubscriber implements HttpResponse.BodySubscriber<byte[]> {
        private final int maxBytes;
        private final ByteArrayOutputStream output = new ByteArrayOutputStream();
        private final CompletableFuture<byte[]> body = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private int received;

        private LimitedBodySubscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public java.util.concurrent.CompletionStage<byte[]> getBody() {
            return body;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            if (this.subscription != null) {
                subscription.cancel();
                return;
            }
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> buffers) {
            if (body.isDone()) return;
            for (ByteBuffer buffer : buffers) {
                int length = buffer.remaining();
                if (length > maxBytes - received) {
                    subscription.cancel();
                    body.completeExceptionally(new IllegalStateException("Points API response exceeded the 4 MiB limit"));
                    return;
                }
                byte[] chunk = new byte[length];
                buffer.get(chunk);
                output.write(chunk, 0, chunk.length);
                received += length;
            }
        }

        @Override
        public void onError(Throwable error) {
            body.completeExceptionally(error);
        }

        @Override
        public void onComplete() {
            body.complete(output.toByteArray());
        }
    }

    private record ErrorDetails(String code, String requestId, String playerId, String lockedRegion, String serverRegion) {}
}
