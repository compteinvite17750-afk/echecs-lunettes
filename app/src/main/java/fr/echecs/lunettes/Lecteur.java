package fr.echecs.lunettes;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** Lecture de l'échiquier à partir des pièces détectées (logique pure, sans Android). */
public final class Lecteur {
    private Lecteur() {}

    public static final String FEN_DEPART = "rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1";
    private static final char[] TYPES = {'b', 'k', 'n', 'p', 'q', 'r'}; // ordre des classes du modèle

    /** Seuil de luminosité qui sépare les pièces blanches (claires) des noires (sombres). */
    public static double seuil(double[] lums) {
        int n = lums.length;
        if (n == 0) return 110;
        double[] s = lums.clone();
        Arrays.sort(s);
        double[] cum = new double[n + 1];
        for (int i = 0; i < n; i++) cum[i + 1] = cum[i] + s[i];
        double best = -1, seuil = 110, sep = 0;
        for (int k = 1; k < n; k++) {
            double m1 = cum[k] / k, m2 = (cum[n] - cum[k]) / (n - k);
            double v = (double) k * (n - k) * (m1 - m2) * (m1 - m2);
            if (v > best) {
                best = v;
                seuil = (s[k - 1] + s[k]) / 2;
                sep = m2 - m1;
            }
        }
        if (n < 2 || sep < 35) { // une seule couleur visible
            double moy = cum[n] / n;
            return moy > 110 ? -1 : 1000;
        }
        return seuil;
    }

    /**
     * Le pied estimé d'une pièce (dans sa boîte) tombe en moyenne un peu trop près de la caméra (~0,2 case sur tes
     * vidéos) : on le corrige avant de chercher sa case. Réglé tout seul pendant la partie (Jeu).
     */
    public static volatile double decal = Reglages.DECAL_DEPART;
    /** Taille (pixels) de l'image dans laquelle sont donnés les coins : sert à savoir quelles cases sont hors du cadre. */
    public static volatile int cadreW = 0, cadreH = 0;

    /** {axe, signe} : axe (0 = u, 1 = v) le long duquel on se rapproche de la caméra, et dans quel sens. */
    static int[] axeCamera(double[][] coins) {
        double[] hi = Coins.homographie(Coins.SQ, coins);
        if (hi == null) return new int[]{1, 1};
        double y0 = Coins.applique(hi, 4, 4)[1];
        double dU = Coins.applique(hi, 5, 4)[1] - y0;
        double dV = Coins.applique(hi, 4, 5)[1] - y0;
        if (Math.abs(dU) > Math.abs(dV)) return new int[]{0, dU >= 0 ? 1 : -1};
        return new int[]{1, dV >= 0 ? 1 : -1};
    }

    /** Coordonnées plateau (u, v, z) du pied, décalage vers la caméra corrigé. */
    static double[] uvPied(double[] versPlateau, int[] ax, double x, double y) {
        double[] uv = Coins.applique(versPlateau, x, y);
        if (ax[0] == 0) uv[0] -= ax[1] * decal; else uv[1] -= ax[1] * decal;
        return uv;
    }

    /**
     * Cases dont la pièce ne peut pas être vue parce qu'elle est hors du cadre de l'image (plateau coupé, tête tournée).
     * Elles ne comptent pas dans les comparaisons : on garde ce qu'on savait d'elles.
     */
    public static boolean[] horsChamp(double[][] coins) {
        boolean[] r = new boolean[64];
        int W = cadreW, H = cadreH;
        if (!Reglages.HORS_CHAMP || W <= 0 || H <= 0 || coins == null) return r;
        double[] hi = Coins.homographie(Coins.SQ, coins);
        if (hi == null) return r;
        int[] ax = axeCamera(coins);
        for (int s = 0; s < 64; s++) {
            double cu = s % 8 + 0.5, cv = s / 8 + 0.5;
            if (ax[0] == 0) cu += ax[1] * decal; else cv += ax[1] * decal;
            double[] p = Coins.applique(hi, cu, cv);
            double[] pu = Coins.applique(hi, cu + 0.5, cv);
            double[] pv = Coins.applique(hi, cu, cv + 0.5);
            double t = 2 * Math.max(Math.hypot(pu[0] - p[0], pu[1] - p[1]), Math.hypot(pv[0] - p[0], pv[1] - p[1]));
            if (p[2] <= 0 || Double.isNaN(p[0]) || p[0] < 0.35 * t || p[0] > W - 0.35 * t || p[1] > H - 0.3 * t || p[1] < 1.0 * t) r[s] = true;
        }
        return r;
    }

