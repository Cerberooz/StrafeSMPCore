package cerberooz.cerberooz.strafeSMPCore.storage;

import cerberooz.cerberooz.strafeSMPCore.storage.AccountApiClient.AccountSnapshot;
import cerberooz.cerberooz.strafeSMPCore.storage.AccountApiClient.SkinAppearance;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.configuration.file.YamlConfiguration;
import java.io.File;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;

/** Short-lived, asynchronous cache of proxy-verified account state. */
public final class AccountService implements Listener, AutoCloseable {
    public static final long CACHE_TTL_MILLIS = TimeUnit.SECONDS.toMillis(30);
    private static final long UNTRUSTED_SESSION_CACHE_TTL_MILLIS = TimeUnit.SECONDS.toMillis(2);
    private static final int MAX_ACCOUNT_CACHE = 25_000;
    private static final int MAX_SKIN_CACHE = 25_000;
    private final JavaPlugin plugin;
    private final boolean enabled;
    private final AccountApiClient api;
    private final Map<UUID, CachedAccount> accounts = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<AccountSnapshot>> inFlightAccounts = new ConcurrentHashMap<>();
    private final Map<UUID, Long> failedAccountUntil = new ConcurrentHashMap<>();
    private final Map<UUID, CachedSkin> skins = new ConcurrentHashMap<>();
    private final Map<UUID, CompletableFuture<SkinAppearance>> inFlightSkins = new ConcurrentHashMap<>();
    private final AtomicLong accountCacheEpoch = new AtomicLong();
    private final AtomicLong tierStatusRevision = new AtomicLong();
    private final Map<UUID, CachedTierStatus> tierStatuses = new ConcurrentHashMap<>();
    private final String moderationKey;
    private final String bridgeSecret;
    private volatile boolean closed;
    private volatile long lastApiWarning;

    public AccountService(JavaPlugin plugin) {
        this.plugin = plugin;
        YamlConfiguration accountConfig = new YamlConfiguration();
        try { accountConfig.load(new File(plugin.getDataFolder(), "database.yml")); }
        catch (Exception invalid) { throw new IllegalStateException("Could not load account settings from database.yml", invalid); }
        this.enabled = accountConfig.getBoolean("account.enabled", false);
        String baseUrl = accountConfig.getString("account.api.base-url", "").trim();
        String apiKey = accountConfig.getString("account.api.api-key", "").trim();
        this.moderationKey = accountConfig.getString("account.api.moderation-key", "").trim();
        this.bridgeSecret = accountConfig.getString("account.bridge-secret", "").trim();
        if (!enabled) {
            this.api = null;
            return;
        }
        if (baseUrl.isBlank() || apiKey.isBlank()) {
            this.api = null;
            plugin.getLogger().warning("Account features are enabled without account.api.base-url and account.api.api-key in database.yml; new battle entries will fail closed until these are configured.");
            return;
        }
        AccountApiClient configured;
        try {
            configured = new AccountApiClient(baseUrl, apiKey,
                moderationKey,
                accountConfig.getInt("account.api.request-timeout-seconds", 5));
        } catch (RuntimeException invalid) {
            configured = null;
            plugin.getLogger().log(Level.SEVERE, "Account API URL is invalid; new battle entries will fail closed.", invalid);
        }
        this.api = configured;
        if (api != null) {
            Bukkit.getPluginManager().registerEvents(this, plugin);
            Bukkit.getOnlinePlayers().forEach(player -> refresh(player.getUniqueId()));
        }
    }

    public boolean enabled() { return enabled; }
    public long moderationRevision() { return accountCacheEpoch.get(); }
    public long tierStatusRevision() { return tierStatusRevision.get(); }

    /** Unknown and expired moderation state is hidden from competitive rankings. */
    public boolean rankingVisible(UUID playerId) {
        if (!enabled) return true;
        CachedTierStatus status = tierStatuses.get(playerId);
        return status != null && status.epoch == accountCacheEpoch.get()
            && status.expiresAt > System.currentTimeMillis() && !status.banned;
    }
    public boolean moderationReady() { return enabled && api != null && !moderationKey.isBlank(); }
    public String bridgeSecret() { return bridgeSecret; }
    public boolean authenticationUnavailable(UUID playerId) {
        if (!enabled) return false;
        if (api == null || closed) return true;
        Long retryAt = failedAccountUntil.get(playerId);
        return retryAt != null && retryAt > System.currentTimeMillis();
    }
    public boolean bridgeReady() { return enabled && api != null && bridgeSecret.getBytes(java.nio.charset.StandardCharsets.UTF_8).length >= 32; }

    public CompletableFuture<AccountApiClient.TierPlayerLookup> findTierPlayer(String exactName) {
        if (!moderationReady()) return CompletableFuture.failedFuture(new IllegalStateException("Tiers moderation API is not configured"));
        return api.findTierPlayer(exactName);
    }

