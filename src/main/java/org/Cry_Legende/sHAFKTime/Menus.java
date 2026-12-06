package org.Cry_Legende.sHAFKTime;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerQuitEvent;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Fait suivre les clics vers le menu de revente ; aucun objet ne bouge jamais dedans. Un bouton ne réagit qu'à un clic
 * simple (gauche, droit, avec ou sans Maj), et le même bouton recliqué en moins de 250 ms ne compte pas. Le départ d'un
 * joueur oublie son dernier clic.
 */
final class Menus implements Listener {

    private static final long ECART_MS = 250;

    private record Clic(int caseMenu, long quand) {
    }

    private final Map<UUID, Clic> derniers = new ConcurrentHashMap<>();

    @EventHandler(priority = EventPriority.LOWEST)
    public void clic(InventoryClickEvent evenement) {
        if (!(evenement.getView().getTopInventory().getHolder(false) instanceof MenuRevente menu)) {
            return;
        }
        evenement.setCancelled(true);
        if (evenement.getClickedInventory() == null || evenement.getClickedInventory() != evenement.getView().getTopInventory()) {
            return;
        }
        ClickType type = evenement.getClick();
        if (type != ClickType.LEFT && type != ClickType.RIGHT && type != ClickType.SHIFT_LEFT && type != ClickType.SHIFT_RIGHT) {
            return;
        }
        UUID joueur = evenement.getWhoClicked().getUniqueId();
        int caseMenu = evenement.getRawSlot();
        long maintenant = System.currentTimeMillis();
        Clic precedent = derniers.put(joueur, new Clic(caseMenu, maintenant));
        // même bouton recliqué trop vite : un double clic ; deux boutons différents passent tous les deux
        if (precedent != null && precedent.caseMenu() == caseMenu && maintenant - precedent.quand() < ECART_MS) {
            return;
        }
        menu.cliquer(caseMenu);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void glisser(InventoryDragEvent evenement) {
        if (evenement.getView().getTopInventory().getHolder(false) instanceof MenuRevente) {
            evenement.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void depart(PlayerQuitEvent evenement) {
        derniers.remove(evenement.getPlayer().getUniqueId());
    }
}