    /**
     * Cases « masquées » : le pied d'une pièce posée là tomberait dans la boîte d'une pièce vue plus près de la caméra.
     * Si on n'y voit rien, ça ne prouve pas qu'elle est vide (ex. pion a7 caché par la dame en a5).
     */
    public static boolean[] masques(double[][] coins, double[] xs, double[] ys, double[] ws, double[] hs) {
        boolean[] r = new boolean[64];
        if (!Reglages.MASQUES || coins == null) return r;
        double[] h = Coins.homographie(coins, Coins.SQ);
        double[] hi = Coins.homographie(Coins.SQ, coins);
        if (h == null || hi == null) return r;
        int[] ax = axeCamera(coins);
        int n = xs.length;
        int[] propre = new int[n];
        for (int i = 0; i < n; i++) propre[i] = caseDe(h, ax, xs[i], ys[i]);
        for (int s = 0; s < 64; s++) {
            double cu = s % 8 + 0.5, cv = s / 8 + 0.5;
            if (ax[0] == 0) cu += ax[1] * decal; else cv += ax[1] * decal;
            double[] p = Coins.applique(hi, cu, cv);
            if (p[2] <= 0 || Double.isNaN(p[0])) continue;
            for (int i = 0; i < n; i++) {
                if (propre[i] == s || ws[i] <= 0 || hs[i] <= 0) continue;
                if (Math.abs(p[0] - xs[i]) < 0.42 * ws[i] && p[1] < ys[i] - 0.08 * hs[i] && p[1] > ys[i] - 0.8 * hs[i]) {
                    r[s] = true;
                    break;
                }
            }
        }
        return r;
    }

    /** Case (0..63, ligne 0 = côté du fond) où se trouve le pied d'une pièce, ou -1 si hors de l'échiquier. */
    static int caseDe(double[] versPlateau, double x, double y) {
        return caseDe(versPlateau, new int[]{1, 0}, x, y);
    }

    static int caseDe(double[] versPlateau, int[] ax, double x, double y) {
        double[] uv = uvPied(versPlateau, ax, x, y);
        if (uv[2] <= 0) return -1;
        if (uv[0] < -0.3 || uv[0] > 8.3 || uv[1] < -0.3 || uv[1] > 8.3) return -1;
        int col = (int) Math.max(0, Math.min(7, Math.floor(uv[0])));
        int row = (int) Math.max(0, Math.min(7, Math.floor(uv[1])));
        return row * 8 + col;
    }

    /** Occupation des 64 cases : 0 vide, 1 blanc, 2 noir. */
    public static int[] occupation(double[][] coins, double[] xs, double[] ys, double[] lums) {
        int[] obs = new int[64];
        double[] h = Coins.homographie(coins, Coins.SQ);
        if (h == null) return obs;
        int[] ax = axeCamera(coins);
        int n = xs.length;
        int[] idx = new int[n];
        int k = 0;
        double[] l = new double[n];
        for (int i = 0; i < n; i++) {
            int c = caseDe(h, ax, xs[i], ys[i]);
            idx[i] = c;
            if (c >= 0) l[k++] = lums[i];
        }
        double s = seuil(Arrays.copyOf(l, k));
        for (int i = 0; i < n; i++) if (idx[i] >= 0 && obs[idx[i]] == 0) obs[idx[i]] = lums[i] > s ? 1 : 2;
        // case hors du cadre (et rien vu dessus) : -1 = « je ne sais pas », elle ne compte pas dans les comparaisons
        boolean[] hc = horsChamp(coins);
        for (int c = 0; c < 64; c++) if (hc[c] && obs[c] == 0) obs[c] = -1;
        return obs;
    }

