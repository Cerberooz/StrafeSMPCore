package cerberooz.cerberooz.strafeSMPCore.axir;

import org.bukkit.configuration.file.YamlConfiguration;
import java.nio.file.Path;
import java.util.Set;
import java.util.stream.Collectors;

record AxirConfig(boolean enabled, String guild, Set<String> roles, Set<String> users,
                  int sessions, int sessionSeconds, int maxPending, int perPlayer,
                  int maxBytes, int imageCacheBytes, int renderQueue, int retentionDays) {
    static AxirConfig read(Path file, boolean enabled) throws Exception {
        YamlConfiguration y = new YamlConfiguration(); y.load(file.toFile());
        String guild = y.getString("guild-id", "").trim();
        if (!guild.isEmpty() && !snowflake(guild)) throw new IllegalArgumentException("Invalid AXIR guild-id");
        Set<String> roles = ids(y, "allowed-role-ids"), users = ids(y, "allowed-user-ids");
        return new AxirConfig(enabled && !guild.isEmpty() && (!roles.isEmpty() || !users.isEmpty()), guild, roles, users,
            bound(y,"limits.sessions",20,1,100), bound(y,"session-timeout-seconds",600,60,840),
            bound(y,"limits.pending-refunds",128,1,1000),bound(y,"limits.pending-per-player",5,1,20),
            bound(y,"limits.snapshot-kib",2048,64,2048)*1024,bound(y,"limits.image-cache-mib",32,1,64)*1024*1024,
            bound(y,"limits.render-queue",16,1,64),bound(y,"audit-retention-days",90,1,3650));
    }
    boolean allowed(String guildId, String user, Iterable<String> memberRoles) {
        if (!enabled || !guild.equals(guildId)) return false;
        if (users.contains(user)) return true;
        for (String role : memberRoles) if (roles.contains(role)) return true;
        return false;
    }
    private static Set<String> ids(YamlConfiguration y,String key) {
        Set<String> values = y.getStringList(key).stream().map(String::trim).collect(Collectors.toUnmodifiableSet());
        if (values.stream().anyMatch(s -> !snowflake(s))) throw new IllegalArgumentException("Invalid AXIR " + key);
        return values;
    }
    private static int bound(YamlConfiguration y,String key,int def,int min,int max) { return Math.clamp(y.getInt(key,def),min,max); }
    static boolean snowflake(String value) { return value != null && value.matches("[0-9]{16,20}"); }
}