    public CompletableFuture<AccountApiClient.TierModerationResult> setTierBanned(UUID playerId, String actor, boolean banned) {
        if (!moderationReady()) return CompletableFuture.failedFuture(new IllegalStateException("Tiers moderation API is not configured"));
        return api.setTierBanned(playerId, actor, banned);
    }

    /** Invalidate every locally known eligibility result and refresh all affected online/recent UUIDs. */
    public CompletableFuture<Set<UUID>> invalidateAndRefreshAccounts(Collection<UUID> additionalPlayerIds) {
        if (!enabled || api == null) return CompletableFuture.failedFuture(new IllegalStateException("Account integration is not configured"));
        Set<UUID> playerIds = ConcurrentHashMap.newKeySet();
        if (additionalPlayerIds != null) playerIds.addAll(additionalPlayerIds);
        playerIds.addAll(Bukkit.getOnlinePlayers().stream().map(org.bukkit.entity.Player::getUniqueId).toList());
        accountCacheEpoch.incrementAndGet();
        tierStatuses.clear();
        tierStatusRevision.incrementAndGet();
        accounts.clear();
        failedAccountUntil.clear();
        inFlightAccounts.forEach((id, future) -> future.completeExceptionally(new CancellationException("Account state invalidated after a tiers moderation change")));
        inFlightAccounts.clear();
        List<UUID> ids = List.copyOf(playerIds);
        return refreshInBatches(ids, 0).thenApply(ignored -> Set.copyOf(ids));
    }

    public CompletableFuture<Void> refreshAccounts(Collection<UUID> playerIds) {
        if (!enabled || api == null) return CompletableFuture.failedFuture(new IllegalStateException("Account integration is not configured"));
        return refreshInBatches(playerIds == null ? List.of() : playerIds.stream().distinct().toList(), 0);
    }

    public CompletableFuture<Set<UUID>> getTierBanned(Collection<UUID> playerIds) {
        if (!enabled || api == null) return CompletableFuture.failedFuture(new IllegalStateException("Account integration is not configured"));
        List<UUID> ids = playerIds == null ? List.of() : playerIds.stream().distinct().toList();
        long epoch = accountCacheEpoch.get();
        long observedAt = System.nanoTime();
        return fetchTierBannedBatches(ids, 0, ConcurrentHashMap.newKeySet()).thenApply(banned -> {
            if (closed || epoch != accountCacheEpoch.get()) throw new CancellationException("Tier status was invalidated during lookup");
            long expiry = System.currentTimeMillis() + CACHE_TTL_MILLIS;
            for (UUID id : ids) rememberTierStatus(id, banned.contains(id), expiry, epoch, observedAt);
            if (tierStatuses.size() > MAX_ACCOUNT_CACHE) {
                tierStatuses.entrySet().removeIf(entry -> entry.getValue().expiresAt <= System.currentTimeMillis());
                int excess = tierStatuses.size() - MAX_ACCOUNT_CACHE;
                if (excess > 0) for (UUID id : tierStatuses.keySet()) {
                    tierStatuses.remove(id);
                    if (--excess <= 0) break;
                }
            }
            tierStatusRevision.incrementAndGet();
            return banned;
        });
    }

    private CompletableFuture<Set<UUID>> fetchTierBannedBatches(List<UUID> ids, int offset, Set<UUID> banned) {
        if (closed) return CompletableFuture.failedFuture(new CancellationException("Account service is closed"));
        if (offset >= ids.size()) return CompletableFuture.completedFuture(Set.copyOf(banned));
        int end = Math.min(ids.size(), offset + 100);
        return api.getTierBanned(ids.subList(offset, end)).thenCompose(batch -> {
            banned.addAll(batch);
            return fetchTierBannedBatches(ids, end, banned);
        });
    }

    private CompletableFuture<Void> refreshInBatches(List<UUID> playerIds, int offset) {
        if (closed || offset >= playerIds.size()) return CompletableFuture.completedFuture(null);
        int end = Math.min(playerIds.size(), offset + 8);
        CompletableFuture<?>[] current = playerIds.subList(offset, end).stream().map(this::refresh)
            .toArray(CompletableFuture[]::new);
        return CompletableFuture.allOf(current).handle((ignored, error) -> null)
            .thenCompose(ignored -> refreshInBatches(playerIds, end));
    }

    /** Returns a fresh snapshot without starting a network operation. */
    public Optional<AccountSnapshot> cached(UUID playerId) {
        if (!enabled || api == null) return Optional.empty();
        CachedAccount value = accounts.get(playerId);
        if (value == null || value.cacheEpoch != accountCacheEpoch.get() || System.currentTimeMillis() >= value.cachedUntil) return Optional.empty();
        return Optional.of(value.snapshot);
    }

