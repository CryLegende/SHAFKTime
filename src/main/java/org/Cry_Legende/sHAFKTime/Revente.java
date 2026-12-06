package org.Cry_Legende.sHAFKTime;

import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import net.milkbowl.vault.economy.Economy;
import net.milkbowl.vault.economy.EconomyResponse;
import org.Cry_Legende.sHLogs.api.SHLogsAPI;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Player;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeSet;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Revente du temps AFK en réserve contre des SHCoins : le gain est celui de base (secondes × money-per-second, sans le
 * boost) multiplié par le taux de {@code revente.taux}, arrondi à la pièce entière vers le bas.
 * <p>
 * Une vente retire d'abord le temps de la réserve, d'un seul geste sous le verrou des soldes (voir
 * {@link SHAFKTime#retirerTemps}), puis paie par Vault ; si le paiement échoue, le temps est remis. Le même temps ne peut
 * donc pas être vendu deux fois, quels que soient les clics, la session AFK qui le consomme ou le fil qui l'exécute.
 */
final class Revente {

    /** Un son de la config : « clé;volume;hauteur ». */
    record Son(Key cle, float volume, float hauteur) {
        static Son lire(String texte, Son parDefaut) {
            if (texte == null || texte.isBlank()) {
                return parDefaut;
            }
            String[] morceaux = texte.trim().split(";");
            try {
                float volume = morceaux.length > 1 ? Float.parseFloat(morceaux[1].trim()) : 1.0f;
                float hauteur = morceaux.length > 2 ? Float.parseFloat(morceaux[2].trim()) : 1.0f;
                return new Son(Key.key(morceaux[0].trim().toLowerCase(Locale.ROOT)), volume, hauteur);
            } catch (RuntimeException invalide) {
                return parDefaut;
            }
        }

        void jouer(Player joueur) {
            joueur.playSound(Sound.sound(cle, Sound.Source.MASTER, volume, hauteur));
        }
    }

    /** Les réglages de la section {@code revente} de config.yml. */
    record Reglages(boolean actif, BigDecimal taux, long minimum, List<Long> choix, String fichierJournal,
                    String ligneJournal, Material fond, Material accent, Material iconeInfo, Material iconeChoix,
                    Material iconeTout, Material iconeConfirmer, Material iconeRien, String commandeRetour, long delaiConfirmationMs,
                    Son navigation, Son validation, Son refus) {

        static final String LIGNE_JOURNAL = "{joueur} : {temps} de temps AFK revendues pour {gain} SHCoins "
                + "(réserve {avant} -> {apres}, taux {taux} %)";

        static Reglages defaut() {
            return lire(new org.bukkit.configuration.file.YamlConfiguration());
        }

        static Reglages lire(ConfigurationSection c) {
            // un taux hors de 0 à 1 (0,5 écrit 50, par exemple) ferait payer plus que la session AFK elle-même
            double taux = Math.max(0.0, Math.min(1.0, c.getDouble("revente.taux", 0.5)));
            long minimum = Math.max(1L, c.getLong("revente.minimum-secondes", 60L));
            TreeSet<Long> choix = new TreeSet<>();
            for (String texte : c.getStringList("revente.choix")) {
                long secondes = SHAFKTime.parseTime(texte.trim());
                if (secondes > 0) {
                    choix.add(secondes);
                }
            }
            return new Reglages(
                    c.getBoolean("revente.actif", true),
                    BigDecimal.valueOf(taux),
                    minimum,
                    List.copyOf(choix),
                    c.getString("revente.journal.fichier", "revente"),
                    c.getString("revente.journal.ligne", LIGNE_JOURNAL),
                    matiere(c.getString("revente.menu.fond"), Material.BLACK_STAINED_GLASS_PANE),
                    matiere(c.getString("revente.menu.accent"), Material.ORANGE_STAINED_GLASS_PANE),
                    matiere(c.getString("revente.menu.icones.info"), Material.CLOCK),
                    matiere(c.getString("revente.menu.icones.choix"), Material.GOLD_NUGGET),
                    matiere(c.getString("revente.menu.icones.tout"), Material.GOLD_INGOT),
                    matiere(c.getString("revente.menu.icones.confirmer"), Material.LIME_DYE),
                    matiere(c.getString("revente.menu.icones.rien"), Material.PAPER),
                    c.getString("revente.menu.retour-commande", "money"),
                    Math.max(0L, c.getLong("revente.menu.delai-confirmation-ms", 600L)),
                    Son.lire(c.getString("revente.sons.navigation"), new Son(Key.key("item.book.page_turn"), 0.8f, 1.0f)),
                    Son.lire(c.getString("revente.sons.validation"), new Son(Key.key("entity.experience_orb.pickup"), 0.35f, 1.2f)),
                    Son.lire(c.getString("revente.sons.refus"), new Son(Key.key("entity.villager.no"), 0.6f, 1.0f)));
        }

        private static Material matiere(String nom, Material parDefaut) {
            Material matiere = nom == null ? null : Material.matchMaterial(nom.trim());
            return matiere != null && matiere.isItem() ? matiere : parDefaut;
        }

        /** Le taux en pourcentage lisible : « 50 », « 33,5 ». */
        String tauxEnPourcents() {
            BigDecimal pourcents = taux.movePointRight(2).stripTrailingZeros();
            return pourcents.scale() < 0 ? pourcents.setScale(0).toPlainString() : pourcents.toPlainString().replace('.', ',');
        }
    }

    /** Ce que le joueur peut revendre : {@code secondes} de temps, pour {@code gain} SHCoins ; {@code tout} suit la réserve. */
    record Offre(long secondes, boolean tout, long gain) {
    }

    /** Ce qu'une vente a donné. */
    enum Issue {
        OK, DESACTIVE, MINIMUM, INSUFFISANT, CHARGEMENT, ECHEC_PAIEMENT, HORS_LIGNE
    }

    record Vente(Issue issue, long secondes, long gain) {
        boolean ok() {
            return issue == Issue.OK;
        }
    }

    // Le plus gros gain accepté pour une vente : bien au-delà de toute réserve réelle, il évite seulement un dépassement
    private static final BigDecimal GAIN_MAX = BigDecimal.valueOf(1_000_000_000_000_000L);

    private final SHAFKTime plugin;

    Revente(SHAFKTime plugin) {
        this.plugin = plugin;
    }

    /** Le gain de base de ces secondes (sans boost) au taux de la revente, arrondi vers le bas. */
    long gain(long secondes) {
        if (secondes <= 0) {
            return 0L;
        }
        BigDecimal gain = BigDecimal.valueOf(secondes)
                .multiply(BigDecimal.valueOf(plugin.moneyPerSecond()))
                .multiply(plugin.reglagesRevente().taux())
                .setScale(0, RoundingMode.FLOOR);
        return gain.min(GAIN_MAX).longValue();
    }

    private Offre offre(long secondes, boolean tout) {
        return new Offre(secondes, tout, gain(secondes));
    }

    /**
     * Les ventes que cette réserve permet : chaque durée de la config qui est au moins le minimum et plus courte que la
     * réserve, puis « tout ». Vide si la revente est coupée ou la réserve sous le minimum.
     */
    List<Offre> offres(long reserve) {
        Reglages r = plugin.reglagesRevente();
        List<Offre> offres = new ArrayList<>();
        if (!r.actif() || reserve < r.minimum() || gain(reserve) <= 0) {
            return offres;
        }
        for (long duree : r.choix()) {
            if (duree >= r.minimum() && duree < reserve && gain(duree) > 0) {
                offres.add(offre(duree, false));
            }
        }
        offres.add(offre(reserve, true));
        return offres;
    }

    /** Le gain de toute la réserve, 0 si la revente est coupée ou la réserve sous le minimum (placeholder). */
    long gainDeLaReserve(long reserve) {
        Reglages r = plugin.reglagesRevente();
        return r.actif() && reserve >= r.minimum() ? gain(reserve) : 0L;
    }

    /** Ouvre le menu de revente, ou dit pourquoi il ne s'ouvre pas. */
    void ouvrir(Player joueur) {
        if (!plugin.reglagesRevente().actif()) {
            joueur.sendMessage(plugin.message("revente-desactivee"));
            return;
        }
        new MenuRevente(plugin, joueur).ouvrir();
    }

    /**
     * Vend cette offre : retire le temps, paie, remet le temps si le paiement échoue. Rien d'autre n'est modifié quand la
     * vente est refusée. À appeler sur le fil du joueur (menu ou commande).
     */
    Vente vendre(Player joueur, Offre offre) {
        Reglages r = plugin.reglagesRevente();
        if (!r.actif()) {
            return new Vente(Issue.DESACTIVE, 0, 0);
        }
        if (!joueur.isOnline()) {
            return new Vente(Issue.HORS_LIGNE, 0, 0);
        }
        UUID uuid = joueur.getUniqueId();
        long avant = plugin.liveBalance(uuid);
        SHAFKTime.Retire retire = plugin.retirerTemps(uuid, offre.secondes(), offre.tout(), r.minimum());
        if (retire.retrait() == SHAFKTime.Retrait.CHARGEMENT) {
            return new Vente(Issue.CHARGEMENT, 0, 0);
        }
        if (retire.retrait() != SHAFKTime.Retrait.FAIT) {
            return new Vente(avant < r.minimum() ? Issue.MINIMUM : Issue.INSUFFISANT, 0, 0);
        }
        long secondes = retire.secondes();
        long gain = gain(secondes);
        // le temps est déjà retiré : l'écriture (base du réseau, players.yml) part avant le paiement
        plugin.enregistrerBientot(uuid);
        if (gain <= 0 || !payer(joueur, gain)) {
            plugin.rendreTemps(uuid, secondes);
            plugin.enregistrerBientot(uuid);
            plugin.getLogger().warning("Revente de " + joueur.getName() + " annulée : " + gain
                    + " SHCoins non payés, " + secondes + " s remises en réserve.");
            return new Vente(gain <= 0 ? Issue.MINIMUM : Issue.ECHEC_PAIEMENT, 0, 0);
        }
        journaliser(joueur, secondes, gain, avant, Math.max(0L, avant - secondes), r);
        return new Vente(Issue.OK, secondes, gain);
    }

    /** Le paiement : appelé d'ici seulement, SHMoney le rattache à la source « Temps AFK revendu » d'après cette classe. */
    private boolean payer(Player joueur, long gain) {
        Economy economie = plugin.economy();
        try {
            EconomyResponse reponse = economie.depositPlayer(joueur, (double) gain);
            return reponse != null && reponse.transactionSuccess();
        } catch (RuntimeException erreur) {
            plugin.getLogger().log(Level.SEVERE, "Paiement de la revente de " + joueur.getName() + " refusé par l'économie", erreur);
            return false;
        }
    }

    private void journaliser(Player joueur, long secondes, long gain, long avant, long apres, Reglages r) {
        String ligne = r.ligneJournal()
                .replace("{joueur}", joueur.getName())
                .replace("{uuid}", joueur.getUniqueId().toString())
                .replace("{temps}", plugin.duree(secondes))
                .replace("{secondes}", String.valueOf(secondes))
                .replace("{gain}", SHAFKTime.montantEntier(gain))
                .replace("{avant}", plugin.duree(avant))
                .replace("{apres}", plugin.duree(apres))
                .replace("{taux}", r.tauxEnPourcents());
        try {
            if (Bukkit.getPluginManager().isPluginEnabled("SHLogs") && SHLogsAPI.log(plugin, r.fichierJournal(), ligne)) {
                return;
            }
        } catch (RuntimeException | LinkageError indisponible) {
            // SHLogs en panne ou absent : la console prend le relais
        }
        plugin.getLogger().info(r.fichierJournal() + " : " + ligne);
    }

    /** Dit au joueur ce que la vente a donné (message du chat) ; le son est joué par l'appelant. */
    void annoncer(Player joueur, Vente vente) {
        Reglages r = plugin.reglagesRevente();
        String cle = switch (vente.issue()) {
            case OK -> "revente-ok";
            case DESACTIVE -> "revente-desactivee";
            case MINIMUM -> "revente-minimum";
            case INSUFFISANT -> "revente-insuffisant";
            case CHARGEMENT -> "revente-chargement";
            case ECHEC_PAIEMENT -> "revente-echec";
            case HORS_LIGNE -> null;
        };
        if (cle == null) {
            return;
        }
        joueur.sendMessage(plugin.message(cle, Map.of(
                "time", plugin.duree(vente.secondes()),
                "money", SHAFKTime.montantEntier(vente.gain()),
                "minimum", plugin.duree(r.minimum()))));
    }
}
