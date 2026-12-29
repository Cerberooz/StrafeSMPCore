package cerberooz.cerberooz.strafeSMPCore.claimables;

import org.bukkit.Bukkit;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;

/** Vault is optional. The Bukkit economy service is selected afresh for each claim. */
final class EconomyClaims {
    private EconomyClaims() {}

    @SuppressWarnings({"rawtypes", "unchecked"})
    static boolean deposit(Player player, long cents, ClaimSettings settings) throws Exception {
        if (!settings.economyProvider().equalsIgnoreCase("vault"))
            throw new IllegalArgumentException("Unsupported economy provider.");
        var vault = Bukkit.getPluginManager().getPlugin("Vault");
        if (vault == null || !vault.isEnabled())
            throw new IllegalArgumentException("Economy unavailable.");
        Class type =
                Class.forName(
                        "net.milkbowl.vault.economy.Economy",
                        true,
                        vault.getClass().getClassLoader());
        Object economy = null;
        if (settings.vaultProvider().isBlank()) {
            var registration = Bukkit.getServicesManager().getRegistration(type);
            if (registration != null && registration.getPlugin().isEnabled())
                economy = registration.getProvider();
        } else {
            for (Object value : Bukkit.getServicesManager().getRegistrations(type)) {
                var registration = (org.bukkit.plugin.RegisteredServiceProvider<?>) value;
                if (registration.getPlugin().isEnabled()
                        && settings.vaultProvider()
                                .equalsIgnoreCase(
                                        (String)
                                                type.getMethod("getName")
                                                        .invoke(registration.getProvider()))) {
                    economy = registration.getProvider();
                    break;
                }
            }
        }
        if (economy == null) throw new IllegalArgumentException("Economy unavailable.");
        int digits = (int) type.getMethod("fractionalDigits").invoke(economy);
        if (digits == 0 && cents % 100 != 0 || digits == 1 && cents % 10 != 0)
            throw new IllegalArgumentException("This economy does not support that amount.");
        Object response =
                type.getMethod("depositPlayer", OfflinePlayer.class, double.class)
                        .invoke(economy, player, cents / 100.0);
        return (boolean) response.getClass().getMethod("transactionSuccess").invoke(response);
    }
}
