package cerberooz.cerberooz.strafeSMPCore.team;

import java.lang.reflect.Method;
import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.plugin.RegisteredServiceProvider;

/** Resolve the configured Vault provider per action so provider reloads are respected. */
public final class TeamEconomy {
    private final Class<?> type;
    private final Object provider;
    private TeamEconomy(Class<?> type, Object provider) { this.type = type; this.provider = provider; }
    @SuppressWarnings({"rawtypes", "unchecked"})
    public static TeamEconomy resolve(ConfigurationSection config) throws ReflectiveOperationException {
        if (!config.getString("teams.economy.provider", "vault").equalsIgnoreCase("vault"))
            throw new IllegalStateException("Unsupported team economy provider");
        var vault = Bukkit.getPluginManager().getPlugin("Vault");
        if (vault == null || !vault.isEnabled()) throw new IllegalStateException("Economy unavailable");
        Class type = Class.forName("net.milkbowl.vault.economy.Economy", true, vault.getClass().getClassLoader());
        String selected = config.getString("teams.economy.vault-provider", "");
        if (selected.isBlank()) {
            var registration = Bukkit.getServicesManager().getRegistration(type);
            if (registration != null && registration.getPlugin().isEnabled())
                return new TeamEconomy(type, registration.getProvider());
        } else {
            for (Object entry : Bukkit.getServicesManager().getRegistrations(type)) {
                var registration = (RegisteredServiceProvider<?>) entry;
                if (registration.getPlugin().isEnabled() && selected.equalsIgnoreCase(
                    (String) type.getMethod("getName").invoke(registration.getProvider())))
                    return new TeamEconomy(type, registration.getProvider());
            }
        }
        throw new IllegalStateException("Economy unavailable");
    }
    public String name() throws ReflectiveOperationException { return (String) type.getMethod("getName").invoke(provider); }
    public double balance(OfflinePlayer player) throws ReflectiveOperationException {
        return (double) type.getMethod("getBalance", OfflinePlayer.class).invoke(provider, player);
    }
    public boolean withdraw(OfflinePlayer player, double amount) throws ReflectiveOperationException {
        Object result = type.getMethod("withdrawPlayer", OfflinePlayer.class, double.class).invoke(provider, player, amount);
        Method success = result.getClass().getMethod("transactionSuccess");
        return (boolean) success.invoke(result);
    }
}
