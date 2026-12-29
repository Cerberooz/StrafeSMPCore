package cerberooz.cerberooz.strafeSMPCore.team;

import org.bukkit.plugin.Plugin;
import java.awt.Color;
import java.lang.reflect.Method;
import java.util.*;

/** Cached reflection keeps Apollo optional and avoids bundling its API or Adventure libraries. */
final class ApolloTeamTransport implements LunarTeamView.Transport {
    private final Plugin dependency;
    private final Object players, module;
    private final Method getPlayer, update, reset, memberBuilder, memberId, memberName, memberColor,
        memberLocation, memberBuild, locationBuilder, locationWorld, locationX, locationY, locationZ, locationBuild, text;

    ApolloTeamTransport(Plugin dependency) throws Exception {
        this.dependency = dependency;
        ClassLoader loader = dependency.getClass().getClassLoader();
        Class<?> apollo = Class.forName("com.lunarclient.apollo.Apollo", true, loader);
        Class<?> playerManager = Class.forName("com.lunarclient.apollo.player.ApolloPlayerManager", true, loader);
        Class<?> moduleManager = Class.forName("com.lunarclient.apollo.module.ApolloModuleManager", true, loader);
        Class<?> team = Class.forName("com.lunarclient.apollo.module.team.TeamModule", true, loader);
        Class<?> recipients = Class.forName("com.lunarclient.apollo.recipients.Recipients", true, loader);
        Class<?> member = Class.forName("com.lunarclient.apollo.module.team.TeamMember", true, loader);
        Class<?> location = Class.forName("com.lunarclient.apollo.common.location.ApolloLocation", true, loader);
        players = apollo.getMethod("getPlayerManager").invoke(null);
        Object modules = apollo.getMethod("getModuleManager").invoke(null);
        module = moduleManager.getMethod("getModule", Class.class).invoke(modules, team);
        if (module == null) throw new IllegalStateException("Apollo Team module unavailable");
        getPlayer = playerManager.getMethod("getPlayer", UUID.class);
        update = team.getMethod("updateTeamMembers", recipients, List.class);
        reset = team.getMethod("resetTeamMembers", recipients);
        memberBuilder = member.getMethod("builder");
        Class<?> mb = memberBuilder.getReturnType();
        memberId = mb.getMethod("playerUuid", UUID.class);
        memberColor = mb.getMethod("markerColor", Color.class);
        memberLocation = mb.getMethod("location", location);
        memberBuild = mb.getMethod("build");
        // Resolve the API's own Component type (Apollo can relocate Adventure).
        memberName = Arrays.stream(mb.getMethods()).filter(m -> m.getName().equals("displayName") && m.getParameterCount() == 1).findFirst().orElseThrow();
        text = memberName.getParameterTypes()[0].getMethod("text", String.class);
        locationBuilder = location.getMethod("builder");
        Class<?> lb = locationBuilder.getReturnType();
        locationWorld = lb.getMethod("world", String.class);
        locationX = lb.getMethod("x", double.class); locationY = lb.getMethod("y", double.class); locationZ = lb.getMethod("z", double.class);
        locationBuild = lb.getMethod("build");
    }
    @Override public Object player(UUID id) throws Exception {
        if (!dependency.isEnabled()) return null;
        return ((Optional<?>) getPlayer.invoke(players, id)).orElse(null);
    }
    Object member(LunarTeamView.Member value) throws Exception {
        Object location = locationBuilder.invoke(null);
        locationWorld.invoke(location, value.world());
        locationX.invoke(location, value.x()); locationY.invoke(location, value.y()); locationZ.invoke(location, value.z());
        Object builder = memberBuilder.invoke(null);
        memberId.invoke(builder, value.id());
        memberName.invoke(builder, text.invoke(null, value.name()));
        memberColor.invoke(builder, new Color(0x13E2DA));
        memberLocation.invoke(builder, locationBuild.invoke(location));
        return memberBuild.invoke(builder);
    }
    @Override public void update(Object viewer, List<LunarTeamView.Member> members) throws Exception {
        List<Object> converted = new ArrayList<>(members.size());
        for (var value : members) converted.add(member(value));
        update.invoke(module, viewer, converted);
    }
    @Override public void reset(Object viewer) throws Exception { reset.invoke(module, viewer); }
}
