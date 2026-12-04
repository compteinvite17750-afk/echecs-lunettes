package fr.echecs.lunettes;

/**
 * Contrôle et affine le quadrillage directement sur l'image.
 *
 * Le repérage par croisements (Lattice) tombe souvent une case à côté, puisqu'un damier se ressemble d'une case à l'autre.
 * Ici on compare l'image avec ce que l'échiquier DOIT montrer : le damier (le sens du contraste alterne case après case)
 * et, tout autour, la bande noire du bord. Une quadrillage décalé d'une case ne colle pas avec la bande noire, il perd.
 * Le quadrillage retenu est ensuite affiné au pixel près.
 */
public final class Alignement {
    private Alignement() {}

    /** Résultat : 4 coins (même ordre que Lattice) et note (plus haut = mieux ; environ 200-260 quand tout colle, < 90 = rien de crédible). */
    public static final class Out {
        public final double[][] q;
        public final double s;
        Out(double[][] q, double s) { this.q = q; this.s = s; }
    }

    // --- points d'échantillonnage dans le repère de l'échiquier (0..8) ---
    private static final int NL;
    private static final double[] LU, LV, LDU, LDV, LS;
    private static final int NC;
    private static final double[] CU, CV, CDU, CDV;
    private static final double DELTA = 0.14, BANDE = 0.10, MARGE = 0.405;

    static {
        int n = 0;
        double[] u = new double[2000], v = new double[2000], du = new double[2000], dv = new double[2000], s = new double[2000];
        for (int k = 1; k < 8; k++) {
            for (int j = 0; j < 8; j++) {
                for (double t = j + 0.18; t < j + 0.83; t += 0.12) {
                    double sg = ((k + j) % 2 == 0) ? 1 : -1;
                    u[n] = k; v[n] = t; du[n] = DELTA; dv[n] = 0; s[n] = sg; n++;
                    u[n] = t; v[n] = k; du[n] = 0; dv[n] = DELTA; s[n] = sg; n++;
                }
            }
        }
        NL = n; LU = u; LV = v; LDU = du; LDV = dv; LS = s;
        int m = 0;
        double[] cu = new double[200], cv = new double[200], cdu = new double[200], cdv = new double[200];
        for (double t = 0.2; t < 8; t += 0.4) {
            cu[m] = t; cv[m] = 0; cdu[m] = 0; cdv[m] = -1; m++;
            cu[m] = t; cv[m] = 8; cdu[m] = 0; cdv[m] = 1; m++;
            cu[m] = 0; cv[m] = t; cdu[m] = -1; cdv[m] = 0; m++;
            cu[m] = 8; cv[m] = t; cdu[m] = 1; cdv[m] = 0; m++;
        }
        NC = m; CU = cu; CV = cv; CDU = cdu; CDV = cdv;
    }

    private static final double[][] UV = {{0, 0}, {8, 0}, {8, 8}, {0, 8}};

    /** Luminance interpolée, ou NaN si le point sort de l'image (ou derrière la caméra). */
    private static double lum(Coins.Gris g, double[] h, double u, double v) {
        double z = h[6] * u + h[7] * v + h[8];
        if (z <= 1e-9) return Double.NaN;
        double x = (h[0] * u + h[1] * v + h[2]) / z, y = (h[3] * u + h[4] * v + h[5]) / z;
        if (!(x >= 2 && y >= 2 && x <= g.w - 3 && y <= g.h - 3)) return Double.NaN;
        int xi = (int) x, yi = (int) y;
        double fx = x - xi, fy = y - yi;
        int i = yi * g.w + xi;
        float[] p = g.p;
        return (p[i] * (1 - fx) + p[i + 1] * fx) * (1 - fy) + (p[i + g.w] * (1 - fx) + p[i + g.w + 1] * fx) * fy;
    }

    private static double aire(double[][] q) {
        double a = 0;
        for (int i = 0; i < 4; i++) a += q[i][0] * q[(i + 1) % 4][1] - q[(i + 1) % 4][0] * q[i][1];
        return Math.abs(a) / 2;
    }

    private static double penalite(double[][] q, double ref) {
        double[] e = new double[4];
        for (int k = 0; k < 4; k++) e[k] = Math.hypot(q[(k + 1) % 4][0] - q[k][0], q[(k + 1) % 4][1] - q[k][1]);
        double a = 0.5 * (e[0] + e[2]), b = 0.5 * (e[1] + e[3]);
        double r = a / Math.max(b, 1e-6);
        double p = 0;
        if (r < 0.6 || r > 1.7) p += 60 * (Math.abs(Math.log(r)) - 0.5);
        if (ref > 0) {
            double la = Math.abs(Math.log(Math.max(aire(q), 1) / Math.max(ref, 1)));
            if (la > 0.25) p += 350 * (la - 0.25);
        }
        return p;
    }

