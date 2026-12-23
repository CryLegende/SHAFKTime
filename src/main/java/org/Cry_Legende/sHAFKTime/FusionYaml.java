package org.Cry_Legende.sHAFKTime;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.reader.UnicodeReader;

import java.io.ByteArrayInputStream;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Ajoute à un fichier YAML les options d'un autre (celui du jar) qui lui manquent, en recopiant leur texte et leurs
 * commentaires à côté des options voisines. Le reste du fichier n'est pas touché. Ne dépend que de SnakeYAML :
 * sert aussi bien sur Paper que sur Velocity.
 * <p>
 * Les sections de contenu (listes de caisses, de récompenses…) passées dans {@code contenus} ne reçoivent jamais les
 * entrées d'exemple du jar. Un segment {@code *} vaut n'importe quelle clé ({@code caisses.*.recompenses}).
 * <p>
 * Le résultat est contrôlé avant d'être rendu : toutes les valeurs d'avant sont identiques et chaque ajout vaut sa
 * valeur du jar. Sinon rien n'est ajouté et {@link Resultat#erreur} dit pourquoi.
 */
public final class FusionYaml {

    private FusionYaml() {
    }

    /** Résultat d'une fusion : le texte complété, les chemins ajoutés, ou la raison d'un refus. */
    public static final class Resultat {
        public final String texte;
        public final List<String> ajouts;
        public final String erreur;

        Resultat(String texte, List<String> ajouts, String erreur) {
            this.texte = texte;
            this.ajouts = ajouts;
            this.erreur = erreur;
        }
    }

    private record Insertion(int ligne, int ordre, List<String> lignes) {
    }

    /**
     * Lecteur à donner à SnakeYAML pour un texte déjà en mémoire. SnakeYAML 2.3 lit par tranches de 1024 caractères et
     * échoue quand un émoji (deux caractères) est coupé au bout d'une tranche ; lu en octets UTF-8, il ne l'est jamais.
     */
    public static Reader lecteur(String texte) {
        return new UnicodeReader(new ByteArrayInputStream(texte.getBytes(StandardCharsets.UTF_8)));
    }

    /** Ajoute à {@code serveur} (texte du fichier du serveur) les options de {@code jar} qui lui manquent. */
    public static Resultat completer(String serveur, String jar, List<String> contenus) {
        String nl = serveur.contains("\r\n") ? "\r\n" : "\n";
        if (!jar.isEmpty() && jar.charAt(0) == '﻿') {
            jar = jar.substring(1);
        }
        List<String> lignesServeur = new ArrayList<>(Arrays.asList(serveur.split("\\R", -1)));
        List<String> lignesJar = Arrays.asList(jar.split("\\R", -1));

        Node racineServeur;
        Node racineJar;
        try {
            racineServeur = yaml().compose(lecteur(serveur));
            racineJar = yaml().compose(lecteur(jar));
        } catch (RuntimeException e) {
            return new Resultat(serveur, List.of(), "lecture : " + e.getMessage());
        }
        if (!(racineJar instanceof MappingNode mj)) {
            return new Resultat(serveur, List.of(), null);
        }
        if (racineServeur != null && !(racineServeur instanceof MappingNode)) {
            return new Resultat(serveur, List.of(), "le fichier n'est pas une suite d'options");
        }

        List<Insertion> insertions = new ArrayList<>();
        List<String> ajouts = new ArrayList<>();
        List<List<String>> chemins = new ArrayList<>();
        parcourir(mj, (MappingNode) racineServeur, new ArrayList<>(), lignesJar, lignesServeur, contenus,
                insertions, ajouts, chemins);
        if (insertions.isEmpty()) {
            return new Resultat(serveur, List.of(), null);
        }

        // Du bas vers le haut pour que les numéros de ligne restent justes ; à la même ligne, l'ordre du jar.
        insertions.sort((a, b) -> a.ligne != b.ligne ? Integer.compare(b.ligne, a.ligne) : Integer.compare(b.ordre, a.ordre));
        for (Insertion ins : insertions) {
            lignesServeur.addAll(ins.ligne, ins.lignes);
        }
        String texte = String.join(nl, lignesServeur);

        // Contrôle : tout ce qui existait garde sa valeur, chaque ajout vaut la valeur du jar.
        try {
            Object avant = yaml().load(lecteur(serveur));
            Object apres = yaml().load(lecteur(texte));
            Object attendu = copie(avant == null ? new LinkedHashMap<>() : avant);
            Object valeursJar = yaml().load(lecteur(jar));
            for (List<String> chemin : chemins) {
                poser(attendu, valeursJar, chemin);
            }
            if (!Objects.equals(attendu, apres)) {
                return new Resultat(serveur, List.of(), "contrôle après ajout différent, fichier laissé tel quel");
            }
        } catch (RuntimeException e) {
            return new Resultat(serveur, List.of(), "contrôle : " + e.getMessage());
        }
        return new Resultat(texte, ajouts, null);
    }

