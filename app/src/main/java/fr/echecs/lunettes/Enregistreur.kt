package fr.echecs.lunettes

import android.content.ContentResolver
import android.content.ContentValues
import android.provider.MediaStore
import android.util.Log
import java.io.DataOutputStream
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Enregistre SANS AUCUNE PERTE les images (une sur trois) exactement telles que l'appli les reçoit des lunettes (octets YUV
 * d'origine, juste "zippés" comme un .zip : on retrouve chaque pixel à l'identique), pour rejouer la partie
 * sur ordinateur. Un nouveau fichier dès qu'il atteint ~28 Mo (pour pouvoir l'envoyer).
 *
 * Chaque fichier est un vrai .zip (envoyable partout) contenant images.ech : "ECHL" puis, pour chaque image :
 *   int largeur, int hauteur, byte entrelacé (1/0), long temps (ms depuis le début), int taille, octets YUV.
 */
class Enregistreur(private val res: ContentResolver, private val noter: (String) -> Unit) {
  // fil de très basse priorité : l'enregistrement ne doit jamais ralentir l'analyse de la partie
  private val fil = Executors.newSingleThreadExecutor { r -> Thread(r, "enregistreur").apply { priority = Thread.MIN_PRIORITY } }
  private var rang = 0
  @Volatile var actif = false
    private set
  @Volatile private var occupe = false

  private var brut: OutputStream? = null
  private var sortie: DataOutputStream? = null
  private var compte: CompteOctets? = null
  private var numero = 0
  private var nbImages = 0
  private var sautees = 0
  private var t0 = 0L
  private var base = ""

  /** Compte les octets réellement écrits sur le disque (après compression). */
  private class CompteOctets(private val o: OutputStream) : OutputStream() {
    var n = 0L
    override fun write(b: Int) { o.write(b); n++ }
    override fun write(b: ByteArray, off: Int, len: Int) { o.write(b, off, len); n += len }
    override fun flush() = o.flush()
    override fun close() = o.close()
  }

  fun demarrer() {
    base = "claude-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.FRANCE).format(Date())
    numero = 0
    sautees = 0
    t0 = System.currentTimeMillis()
    actif = true
    noter("ENREGISTREMENT démarré ($base), images sans perte")
  }

  fun arreter() {
    actif = false
    fil.execute {
      fermer()
      noter("ENREGISTREMENT arrêté ($sautees images sautées parce que le téléphone était occupé)")
    }
  }

  /** Appelé à chaque image des lunettes. Si l'écriture précédente n'est pas finie, l'image est sautée (et comptée). */
  fun image(d: ByteArray, w: Int, h: Int, entrelace: Boolean) {
    if (!actif) return
    // une image sur trois seulement (environ 2 par seconde) : assez pour rejouer une partie, assez léger pour jouer en même temps
    if (rang++ % 3 != 0) return
    if (occupe) { sautees++; return }
    occupe = true
    val copie = d.copyOf()
    val t = System.currentTimeMillis() - t0
    fil.execute {
      try {
        if (sortie == null || (compte?.n ?: 0L) > 28_000_000L) {
          fermer()
          ouvrir()
        }
        val s = sortie ?: return@execute
        s.writeInt(w)
        s.writeInt(h)
        s.writeByte(if (entrelace) 1 else 0)
        s.writeLong(t)
        s.writeInt(copie.size)
        s.write(copie)
        nbImages++
      } catch (e: Exception) {
        Log.w("Enregistreur", "image : $e")
        noter("ENREGISTREMENT erreur : ${e.message}")
        fermer()
      } finally {
        occupe = false
      }
    }
  }

  private fun ouvrir() {
    numero++
    val nom = "$base-${"%02d".format(numero)}.zip"
    val cv = ContentValues()
    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, nom)
    cv.put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/echecs-photos")
    val uri = res.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IllegalStateException("fichier impossible")
    val o = res.openOutputStream(uri) ?: throw IllegalStateException("fichier impossible")
    brut = o
    val c = CompteOctets(o)
    compte = c
    // compression rapide (niveau 1) : sans perte, et légère pour le téléphone
    val z = ZipOutputStream(c.buffered(1 shl 16))
    z.setLevel(Deflater.BEST_SPEED)
    z.putNextEntry(ZipEntry("images.ech"))
    val s = DataOutputStream(z.buffered(1 shl 16))
    s.writeBytes("ECHL")
    sortie = s
    nbImages = 0
    noter("ENREGISTREMENT fichier $nom")
  }

  private fun fermer() {
    val s = sortie ?: return
    try { s.close() } catch (e: Exception) { Log.w("Enregistreur", "fin : $e") }
    noter("ENREGISTREMENT fichier fermé ($nbImages images, ${(compte?.n ?: 0L) / 1_000_000} Mo)")
    sortie = null
    brut = null
    compte = null
  }
}