    /** Cases (0 rien, 1 blanc, 2 noir) des détections faibles ; la couleur est jugée avec le seuil des pièces sûres. */
    public static int[] occupationFaible(double[][] coins, double[] lumsSures, double[] xs, double[] ys, double[] lums) {
        int[] o = new int[64];
        double[] h = Coins.homographie(coins, Coins.SQ);
        if (h == null) return o;
        int[] ax = axeCamera(coins);
        double s = seuil(lumsSures);
        for (int i = 0; i < xs.length; i++) {
            int c = caseDe(h, ax, xs[i], ys[i]);
            if (c >= 0 && o[c] == 0) o[c] = lums[i] > s ? 1 : 2;
        }
        return o;
    }

    /** Position complète (lettres FEN, majuscule = blanc) vue depuis la caméra : ligne 0 = côté du fond. */
    public static char[] lire(double[][] coins, double[] xs, double[] ys, double[] lums, int[] cls, double[] conf) {
        char[] b = new char[64];
        Arrays.fill(b, '.');
        double[] h = Coins.homographie(coins, Coins.SQ);
        if (h == null) return b;
        int[] ax = axeCamera(coins);
        int n = xs.length;
        int[] idx = new int[n];
        double[] l = new double[n];
        int k = 0;
        for (int i = 0; i < n; i++) {
            idx[i] = caseDe(h, ax, xs[i], ys[i]);
            if (idx[i] >= 0) l[k++] = lums[i];
        }
        double s = seuil(Arrays.copyOf(l, k));
        double[] meilleur = new double[64];
        for (int i = 0; i < n; i++) {
            int c = idx[i];
            if (c < 0 || cls[i] < 0 || cls[i] > 5) continue;
            if (b[c] != '.' && conf[i] <= meilleur[c]) continue;
            char t = TYPES[cls[i]];
            b[c] = lums[i] > s ? Character.toUpperCase(t) : t;
            meilleur[c] = conf[i];
        }
        return b;
    }

    public static char[] tourne180(char[] b) {
        char[] r = new char[64];
        for (int i = 0; i < 64; i++) r[63 - i] = b[i];
        return r;
    }

    /** Positif si les blancs sont plutôt en bas (lignes 4 à 7) et les noirs en haut : orientation standard. */
    public static int scoreOrientation(char[] b) {
        int s = 0;
        for (int i = 0; i < 64; i++) {
            if (b[i] == '.') continue;
            boolean blanc = Character.isUpperCase(b[i]);
            boolean bas = i >= 32;
            s += (blanc == bas) ? 1 : -1;
        }
        return s;
    }

    /** Une position plausible : 1 roi par camp, pas de pion sur la 1re/8e rangée, pas trop de pièces. */
    public static boolean valide(char[] b) {
        int rb = 0, rn = 0, pb = 0, pn = 0, tb = 0, tn = 0;
        for (int i = 0; i < 64; i++) {
            char c = b[i];
            if (c == '.') continue;
            boolean blanc = Character.isUpperCase(c);
            if (blanc) tb++; else tn++;
            char t = Character.toLowerCase(c);
            if (t == 'k') { if (blanc) rb++; else rn++; }
            if (t == 'p') {
                if (i < 8 || i >= 56) return false;
                if (blanc) pb++; else pn++;
            }
        }
        if (!(rb == 1 && rn == 1 && pb <= 8 && pn <= 8 && tb <= 16 && tn <= 16)) return false;
        if (Reglages.POSITION_POSSIBLE) {
            // deux rois collés : position impossible (Stockfish peut se bloquer dessus)
            int kb = -1, kn = -1;
            for (int i = 0; i < 64; i++) { if (b[i] == 'K') kb = i; if (b[i] == 'k') kn = i; }
            if (Math.abs(kb / 8 - kn / 8) <= 1 && Math.abs(kb % 8 - kn % 8) <= 1) return false;
        }
        return true;
    }