    /** Note d'un quadrillage : contraste du damier + bande noire du bord, moins une pénalité si la forme est absurde. */
    static double score(Coins.Gris g, double[][] q, double ref) {
        double[] h = Coins.homographie(UV, q);
        if (h == null) return -999;
        double sg = 0;
        int n = 0;
        for (int i = 0; i < NL; i++) {
            double a = lum(g, h, LU[i] - LDU[i], LV[i] - LDV[i]);
            double b = lum(g, h, LU[i] + LDU[i], LV[i] + LDV[i]);
            if (Double.isNaN(a) || Double.isNaN(b)) continue;
            sg += LS[i] * (b - a);
            n++;
        }
        if (n < 0.25 * NL) return -50;
        double eg = Math.abs(sg / n);
        double sc = 0;
        int nc = 0;
        for (int i = 0; i < NC; i++) {
            double lb = lum(g, h, CU[i] + CDU[i] * BANDE, CV[i] + CDV[i] * BANDE);
            double lm = lum(g, h, CU[i] + CDU[i] * MARGE, CV[i] + CDV[i] * MARGE);
            if (Double.isNaN(lb) || Double.isNaN(lm)) continue;
            sc += lm - lb;
            nc++;
        }
        double ec = nc >= 8 ? sc / nc : 0;
        double couv = Math.min(1.0, n / (0.8 * NL));
        return (eg - ec) * (0.9 + 0.1 * couv) - penalite(q, ref);
    }

    public static double note(Coins.Gris g, double[][] q, double[][] avant) {
        return score(g, q, (avant != null && avant.length == 4) ? aire(avant) : -1);
    }

    /** Le même plateau décalé de (du, dv) cases. */
    private static double[][] decale(double[] h, int du, int dv) {
        double[][] r = new double[4][];
        double[][] c = {{du, dv}, {8 + du, dv}, {8 + du, 8 + dv}, {du, 8 + dv}};
        for (int i = 0; i < 4; i++) {
            double[] p = Coins.applique(h, c[i][0], c[i][1]);
            r[i] = new double[]{p[0], p[1]};
        }
        return r;
    }

    private static double[][] copie(double[][] q) {
        double[][] r = new double[4][];
        for (int i = 0; i < 4; i++) r[i] = q[i].clone();
        return r;
    }

    /** Affinage par recherche locale sur les 8 coordonnées des coins. */
    private static Out affine(Coins.Gris g, double[][] q0, double ref) {
        double[][] q = copie(q0);
        double best = score(g, q, ref);
        double cell = Math.max(4, Math.hypot(q[1][0] - q[0][0], q[1][1] - q[0][1]) / 8);
        double step = 0.30 * cell;
        int evals = 0;
        while (step > 0.03 * cell && evals < 700) {
            boolean mieux = false;
            for (int k = 0; k < 8; k++) {
                int c = k / 2, d = k % 2;
                for (int sgn = -1; sgn <= 1; sgn += 2) {
                    double old = q[c][d];
                    q[c][d] = old + sgn * step;
                    double s = score(g, q, ref);
                    evals++;
                    if (s > best + 1e-6) { best = s; mieux = true; break; }
                    q[c][d] = old;
                }
            }
            if (!mieux) step *= 0.5;
        }
        return new Out(q, best);
    }

    /**
     * Corrige un quadrillage proposé (q, peut être null) en le comparant aux décalages d'une ou deux cases et au quadrillage de
     * l'image précédente (avant, peut être null). Retourne null si rien de crédible.
     */
    public static Out corrige(Coins.Gris g, double[][] q, double[][] avant) {
        double ref = (avant != null && avant.length == 4) ? aire(avant) : -1;
        double[][][] cand = new double[2][][];
        int nc = 0;
        if (avant != null && avant.length == 4) cand[nc++] = avant;
        if (q != null) cand[nc++] = q;
        if (nc == 0) return null;
        // les 3 meilleurs (candidat, décalage) avant affinage
        double[][][] top = new double[3][][];
        double[] topS = {-1e18, -1e18, -1e18};
        for (int c = 0; c < nc; c++) {
            double[] h = Coins.homographie(UV, cand[c]);
            if (h == null) continue;
            for (int dv = -2; dv <= 2; dv++) {
                for (int du = -2; du <= 2; du++) {
                    double[][] qq = (du == 0 && dv == 0) ? cand[c] : decale(h, du, dv);
                    double s = score(g, qq, ref);
                    for (int t = 0; t < 3; t++) {
                        if (s > topS[t]) {
                            for (int u = 2; u > t; u--) { topS[u] = topS[u - 1]; top[u] = top[u - 1]; }
                            topS[t] = s; top[t] = qq;
                            break;
                        }
                    }
                }
            }
        }
        Out best = null;
        for (int t = 0; t < 3; t++) {
            if (top[t] == null) continue;
            Out o = affine(g, top[t], ref);
            if (best == null || o.s > best.s) best = o;
        }
        return best;
    }
}
