package fr.echecs.lunettes;

/**
 * Réglages des améliorations du suivi. Les valeurs par défaut sont celles de l'appli ; sur ordinateur (simulation),
 * chacune peut être changée par une variable d'environnement EL_NOM (1 = oui, 0 = non, ou un nombre) pour comparer.
 */
public final class Reglages {
    private Reglages() {}

    private static String env(String n) {
        try {
            return System.getenv("EL_" + n);
        } catch (Throwable t) {
            return null;
        }
    }

    static boolean oui(String n, boolean d) {
        String v = env(n);
        return v == null ? d : v.equals("1");
    }

    static double nombre(String n, double d) {
        String v = env(n);
        if (v == null) return d;
        try {
            return Double.parseDouble(v);
        } catch (NumberFormatException e) {
            return d;
        }
    }

    /** Les cases hors du cadre de l'image ne comptent pas : on garde ce qu'on savait d'elles (mémoire). */
    public static final boolean HORS_CHAMP = oui("HORS_CHAMP", true);
    /** Décalage de départ (en cases, vers la caméra) du pied estimé des pièces. Mesuré sur tes vidéos : ~0,18. */
    public static final double DECAL_DEPART = nombre("DECAL", 0.18);
    /** Le décalage se règle tout seul pendant la partie (d'après les pièces dont on connaît la case). */
    public static final boolean DECAL_AUTO = oui("DECAL_AUTO", true);
    /**
     * Quand le plateau est en partie hors du cadre, le quadrillage trouvé peut être décalé d'une ou deux cases :
     * j'essaie les décalages et je garde celui qui colle à la partie que j'ai en tête.
     */
    public static final boolean FENETRE = oui("FENETRE", true);
    /** Le suivi par hypothèses peut remplacer mon dernier conseil par le coup que tu as vraiment joué (+ la réponse). */
    public static final boolean REMPLACE_CONSEIL = oui("REMPLACE_CONSEIL", true);
    /**
     * Main devant l'échiquier = baisse soudaine du nombre de pièces vues (par rapport aux images d'avant), et pas « moins
     * de pièces que dans la partie » (certaines ne sont jamais vues depuis cet angle). Et jamais de relecture complète
     * d'une image à qui il manque des pièces quand j'ai la partie en mémoire.
     */
    public static final boolean MAIN_RELATIVE = oui("MAIN_RELATIVE", true);
    /** Un coup peut aussi être reconnu par la preuve accumulée sur plusieurs images (case vidée + meilleur sur la durée). */
    public static final boolean CUMUL = oui("CUMUL", true);
    /** J'ai vu le coup adverse en retard et tu as déjà joué le coup que j'allais te donner : je le prends sans le redemander. */
    public static final boolean DEJA_JOUE = oui("DEJA_JOUE", true);
    /** Une pièce adverse est partie de sa case mais je vois mal où elle est arrivée : après ~6 images, je prends l'arrivée la plus logique. */
    public static final boolean ARRIVEE_PROBABLE = oui("ARRIVEE_PROBABLE", true);
    /** Un coup adverse annulé une fois n'est plus accepté que sur lecture nette ou longue confirmation. */
    public static final boolean REFUTES = oui("REFUTES", true);
    /** Si ma partie en mémoire est fausse, la version du suivi qui colle nettement mieux la remplace après 6 lectures. */
    public static final boolean REECRITURE = oui("REECRITURE", true);
    /** Une case vide derrière une pièce plus proche (dans sa boîte) = « je ne sais pas », pas « vide ». */
    public static final boolean MASQUES = oui("MASQUES", true);
    /** Le suivi par hypothèses n'ajoute un coup adverse que si l'image colle nettement, jamais juste après une annulation. */
    public static final boolean RECALAGE_STRICT = oui("RECALAGE_STRICT", true);
    /** Un coup adverse qui défait exactement son coup d'avant = son coup d'avant était faux : je l'enlève, pas de 2e conseil. */
    public static final boolean FAUX_INVERSE = oui("FAUX_INVERSE", true);
    /** Ton coup différent de mon conseil : écart 1 au plus (0 pour une prise) et 3 lectures. */
    public static final boolean AUTRE_STRICT = oui("AUTRE_STRICT", true);
    /** « Relire le plateau » pendant une partie : je garde l'échiquier suivi et je recale ma mémoire sur les couleurs vues. */
    public static final boolean RELIRE_SUIVI = oui("RELIRE_SUIVI", true);
    /** Partie finie (mat/pat) : relancer l'appli ou « Relire le plateau » démarre une nouvelle partie. */
    public static final boolean FIN_NOUVELLE = oui("FIN_NOUVELLE", true);
    /** Coup adverse peu net : refusé tant que des lectures nettes montrent encore « rien n'a bougé » (même après une longue attente). */
    public static final boolean IMMOBILE = oui("IMMOBILE", true);
    /** Repérage du plateau hors partie : les pièces prises posées à côté n'empêchent plus de trouver l'échiquier. */
    public static final boolean PRISES_A_COTE = oui("PRISES_A_COTE", true);
    /** Reprendre une partie en cours (peu de pièces sur l'échiquier) : plus besoin de 10 pièces de chaque camp. */
    public static final boolean REPRISE_MILIEU = oui("REPRISE_MILIEU", true);
    /** Stockfish bloqué par une position impossible : relancé au bout de 8 s au lieu de figer l'appli. */
    public static final boolean MOTEUR_GARDE = oui("MOTEUR_GARDE", true);
    /** Lecture de l'échiquier refusée si la position est impossible (pion sur la 1re/8e rangée, rois collés…). */
    public static final boolean POSITION_POSSIBLE = oui("POSITION_POSSIBLE", true);
    /** Reprise d'une partie par relecture : chaque pièce doit avoir le même type sur 70 % d'au moins 6 images. */
    public static final boolean REPRISE_SURE = oui("REPRISE_SURE", true);
    /** Aller-retour d'une pièce adverse : je ne le prends pour une erreur que si le coup d'avant était validé de justesse, et jamais pour sortir d'un échec. */
    public static final boolean INVERSE_PRUDENT = oui("INVERSE_PRUDENT", true);
    /** Roque presque aussi probable qu'un coup de la tour depuis son coin : je choisis le roque. */
    public static final boolean ROQUE_PREFERE = oui("ROQUE_PREFERE", true);
    /** Partie reprise par relecture : si un coup ne s'explique pas, j'essaie de changer le type d'une pièce adverse mal lue. */
    public static final boolean RETYPER = oui("RETYPER", true);
    /** Reprise par relecture : je dis les pièces lues (hors pions) pour que tu vérifies. */
    public static final boolean DIRE_PIECES = oui("DIRE_PIECES", true);
    /** « Rien n'a bougé » ne compte que s'il colle strictement mieux que le meilleur coup (une égalité = pièce cachée). */
    public static final boolean CALME_STRICT = oui("CALME_STRICT", true);
    /** Coup deviné sur plusieurs images : refusé aussi si des lectures récentes montrent que rien n'a bougé. */
    public static final boolean IMMOBILE_DEVINE = oui("IMMOBILE_DEVINE", true);
    /** Pièce partie mais arrivée invisible : si une seule case d'arrivée reste possible (les autres vues vides), je la prends. */
    public static final boolean ARRIVEE_CACHEE = oui("ARRIVEE_CACHEE", true);
    /** Couleur d'une pièce en partie cachée par une pièce plus proche : je regarde aussi le haut de sa boîte. */
    public static final boolean COULEUR_HAUT = oui("COULEUR_HAUT", true);
    /** (simulation) détail des preuves accumulées dans le journal. */
    public static final boolean DEBUG_CUMUL = oui("DEBUG_CUMUL", false);
}