    /** FEN d'une position ; trait = 'w' ou 'b'. Les roques sont autorisés quand roi et tour sont à leur place. */
    public static String fen(char[] b, char trait) {
        StringBuilder sb = new StringBuilder();
        for (int r = 0; r < 8; r++) {
            int vides = 0;
            for (int c = 0; c < 8; c++) {
                char p = b[r * 8 + c];
                if (p == '.') { vides++; continue; }
                if (vides > 0) { sb.append(vides); vides = 0; }
                sb.append(p);
            }
            if (vides > 0) sb.append(vides);
            if (r < 7) sb.append('/');
        }
        StringBuilder ro = new StringBuilder();
        if (b[60] == 'K' && b[63] == 'R') ro.append('K');
        if (b[60] == 'K' && b[56] == 'R') ro.append('Q');
        if (b[4] == 'k' && b[7] == 'r') ro.append('k');
        if (b[4] == 'k' && b[0] == 'r') ro.append('q');
        if (ro.length() == 0) ro.append('-');
        return sb + " " + trait + " " + ro + " - 0 1";
    }

    /** Écart entre l'occupation vue et la position de départ (0 = identique). */
    public static int ecartDepart(int[] obs) {
        int[] att = Partie.occupation(Partie.depuisFen(FEN_DEPART));
        return Partie.ecart(obs, att);
    }

    /** Position lue -> board standard (blancs en bas), et true si il a fallu retourner (je joue les noirs). */
    public static boolean orienteNoirs(char[] lu) {
        return scoreOrientation(tourne180(lu)) > scoreOrientation(lu);
    }

    // ------------------------------------------------------------------
    // Comparaison "souple" : une pièce posée près d'une ligne entre deux cases
    // est rattachée à la case attendue la plus proche, pas à une case choisie d'avance.
    // ------------------------------------------------------------------
    static final double RAYON = 0.7; // distance maximale (en cases) entre une pièce vue et sa case

    public static final class Vue {
        final double[] u, v;
        final int[] col; // 1 blanc, 2 noir
        final char[] typ; // b k n p q r
        final int n;
        int axe = 1;        // axe (0 = u, 1 = v) le long duquel on se rapproche de la caméra
        double signe = 1;   // sens (+1 / -1) vers la caméra le long de cet axe
        /** Cases hors du cadre de l'image : ce qu'on y attend n'est pas compté comme manquant. */
        public boolean[] hors = new boolean[64];
        /** Cases cachées par une pièce plus proche : une pièce attendue là et non vue ne compte presque pas. */
        public boolean[] masque = new boolean[64];

        /** Nombre de pièces attendues sur des cases visibles. */
        public int attenduesVisibles(char[] att) {
            int k = 0;
            for (int s = 0; s < 64; s++) if (att[s] != '.' && !hors[s]) k++;
            return k;
        }

        public int nbHors() {
            int k = 0;
            for (int s = 0; s < 64; s++) if (hors[s]) k++;
            return k;
        }

        /**
         * Décalage restant (en cases, vers la caméra) entre les pièces vues et le centre de leur case, quand on connaît
         * la position : médiane sur les pièces proches d'une case occupée attendue. NaN s'il y a trop peu de pièces.
         */
        public double residu(char[] att) {
            double[] r = new double[n];
            int k = 0;
            for (int i = 0; i < n; i++) {
                int best = -1;
                double dm = 0.6;
                for (int s = 0; s < 64; s++) {
                    if (att[s] == '.') continue;
                    double du = u[i] - (s % 8 + 0.5), dv = v[i] - (s / 8 + 0.5);
                    double d = Math.sqrt(du * du + dv * dv);
                    if (d < dm) { dm = d; best = s; }
                }
                if (best < 0) continue;
                r[k++] = (axe == 0 ? u[i] - (best % 8 + 0.5) : v[i] - (best / 8 + 0.5)) * signe;
            }
            if (k < 10) return Double.NaN;
            double[] t = Arrays.copyOf(r, k);
            Arrays.sort(t);
            return t[k / 2];
        }

        Vue(double[] u, double[] v, int[] col, char[] typ, int n) {
            this.u = u; this.v = v; this.col = col; this.typ = typ; this.n = n;
        }

