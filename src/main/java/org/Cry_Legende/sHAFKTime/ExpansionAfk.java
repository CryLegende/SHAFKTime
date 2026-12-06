package org.Cry_Legende.sHAFKTime;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import org.bukkit.OfflinePlayer;
import org.jetbrains.annotations.NotNull;

/**
 * Placeholders du temps AFK en réserve (session en cours comprise) et de sa revente :
 * {@code %shafktime_reserve%} (« 2 h 13 min »), {@code %shafktime_reserve_secondes%}, {@code %shafktime_revente%}
 * (ce que toute la réserve rapporte, 0 si elle est sous le minimum ou si la revente est coupée) et
 * {@code %shafktime_taux%} (le taux de revente en pourcents). Classe chargée seulement si PlaceholderAPI est là ;
 * chaque réponse est une lecture en mémoire, sans attente.
 */
final class ExpansionAfk extends PlaceholderExpansion {

    private final SHAFKTime plugin;

    private ExpansionAfk(SHAFKTime plugin) {
        this.plugin = plugin;
    }

    /** Enregistre les placeholders et rend de quoi les retirer. */
    static Runnable register(SHAFKTime plugin) {
        ExpansionAfk expansion = new ExpansionAfk(plugin);
        expansion.register();
        return () -> {
            if (expansion.isRegistered()) {
                expansion.unregister();
            }
        };
    }

    @Override
    public @NotNull String getIdentifier() {
        return "shafktime";
    }

    @Override
    public @NotNull String getAuthor() {
        return "Cry_Legende";
    }

    @Override
    public @NotNull String getVersion() {
        return plugin.getPluginMeta().getVersion();
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public String onRequest(OfflinePlayer joueur, @NotNull String params) {
        String nom = params.toLowerCase(java.util.Locale.ROOT);
        if (nom.equals("taux")) {
            return plugin.reglagesRevente().tauxEnPourcents();
        }
        if (joueur == null) {
            return "";
        }
        long reserve = plugin.liveBalance(joueur.getUniqueId());
        return switch (nom) {
            case "reserve" -> plugin.duree(reserve);
            case "reserve_secondes" -> String.valueOf(reserve);
            case "revente" -> SHAFKTime.montantEntier(plugin.revente().gainDeLaReserve(reserve));
            default -> null;
        };
    }
}
