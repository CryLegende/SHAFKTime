<div align="center">

<img src="assets/logo.png" alt="SkyHand" width="140">

# SHAFKTime

*Rapporte des SHCoins pour le temps passé AFK dans les mondes autorisés, avec bossbar, boosts par permission et revente du temps en réserve.*

<img src="https://img.shields.io/badge/Paper-26.3-f2a900?style=for-the-badge" alt="Paper 26.3"> <img src="https://img.shields.io/badge/Java-25-e76f00?style=for-the-badge" alt="Java 25"> <img src="https://img.shields.io/badge/SkyHand-Opale-3aa655?style=for-the-badge" alt="SkyHand Opale">

</div>

---

## Présentation

Rapporte des SHCoins pour le temps passé AFK dans les mondes autorisés, avec bossbar, boosts par permission et revente du temps en réserve.

Utilisé sur : **Opale**.

## Dépendances

- Obligatoires : `Vault`
- Optionnelles : `SHNetwork` (mode réseau), `PlaceholderAPI` (placeholders), `SHLogs` (journal des reventes)

## Revente du temps AFK

Le temps AFK en réserve (votes, boxes, récompenses) se vide au spawn contre des SHCoins. Un joueur peut aussi le **revendre** au taux `revente.taux` (la moitié par défaut) du gain de base, c'est-à-dire secondes × `money-per-second`, sans le boost, arrondi à la pièce entière vers le bas.

- Le bouton « Temps AFK » du menu de `/money` (SHMoney) lance `/shafktime revendre`, qui ouvre le menu de revente : les durées de `revente.choix` que la réserve couvre, puis « Tout », chacune avec ce qu'elle rapporte.
- Un clic sur une durée ouvre la confirmation, qui montre une dernière fois ce que le joueur reçoit. Le bouton Confirmer ne répond qu'après `revente.menu.delai-confirmation-ms`, et une confirmation ne vend qu'une fois.
- Le temps est retiré de la réserve d'un seul geste, avant le paiement par Vault, et remis si le paiement échoue : le même temps ne peut pas être vendu deux fois, même avec une session AFK qui le consomme au même moment, en mode réseau, ou si le joueur part en pleine vente. La base du réseau (ou `players.yml`) est écrite tout de suite après chaque vente.
- Une vente fait l'objet d'une ligne dans SHLogs (`revente.journal`) et d'un message `Temps AFK • 1 h revendues • +7 200 SHCoins (/money)`. Dans le journal d'argent de SHMoney, le paiement se range dans une source à part avec la règle `regles-par-classe` de `sources.yml` sur la classe `org.Cry_Legende.sHAFKTime.Revente`.
- La fin d'une session AFK dit au joueur où revendre le temps qui lui reste.

Exemple de bouton pour le menu de `/money` (`plugins/SHMoney/menus.yml`, page `accueil`, objets) :

```yaml
    afk:
      case: 40
      icone: RED_BED
      nom: "&bTemps AFK"
      lore:
        - ""
        - "[si:%shafktime_reserve_secondes%]&b%shafktime_reserve% &7de temps AFK en réserve"
        - "[sinon:%shafktime_reserve_secondes%]&7Aucun temps AFK en réserve."
        - "[si:%shafktime_revente%]&a%shafktime_revente% SHCoins &7si vous le revendez"
        - ""
        - "&7Revendu à %shafktime_taux% % de ce qu'il"
        - "&7rapporte en restant au spawn."
        - ""
        - "&7&o(( Cliquez pour revendre ))"
      clic:
        - "[joueur] shafktime revendre"
```

Source du journal de SHMoney (`plugins/SHMoney/sources.yml`) : une entrée sous `sources`, et sa règle sous `regles-par-classe`.

```yaml
sources:
  afk-revente:
    nom: "Temps AFK revendu"
    icone: RED_BED

regles-par-classe:
  - plugin: SHAFKTime
    classe: org.Cry_Legende.sHAFKTime.Revente
    source: afk-revente
```

### Placeholders

Avec PlaceholderAPI :

| Placeholder | Valeur |
|---|---|
| `%shafktime_reserve%` | Temps AFK en réserve, session en cours comprise : « 2 h 13 min ». |
| `%shafktime_reserve_secondes%` | La même réserve en secondes. |
| `%shafktime_revente%` | Ce que toute la réserve rapporte à la revente, « 1 500 » ; 0 si elle est sous le minimum ou si la revente est coupée. |
| `%shafktime_taux%` | Le taux de revente en pourcents : « 50 ». |

## Mode réseau

Avec **SHNetwork** installé (et `reseau.actif: true`, valeur par défaut), plusieurs serveurs de jeu partagent le temps AFK :