        /** Une pièce attendue en s peut être cachée si une pièce vue se trouve juste devant elle (côté caméra). */
        boolean cachee(int s) {
            double cu = s % 8 + 0.5, cv = s / 8 + 0.5;
            for (int i = 0; i < n; i++) {
                double along = (axe == 0 ? u[i] - cu : v[i] - cv) * signe;
                double perp = Math.abs(axe == 0 ? v[i] - cv : u[i] - cu);
                if (along > 0.3 && along < 1.9 && perp < 0.75) return true;
            }
            return false;
        }

        public int nbPieces() { return n; }

        /** Couleur (1 blanc, 2 noir) de la pièce vue sur la case s (index FEN), 0 s'il n'y en a pas. */
        public int occupant(int s) {
            double cu = s % 8 + 0.5, cv = s / 8 + 0.5;
            int res = 0;
            double dmin = 0.4;
            for (int i = 0; i < n; i++) {
                double du = u[i] - cu, dv = v[i] - cv;
                double d = Math.sqrt(du * du + dv * dv);
                if (d < dmin) { dmin = d; res = col[i]; }
            }
            return res;
        }

        /** Type (b k n p q r) de la pièce vue sur la case s (index FEN), ' ' s'il n'y en a pas. */
        public char typeSur(int s) {
            double cu = s % 8 + 0.5, cv = s / 8 + 0.5;
            char res = ' ';
            double dmin = 0.4;
            for (int i = 0; i < n; i++) {
                double du = u[i] - cu, dv = v[i] - cv;
                double d = Math.sqrt(du * du + dv * dv);
                if (d < dmin) { dmin = d; res = typ[i]; }
            }
            return res;
        }

        /** {erreurs, somme des distances} entre ce qu'on voit et une position attendue (lettres FEN). */
        public double[] compare(char[] att) {
            int nAtt = 0;
            for (int s = 0; s < 64; s++) if (att[s] != '.') nAtt++;
            List<double[]> paires = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                for (int s = 0; s < 64; s++) {
                    char a = att[s];
                    if (a == '.') continue;
                    int c = Character.isUpperCase(a) ? 1 : 2;
                    double du = u[i] - (s % 8 + 0.5), dv = v[i] - (s / 8 + 0.5);
                    double d = Math.sqrt(du * du + dv * dv);
                    if (d > RAYON) continue;
                    // une couleur mal lue (ombre, soleil) coûte 1 erreur au lieu de 2 (une absente + une en trop)
                    // le type (fou, cavalier…) est souvent mal reconnu de loin (lunettes) : il ne compte presque pas,
                    // la présence et la couleur suffisent à reconnaître un coup
                    double mal = c != col[i] ? 2 : (Character.toLowerCase(a) == typ[i] ? 0 : 0.2);
                    paires.add(new double[]{d + 0.4 * mal, i, s, mal, d});
                }
            }
            paires.sort((x, y) -> Double.compare(x[0], y[0]));
            boolean[] pris = new boolean[n];
            boolean[] occupee = new boolean[64];
            int nb = 0;
            double somme = 0, mauvais = 0;
            for (double[] p : paires) {
                int i = (int) p[1], s = (int) p[2];
                if (pris[i] || occupee[s]) continue;
                pris[i] = true;
                occupee[s] = true;
                nb++;
                somme += p[4];
                mauvais += p[3];
            }
            double manquantes = 0;
            for (int s = 0; s < 64; s++) {
                if (att[s] == '.' || occupee[s] || hors[s]) continue;
                manquantes += (cachee(s) || masque[s]) ? 0.25 : 1.0; // une pièce cachée derrière une autre n'est pas une vraie erreur
            }
            return new double[]{(n - nb) + manquantes + 0.5 * mauvais, somme};
        }

