package cerberooz.cerberooz.strafeSMPCore.placeholder;

import cerberooz.cerberooz.strafeSMPCore.storage.AccountApiClient.SkinAppearance;
import cerberooz.cerberooz.strafeSMPCore.storage.AccountService;

import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/** Reads only the account-owned saved appearance for ranked NPC skin placeholders. */
public final class RankedSkinProvider {
    public static final String DEFAULT_SKIN_URL =
        "https://textures.minecraft.net/texture/6d3b06c38504ffc0229b9492147c69fcf59fd2ed7885f78502152f77b4d50de1";
    private static final long REFRESH_MILLIS = TimeUnit.SECONDS.toMillis(30);
    private static final int MAX_CACHE_ENTRIES = 25_000;
    private final AccountService accounts;
    private final Map<UUID, CachedSkin> cache = new ConcurrentHashMap<>();
    private final Set<UUID> pending = ConcurrentHashMap.newKeySet();

    public RankedSkinProvider(AccountService accounts) {
        this.accounts = accounts;
    }

    public boolean hasAccountApi() {
        return accounts != null && accounts.enabled();
    }

    /** Player names and live profiles are deliberately ignored; placeholders are account-skin only. */
    public String skinFor(UUID playerId, String ignoredPlayerName) {
        if (accounts == null) return DEFAULT_SKIN_URL;
        long now = System.currentTimeMillis();
        CachedSkin saved = cache.get(playerId);
        if ((saved == null || now >= saved.retryAfter) && pending.add(playerId)) {
            accounts.getOrRefreshSkin(playerId).whenComplete((appearance, error) -> {
                long checkedAt = System.currentTimeMillis();
                if (error != null) {
                    cache.compute(playerId, (id, old) -> new CachedSkin(old == null ? DEFAULT_SKIN_URL : old.url, checkedAt + REFRESH_MILLIS));
                    pending.remove(playerId);
                    boundCache();
                    return;
                }
                String url = textureUrl(appearance);
                cache.put(playerId, new CachedSkin(url == null ? DEFAULT_SKIN_URL : url, checkedAt + REFRESH_MILLIS));
                pending.remove(playerId);
                boundCache();
            });
        }
        return saved == null ? DEFAULT_SKIN_URL : saved.url;
    }

    private static String textureUrl(SkinAppearance skin) {
        if (skin == null || skin.textureUrl() == null) return null;
        String value = skin.textureUrl();
        return value.matches("https://textures\\.minecraft\\.net/texture/[0-9a-fA-F]{40,128}") ? value : null;
    }

    private void boundCache() {
        if (cache.size() <= MAX_CACHE_ENTRIES) return;
        int excess = cache.size() - MAX_CACHE_ENTRIES;
        for (UUID id : cache.keySet()) {
            if (pending.contains(id)) continue;
            cache.remove(id);
            if (--excess <= 0) break;
        }
    }

    private record CachedSkin(String url, long retryAfter) { }
}