    public AccountDecision decision(UUID playerId) {
        if (!enabled) return AccountDecision.ALLOWED;
        CachedTierStatus tier = tierStatuses.get(playerId);
        if (tier != null && tier.epoch == accountCacheEpoch.get() && tier.expiresAt > System.currentTimeMillis() && tier.banned) return AccountDecision.BAN_REQUIRED;
        Optional<AccountSnapshot> cached = cached(playerId);
        return cached.map(snapshot -> decision(snapshot, Instant.now())).orElse(AccountDecision.UNKNOWN);
    }

    public static AccountDecision decision(AccountSnapshot snapshot, Instant now) {
        if (snapshot == null) return AccountDecision.UNKNOWN;
        if (snapshot.tiersBanned()) return AccountDecision.BAN_REQUIRED;
        if (snapshot.premium() == null) return AccountDecision.UNKNOWN;
        if (!snapshot.sessionAvailable() || snapshot.sessionExpiresAt() == null || !snapshot.sessionExpiresAt().isAfter(now)) {
            return AccountDecision.AUTH_REQUIRED;
        }
        if (!snapshot.premium() && !snapshot.linked()) return AccountDecision.LINK_REQUIRED;
        return AccountDecision.ALLOWED;
    }

    public CompletableFuture<AccountSnapshot> getOrRefresh(UUID playerId) {
        if (closed) return CompletableFuture.failedFuture(new CancellationException("Account service is closed"));
        Optional<AccountSnapshot> value = cached(playerId);
        if (value.isPresent()) return CompletableFuture.completedFuture(value.get());
        Long retryAt = failedAccountUntil.get(playerId);
        if (retryAt != null && System.currentTimeMillis() < retryAt) {
            return CompletableFuture.failedFuture(new IllegalStateException("Account API retry is briefly rate-limited"));
        }
        return refresh(playerId);
    }

    /** Explicitly refreshes stale state; concurrent refreshes for a UUID share one request. */
    public CompletableFuture<AccountSnapshot> refresh(UUID playerId) {
        if (closed) return CompletableFuture.failedFuture(new CancellationException("Account service is closed"));
        if (!enabled) return CompletableFuture.failedFuture(new IllegalStateException("Account integration is disabled"));
        if (api == null) return CompletableFuture.failedFuture(new IllegalStateException("Account API is not configured"));
        CompletableFuture<AccountSnapshot> promise = new CompletableFuture<>();
        CompletableFuture<AccountSnapshot> raced = inFlightAccounts.putIfAbsent(playerId, promise);
        if (raced != null) return raced;
        long requestEpoch = accountCacheEpoch.get();
        long observedAt = System.nanoTime();
        try {
            api.getAccount(playerId).whenComplete((snapshot, error) -> {
                if (error != null) {
                    inFlightAccounts.remove(playerId, promise);
                    if (!closed && requestEpoch == accountCacheEpoch.get()) {
                        long now = System.currentTimeMillis();
                        failedAccountUntil.put(playerId, now + TimeUnit.SECONDS.toMillis(5));
                        boundAccountCache(now);
                        warnApiFailure("account state", error);
                    }
                    promise.completeExceptionally(error);
                    return;
                }
                if (closed || requestEpoch != accountCacheEpoch.get()) {
                    inFlightAccounts.remove(playerId, promise);
                    promise.completeExceptionally(new CancellationException("Account state was invalidated while refreshing"));
                    return;
                }
                long now = System.currentTimeMillis();
                failedAccountUntil.remove(playerId);
                accounts.put(playerId, new CachedAccount(snapshot, now + accountCacheTtl(snapshot, now), requestEpoch));
                rememberTierStatus(playerId, snapshot.tiersBanned(), now + CACHE_TTL_MILLIS, requestEpoch, observedAt);
                tierStatusRevision.incrementAndGet();
                boundAccountCache(now);
                inFlightAccounts.remove(playerId, promise);
                promise.complete(snapshot);
            });
        } catch (RuntimeException error) {
            inFlightAccounts.remove(playerId, promise);
            promise.completeExceptionally(error);
        }
        return promise;
    }

    private static long accountCacheTtl(AccountSnapshot snapshot, long nowMillis) {
        Instant now = Instant.ofEpochMilli(nowMillis);
        Instant expiry = snapshot.sessionExpiresAt();
        if (snapshot.premium() == null || !snapshot.sessionAvailable() || expiry == null || !expiry.isAfter(now)) {
            return UNTRUSTED_SESSION_CACHE_TTL_MILLIS;
        }
        return Math.min(CACHE_TTL_MILLIS, Math.max(1L, expiry.toEpochMilli() - nowMillis));
    }

    private void rememberTierStatus(UUID id, boolean banned, long expiry, long epoch, long observedAt) {
        tierStatuses.compute(id, (ignored, previous) -> previous != null && previous.epoch == epoch
            && previous.observedAt > observedAt ? previous : new CachedTierStatus(banned, expiry, epoch, observedAt));
    }

