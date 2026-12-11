package fr.echecs.lunettes;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.util.ArrayList;
import java.util.List;

/** Dialogue avec Stockfish (protocole UCI). */
public final class Moteur {

    private Process proc;
    private BufferedWriter out;
    private BufferedReader in;
    private final String chemin;
    /** Nombre de fois où Stockfish ne répondait plus et a été relancé (pour le journal). */
    public volatile int relances = 0;

    public Moteur(String chemin) throws IOException {
        this.chemin = chemin;
        demarre();
    }

    private void demarre() throws IOException {
        proc = new ProcessBuilder(chemin).redirectErrorStream(true).start();
        out = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream()));
        in = new BufferedReader(new InputStreamReader(proc.getInputStream()));
        envoie("uci");
        lisJusqua("uciok");
        envoie("isready");
        lisJusqua("readyok");
    }

    private void envoie(String s) throws IOException {
        out.write(s);
        out.write("\n");
        out.flush();
    }

    private List<String> lisJusqua(String debut) throws IOException {
        List<String> lignes = new ArrayList<>();
        // une position impossible (lecture fausse de l'échiquier) peut bloquer Stockfish : au bout de 8 s sans réponse
        // complète, je le relance au lieu de bloquer toute l'appli
        long limite = System.currentTimeMillis() + 8000L;
        while (true) {
            while (!in.ready()) {
                if (Reglages.MOTEUR_GARDE && System.currentTimeMillis() > limite) {
                    relance();
                    throw new IOException("Stockfish ne répondait plus : relancé");
                }
                try { Thread.sleep(2); } catch (InterruptedException e) { throw new IOException("interrompu"); }
                if (!proc.isAlive() && !in.ready()) throw new IOException("Stockfish s'est arrêté");
            }
            String l = in.readLine();
            if (l == null) throw new IOException("Stockfish s'est arrêté");
            lignes.add(l);
            if (l.trim().startsWith(debut)) return lignes;
        }
    }

    /** Liste des coups légaux (format UCI) pour une commande "position ...". */
    public synchronized List<String> coupsLegaux(String position) throws IOException {
        envoie(position);
        envoie("go perft 1");
        List<String> r = new ArrayList<>();
        for (String l : lisJusqua("Nodes searched")) {
            String t = l.trim();
            int i = t.indexOf(':');
            if (i < 4 || i > 5) continue;
            String m = t.substring(0, i);
            // promotion : on suppose toujours une dame (comme tout le monde, et une dame de remplacement est souvent une autre pièce)
            if (m.matches("[a-h][1-8][a-h][1-8][qrbn]?") && (m.length() < 5 || m.charAt(4) == 'q')) r.add(m);
        }
        return r;
    }

    /** {fen, "1" si le camp au trait est en échec sinon "0"}. */
    public synchronized String[] etat(String position) throws IOException {
        envoie(position);
        envoie("d");
        String fen = null;
        boolean echec = false;
        for (String l : lisJusqua("Checkers")) {
            String t = l.trim();
            if (t.startsWith("Fen:")) fen = t.substring(4).trim();
            if (t.startsWith("Checkers")) {
                int i = t.indexOf(':');
                echec = i >= 0 && !t.substring(i + 1).trim().isEmpty();
            }
        }
        if (fen == null) throw new IOException("FEN introuvable");
        return new String[]{fen, echec ? "1" : "0"};
    }

    /** Meilleur coup (UCI) ou null s'il n'y en a pas. */
    public synchronized String meilleurCoup(String position, int ms) throws IOException {
        envoie(position);
        envoie("go movetime " + ms);
        List<String> l = lisJusqua("bestmove");
        String[] t = l.get(l.size() - 1).trim().split("\\s+");
        if (t.length < 2 || t[1].startsWith("(")) return null;
        return t[1];
    }

    /**
     * Évaluation (en centipions, du point de vue du camp qui a le trait) d'une position, après une courte réflexion.
     * Un mat est compté +-1000 ; un camp déjà maté vaut -1000. Sert seulement à estimer le niveau en fin de partie.
     */
    public synchronized int evaluation(String position, int ms) throws IOException {
        envoie(position);
        envoie("go movetime " + ms);
        int score = 0;
        for (String l : lisJusqua("bestmove")) {
            int i = l.indexOf(" score ");
            if (i < 0 || l.contains("lowerbound") || l.contains("upperbound")) continue;
            String[] t = l.substring(i + 7).trim().split("\\s+");
            if (t.length < 2) continue;
            try {
                int v = Integer.parseInt(t[1]);
                if (t[0].equals("cp")) score = v;
                else if (t[0].equals("mate")) score = v > 0 ? 1000 : (v < 0 ? -1000 : -1000);
            } catch (NumberFormatException ignored) { }
        }
        return Math.max(-1000, Math.min(1000, score));
    }

    private void relance() {
        relances++;
        try { proc.destroy(); } catch (Exception ignored) { }
        try { demarre(); } catch (IOException ignored) { }
    }

    public void ferme() {
        try { envoie("quit"); } catch (IOException ignored) { }
        proc.destroy();
    }
}