    private static void parcourir(MappingNode jar, MappingNode serveur, List<String> chemin, List<String> lignesJar,
                                  List<String> lignesServeur, List<String> contenus, List<Insertion> insertions,
                                  List<String> ajouts, List<List<String>> chemins) {
        if (estContenu(chemin, contenus)) {
            return;
        }
        if (serveur != null && serveur.getFlowStyle() == DumperOptions.FlowStyle.FLOW) {
            return;
        }
        List<NodeTuple> tuplesJar = jar.getValue();
        for (int i = 0; i < tuplesJar.size(); i++) {
            NodeTuple t = tuplesJar.get(i);
            if (!(t.getKeyNode() instanceof ScalarNode cle)) {
                continue;
            }
            List<String> sous = new ArrayList<>(chemin);
            sous.add(cle.getValue());
            NodeTuple present = serveur == null ? null : chercher(serveur, cle.getValue());
            if (present != null) {
                if (t.getValueNode() instanceof MappingNode mj && present.getValueNode() instanceof MappingNode ms
                        && mj.getFlowStyle() == DumperOptions.FlowStyle.BLOCK) {
                    parcourir(mj, ms, sous, lignesJar, lignesServeur, contenus, insertions, ajouts, chemins);
                }
                continue;
            }
            if (serveur == null || serveur.getValue().isEmpty() || estContenu(sous, contenus)) {
                continue;
            }
            Insertion ins = placer(tuplesJar, i, serveur, lignesJar, lignesServeur);
            if (ins != null) {
                insertions.add(new Insertion(ins.ligne(), insertions.size(), ins.lignes()));
                ajouts.add(String.join(".", sous));
                chemins.add(sous);
            }
        }
    }

    private static boolean estContenu(List<String> chemin, List<String> contenus) {
        for (String c : contenus) {
            String[] parts = c.split("\\.");
            if (parts.length > chemin.size()) {
                continue;
            }
            boolean ok = true;
            for (int i = 0; i < parts.length && ok; i++) {
                ok = parts[i].equals("*") || parts[i].equals(chemin.get(i));
            }
            if (ok) {
                return true;
            }
        }
        return false;
    }

    private static NodeTuple chercher(MappingNode m, String cle) {
        for (NodeTuple t : m.getValue()) {
            if (t.getKeyNode() instanceof ScalarNode s && s.getValue().equals(cle)) {
                return t;
            }
        }
        return null;
    }

    /** Bloc de l'option {@code tuplesJar[i]} (commentaires compris), ré-indenté et placé près de ses voisines. */
    private static Insertion placer(List<NodeTuple> tuplesJar, int i, MappingNode serveur, List<String> lignesJar,
                                    List<String> lignesServeur) {
        NodeTuple t = tuplesJar.get(i);
        int debutCle = t.getKeyNode().getStartMark().getLine();
        int retraitJar = t.getKeyNode().getStartMark().getColumn();
        int debut = debutCommentaires(lignesJar, debutCle, retraitJar);
        int fin = derniereLigne(lignesJar, t.getValueNode(), debutCle);
        if (serveur.getValue().isEmpty()) {
            return null;
        }
        int retraitServeur = serveur.getValue().get(0).getKeyNode().getStartMark().getColumn();

        List<String> bloc = new ArrayList<>();
        if (debut > 0 && lignesJar.get(debut - 1).isBlank()) {
            bloc.add("");
        }
        for (int l = debut; l <= fin; l++) {
            String ligne = lignesJar.get(l);
            if (ligne.isBlank()) {
                bloc.add("");
                continue;
            }
            int retrait = retrait(ligne);
            if (retrait < retraitJar) {
                return null;
            }
            bloc.add(" ".repeat(retraitServeur) + ligne.substring(retraitJar));
        }

        // Après la voisine précédente du jar si le serveur l'a, sinon avant la suivante, sinon en fin de section.
        for (int j = i - 1; j >= 0; j--) {
            NodeTuple avant = tuplesJar.get(j);
            if (avant.getKeyNode() instanceof ScalarNode s) {
                NodeTuple ici = chercher(serveur, s.getValue());
                if (ici != null) {
                    int apres = derniereLigne(lignesServeur, ici.getValueNode(),
                            ici.getKeyNode().getStartMark().getLine());
                    return new Insertion(apres + 1, 0, bloc);
                }
            }
        }
        for (int j = i + 1; j < tuplesJar.size(); j++) {
            NodeTuple suivante = tuplesJar.get(j);
            if (suivante.getKeyNode() instanceof ScalarNode s) {
                NodeTuple ici = chercher(serveur, s.getValue());
                if (ici != null) {
                    int ligneCle = ici.getKeyNode().getStartMark().getLine();
                    int avantCle = debutCommentaires(lignesServeur, ligneCle,
                            ici.getKeyNode().getStartMark().getColumn());
                    return new Insertion(avantCle, 0, bloc);
                }
            }
        }
        NodeTuple derniere = serveur.getValue().get(serveur.getValue().size() - 1);
        int apres = derniereLigne(lignesServeur, derniere.getValueNode(), derniere.getKeyNode().getStartMark().getLine());
        return new Insertion(apres + 1, 0, bloc);
    }