    public CompletableFuture<SkinAppearance> getOrRefreshSkin(UUID playerId) {
        CachedSkin cached = skins.get(playerId);
        long now = System.currentTimeMillis();
        if (cached != null && now < cached.cachedUntil) return CompletableFuture.completedFuture(cached.skin);
        if (api == null) return CompletableFuture.failedFuture(new IllegalStateException("Account API is not configured"));
        if (closed) return CompletableFuture.failedFuture(new CancellationException("Account service is closed"));
        CompletableFuture<SkinAppearance> promise = new CompletableFuture<>();
        CompletableFuture<SkinAppearance> raced = inFlightSkins.putIfAbsent(playerId, promise);
        if (raced != null) return raced;
        try {
            api.getSkins(List.of(playerId)).whenComplete((values, error) -> {
                if (error != null) {
                    inFlightSkins.remove(playerId, promise);
                    if (!closed) warnApiFailure("account skin", error);
                    promise.completeExceptionally(error);
                    return;
                }
                if (closed) { promise.completeExceptionally(new CancellationException("Account service is closed")); return; }
                SkinAppearance skin = values.getOrDefault(playerId, SkinAppearance.NONE);
                skins.put(playerId, new CachedSkin(skin, System.currentTimeMillis() + CACHE_TTL_MILLIS));
                boundSkinCache();
                inFlightSkins.remove(playerId, promise);
                promise.complete(skin);
            });
        } catch (RuntimeException error) {
            inFlightSkins.remove(playerId, promise);
            promise.completeExceptionally(error);
        }
        return promise;
    }

    public void preloadSkin(UUID playerId) {
        getOrRefreshSkin(playerId).exceptionally(error -> null);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onJoin(PlayerJoinEvent event) {
        if (enabled) getOrRefresh(event.getPlayer().getUniqueId()).exceptionally(error -> null);
    }

    private void warnApiFailure(String kind, Throwable error) {
        long now = System.currentTimeMillis();
        if (now - lastApiWarning < TimeUnit.SECONDS.toMillis(30)) return;
        lastApiWarning = now;
        Throwable cause = error;
        while (cause.getCause() != null && cause.getCause() != cause) cause = cause.getCause();
        plugin.getLogger().log(Level.WARNING, "Could not refresh " + kind + " from the Accounts API; account-gated actions remain unavailable until a refresh succeeds.", cause);
    }

    private void boundAccountCache(long now) {
        if (failedAccountUntil.size() > MAX_ACCOUNT_CACHE) {
            failedAccountUntil.entrySet().removeIf(entry -> now >= entry.getValue());
            int excess = failedAccountUntil.size() - MAX_ACCOUNT_CACHE;
            for (UUID id : failedAccountUntil.keySet()) {
                failedAccountUntil.remove(id);
                if (--excess <= 0) break;
            }
        }
        if (accounts.size() > MAX_ACCOUNT_CACHE) {
            accounts.entrySet().removeIf(entry -> now >= entry.getValue().cachedUntil);
            int remove = accounts.size() - MAX_ACCOUNT_CACHE;
            if (remove > 0) {
                for (UUID id : accounts.keySet()) {
                    accounts.remove(id);
                    if (--remove <= 0) break;
                }
            }
        }
    }

    private void boundSkinCache() {
        if (skins.size() <= MAX_SKIN_CACHE) return;
        long now = System.currentTimeMillis();
        skins.entrySet().removeIf(entry -> now >= entry.getValue().cachedUntil);
        if (skins.size() > MAX_SKIN_CACHE) {
            int remove = skins.size() - MAX_SKIN_CACHE;
            if (remove > 0) {
                for (UUID id : skins.keySet()) {
                    skins.remove(id);
                    if (--remove <= 0) break;
                }
            }
        }
    }

    @Override public void close() {
        closed = true;
        if (api != null) api.close();
        inFlightAccounts.values().forEach(future -> future.completeExceptionally(new CancellationException("Account service is closed")));
        inFlightSkins.values().forEach(future -> future.completeExceptionally(new CancellationException("Account service is closed")));
        inFlightAccounts.clear(); inFlightSkins.clear();
        accounts.clear(); skins.clear(); failedAccountUntil.clear(); tierStatuses.clear();
    }

    public enum AccountDecision { ALLOWED, BAN_REQUIRED, LINK_REQUIRED, AUTH_REQUIRED, UNKNOWN }
    private record CachedAccount(AccountSnapshot snapshot, long cachedUntil, long cacheEpoch) { }
    private record CachedTierStatus(boolean banned, long expiresAt, long epoch, long observedAt) { }
    private record CachedSkin(SkinAppearance skin, long cachedUntil) { }
}