- il est en MariaDB (table `shafktime` : `uuid`, `seconds`) au lieu de `players.yml` ;
- à la connexion, une fois que l'autre serveur a fini de sauvegarder le joueur, son temps est lu en base ;
- tant que le joueur est sur un serveur, la mémoire de ce serveur fait foi (la session AFK décompte en mémoire) ; la base reçoit sa valeur à chaque sauvegarde automatique, après chaque commande d'administration et à son départ, avant que l'autre serveur ne le lise ;
- `add`, `take` et `set` visant un joueur d'un autre serveur lui sont transmis et exécutés là où se trouve sa session ; `check` lit la base ;
- le temps déjà dans `players.yml` se copie une fois avec `/shafktime import` (rien n'est écrasé).

Les mondes autorisés (`whitelist-worlds`) n'existent que sur le serveur du spawn : les sessions AFK ne tournent que là. Le temps, lui, se remplit depuis n'importe quel serveur (votes, boutique), d'où la base partagée.

Sans SHNetwork, ou sans les clés `reseau` dans la configuration, le temps reste dans `players.yml`. Si la base est injoignable au démarrage, il reste en mode local. La table se crée toute seule, ou à la main avec `sql/schema.sql`.

## Commandes

Racine d'administration `/shafktime` (console comprise). Sans argument, elle rappelle les sous-commandes que l'on a le droit d'utiliser.

| Commande | Alias | Description | Permission |
|---|---|---|---|
| `/shafktime revendre` | — | Ouvre le menu de revente du temps AFK. Lancée par le bouton du menu de `/money` ; elle n'est ni dans l'aide ni dans la complétion. | `shafktime.revendre` |
| `/shafktime check <joueur>` | — | Temps AFK en réserve. | `shafktime.admin.check` |
| `/shafktime add <joueur> <durée>` | — | Ajoute du temps (`5s`, `10m`, `2h`, `1d`). | `shafktime.admin.add` |
| `/shafktime take <joueur> <durée>` | — | Retire du temps. | `shafktime.admin.take` |
| `/shafktime set <joueur> <durée>` | — | Fixe le temps. | `shafktime.admin.set` |
| `/shafktime import` | — | Mode réseau : copie les temps de `players.yml` dans la base, sans rien écraser. | `shafktime.admin.import` |
| `/shafktime reload` | — | Recharge `config.yml` et `messages.yml`. Un fichier illisible ne change rien : le message donne le fichier et l'erreur. `players.yml` n'est jamais relu, la section `reseau` demande un redémarrage. | `shafktime.admin.reload` |

`add`, `take`, `set` et `check` visent un joueur connecté. `add` est aussi lancé en console par les récompenses de vote, la boutique et les caisses.

## Permissions

| Permission | Description | Par défaut |
|---|---|---|
| `shafktime.revendre` | Revendre du temps AFK (`/shafktime revendre`). | `true` |
| `shafktime.admin` | Toute l'administration (parent de toutes les permissions `shafktime.admin.*`). | `op` |
| `shafktime.admin.check` | `/shafktime check`. | `op` |
| `shafktime.admin.add` | `/shafktime add`. | `op` |
| `shafktime.admin.take` | `/shafktime take`. | `op` |
| `shafktime.admin.set` | `/shafktime set`. | `op` |
| `shafktime.admin.import` | `/shafktime import`. | `op` |
| `shafktime.admin.reload` | `/shafktime reload`. | `op` |
| `shafktime.boost` | Permission de base pour appliquer un boost au gain (à utiliser avec le suffixe numérique, ex: shafktime.boost.20). | `true` |
| `shafktime.boost.<n>` | Gain majoré de n % (la plus grande valeur est retenue), par exemple `shafktime.boost.20`. Le boost ne compte pas dans la revente. | non déclarée |

## Configuration

Fichiers par défaut, avec des valeurs d'exemple. Cliquez sur un fichier pour l'ouvrir :

<pre>
plugins/SHAFKTime/
├── <a href="src/main/resources/config.yml">config.yml</a>     réglages du gain, mondes, bossbar et actionbar, revente, mode réseau
├── <a href="src/main/resources/messages.yml">messages.yml</a>   messages du plugin et textes du menu de revente
└── <a href="src/main/resources/players.yml">players.yml</a>    temps AFK de chaque joueur (données, créé par le plugin)
</pre>

Au premier démarrage, `messages.yml` est créé à partir des sections `messages` et `admin-messages` de l'ancien `config.yml` si elles existent, puis complété par les valeurs du jar. Ces sections ne sont plus lues ensuite. Le texte de la bossbar et celui de l'actionbar restent dans `config.yml`, avec leurs options d'affichage.

## Compilation

Java 25 et Maven :

```bash
mvn clean package
```

Le jar est généré dans `target/`.

---

<div align="center">

<sub>Développé par <b>Cry_Legende</b> pour le serveur <b>SkyHand</b> · Tous droits réservés</sub>

</div>