        public int ecart(char[] att) { return (int) Math.round(compare(att)[0]); }
    }

    /** Pièces vues, placées en cases (coordonnées du plateau). Les doublons (même pièce vue deux fois) sont retirés. */
    public static Vue vue(double[][] coins, double[] xs, double[] ys, double[] lums, int[] cls, double[] conf) {
        double[] h = Coins.homographie(coins, Coins.SQ);
        int[] ax = axeCamera(coins);
        int n = xs.length;
        double[] u = new double[n], v = new double[n], l = new double[n];
        boolean[] ok = new boolean[n];
        int k = 0;
        if (h != null) {
            for (int i = 0; i < n; i++) {
                double[] uv = uvPied(h, ax, xs[i], ys[i]);
                if (uv[2] <= 0) continue;
                if (uv[0] < -0.15 || uv[0] > 8.15 || uv[1] < -0.15 || uv[1] > 8.15) continue;
                ok[i] = true;
                u[i] = uv[0];
                v[i] = uv[1];
                l[k++] = lums[i];
            }
        }
        double seuil = seuil(Arrays.copyOf(l, k));
        Integer[] ordre = new Integer[n];
        for (int i = 0; i < n; i++) ordre[i] = i;
        Arrays.sort(ordre, (a, b) -> Double.compare(conf[b], conf[a]));
        List<Integer> gardes = new ArrayList<>();
        for (int idx : ordre) {
            if (!ok[idx]) continue;
            boolean dbl = false;
            boolean cI = lums[idx] > seuil;
            for (int g : gardes) {
                boolean cG = lums[g] > seuil;
                double du = u[idx] - u[g], dv = v[idx] - v[g];
                if (cI == cG && du * du + dv * dv < 0.5 * 0.5) { dbl = true; break; }
            }
            if (!dbl) gardes.add(idx);
        }
        int m = gardes.size();
        double[] uu = new double[m], vv = new double[m];
        int[] cc = new int[m];
        char[] tt = new char[m];
        for (int j = 0; j < m; j++) {
            int g = gardes.get(j);
            uu[j] = u[g];
            vv[j] = v[g];
            cc[j] = lums[g] > seuil ? 1 : 2;
            tt[j] = (cls[g] >= 0 && cls[g] <= 5) ? TYPES[cls[g]] : '?';
        }
        Vue res = new Vue(uu, vv, cc, tt, m);
        res.hors = horsChamp(coins);
        // une pièce vue sur une case « hors du cadre » prouve qu'elle est visible
        for (int j = 0; j < m; j++) {
            int c = (int) Math.floor(uu[j]), r = (int) Math.floor(vv[j]);
            if (c >= 0 && c < 8 && r >= 0 && r < 8) res.hors[r * 8 + c] = false;
        }
        double[] hi = Coins.homographie(Coins.SQ, coins);
        if (hi != null) {
            double y0 = Coins.applique(hi, 4, 4)[1];
            double dU = Coins.applique(hi, 5, 4)[1] - y0;
            double dV = Coins.applique(hi, 4, 5)[1] - y0;
            if (Math.abs(dU) > Math.abs(dV)) { res.axe = 0; res.signe = dU >= 0 ? 1 : -1; }
            else { res.axe = 1; res.signe = dV >= 0 ? 1 : -1; }
        }
        return res;
    }

    /** Coups légaux classés du plus au moins probable d'après ce qu'on voit (comparaison souple). */
    public static List<Partie.Note> classeSouple(Vue vue, char[] b, List<String> legaux) {
        List<double[]> cout = new ArrayList<>();
        List<String> coups = new ArrayList<>();
        for (String m : legaux) {
            cout.add(vue.compare(Partie.apres(b, m)));
            coups.add(m);
        }
        Integer[] ordre = new Integer[coups.size()];
        for (int i = 0; i < ordre.length; i++) ordre[i] = i;
        Arrays.sort(ordre, (x, y) -> {
            int c = Double.compare(cout.get(x)[0], cout.get(y)[0]);
            return c != 0 ? c : Double.compare(cout.get(x)[1], cout.get(y)[1]);
        });
        List<Partie.Note> r = new ArrayList<>();
        for (int i : ordre) r.add(new Partie.Note((int) Math.round(cout.get(i)[0]), coups.get(i), cout.get(i)[0] + cout.get(i)[1]));
        return r;
    }
}
