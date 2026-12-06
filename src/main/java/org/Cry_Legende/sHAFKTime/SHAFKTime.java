package org.Cry_Legende.sHAFKTime;

import net.milkbowl.vault.economy.Economy;
import org.Cry_Legende.sHAFKTime.network.AfkDatabase;
import org.Cry_Legende.sHAFKTime.network.NetworkAfk;
import org.Cry_Legende.sHAFKTime.network.NetworkLink;
import org.Cry_Legende.sHAFKTime.network.ShNetworkLink;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.World;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.InvalidConfigurationException;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Level;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class SHAFKTime extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private Economy economy;
    // Les écouteurs tournent sur plusieurs fils à la fois : toute lecture, écriture ou modification d'un temps
    // (réserve, session en cours) se fait sous ce verrou, qui n'enferme jamais d'appel à Bukkit ni à Vault.
    private final Object soldes = new Object();
    // Stocke uniquement les joueurs ayant un temps AFK > 0
    private final Map<UUID, Long> afkBalances = new ConcurrentHashMap<>();
    // Sessions AFK actives pour les joueurs dans un monde whitelist
    private final Map<UUID, AfkSession> activeSessions = new ConcurrentHashMap<>();
    // Données de sessions terminées à notifier lors de la reconnexion
    private final Map<UUID, OfflineSessionData> offlineSessions = new ConcurrentHashMap<>();

    private FileConfiguration configFile;
    // Textes de messages.yml (bossbar et actionbar restent dans config.yml, avec leurs options)
    private YamlConfiguration messages = new YamlConfiguration();
    // Fichier de données pour les joueurs (players.yml)
    private File playersFile;
    private FileConfiguration playersConfig;

    // Tâche d'autosave stockée pour pouvoir l'annuler
    private BukkitTask autosaveTask;

    // Faux tant que players.yml n'a pas été lu : on n'écrit alors jamais le fichier (voir onDisable)
    private boolean playersLoaded = false;

    // Non nul seulement avec SHNetwork : le temps AFK de chaque joueur est dans la base partagée
    private NetworkAfk network;
    // Mode réseau : joueurs dont le temps n'est pas encore lu en base (ni session, ni commande, ni écriture pour eux)
    private final Set<UUID> pending = ConcurrentHashMap.newKeySet();

    // Réglages lus une seule fois (la config n'est jamais rechargée) : les sessions tournent chaque seconde
    private Set<String> whitelistWorlds = Set.of();
    private volatile double moneyPerSecond;
    private int minSession;
    private String timeFormat;
    private boolean actionbarEnabled;
    private String actionbarMessage;
    private boolean bossbarEnabled;
    private String bossbarMessage;
    private BarColor bossbarColor;
    private BarStyle bossbarStyle;

    // Revente du temps en SHCoins : réglages (relus au rechargement) et logique
    private volatile Revente.Reglages reventeReglages = Revente.Reglages.defaut();
    private Revente revente;
    // Retire les placeholders à l'arrêt ; nul sans PlaceholderAPI
    private Runnable unregisterPlaceholders;
    // Une sauvegarde de players.yml est déjà prévue juste après une revente
    private final AtomicBoolean sauvegardePrevue = new AtomicBoolean();

    @Override
    public void onEnable() {
        try {
            configFile = readConfig();
        } catch (IOException | InvalidConfigurationException e) {
            getLogger().severe("config.yml illisible (" + errorText(e) + "), valeurs du jar utilisées. Corrigez le fichier puis faites /shafktime reload.");
            configFile = getConfig();
        }
        loadSettings();
        loadMessagesAtStart();
        setupPlayersFile();

        if (!setupEconomy()) {
            getLogger().severe("Vault n'est pas trouvé ou l'économie n'est pas disponible !");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        enableNetwork();

        // Charger les données joueurs depuis players.yml (en mode réseau, le temps de chaque joueur est lu en base à sa connexion)
        if (network == null) {
            loadPlayersData();
        }
        playersLoaded = true;

        declarePermissions();
        revente = new Revente(this);
        getServer().getPluginManager().registerEvents(this, this);
        getServer().getPluginManager().registerEvents(new Menus(), this);
        if (network != null) {
            // joueurs déjà là (rechargement à chaud) : lus comme à une arrivée
            for (Player online : Bukkit.getOnlinePlayers()) {
                beginNetworkJoin(online);
            }
        } else {
            // rechargement à chaud : les joueurs déjà dans un monde autorisé reprennent leur session
            for (Player online : Bukkit.getOnlinePlayers()) {
                if (isWorldWhitelisted(online.getWorld())) {
                    startSession(online);
                }
            }
        }
        PluginCommand cmd = getCommand("shafktime");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }
        if (getServer().getPluginManager().isPluginEnabled("PlaceholderAPI")) {
            unregisterPlaceholders = ExpansionAfk.register(this);
        }
        scheduleAutosave();
    }

    // Un chargement à chaud n'enregistre pas les permissions de plugin.yml : celles qui restent à tous doivent exister
    private void declarePermissions() {
        org.bukkit.plugin.PluginManager manager = getServer().getPluginManager();
        for (org.bukkit.permissions.Permission permission : getPluginMeta().getPermissions()) {
            if (manager.getPermission(permission.getName()) == null) {
                manager.addPermission(permission);
            }
        }
    }

    @Override
    public void onDisable() {
        // Annuler l'autosave s'il est actif
        if (autosaveTask != null) {
            autosaveTask.cancel();
        }
        if (unregisterPlaceholders != null) {
            unregisterPlaceholders.run();
            unregisterPlaceholders = null;
        }
        // Un menu de revente resté ouvert ne doit plus servir une fois le plugin arrêté
        for (Player online : Bukkit.getOnlinePlayers()) {
            try {
                if (online.getOpenInventory().getTopInventory().getHolder(false) instanceof MenuRevente) {
                    online.closeInventory();
                }
            } catch (RuntimeException ignored) {
                // joueur en train de partir : plus rien à fermer
            }
        }
        // Terminer toutes les sessions actives (copie : endSession() retire la session de la map)
        for (AfkSession session : new ArrayList<>(activeSessions.values())) {
            session.endSession();
        }
        // Le scheduler refuse les tâches d'un plugin en cours d'arrêt : écriture finale synchrone.
        // Si Vault manquait au démarrage, les données n'ont pas été lues : écrire effacerait tout le fichier.
        if (playersLoaded) {
            if (network != null) {
                network.save(collectLocalBalances());
            } else {
                writePlayersData(collectPlayersData());
            }
        }
        if (network != null) {
            network.stop();
        }
    }

    /**
     * Passe en mode réseau si SHNetwork est installé et 'reseau.actif' est vrai. Les classes qui touchent à SHNetwork
     * ne sont chargées qu'ici : sans lui, le plugin se comporte exactement comme avant.
     */
    private void enableNetwork() {
        if (!configFile.getBoolean("reseau.actif", true)) return;
        if (!Bukkit.getPluginManager().isPluginEnabled("SHNetwork")) return;
        AfkDatabase db = null;
        try {
            NetworkLink link = ShNetworkLink.open();
            db = new AfkDatabase(
                configFile.getString("reseau.base-de-donnees.url", ""),
                configFile.getString("reseau.base-de-donnees.utilisateur", ""),
                configFile.getString("reseau.base-de-donnees.mot-de-passe", ""),
                Math.max(250, configFile.getInt("reseau.base-de-donnees.delai-ms", 3000)));
            db.createTable();
            Duration wait = Duration.ofSeconds(Math.max(1, configFile.getInt("reseau.attente-max-secondes", 10)));
            NetworkAfk net = new NetworkAfk(this, db, link, wait);
            net.start(this::flushPlayer);
            network = net;
            getLogger().info("SHNetwork détecté : le temps AFK est dans la base partagée.");
        } catch (Exception | LinkageError e) {
            if (db != null) db.close();
            getLogger().log(Level.SEVERE, "SHNetwork présent mais inutilisable, temps AFK local à ce serveur : " + e);
        }
    }

    // Mode réseau : lit le temps du joueur qui arrive (déjà lu à sa pré-connexion, sinon en base maintenant)
    private void beginNetworkJoin(Player p) {
        UUID uuid = p.getUniqueId();
        OptionalLong loaded = network.takePreloaded(uuid);
        if (loaded.isPresent()) {
            applyBalance(uuid, loaded.getAsLong());
            return;
        }
        pending.add(uuid);
        network.loadLater(uuid, seconds -> {
            if (!pending.remove(uuid)) return; // parti entre-temps
            applyBalance(uuid, seconds);
            Player online = Bukkit.getPlayer(uuid);
            if (online != null && isWorldWhitelisted(online.getWorld())) {
                startSession(online);
            }
        });
    }

    private void applyBalance(UUID uuid, long seconds) {
        if (seconds > 0) {
            afkBalances.put(uuid, seconds);
        } else {
            afkBalances.remove(uuid);
        }
    }

    // Temps du joueur à cet instant : celui de sa session en cours, sinon celui de sa réserve
    long liveBalance(UUID uuid) {
        synchronized (soldes) {
            AfkSession session = activeSessions.get(uuid);
            return session != null ? session.remainingBalance : afkBalances.getOrDefault(uuid, 0L);
        }
    }

    /** Résultat d'un retrait de temps pour la revente : les secondes retirées, ou la raison du refus. */
    enum Retrait {
        FAIT, INSUFFISANT, CHARGEMENT
    }

    /** Ce que {@link #retirerTemps} a fait : {@code retrait} et, quand il est {@code FAIT}, les secondes retirées. */
    record Retire(Retrait retrait, long secondes) {
    }

    /**
     * Retire du temps de la réserve du joueur, session en cours comprise, en une seule opération sous le verrou des
     * soldes : le même temps ne peut pas être retiré deux fois, ni par deux clics, ni par la session qui le consomme.
     * Avec {@code toutSiMoins}, on retire ce qu'il y a si c'est moins que demandé (mais jamais moins que {@code minimum}).
     */
    Retire retirerTemps(UUID uuid, long secondes, boolean toutSiMoins, long minimum) {
        synchronized (soldes) {
            if (network != null && pending.contains(uuid)) {
                return new Retire(Retrait.CHARGEMENT, 0);
            }
            AfkSession session = activeSessions.get(uuid);
            long disponible = session != null ? session.remainingBalance : afkBalances.getOrDefault(uuid, 0L);
            long prise = toutSiMoins ? Math.min(disponible, secondes) : secondes;
            if (prise <= 0 || prise < minimum || disponible < prise) {
                return new Retire(Retrait.INSUFFISANT, 0);
            }
            fixerSolde(uuid, session, disponible - prise);
            return new Retire(Retrait.FAIT, prise);
        }
    }

    /** Remet du temps retiré par {@link #retirerTemps} dont le paiement a échoué. */
    void rendreTemps(UUID uuid, long secondes) {
        synchronized (soldes) {
            AfkSession session = activeSessions.get(uuid);
            long disponible = session != null ? session.remainingBalance : afkBalances.getOrDefault(uuid, 0L);
            fixerSolde(uuid, session, disponible > Long.MAX_VALUE - secondes ? Long.MAX_VALUE : disponible + secondes);
        }
    }

    // Sous le verrou des soldes : écrit le temps du joueur dans sa session ou, sans session, dans sa réserve
    private void fixerSolde(UUID uuid, AfkSession session, long secondes) {
        if (session != null) {
            session.remainingBalance = secondes;
        } else if (secondes > 0) {
            afkBalances.put(uuid, secondes);
        } else {
            afkBalances.remove(uuid);
        }
    }

    /**
     * Après un changement de temps du joueur (revente, remboursement) : en mode réseau le temps part tout de suite en
     * base ; sans lui, players.yml est réécrit dans les secondes qui suivent (une seule fois pour plusieurs changements),
     * pour qu'un arrêt brutal ne rende pas du temps déjà payé.
     */
    void enregistrerBientot(UUID uuid) {
        if (network != null) {
            writeThrough(uuid);
            return;
        }
        if (sauvegardePrevue.compareAndSet(false, true)) {
            try {
                Bukkit.getScheduler().runTaskLater(this, () -> {
                    sauvegardePrevue.set(false);
                    asyncSavePlayersData();
                }, 40L);
            } catch (RuntimeException arret) {
                sauvegardePrevue.set(false);
            }
        }
    }

    // Mode réseau : temps des joueurs de ce serveur dont la lecture en base est faite
    private Map<UUID, Long> collectLocalBalances() {
        Map<UUID, Long> balances = new HashMap<>();
        for (Player online : Bukkit.getOnlinePlayers()) {
            UUID uuid = online.getUniqueId();
            if (!pending.contains(uuid)) {
                balances.put(uuid, liveBalance(uuid));
            }
        }
        return balances;
    }

    // Mode réseau, au départ du joueur (fil principal, après la fin de sa session) : écrit son temps puis l'oublie
    private CompletableFuture<Void> flushPlayer(Player p) {
        UUID uuid = p.getUniqueId();
        if (pending.remove(uuid)) {
            return CompletableFuture.completedFuture(null); // temps jamais lu : on n'écrase rien
        }
        long balance;
        synchronized (soldes) {
            balance = liveBalance(uuid);
            afkBalances.remove(uuid);
        }
        return network.save(Map.of(uuid, balance));
    }

    // Planifie (ou replanifie) la sauvegarde périodique avec l'intervalle de la config
    private void scheduleAutosave() {
        if (autosaveTask != null) {
            autosaveTask.cancel();
        }
        int autosaveDelay = Math.max(1, configFile.getInt("autosave-delay", 300));
        autosaveTask = Bukkit.getScheduler().runTaskTimer(this, this::asyncSavePlayersData, autosaveDelay * 20L, autosaveDelay * 20L);
    }

    // Texte de messages.yml (celui du jar s'il manque), couleurs appliquées
    String message(String key) {
        String text = messages.getString(key);
        return ChatColor.translateAlternateColorCodes('&', text != null ? text : key);
    }

    /** Texte de messages.yml dont chaque {nom} est remplacé par sa valeur. */
    String message(String key, Map<String, String> valeurs) {
        return remplacer(message(key), valeurs);
    }

    /** Lignes de messages.yml (liste, ou texte sur plusieurs lignes), {nom} remplacés ; vide si la clé manque. */
    List<String> messageLines(String key, Map<String, String> valeurs) {
        List<String> lignes = messages.isList(key) ? messages.getStringList(key) : null;
        if (lignes == null) {
            String text = messages.getString(key);
            lignes = text == null ? List.of() : Arrays.asList(text.split("\\R"));
        }
        List<String> rendu = new ArrayList<>(lignes.size());
        for (String ligne : lignes) {
            rendu.add(remplacer(ChatColor.translateAlternateColorCodes('&', ligne), valeurs));
        }
        return rendu;
    }

    private static String remplacer(String texte, Map<String, String> valeurs) {
        String rendu = texte;
        for (Map.Entry<String, String> valeur : valeurs.entrySet()) {
            rendu = rendu.replace("{" + valeur.getKey() + "}", valeur.getValue());
        }
        return rendu;
    }

    /** Durée lue par un joueur : « 2 h 13 min », « 45 s » (unités dans messages.yml, section duree). */
    String duree(long secondes) {
        long reste = Math.max(0, secondes);
        long heures = reste / 3600;
        long minutes = (reste % 3600) / 60;
        long secs = reste % 60;
        List<String> morceaux = new ArrayList<>(3);
        if (heures > 0) morceaux.add(message("duree.heures", Map.of("n", String.valueOf(heures))));
        if (minutes > 0) morceaux.add(message("duree.minutes", Map.of("n", String.valueOf(minutes))));
        if (secs > 0 || morceaux.isEmpty()) morceaux.add(message("duree.secondes", Map.of("n", String.valueOf(secs))));
        // au-delà de l'heure, les secondes ne servent plus à rien
        if (heures > 0 && morceaux.size() == 3) morceaux.remove(2);
        return String.join(" ", morceaux);
    }

    Economy economy() {
        return economy;
    }

    Revente revente() {
        return revente;
    }

    Revente.Reglages reglagesRevente() {
        return reventeReglages;
    }

    /** Montant avec espace des milliers, comme Essentials sur SkyHand : « 1 500 ». */
    static String montantEntier(long valeur) {
        return String.format(Locale.ROOT, "%,d", valeur).replace(',', ' ');
    }

    /**
     * config.yml du serveur, créé depuis le jar s'il manque et complété des options nouvelles du jar, avec les valeurs
     * du jar par défaut. La liste des mondes du serveur reste la sienne.
     */
    private YamlConfiguration readConfig() throws IOException, InvalidConfigurationException {
        return FichierConfig.charger(this, "config.yml", "whitelist-worlds");
    }

    private YamlConfiguration jarMessages() {
        try (InputStreamReader reader = new InputStreamReader(Objects.requireNonNull(getResource("messages.yml")), StandardCharsets.UTF_8)) {
            return YamlConfiguration.loadConfiguration(reader);
        } catch (IOException | RuntimeException e) {
            return new YamlConfiguration();
        }
    }

    // Ancien emplacement d'un texte dans config.yml : messages.session-end, admin-messages.<clé>
    private static String legacyPath(String key) {
        return key.equals("session-end") ? "messages.session-end" : "admin-messages." + key;
    }

    /**
     * messages.yml du serveur, complété par les valeurs du jar. S'il n'existe pas, il est créé à partir des textes
     * de config.yml (sections messages et admin-messages, textes du serveur conservés) ; ces sections ne sont plus
     * lues ensuite.
     */
    private YamlConfiguration readMessages(FileConfiguration source) throws IOException, InvalidConfigurationException {
        File file = new File(getDataFolder(), "messages.yml");
        YamlConfiguration defaults = jarMessages();
        if (!file.exists()) {
            YamlConfiguration created = new YamlConfiguration();
            created.options().setHeader(List.of(
                "Messages de SHAFKTime. Couleurs avec &. Placeholders : {time}, {money}, {boost}, {player}, {server},",
                "{commands}, {file}, {error}, {imported}, {present}, et pour la revente {reste}, {reserve}, {taux}, {minimum}.",
                "Le texte de la bossbar et celui de l'actionbar sont dans config.yml, avec leurs options."));
            for (String key : defaults.getKeys(false)) {
                if (defaults.isConfigurationSection(key)) {
                    continue; // sections nouvelles : ajoutées avec leurs commentaires par FichierConfig
                }
                String legacy = legacyPath(key);
                created.set(key, source.contains(legacy, true) ? source.getString(legacy) : defaults.getString(key));
            }
            getDataFolder().mkdirs();
            created.save(file);
        }
        // textes nouveaux du jar ajoutés au fichier du serveur ; le jar reste la valeur par défaut
        return FichierConfig.charger(this, "messages.yml");
    }

    // Au démarrage : un messages.yml illisible n'est jamais réécrit, les textes du jar servent en attendant
    private void loadMessagesAtStart() {
        try {
            messages = readMessages(configFile);
        } catch (IOException | InvalidConfigurationException e) {
            getLogger().severe("messages.yml illisible (" + errorText(e) + "), textes du jar utilisés. Corrigez le fichier puis faites /shafktime reload.");
            messages = new YamlConfiguration();
            messages.setDefaults(jarMessages());
        }
    }

    private static String errorText(Exception error) {
        // erreur de FichierConfig : le fichier est déjà nommé par l'appelant, on garde l'erreur YAML d'origine
        Throwable cause = error.getCause() instanceof InvalidConfigurationException inner ? inner : error;
        String text = cause.getMessage() == null ? cause.getClass().getSimpleName() : cause.getMessage();
        text = text.replaceAll("[\\s&§]+", " ").strip();
        return text.length() > 200 ? text.substring(0, 200) + "..." : text;
    }

    // Lit les réglages de config.yml
    private void loadSettings() {
        whitelistWorlds = new HashSet<>(configFile.getStringList("whitelist-worlds"));
        moneyPerSecond = configFile.getDouble("money-per-second", 1.0);
        minSession = configFile.getInt("min-session", 300);
        timeFormat = configFile.getString("time-format", "{h}h:{m}m:{s}s");
        actionbarEnabled = configFile.getBoolean("actionbar.enabled", false);
        actionbarMessage = ChatColor.translateAlternateColorCodes('&', configFile.getString("actionbar.message", ""));
        bossbarEnabled = configFile.getBoolean("bossbar.enabled", false);
        bossbarMessage = ChatColor.translateAlternateColorCodes('&', configFile.getString("bossbar.message", ""));
        try {
            bossbarColor = BarColor.valueOf(configFile.getString("bossbar.color", "BLUE").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            bossbarColor = BarColor.BLUE;
        }
        try {
            bossbarStyle = BarStyle.valueOf(configFile.getString("bossbar.style", "SOLID").toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            bossbarStyle = BarStyle.SOLID;
        }
        reventeReglages = Revente.Reglages.lire(configFile);
    }

    double moneyPerSecond() {
        return moneyPerSecond;
    }

    // Initialise le fichier players.yml
    private void setupPlayersFile() {
        playersFile = new File(getDataFolder(), "players.yml");
        if (!playersFile.exists()) {
            playersFile.getParentFile().mkdirs();
            saveResource("players.yml", false);
        }
        playersConfig = new YamlConfiguration();
        try {
            playersConfig.load(playersFile);
        } catch (IOException | InvalidConfigurationException e) {
            // Fichier illisible : on le met de côté avant que l'autosave ne l'écrase par des données vides
            getLogger().log(Level.SEVERE, "players.yml illisible, copie de sauvegarde puis démarrage à vide", e);
            try {
                Files.copy(playersFile.toPath(), new File(getDataFolder(), "players.yml.corrompu-" + System.currentTimeMillis()).toPath());
            } catch (IOException copyError) {
                getLogger().log(Level.SEVERE, "Sauvegarde de players.yml impossible", copyError);
            }
            playersConfig = new YamlConfiguration();
        }
    }

    // Configuration de Vault Economy
    private boolean setupEconomy() {
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) return false;
        economy = rsp.getProvider();
        return economy != null;
    }

    // Chargement des données joueurs depuis players.yml (seuls ceux avec temps > 0)
    private void loadPlayersData() {
        if (playersConfig.isConfigurationSection("players")) {
            for (String key : playersConfig.getConfigurationSection("players").getKeys(false)) {
                try {
                    UUID uuid = UUID.fromString(key);
                    long time = playersConfig.getLong("players." + key + ".afkTime", 0);
                    if (time > 0) {
                        afkBalances.put(uuid, time);
                    }
                } catch (IllegalArgumentException e) {
                    getLogger().warning("UUID invalide dans players.yml: " + key);
                }
            }
        }
    }

    /**
     * Rassemble les données (incluant celles des sessions actives) et lance la sauvegarde asynchrone.
     */
    private void asyncSavePlayersData() {
        if (network != null) {
            network.save(collectLocalBalances());
            return;
        }
        // Récupérer les données sur le thread principal
        Map<UUID, Long> dataToSave = collectPlayersData();
        // Effectuer la sauvegarde asynchrone
        Bukkit.getScheduler().runTaskAsynchronously(this, () -> writePlayersData(dataToSave));
    }

    private Map<UUID, Long> collectPlayersData() {
        synchronized (soldes) {
            Map<UUID, Long> dataToSave = new HashMap<>(afkBalances);
            for (Map.Entry<UUID, AfkSession> entry : activeSessions.entrySet()) {
                dataToSave.put(entry.getKey(), entry.getValue().remainingBalance);
            }
            return dataToSave;
        }
    }

    // synchronized : une sauvegarde async encore en cours ne doit pas croiser l'écriture de onDisable()
    private synchronized void writePlayersData(Map<UUID, Long> dataToSave) {
        FileConfiguration asyncConfig = new YamlConfiguration();
        asyncConfig.set("players", null);
        for (Map.Entry<UUID, Long> entry : dataToSave.entrySet()) {
            if (entry.getValue() > 0) {
                asyncConfig.set("players." + entry.getKey().toString() + ".afkTime", entry.getValue());
            }
        }
        // Fichier temporaire puis remplacement : un arrêt brutal ne laisse jamais un players.yml tronqué
        Path target = playersFile.toPath();
        Path tmp = target.resolveSibling(playersFile.getName() + ".tmp");
        try {
            Files.writeString(tmp, asyncConfig.saveToString(), StandardCharsets.UTF_8);
            try {
                Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            getLogger().log(Level.SEVERE, "Impossible d'écrire players.yml", e);
        }
    }

    // -------------------- GESTION DES ÉVÉNEMENTS --------------------

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        UUID uuid = p.getUniqueId();
        if (network != null) {
            beginNetworkJoin(p);
        }
        OfflineSessionData data = offlineSessions.remove(uuid);
        if (data != null) {
            p.sendMessage(sessionEndMessage(data.sessionSeconds, data.moneyEarned, data.boostPercentage, data.remaining));
        }
        if (isWorldWhitelisted(p.getWorld())) {
            if (afkBalances.getOrDefault(uuid, 0L) > 0) {
                startSession(p);
            }
        }
    }

    @EventHandler
    public void onPlayerQuit(PlayerQuitEvent event) {
        endSession(event.getPlayer());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player p = event.getPlayer();
        if (isWorldWhitelisted(p.getWorld())) {
            if (afkBalances.getOrDefault(p.getUniqueId(), 0L) > 0 && !activeSessions.containsKey(p.getUniqueId())) {
                startSession(p);
            }
        } else {
            endSession(p);
        }
    }

    // MONITOR : un autre plugin peut annuler la téléportation après nous, la session ne doit alors pas changer
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent event) {
        Player p = event.getPlayer();
        if (event.getTo().getWorld() == null) return; // monde pas encore chargé : on ne sait rien décider
        if (isWorldWhitelisted(event.getTo().getWorld())) {
            if (afkBalances.getOrDefault(p.getUniqueId(), 0L) > 0 && !activeSessions.containsKey(p.getUniqueId())) {
                startSession(p);
            }
        } else {
            endSession(p);
        }
    }


    // Démarre une session AFK si le joueur a du temps et se trouve dans un monde whitelist
    private void startSession(Player p) {
        UUID uuid = p.getUniqueId();
        if (activeSessions.containsKey(uuid)) return;
        double boost = getPlayerBoost(p);
        AfkSession session;
        synchronized (soldes) {
            if (activeSessions.containsKey(uuid)) return;
            long balance = afkBalances.getOrDefault(uuid, 0L);
            if (balance <= 0) return;
            // Retirer le joueur de afkBalances pour éviter une double gestion
            afkBalances.remove(uuid);
            session = new AfkSession(p, balance, boost);
            activeSessions.put(uuid, session);
        }
        session.start();
    }

    // Termine la session AFK active d'un joueur
    private void endSession(Player p) {
        AfkSession session = activeSessions.get(p.getUniqueId());
        if (session != null) {
            session.endSession();
        }
    }

    // Texte de fin de session : le message du serveur puis, si la revente est ouverte, la ligne qui dit où revendre le reste
    private String sessionEndMessage(long sessionSeconds, double moneyEarned, int boostPercentage, long remaining) {
        String text = message("session-end")
            .replace("{time}", formatTime(sessionSeconds))
            .replace("{money}", montant(moneyEarned))
            .replace("{boost}", String.valueOf(boostPercentage));
        Revente.Reglages r = reventeReglages;
        if (r.actif()) {
            String line = remaining >= r.minimum()
                ? message("session-end-revente-reste", Map.of("reste", duree(remaining)))
                : message("session-end-revente");
            text = text + "\n" + line;
        }
        return text;
    }

    // Vérifie si le monde est dans la whitelist de la config
    private boolean isWorldWhitelisted(World world) {
        return whitelistWorlds.contains(world.getName());
    }

    /**
     * Renvoie le multiplicateur de boost basé sur la permission "shafktime.boost.X".
     * On parcourt toutes les permissions du joueur et on prend la valeur maximale.
     */
    private double getPlayerBoost(Player p) {
        double maxBoost = 0.0;
        for (org.bukkit.permissions.PermissionAttachmentInfo permInfo : p.getEffectivePermissions()) {
            String perm = permInfo.getPermission();
            if (perm.startsWith("shafktime.boost.")) {
                try {
                    double value = Double.parseDouble(perm.substring("shafktime.boost.".length()));
                    if (value > maxBoost) {
                        maxBoost = value;
                    }
                } catch (NumberFormatException ignored) {
                    // Ignorer les permissions mal formées
                }
            }
        }
        return 1.0 + maxBoost / 100.0;
    }

    // Formate le temps selon le pattern défini dans la config (ex: "{h}h:{m}m:{s}s")
    private String formatTime(long seconds) {
        String format = timeFormat;
        long h = seconds / 3600;
        long m = (seconds % 3600) / 60;
        long s = seconds % 60;
        return format.replace("{h}", String.format("%02d", h))
            .replace("{m}", String.format("%02d", m))
            .replace("{s}", String.format("%02d", s));
    }

    // -------------------- GESTION DES COMMANDES --------------------
    // Commandes : /shafktime check <joueur>, add, take, set, import, reload. Chaque sous-commande a sa permission
    // shafktime.admin.<nom> ; shafktime.admin les donne toutes.
    private static final List<String> SUBCOMMANDS = List.of("check", "add", "take", "set", "import", "reload");

    private boolean can(CommandSender sender, String sub) {
        return sender.hasPermission("shafktime.admin." + sub);
    }

    // Sous-commandes que l'expéditeur peut utiliser (import seulement en mode réseau)
    private List<String> allowedSubcommands(CommandSender sender) {
        List<String> result = new ArrayList<>();
        for (String sub : SUBCOMMANDS) {
            if (sub.equals("import") && network == null) continue;
            if (can(sender, sub)) result.add(sub);
        }
        return result;
    }

    // Une seule ligne d'usage, limitée aux sous-commandes permises
    private String usageLine(CommandSender sender) {
        List<String> allowed = allowedSubcommands(sender);
        if (allowed.isEmpty()) {
            return message("no-permission");
        }
        return message("admin-usage").replace("{commands}", String.join("|", allowed));
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String subCmd = args.length == 0 ? "" : args[0].toLowerCase(Locale.ROOT);
        // Entrée des joueurs : le bouton « Temps AFK » du menu de /money lance cette sous-commande, qui n'est pas listée
        if (subCmd.equals("revendre")) {
            if (!(sender instanceof Player joueur)) {
                sender.sendMessage(message("revente-joueur"));
            } else if (!joueur.hasPermission("shafktime.revendre")) {
                sender.sendMessage(message("no-permission"));
            } else {
                revente.ouvrir(joueur);
            }
            return true;
        }
        if (!SUBCOMMANDS.contains(subCmd)) {
            sender.sendMessage(usageLine(sender));
            return true;
        }
        if (!can(sender, subCmd)) {
            sender.sendMessage(message("no-permission"));
            return true;
        }
        String usageMsg = usageLine(sender);
        String playerNotOnline = message("player-not-online");
        String timeInvalid = message("time-invalid");
        String commandUnknown = message("command-unknown");
        // La console (votes, boxes, quêtes) en lance des centaines par jour : pas de compte rendu, seulement les erreurs
        boolean console = (sender instanceof org.bukkit.command.ConsoleCommandSender || sender instanceof org.bukkit.command.RemoteConsoleCommandSender);
        String addedMsg = message("added");
        String takenMsg = message("taken");
        String setMsg = message("set");
        String checkMsg = message("check");

        if (subCmd.equals("reload")) {
            reloadAll(sender);
            return true;
        }
        if (subCmd.equals("import")) {
            if (args.length == 1) {
                importPlayersFile(sender);
            } else {
                sender.sendMessage(usageMsg);
            }
            return true;
        }
        if (args.length < 2) {
            sender.sendMessage(usageMsg);
            return true;
        }
        Player target = Bukkit.getPlayerExact(args[1]);
        if (target == null) {
            if (network != null && forwardToOtherServer(sender, subCmd, args, usageMsg, timeInvalid, commandUnknown, checkMsg)) {
                return true;
            }
            sender.sendMessage(playerNotOnline);
            return true;
        }
        UUID uuid = target.getUniqueId();
        if (network != null && pending.contains(uuid)) {
            sender.sendMessage(message("loading").replace("{player}", target.getName()));
            return true;
        }
        if (subCmd.equals("check")) {
            sender.sendMessage(checkMsg.replace("{time}", formatTime(liveBalance(uuid))).replace("{player}", target.getName()));
        } else if (args.length < 3) {
            sender.sendMessage(usageMsg);
            return true;
        } else {
            long amount = parseTime(args[2]);
            if (amount < 0) {
                sender.sendMessage(timeInvalid);
                return true;
            }
            modifierTemps(target, subCmd, amount);
            writeThrough(uuid);
            if (!console) {
                String done = switch (subCmd) {
                    case "add" -> addedMsg;
                    case "take" -> takenMsg;
                    default -> setMsg;
                };
                sender.sendMessage(done.replace("{time}", formatTime(amount)).replace("{player}", target.getName()));
            }
        }
        return true;
    }

    // add, take et set : le calcul et l'écriture du nouveau temps se font d'un seul geste sous le verrou des soldes
    private void modifierTemps(Player target, String mode, long amount) {
        UUID uuid = target.getUniqueId();
        boolean demarrer;
        synchronized (soldes) {
            AfkSession session = activeSessions.get(uuid);
            long courant = session != null ? session.remainingBalance : afkBalances.getOrDefault(uuid, 0L);
            long nouveau = switch (mode) {
                case "add" -> courant > Long.MAX_VALUE - amount ? Long.MAX_VALUE : courant + amount;
                case "take" -> Math.max(0, courant - amount);
                default -> amount;
            };
            fixerSolde(uuid, session, nouveau);
            demarrer = session == null && nouveau > 0 && !mode.equals("take");
        }
        if (demarrer && isWorldWhitelisted(target.getWorld())) {
            startSession(target);
        }
    }

    // Mode réseau : écrit tout de suite en base le temps d'un joueur de ce serveur après une commande d'administration
    private void writeThrough(UUID uuid) {
        if (network != null) {
            network.save(Map.of(uuid, liveBalance(uuid)));
        }
    }

    /**
     * Mode réseau : la commande vise un joueur connecté sur un autre serveur. add, take et set y sont exécutés,
     * là où se trouve sa session ; check lit la base (la valeur peut retarder de la durée de la sauvegarde automatique).
     *
     * @return vrai si le joueur est sur un autre serveur (la commande est traitée ou refusée)
     */
    private boolean forwardToOtherServer(CommandSender sender, String subCmd, String[] args, String usageMsg,
                                         String timeInvalid, String commandUnknown, String checkMsg) {
        NetworkLink link = network.link();
        Optional<NetworkLink.Remote> found = link.find(args[1]).filter(r -> !r.server().equalsIgnoreCase(link.serverName()));
        if (found.isEmpty()) {
            return false;
        }
        NetworkLink.Remote remote = found.get();
        if (subCmd.equals("check")) {
            network.read(remote.uuid(), seconds -> {
                if (seconds == null) {
                    sender.sendMessage(message("database-error"));
                } else {
                    sender.sendMessage(checkMsg.replace("{time}", formatTime(seconds)).replace("{player}", remote.name()));
                }
            });
            return true;
        }
        if (!subCmd.equals("add") && !subCmd.equals("take") && !subCmd.equals("set")) {
            sender.sendMessage(commandUnknown);
            return true;
        }
        if (args.length < 3) {
            sender.sendMessage(usageMsg);
            return true;
        }
        if (parseTime(args[2]) < 0) {
            sender.sendMessage(timeInvalid);
            return true;
        }
        link.runFor(remote.name(), "shafktime " + subCmd + " " + remote.name() + " " + args[2]);
        sender.sendMessage(message("forwarded").replace("{player}", remote.name()).replace("{server}", remote.server()));
        return true;
    }

    // /shafktime import : copie les temps de players.yml dans la base du réseau, sans rien écraser
    private void importPlayersFile(CommandSender sender) {
        if (network == null) {
            sender.sendMessage(message("import-no-network"));
            return;
        }
        Map<UUID, Long> balances = new HashMap<>();
        if (playersConfig.isConfigurationSection("players")) {
            for (String key : playersConfig.getConfigurationSection("players").getKeys(false)) {
                try {
                    balances.put(UUID.fromString(key), playersConfig.getLong("players." + key + ".afkTime", 0));
                } catch (IllegalArgumentException e) {
                    getLogger().warning("UUID invalide dans players.yml: " + key);
                }
            }
        }
        network.importBalances(balances, result -> sender.sendMessage(result == null
            ? message("import-failed")
            : message("import-done").replace("{imported}", String.valueOf(result[0])).replace("{present}", String.valueOf(result[1]))));
    }

    /**
     * /shafktime reload : relit config.yml (réglages, bossbar, actionbar) et messages.yml. Les deux fichiers sont lus
     * à part et vérifiés d'abord : si l'un est illisible, rien ne change. players.yml et la base ne sont ni relus
     * ni écrits ; la section reseau demande un redémarrage.
     */
    private void reloadAll(CommandSender sender) {
        YamlConfiguration fresh;
        try {
            fresh = readConfig();
        } catch (IOException | InvalidConfigurationException e) {
            reloadFailed(sender, "config.yml", e);
            return;
        }
        YamlConfiguration freshMessages;
        try {
            freshMessages = readMessages(fresh);
        } catch (IOException | InvalidConfigurationException e) {
            reloadFailed(sender, "messages.yml", e);
            return;
        }
        configFile = fresh;
        messages = freshMessages;
        loadSettings();
        scheduleAutosave();
        sender.sendMessage(message("reload-ok"));
    }

    private void reloadFailed(CommandSender sender, String file, Exception error) {
        String detail = errorText(error);
        getLogger().warning("Rechargement annulé, " + file + " illisible : " + detail);
        sender.sendMessage(message("reload-error").replace("{file}", file).replace("{error}", detail));
    }

    // Complétion d'onglets, limitée aux sous-commandes que l'expéditeur peut utiliser
    @Override
    public List<String> onTabComplete(CommandSender sender, Command command, String alias, String[] args) {
        if (args.length == 1) {
            String start = args[0].toLowerCase(Locale.ROOT);
            return allowedSubcommands(sender).stream().filter(sub -> sub.startsWith(start)).toList();
        }
        String sub = args[0].toLowerCase(Locale.ROOT);
        if (!SUBCOMMANDS.contains(sub) || !can(sender, sub)) {
            return List.of();
        }
        boolean hasTarget = sub.equals("check") || sub.equals("add") || sub.equals("take") || sub.equals("set");
        if (hasTarget && args.length == 2) {
            // null : le serveur propose les noms des joueurs en ligne
            return null;
        }
        if (hasTarget && !sub.equals("check") && args.length == 3) {
            return Arrays.asList("5s", "5m", "1h", "1d");
        }
        return List.of();
    }

    private static final Pattern TIME_PATTERN = Pattern.compile("^(\\d+)([smhd])$");

    // Analyse une durée (ex : "5s", "10m", "2h", "1d")
    static long parseTime(String input) {
        Matcher matcher = TIME_PATTERN.matcher(input);
        if (!matcher.find()) return -1;
        try {
            long time = Long.parseLong(matcher.group(1));
            return switch (matcher.group(2)) {
                case "s" -> time;
                case "m" -> Math.multiplyExact(time, 60L);
                case "h" -> Math.multiplyExact(time, 3600L);
                case "d" -> Math.multiplyExact(time, 86400L);
                default -> -1L;
            };
        } catch (NumberFormatException | ArithmeticException e) {
            // Trop grand pour un long : même réponse qu'un format invalide
            return -1;
        }
    }

    // -------------------- CLASSES INTERNES --------------------

    // Gère une session AFK active pour un joueur. Les compteurs (temps restant, durée, gain) ne changent que sous le
    // verrou des soldes : la tâche de la session, la revente et les commandes d'administration les touchent chacune
    // depuis son propre fil.
    private class AfkSession {
        private final Player player;
        private long sessionSeconds = 0;
        private double moneyEarned = 0.0;
        private long remainingBalance;
        private boolean ended = false;
        private volatile BukkitTask task;
        private final double boostMultiplier;
        // Arrondi le boost pour éviter les problèmes d'imprécision
        private final int boostPercentage;
        private BossBar bossBar;

        public AfkSession(Player player, long balance, double boostMultiplier) {
            this.player = player;
            this.remainingBalance = balance;
            this.boostMultiplier = boostMultiplier;
            this.boostPercentage = (int) Math.round((boostMultiplier - 1.0) * 100);
        }

        public void start() {
            if (bossbarEnabled) {
                bossBar = Bukkit.createBossBar(bossbarMessage, bossbarColor, bossbarStyle);
                bossBar.addPlayer(player);
            }
            // Démarrer la tâche de mise à jour du timer et des messages chaque seconde
            BukkitTask started = Bukkit.getScheduler().runTaskTimer(SHAFKTime.this, () -> {
                if (!isWorldWhitelisted(player.getWorld())) {
                    endSession();
                    return;
                }
                long restant;
                long duree;
                double gagne;
                boolean fini = false;
                synchronized (soldes) {
                    if (ended) {
                        return;
                    }
                    if (remainingBalance > 0) {
                        remainingBalance--;
                        sessionSeconds++;
                        moneyEarned += moneyPerSecond * boostMultiplier;
                    } else {
                        fini = true;
                    }
                    restant = remainingBalance;
                    duree = sessionSeconds;
                    gagne = moneyEarned;
                }
                if (fini) {
                    endSession();
                    return;
                }
                updateDisplay(restant, duree, gagne);
            }, 20L, 20L);
            task = started;
            synchronized (soldes) {
                if (ended) {
                    // terminée pendant son démarrage (départ du joueur) : la tâche et la barre ne servent plus
                    started.cancel();
                    if (bossBar != null) {
                        bossBar.removeAll();
                    }
                }
            }
        }

        /**
         * Met à jour l'actionbar et la bossbar avec le temps restant, l'argent gagné et le boost.
         */
        private void updateDisplay(long restant, long duree, double gagne) {
            if (actionbarEnabled) {
                String actionMsg = actionbarMessage;
                actionMsg = actionMsg.replace("{time}", formatTime(restant))
                    .replace("{money}", montant(gagne))
                    .replace("{boost}", String.valueOf(boostPercentage));
                player.sendActionBar(actionMsg);
            }
            BossBar barre = bossBar;
            if (barre != null) {
                String updatedMsg = bossbarMessage;
                updatedMsg = updatedMsg.replace("{time}", formatTime(restant))
                    .replace("{money}", montant(gagne))
                    .replace("{boost}", String.valueOf(boostPercentage));
                barre.setTitle(updatedMsg);
                double progress = (double) restant / Math.max(1, duree + restant);
                barre.setProgress(Math.max(0.0, Math.min(1.0, progress)));
            }
        }

        public void endSession() {
            long restant;
            long duree;
            double gagne;
            UUID uuid = player.getUniqueId();
            synchronized (soldes) {
                // une seule fin par session : le départ du joueur et la tâche peuvent arriver en même temps
                if (ended) {
                    return;
                }
                ended = true;
                activeSessions.remove(uuid, this);
                // Si du temps reste, on le remet dans afkBalances
                if (remainingBalance > 0) {
                    afkBalances.put(uuid, remainingBalance);
                } else {
                    afkBalances.remove(uuid);
                }
                restant = remainingBalance;
                duree = sessionSeconds;
                gagne = moneyEarned;
            }
            BukkitTask tache = task;
            if (tache != null) {
                tache.cancel();
            }
            BossBar barre = bossBar;
            if (barre != null) {
                barre.removeAll();
            }

            if (gagne > 0) {
                economy.depositPlayer(player, gagne);
            }
            if (duree >= minSession) {
                if (player.isOnline()) {
                    player.sendMessage(sessionEndMessage(duree, gagne, boostPercentage, restant));
                } else {
                    offlineSessions.put(uuid, new OfflineSessionData(duree, gagne, boostPercentage, restant));
                }
            }
            // La sauvegarde du fichier sera effectuée par l'autosave ou dans onDisable()
        }
    }

    // Données de session à notifier lors de la reconnexion
    private class OfflineSessionData {
        long sessionSeconds;
        double moneyEarned;
        int boostPercentage;
        long remaining;

        public OfflineSessionData(long sessionSeconds, double moneyEarned, int boostPercentage, long remaining) {
            this.sessionSeconds = sessionSeconds;
            this.moneyEarned = moneyEarned;
            this.boostPercentage = boostPercentage;
            this.remaining = remaining;
        }
    }

    /** Montant entier avec espace des milliers, comme Essentials sur SkyHand : « 1 500 ». */
    private static String montant(double valeur) {
        return String.format(java.util.Locale.ROOT, "%,d", (long) valeur).replace(',', ' ');
    }
}
