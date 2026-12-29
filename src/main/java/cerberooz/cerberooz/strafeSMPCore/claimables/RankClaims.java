package cerberooz.cerberooz.strafeSMPCore.claimables;

import net.luckperms.api.LuckPermsProvider;
import net.luckperms.api.context.ContextSet;
import net.luckperms.api.model.PermissionHolder;
import net.luckperms.api.model.data.TemporaryNodeMergeStrategy;
import net.luckperms.api.model.user.User;
import net.luckperms.api.node.types.InheritanceNode;
import net.luckperms.api.node.types.PermissionNode;
import net.luckperms.api.node.Node;
import net.luckperms.api.node.metadata.types.InheritanceOriginMetadata;
import net.luckperms.api.model.data.DataType;
import net.luckperms.api.query.QueryOptions;
import net.luckperms.api.util.Tristate;

import org.bukkit.Bukkit;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicReference;

/** Isolated optional API access. LuckPerms handles its own asynchronous load/save operations. */
final class RankClaims {
    record Grant(boolean permanent, Instant previousExpiry, Instant expiry) {}

    private RankClaims() {}

    static CompletableFuture<Grant> grant(UUID player, String group, long seconds) {
        var plugin = Bukkit.getPluginManager().getPlugin("LuckPerms");
        if (plugin == null || !plugin.isEnabled())
            throw new IllegalArgumentException("Ranks unavailable.");
        return Access.grant(player, group, seconds, false);
    }

    static CompletableFuture<Grant> grantPermission(UUID player, String permission, long seconds) {
        var plugin = Bukkit.getPluginManager().getPlugin("LuckPerms");
        if (plugin == null || !plugin.isEnabled())
            throw new IllegalArgumentException("Permissions unavailable.");
        return Access.grant(player, permission, seconds, true);
    }

    private static final class Access {
        static CompletableFuture<Grant> grant(UUID player, String target, long seconds, boolean permission) {
            var api = LuckPermsProvider.get();
            if (!permission && api.getGroupManager().getGroup(target) == null)
                throw new IllegalArgumentException("Rank unavailable.");
            User loaded = api.getUserManager().getUser(player);
            if (loaded == null)
                throw new IllegalArgumentException("Rank data is loading. Try again.");
            QueryOptions options = loaded.getQueryOptions();
            AtomicReference<Grant> grant = new AtomicReference<>();
            return api.getUserManager()
                    .modifyUser(
                            player,
                            user -> {
                                if (alreadyPermanent(user, target, options, permission)) {
                                    grant.set(new Grant(true, null, null));
                                    return;
                                }
                                Node node = permission
                                        ? PermissionNode.builder(target).value(true).expiry(Duration.ofSeconds(seconds)).build()
                                        : InheritanceNode.builder(target).expiry(Duration.ofSeconds(seconds)).build();
                                Instant now = Instant.now();
                                Instant before = expiry(user, node, now);
                                var result =
                                        user.data()
                                                .add(
                                                        node,
                                                        TemporaryNodeMergeStrategy
                                                                .ADD_NEW_DURATION_TO_EXISTING);
                                if (!result.getResult().wasSuccessful()) {
                                    if (alreadyPermanent(user, target, options, permission)) grant.set(new Grant(true, null, null));
                                    else
                                        throw new IllegalStateException(
                                                "LuckPerms declined the trial mutation");
                                } else {
                                    grant.set(new Grant(false, before, expiry(user, node, now)));
                                }
                            })
                    .thenApply(ignored -> grant.get());
        }
    }

    private static Instant expiry(User user, Node trial, Instant now) {
        return user.data().toCollection().stream()
                .filter(node -> node.hasExpiry() && node.getValue() == trial.getValue()
                        && node.getKey().equals(trial.getKey())
                        && node.getContexts().equals(trial.getContexts()))
                .map(Node::getExpiry)
                .filter(expiry -> expiry != null && expiry.isAfter(now))
                .max(Instant::compareTo).orElse(null);
    }

