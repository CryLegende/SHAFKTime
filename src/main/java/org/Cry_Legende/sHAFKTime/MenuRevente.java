package org.Cry_Legende.sHAFKTime;

import io.papermc.paper.datacomponent.DataComponentTypes;
import io.papermc.paper.datacomponent.item.TooltipDisplay;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.jetbrains.annotations.NotNull;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Le menu de revente du temps AFK, en trois lignes. Une page « choix » (les durées que la réserve permet, puis « tout »,
 * chacune avec ce qu'elle rapporte) et une page « confirmation » qui montre une dernière fois ce que le joueur reçoit :
 * la vente n'a lieu qu'au clic sur « Confirmer », qui ne marche qu'une fois par page. Chaque page est un inventaire à elle
 * (son titre change), recréé à chaque ouverture avec la réserve du moment. Tout s'exécute sur le fil du joueur.
 */
final class MenuRevente implements InventoryHolder {

    private enum Page {
        CHOIX, CONFIRMATION
    }

    private static final int LIGNES = 3;
    private static final int CASE_INFO = 4;
    private static final int CASE_RETOUR = 22;
    // Cases des choix de la ligne du milieu selon leur nombre, du plus petit temps à « tout »
    private static final int[][] CASES_CHOIX = {
            {},
            {13},
            {12, 14},
            {11, 13, 15},
            {10, 12, 14, 16},
            {11, 12, 13, 14, 15},
            {10, 11, 12, 14, 15, 16},
            {10, 11, 12, 13, 14, 15, 16}
    };
    /** Au plus ce nombre de durées en plus de « tout » (la ligne n'a que sept cases). */
    static final int CHOIX_MAX = 6;

    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacySection();

    private final SHAFKTime plugin;
    private final Revente revente;
    private final Player joueur;
    private final Page page;
    private final Revente.Offre offre;
    private final Inventory inventaire;
    private final Map<Integer, Runnable> actions = new HashMap<>();
    // Une confirmation ne vend qu'une fois : un second clic sur « Confirmer » ne fait rien
    private boolean confirme;
    // Instant d'ouverture de la page : le bouton « Confirmer » ne répond pas tout de suite, un double clic sur la durée
    // choisie (le bouton tombe sous la même case) ne doit rien vendre
    private final long ouvertA = System.nanoTime();

    MenuRevente(SHAFKTime plugin, Player joueur) {
        this(plugin, joueur, Page.CHOIX, null);
    }

    private MenuRevente(SHAFKTime plugin, Player joueur, Page page, Revente.Offre offre) {
        this.plugin = plugin;
        this.revente = plugin.revente();
        this.joueur = joueur;
        this.page = page;
        this.offre = offre;
        String titre = plugin.message(page == Page.CHOIX ? "menu.choix.titre" : "menu.confirmation.titre");
        this.inventaire = Bukkit.createInventory(this, LIGNES * 9, LEGACY.deserialize(titre));
        if (page == Page.CHOIX) {
            dessinerChoix();
        } else {
            dessinerConfirmation();
        }
    }

    @Override
    public @NotNull Inventory getInventory() {
        return inventaire;
    }

    /** Ouvre cette page au joueur. */
    void ouvrir() {
        joueur.openInventory(inventaire);
    }

    /** Clic sur une case du menu (déjà filtré : clic simple, pas deux fois en 250 ms). */
    void cliquer(int caseMenu) {
        Runnable action = actions.get(caseMenu);
        if (action != null) {
            action.run();
        }
    }

    // ------------------------------------------------------------------ pages

    private void dessinerChoix() {
        Revente.Reglages r = plugin.reglagesRevente();
        long reserve = plugin.liveBalance(joueur.getUniqueId());
        poserCadre(r);
        Map<String, String> valeurs = valeursGenerales(r, reserve);
        poser(CASE_INFO, r.iconeInfo(), "menu.choix.info", valeurs, null);

        List<Revente.Offre> offres = revente.offres(reserve);
        if (offres.isEmpty()) {
            poser(CASES_CHOIX[1][0], r.iconeRien(), "menu.choix.rien", valeurs, null);
        } else {
            // au-delà de la place disponible, les plus grandes durées sautent, « tout » reste toujours
            List<Revente.Offre> montrees = new ArrayList<>(offres);
            while (montrees.size() > CHOIX_MAX + 1) {
                montrees.remove(montrees.size() - 2);
            }
            int[] cases = CASES_CHOIX[montrees.size()];
            for (int i = 0; i < montrees.size(); i++) {
                Revente.Offre proposee = montrees.get(i);
                Map<String, String> v = new HashMap<>(valeurs);
                v.putAll(valeursOffre(proposee, reserve));
                poser(cases[i], proposee.tout() ? r.iconeTout() : r.iconeChoix(),
                        proposee.tout() ? "menu.choix.tout" : "menu.choix.duree", v, () -> choisir(proposee));
            }
        }
        poserRetour(() -> {
            r.navigation().jouer(joueur);
            retourAuMenuPrincipal();
        });
    }

    private void dessinerConfirmation() {
        Revente.Reglages r = plugin.reglagesRevente();
        long reserve = plugin.liveBalance(joueur.getUniqueId());
        poserCadre(r);
        Map<String, String> valeurs = new HashMap<>(valeursGenerales(r, reserve));
        valeurs.putAll(valeursOffre(offre, reserve));
        poser(CASE_INFO, r.iconeInfo(), "menu.confirmation.info", valeurs, null);
        poser(13, r.iconeConfirmer(), "menu.confirmation.confirmer", valeurs, this::confirmer);
        poserRetour(() -> {
            r.navigation().jouer(joueur);
            new MenuRevente(plugin, joueur).ouvrir();
        });
    }

    // ------------------------------------------------------------------ actions

    /** Clic sur une durée : la réserve du moment décide si elle est encore possible, puis la confirmation s'ouvre. */
    private void choisir(Revente.Offre choisie) {
        Revente.Reglages r = plugin.reglagesRevente();
        long reserve = plugin.liveBalance(joueur.getUniqueId());
        Revente.Offre actuelle = null;
        for (Revente.Offre possible : revente.offres(reserve)) {
            if (possible.tout() == choisie.tout() && (possible.tout() || possible.secondes() == choisie.secondes())) {
                actuelle = possible;
            }
        }
        if (actuelle == null) {
            // la réserve a changé depuis l'ouverture : le menu se redessine avec ce qu'elle permet maintenant
            r.refus().jouer(joueur);
            new MenuRevente(plugin, joueur).ouvrir();
            return;
        }
        r.navigation().jouer(joueur);
        new MenuRevente(plugin, joueur, Page.CONFIRMATION, actuelle).ouvrir();
    }

    /** Clic sur « Confirmer » : la vente, son message et son son, puis le menu se redessine avec la réserve qui reste. */
    private void confirmer() {
        Revente.Reglages r = plugin.reglagesRevente();
        if (confirme || (System.nanoTime() - ouvertA) / 1_000_000L < r.delaiConfirmationMs()) {
            return;
        }
        confirme = true;
        Revente.Vente vente = revente.vendre(joueur, offre);
        revente.annoncer(joueur, vente);
        if (vente.ok()) {
            r.validation().jouer(joueur);
        } else {
            r.refus().jouer(joueur);
        }
        if (joueur.isOnline()) {
            new MenuRevente(plugin, joueur).ouvrir();
        }
    }

    private void retourAuMenuPrincipal() {
        String commande = plugin.reglagesRevente().commandeRetour();
        joueur.closeInventory();
        if (commande != null && !commande.isBlank()) {
            joueur.performCommand(commande.trim());
        }
    }

    // ------------------------------------------------------------------ objets

    private Map<String, String> valeursGenerales(Revente.Reglages r, long reserve) {
        Map<String, String> valeurs = new HashMap<>();
        valeurs.put("reserve", plugin.duree(reserve));
        valeurs.put("taux", r.tauxEnPourcents());
        valeurs.put("minimum", plugin.duree(r.minimum()));
        return valeurs;
    }

    private Map<String, String> valeursOffre(Revente.Offre proposee, long reserve) {
        Map<String, String> valeurs = new HashMap<>();
        valeurs.put("time", plugin.duree(proposee.secondes()));
        valeurs.put("money", SHAFKTime.montantEntier(proposee.gain()));
        valeurs.put("reste", plugin.duree(Math.max(0L, reserve - proposee.secondes())));
        return valeurs;
    }

    /** Un bouton : le nom et la description viennent de messages.yml (clé.nom, clé.lore). */
    private void poser(int caseMenu, Material matiere, String cle, Map<String, String> valeurs, Runnable action) {
        ItemStack objet = ItemStack.of(matiere);
        ItemMeta meta = objet.getItemMeta();
        meta.itemName(texte(plugin.message(cle + ".nom", valeurs)));
        List<Component> lore = new ArrayList<>();
        for (String ligne : plugin.messageLines(cle + ".lore", valeurs)) {
            lore.add(texte(ligne));
        }
        meta.lore(lore);
        objet.setItemMeta(meta);
        inventaire.setItem(caseMenu, objet);
        if (action != null) {
            actions.put(caseMenu, action);
        }
    }

    private void poserRetour(Runnable action) {
        poser(CASE_RETOUR, Material.PAPER, "menu.retour", Map.of(), action);
    }

    /** Le cadre des menus du serveur : la vitre du fond autour, deux vitres d'accent de part et d'autre du haut. */
    private void poserCadre(Revente.Reglages r) {
        ItemStack bord = vitre(r.fond());
        for (int i = 0; i < LIGNES * 9; i++) {
            int ligne = i / 9;
            int colonne = i % 9;
            if (ligne == 0 || ligne == LIGNES - 1 || colonne == 0 || colonne == 8) {
                inventaire.setItem(i, bord);
            }
        }
        ItemStack accent = vitre(r.accent());
        inventaire.setItem(CASE_INFO - 1, accent);
        inventaire.setItem(CASE_INFO + 1, accent);
    }

    /** Une vitre de décor : sans nom ni infobulle. */
    private static ItemStack vitre(Material matiere) {
        ItemStack vitre = ItemStack.of(matiere);
        vitre.setData(DataComponentTypes.TOOLTIP_DISPLAY, TooltipDisplay.tooltipDisplay().hideTooltip(true).build());
        return vitre;
    }

    /** Un texte à codes § : sans l'italique que le jeu met par défaut aux descriptions. */
    private static Component texte(String legacy) {
        return LEGACY.deserialize(legacy).decorationIfAbsent(TextDecoration.ITALIC, TextDecoration.State.FALSE);
    }
}