    /** Première ligne du bloc de commentaires collé au-dessus de la clé (même retrait ou plus). */
    private static int debutCommentaires(List<String> lignes, int ligneCle, int retraitCle) {
        int l = ligneCle;
        while (l > 0) {
            String prec = lignes.get(l - 1);
            String nu = prec.strip();
            if (nu.startsWith("#") && retrait(prec) >= retraitCle) {
                l--;
            } else {
                break;
            }
        }
        return l;
    }

    /** Dernière ligne écrite d'une valeur, sans les lignes vides ni les commentaires qui la suivent. */
    private static int derniereLigne(List<String> lignes, Node valeur, int ligneCle) {
        Node n = valeur;
        while (true) {
            if (n instanceof MappingNode m && !m.getValue().isEmpty() && m.getFlowStyle() == DumperOptions.FlowStyle.BLOCK) {
                n = m.getValue().get(m.getValue().size() - 1).getValueNode();
            } else if (n instanceof SequenceNode s && !s.getValue().isEmpty() && s.getFlowStyle() == DumperOptions.FlowStyle.BLOCK) {
                n = s.getValue().get(s.getValue().size() - 1);
            } else {
                break;
            }
        }
        int fin = n.getEndMark().getLine();
        if (n.getEndMark().getColumn() == 0 && fin > n.getStartMark().getLine()) {
            fin--;
        }
        fin = Math.min(fin, lignes.size() - 1);
        while (fin > ligneCle) {
            String nu = lignes.get(fin).strip();
            if (nu.isEmpty() || nu.startsWith("#")) {
                fin--;
            } else {
                break;
            }
        }
        return Math.max(fin, ligneCle);
    }

    private static int retrait(String ligne) {
        int n = 0;
        while (n < ligne.length() && ligne.charAt(n) == ' ') {
            n++;
        }
        return n;
    }

    private static Yaml yaml() {
        LoaderOptions options = new LoaderOptions();
        options.setMaxAliasesForCollections(Integer.MAX_VALUE);
        options.setCodePointLimit(Integer.MAX_VALUE);
        return new Yaml(options);
    }

    @SuppressWarnings("unchecked")
    private static Object copie(Object o) {
        if (o instanceof Map<?, ?> m) {
            Map<Object, Object> c = new LinkedHashMap<>();
            m.forEach((k, v) -> c.put(k, copie(v)));
            return c;
        }
        if (o instanceof List<?> l) {
            List<Object> c = new ArrayList<>();
            l.forEach(v -> c.add(copie(v)));
            return c;
        }
        return o;
    }

    @SuppressWarnings("unchecked")
    private static void poser(Object attendu, Object jar, List<String> chemin) {
        Map<Object, Object> m = (Map<Object, Object>) attendu;
        Map<?, ?> j = (Map<?, ?>) jar;
        for (int i = 0; i < chemin.size() - 1; i++) {
            m = (Map<Object, Object>) m.get(cleReelle(m, chemin.get(i)));
            j = (Map<?, ?>) trouver(j, chemin.get(i));
        }
        Object cle = cleReelle(j, chemin.get(chemin.size() - 1));
        m.put(cle, copie(j.get(cle)));
    }

    // Les clés numériques (1:, 2:) sont des Integer pour SnakeYAML : on retrouve la clé d'origine par son texte.
    private static Object trouver(Map<?, ?> m, String cle) {
        for (Map.Entry<?, ?> e : m.entrySet()) {
            if (String.valueOf(e.getKey()).equals(cle)) {
                return e.getValue();
            }
        }
        return null;
    }

    private static Object cleReelle(Map<?, ?> m, String cle) {
        for (Object k : m.keySet()) {
            if (String.valueOf(k).equals(cle)) {
                return k;
            }
        }
        return cle;
    }

}