    private static boolean alreadyPermanent(User user, String target, QueryOptions options, boolean permission) {
        return permission ? permanentPermission(user, target, options) : permanent(user, target, options.context());
    }

    /** Let LuckPerms resolve wildcard/negation precedence, then prove the winning grant is permanent. */
    static boolean permanentPermission(User user, String permission, QueryOptions options) {
        return Instant.MAX.equals(permissionExpiry(user, permission, options, Instant.now(), false));
    }

    static Instant permissionExpiry(User user, String permission, QueryOptions options, Instant now, boolean includeTemporary) {
        var result = user.getCachedData().getPermissionData(options).queryPermission(permission);
        Node node = result.node();
        if (result.result() != Tristate.TRUE || (node != null && !node.getValue())) return null;
        if (!includeTemporary && (node == null || node.hasExpiry())) return null;
        if (node == null) throw new IllegalStateException("Permission grant is unavailable");
        Instant expiry = node.hasExpiry() ? node.getExpiry() : Instant.MAX;
        if (expiry == null || !expiry.isAfter(now)) return null;
        var origin = node.getMetadata(InheritanceOriginMetadata.KEY).orElse(null);
        if (origin == null || origin.getDataType() != DataType.NORMAL) {
            if (includeTemporary) throw new IllegalStateException("Permission duration is unavailable");
            return null;
        }
        var holder = origin.getOrigin();
        if (holder.equals(user.getIdentifier())) return expiry;
        Instant inheritanceExpiry = groupExpiry(user, holder.getName(), options.context(), now, includeTemporary);
        return inheritanceExpiry != null && expiry.isBefore(inheritanceExpiry) ? expiry : inheritanceExpiry;
    }

    /**
     * Follow only permanent applicable inheritance paths, including permanently owned higher ranks.
     */
    static boolean permanent(User user, String target, ContextSet contexts) {
        return Instant.MAX.equals(groupExpiry(user, target, contexts, Instant.now(), false));
    }

    /** The longest applicable inheritance path, limited by the first grant to expire on each path. */
    static Instant groupExpiry(User user, String target, ContextSet contexts, Instant now, boolean includeTemporary) {
        var api = LuckPermsProvider.get();
        record Path(PermissionHolder holder, Instant expiry) {}
        ArrayDeque<Path> pending = new ArrayDeque<>();
        HashMap<String, Instant> visited = new HashMap<>();
        Instant latest = null;
        pending.add(new Path(user, Instant.MAX));
        while (!pending.isEmpty()) {
            Path path = pending.removeFirst();
            for (var node : path.holder().data().toCollection()) {
                if (!(node instanceof InheritanceNode parent)
                        || !parent.getValue()
                        || (!includeTemporary && parent.hasExpiry())
                        || !parent.getContexts().isSatisfiedBy(contexts)) continue;
                Instant expiry = parent.hasExpiry() ? parent.getExpiry() : Instant.MAX;
                if (expiry == null || !expiry.isAfter(now)) continue;
                if (path.expiry().isBefore(expiry)) expiry = path.expiry();
                if (parent.getGroupName().equalsIgnoreCase(target)) {
                    if (expiry.equals(Instant.MAX)) return expiry;
                    if (latest == null || expiry.isAfter(latest)) latest = expiry;
                    continue;
                }
                String name = parent.getGroupName();
                Instant previous = visited.get(name);
                if (previous != null && !expiry.isAfter(previous)) continue;
                visited.put(name, expiry);
                if (visited.size() > 256)
                    throw new IllegalStateException("Rank inheritance is too large");
                var group = api.getGroupManager().getGroup(name);
                if (group == null)
                    throw new IllegalStateException("Rank inheritance is unavailable");
                pending.add(new Path(group, expiry));
            }
        }
        return latest;
    }
}
