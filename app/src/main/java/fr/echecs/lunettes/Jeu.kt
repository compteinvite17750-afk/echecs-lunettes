package fr.echecs.lunettes

import android.app.Application
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.provider.MediaStore
import android.speech.tts.TextToSpeech
import android.util.Log
import android.view.OrientationEventListener
import android.view.Surface
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import android.util.Size
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import android.graphics.Matrix
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.meta.wearable.dat.camera.Camera
import com.meta.wearable.dat.camera.Stream
import com.meta.wearable.dat.camera.addCamera
import com.meta.wearable.dat.camera.types.PhotoData
import com.meta.wearable.dat.camera.types.StreamConfiguration
import com.meta.wearable.dat.camera.types.VideoFrame
import com.meta.wearable.dat.camera.types.VideoQuality
import com.meta.wearable.dat.core.Wearables
import com.meta.wearable.dat.core.selectors.AutoDeviceSelector
import com.meta.wearable.dat.core.session.DeviceSession
import com.meta.wearable.dat.core.session.DeviceSessionState
import com.meta.wearable.dat.core.types.Permission
import com.meta.wearable.dat.core.types.PermissionStatus
import com.meta.wearable.dat.core.types.RegistrationState
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class EcranEtat(
    val statut: String = "Démarrage…",
    val dernierePhrase: String = "",
    val enregistrement: String = "",
    val estEnregistre: Boolean = false,
    val lunettes: String = "non connectées",
    val flux: String = "",
    val mouvement: Float = 0f,
    val modeleManquant: Boolean = false,
    val partie: String = "",
    val details: String = "",
    val image: Bitmap? = null,
    val apercuLunettes: Bitmap? = null,
    val enregistre: Boolean = false,
    val enAnalyse: Boolean = false,
)

class Jeu(app: Application) : AndroidViewModel(app) {

  companion object {
    private const val TAG = "EchecsLunettes"
    private const val MOUVEMENT = 6f // différence moyenne (0-255) au-dessus de laquelle "ça bouge"
    private const val CALME_MS = 150L // temps sans mouvement avant de prendre la photo
    private const val VERIF_MS = 20000L // nouvelle vérification de temps en temps, même sans mouvement
    private const val TEMPS_MOTEUR = 700
  }

  private val _etat = MutableStateFlow(EcranEtat())
  val etat: StateFlow<EcranEtat> = _etat.asStateFlow()

  private val prefs = app.getSharedPreferences("partie", Context.MODE_PRIVATE)
  private var coups = ArrayList<String>()
  private var moi = 'w'
  private var coinsSauves: Array<DoubleArray>? = null
  private var rotMem = 0
  @Volatile private var rotVideoSure = false
  private var coupEnAttenteA = 0L

  // photos gardées pour réentraîner la reconnaissance (dossier Téléchargements/echecs-photos)
  private var dernierEnreg = 0L
  private var dernierCle = -1
  private var dernierePropA = 0L
  private var petitEcart = 0
  private var forceRelire = false

  // journal de ce que fait l'appli (Téléchargements/echecs-photos/echecs-journal.txt) : sert à comprendre les erreurs
  private val journal = ArrayList<String>()
  private var dernierJournal = 0L
  private val nomJournal = "echecs-journal-" + java.text.SimpleDateFormat("yyyyMMdd-HHmm", Locale.FRANCE).format(java.util.Date()) + ".txt"
  @Volatile private var journalUri: Uri? = null // le même fichier pendant toute la durée de l'appli (sinon Android en crée un nouveau à chaque écriture)

  /** Heure affichée dans le journal (remplacée par l'heure simulée quand on rejoue une séance sur ordinateur). */
  internal var heureJournal: () -> Long = { System.currentTimeMillis() }

  private fun noter(s: String) {
    try {
      val h = java.text.SimpleDateFormat("HH:mm:ss", Locale.FRANCE).format(java.util.Date(heureJournal()))
      synchronized(journal) {
        journal.add("$h $s")
        while (journal.size > 12000) journal.removeAt(0)
      }
      val now = SystemClock.elapsedRealtime()
      if (now - dernierJournal > 4000) {
        dernierJournal = now
        ecrireJournal()
      }
    } catch (e: Exception) {
    }
  }

  private fun ecrireJournal() {
    try {
      val res = getApplication<Application>().contentResolver
      val col = MediaStore.Downloads.EXTERNAL_CONTENT_URI
      var uri: Uri? = journalUri
      if (uri == null) {
        // un seul fichier par lancement de l'appli, au nom unique (l'ancien journal n'est jamais effacé ni mélangé) ; il est réécrit entièrement à chaque fois
        val cv = ContentValues()
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME, nomJournal)
        cv.put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/echecs-photos")
        uri = res.insert(col, cv)
        journalUri = uri
      }
      val u = uri ?: return
      val texte = synchronized(journal) { journal.joinToString("\n") }
      res.openOutputStream(u, "wt")?.use { it.write(texte.toByteArray()) }
    } catch (e: Exception) {
      Log.w("Jeu", "journal impossible : " + e.message)
    }
  }
  private var relectures = 0
  private var nbEnreg = -1

  /** Garde une image où la position lue colle avec la partie suivie, avec la position exacte et les coins du plateau. */
  private fun enregistrer(img: Bitmap, fen: String, coins: Array<DoubleArray>, cle: Int) {
    try {
      val now = SystemClock.elapsedRealtime()
      // une seule photo par position de la partie (après chaque coup, le tien comme celui de l'adversaire)
      if (cle == dernierCle || now - dernierEnreg < 1500) return
      val res = getApplication<Application>().contentResolver
      if (nbEnreg < 0 || nbEnreg >= 400) {
        // on compte les photos réellement présentes dans le dossier (si tu les supprimes, ça repart)
        val cur =
            res.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID),
                MediaStore.MediaColumns.RELATIVE_PATH + " LIKE ? AND " + MediaStore.MediaColumns.MIME_TYPE + " = ?",
                arrayOf("Download/echecs-photos%", "image/jpeg"),
                null,
            )
        nbEnreg = cur?.use { it.count } ?: 0
      }
      if (nbEnreg >= 400) return
      dernierEnreg = now
      dernierCle = cle
      val nom = "p" + System.currentTimeMillis()
      val cvImg = ContentValues()
      cvImg.put(MediaStore.MediaColumns.DISPLAY_NAME, "$nom.jpg")
      cvImg.put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
      cvImg.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/echecs-photos")
      val uriImg = res.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cvImg) ?: return
      res.openOutputStream(uriImg)?.use { img.compress(Bitmap.CompressFormat.JPEG, 88, it) }
      // plus de petit fichier .txt à côté de chaque photo : tout est dans le journal unique (une ligne PHOTO par image)
      val pts = coins.joinToString(" ") { "" + Math.round(it[0]) + "," + Math.round(it[1]) }
      noter("PHOTO $nom.jpg : $fen $moi $pts")
      nbEnreg++
    } catch (e: Exception) {
      Log.w("Jeu", "enregistrement impossible : " + e.message)
    }
  }
  private var baseFen: String? = null // position de départ si la partie a été reprise en cours de route
  private var partieActive = false // true quand l'application suit une partie
  private var autoReprise = true // false après une fin de partie, jusqu'à ce qu'on revoie une position de départ
  private val tamponLectures = HashMap<Int, ArrayDeque<CharArray>>() // dernières lectures complètes, par rotation

  /**
   * Lecture complète stabilisée : pour chaque case, la pièce la plus souvent lue sur les dernières images, puis un seul roi
   * par camp (le roi est la pièce qui a été le plus souvent lue « roi » parmi celles de sa couleur).
   */
  private val voteSur = HashMap<Int, Boolean>()

  private fun lectureVotee(rot: Int, lu: CharArray): CharArray {
    val q = tamponLectures.getOrPut(rot) { ArrayDeque() }
    q.addLast(lu)
    while (q.size > 12) q.removeFirst()
    if (q.size < 4) { voteSur[rot] = false; return lu }
    val cnt = Array(64) { HashMap<Char, Int>() }
    for (r in q) for (i in 0 until 64) cnt[i][r[i]] = (cnt[i][r[i]] ?: 0) + 1
    val v = CharArray(64) { i -> cnt[i].maxByOrNull { it.value }!!.key }
    // lecture sûre : au moins 6 images, et chaque pièce lue avec le même type sur au moins 70 % des images
    // (sinon un cavalier lu « pion » une fois sur deux passe pour un pion)
    var douteux = 0
    for (i in 0 until 64) {
      if (v[i] == '.') continue
      val pieces = cnt[i].filterKeys { it != '.' }
      val tot = pieces.values.sum()
      if (tot > 0 && (pieces[v[i]] ?: 0) < 0.7 * tot) douteux++
    }
    voteSur[rot] = q.size >= 6 && douteux == 0
    for (blanc in listOf(true, false)) {
      val roi = if (blanc) 'K' else 'k'
      val dame = if (blanc) 'Q' else 'q'
      val rois = (0 until 64).filter { v[it] == roi }
      if (rois.size == 1) continue
      val cand =
          (0 until 64).filter {
            v[it] != '.' && Character.isUpperCase(v[it]) == blanc && v[it].lowercaseChar() != 'p'
          }
      if (cand.isEmpty()) continue
      val best = cand.maxByOrNull { i -> cnt[i][roi] ?: 0 }!!
      if ((cnt[best][roi] ?: 0) == 0) continue
      for (i in rois) v[i] = dame
      v[best] = roi
    }
    return v
  }

  private fun couleurDe(c: Char): Int = if (c == '.') 0 else if (Character.isUpperCase(c)) 1 else 2

  private fun peutAller(p: Char, de: Int, vers: Int): Boolean {
    val dr = vers / 8 - de / 8
    val dc = vers % 8 - de % 8
    val ar = Math.abs(dr)
    val ac = Math.abs(dc)
    return when (p.lowercaseChar()) {
      'n' -> ar * ac == 2
      'k' -> maxOf(ar, ac) == 1 || (ar == 0 && ac == 2)
      'r' -> dr == 0 || dc == 0
      'b' -> ar == ac && ar > 0
      'q' -> dr == 0 || dc == 0 || ar == ac
      'p' -> ac <= 1 && ar in 1..2 && (if (Character.isUpperCase(p)) dr < 0 else dr > 0)
      else -> false
    }
  }

  /**
   * Remet la position que j'avais en tête (ref) d'accord avec ce que la caméra voit, en ne se servant que des COULEURS
   * des cases : une pièce qui a quitté une case va sur une case nouvellement occupée par la même couleur ; une case qui se
   * vide sans remplaçante = pièce prise. Les types de pièces restent ceux que je connais.
   */
  /** Le type de la dernière pièce de couleur col (1 blanc, 2 noir) posée sur la case sq dans l'histoire de la partie. */
  private fun revenantHistoire(): (Int, Int) -> Char? {
    val m = moteur
    val boards = ArrayList<CharArray>()
    try {
      if (m != null) for (i in coups.size downTo maxOf(0, coups.size - 30)) boards.add(Partie.depuisFen(m.etat(positionDe(coups.subList(0, i)))[0]))
    } catch (e: Exception) {}
    return { sq, col -> boards.firstOrNull { couleurDe(it[sq]) == col }?.get(sq)?.takeIf { it.lowercaseChar() != 'k' } }
  }

  private fun concilier(ref: CharArray, o: IntArray, revenant: ((Int, Int) -> Char?)? = null): CharArray? {
    val res = ref.copyOf()
    val aEffacer = ArrayList<Int>()
    val aPoser = ArrayList<Pair<Int, Char>>()
    for (col in 1..2) {
      val src = (0 until 64).filter { couleurDe(ref[it]) == col && o[it] >= 0 && o[it] != col }
      val cib = (0 until 64).filter { o[it] == col && couleurDe(ref[it]) != col }
      // une pièce vue là où je n'en ai pas, sans pièce de sa couleur qui ait pu y aller : une pièce que j'avais crue prise
      // (on garde le type qu'elle avait la dernière fois sur cette case)
      val types = cib.map { revenant?.invoke(it, col) }
      if ((cib.size > src.size && revenant == null) || src.size > 7 || cib.size > src.size + 2) return null
      var meilleur = Int.MAX_VALUE
      var choix: IntArray? = null
      val pris = BooleanArray(src.size)
      val cur = IntArray(cib.size)
      fun rec(j: Int, cout: Int) {
        if (cout >= meilleur) return
        if (j == cib.size) {
          var total = cout
          for (i in src.indices) if (!pris[i]) {
            if (ref[src[i]].lowercaseChar() == 'k') return
            total += 1
          }
          if (total < meilleur) {
            meilleur = total
            choix = cur.clone()
          }
          return
        }
        for (i in src.indices) {
          if (pris[i]) continue
          pris[i] = true
          cur[j] = i
          rec(j + 1, cout + if (peutAller(ref[src[i]], src[i], cib[j])) 0 else 3)
          pris[i] = false
        }
        if (types[j] != null) {
          cur[j] = -1
          rec(j + 1, cout + 2)
        }
      }
      rec(0, 0)
      val ch = choix ?: return null
      for (s0 in src) aEffacer.add(s0)
      for (j in cib.indices) aPoser.add(Pair(cib[j], if (ch[j] < 0) types[j]!! else ref[src[ch[j]]]))
    }
    for (i in aEffacer) res[i] = '.'
    for ((i, p) in aPoser) res[i] = p
    return if (Lecteur.valide(res)) res else null
  }

  private var relireEssais = 0
  @Volatile private var relectureForcee = false // bouton « Relire le plateau » : on reprend l'échiquier tel qu'il est
  private var lectureVue: String? = null // dernière lecture complète (il en faut 2 identiques)

  private class Lecture(
      val rot: Int,
      val im: Bitmap,
      val px: Array<DoubleArray>,
      val rc: Coins.Resultat,
      val r: Detecteur.Resultat,
      val actuel: Int,
      val notes: List<Partie.Note>,
      val qualite: Int,
      val brut: IntArray,
      val vue: Lecteur.Vue,
  )

  private var moteur: Moteur? = null
  private var detecteur: Detecteur? = null
  private var tts: TextToSpeech? = null

  // lunettes
  private var session: DeviceSession? = null
  private var camera: Camera? = null
  private var flux: Stream? = null
  private var sdkPret = false

  // caméra du téléphone
  private var telephone = false
  private var fournisseur: ProcessCameraProvider? = null
  private var capturePhoto: ImageCapture? = null
  private var capteurOrientation: OrientationEventListener? = null
  private val execAnalyse = Executors.newSingleThreadExecutor()
  private val fileImages = Dispatchers.Default.limitedParallelism(1)

  // détection de mouvement
  private var precedent: FloatArray? = null
  private var aBouge = false
  private var dernierMouvement = 0L
  private var derniereCapture = 0L
  private var verifDemandeeA = 0L
  @Volatile private var dernierY: ByteArray? = null
  @Volatile private var dernierYw = 0
  @Volatile private var dernierYh = 0

  // analyse
  private val occupe = AtomicBoolean(false)
  private var coupEnAttente: String? = null
  private var confirmeCoup = 0
  private val histoMeil = ArrayList<Triple<Long, String, Int>>()
  // lectures nettes où « rien n'a bougé » colle aussi bien que le meilleur coup (horodatées), et 1re fois où chaque coup a été lu
  private val calmes = ArrayList<Long>()
  // indices (dans coups) des coups adverses validés de justesse (lecture peu nette, preuve sur plusieurs images, recalage)
  private val faiblesIdx = HashSet<Int>()
  private val candPremier = HashMap<String, Long>()
  // la partie s'est terminée (mat ou pat) : relancer l'appli ou « Relire le plateau » repart sur une nouvelle partie
  @Volatile private var partieFinie = false
  private var histoNb = -1
  private var contreCoup = 0 // lectures qui montrent la position d'avant pendant qu'un coup est en attente
  private var incertain = 0
  private var attendMonCoup = false
  private var avisJoue = 0
  private var reecritN = 0
  private var retourA = 0L
  private val refutes = HashSet<String>() // coups adverses que j'ai dû annuler : je les crois moins la fois suivante
  private var occAvant: IntArray? = null
  private var attenteVaine = 0

  init {
    charger()
    tts =
        TextToSpeech(app) { st ->
          if (st == TextToSpeech.SUCCESS) {
            tts?.language = Locale.FRANCE
            tts?.setSpeechRate(0.85f)
          }
        }
    viewModelScope.launch(Dispatchers.IO) {
      try {
        val chemin = app.applicationInfo.nativeLibraryDir + "/libstockfish.so"
        if (!File(chemin).exists()) {
          statut("ERREUR : Stockfish manquant dans l'application.")
        } else {
          moteur = Moteur(chemin)
        }
      } catch (e: Exception) {
        statut("ERREUR Stockfish : ${e.message}")
      }
      chargerModele()
      majPartie()
      if (moteur != null && detecteur != null) {
        try {
          val a = getApplication<Application>()
          @Suppress("DEPRECATION")
          noter("VERSION de l'appli : " + a.packageManager.getPackageInfo(a.packageName, 0).versionName)
        } catch (e: Exception) {}
        statut("Prêt.")
      }
    }
  }

  // ---------------- sauvegarde ----------------
  private fun charger() {
    coups = ArrayList(prefs.getString("coups", "")!!.split(" ").filter { it.isNotBlank() })
    moi = prefs.getString("moi", "w")!![0]
    baseFen = prefs.getString("base", "")!!.ifBlank { null }
    Partie.style = prefs.getInt("style_cases", 0)
    coinsSauves =
        prefs.getString("coins", null)?.let { s ->
          val v = s.split(",").mapNotNull { it.toDoubleOrNull() }
          if (v.size == 8) Array(4) { doubleArrayOf(v[2 * it], v[2 * it + 1]) } else null
        }
  }

  private fun sauver() {
    prefs
        .edit()
        .putString("coups", if (partieFinie && Reglages.FIN_NOUVELLE) "" else coups.joinToString(" "))
        .putString("moi", moi.toString())
        .putString("base", if (partieFinie && Reglages.FIN_NOUVELLE) "" else (baseFen ?: ""))
        .putString("coins", coinsSauves?.joinToString(",") { "${it[0]},${it[1]}" })
        .apply()
  }

  /**
   * Le « coup » de l'adversaire que je vois est l'inverse exact de son coup d'avant (ex. a8b8 puis b8a8) :
   * c'est que son coup d'avant était faux (la pièce n'avait jamais bougé). Je l'enlève de la partie, je garde le tien,
   * et j'attends son vrai coup au lieu de te donner un 2e conseil.
   */
  private fun annulerFauxCoup(c: String, obs: IntArray? = null): Boolean {
    if (!Reglages.FAUX_INVERSE || coups.size < 2 || c.length < 4) return false
    val m = moteur ?: return false
    val prev = coups[coups.size - 2]
    if (prev.length < 4 || c.substring(0, 2) != prev.substring(2, 4) || c.substring(2, 4) != prev.substring(0, 2)) return false
    // un vrai aller-retour existe (ex. le roi revient pour sortir d'un échec) : je ne doute que d'un coup validé de justesse
    if (Reglages.INVERSE_PRUDENT) {
      if (!faiblesIdx.contains(coups.size - 2)) return false
      try {
        if (m.etat(position())[1] == "1") return false // il est en échec : revenir en arrière est un vrai coup
      } catch (e: Exception) { return false }
    }
    return try {
      // coups = [..., mon coup d'avant, son faux coup (prev), mon coup conseillé (mien)]
      val avant = coups.subList(0, coups.size - 2).toList()
      val etatAv = m.etat(positionDe(avant))[0]
      val bAv = Partie.depuisFen(etatAv)
      if (bAv[Partie.caseDe(prev.substring(2, 4))] != '.') return false // c'était une prise : pas un simple aller-retour
      val trait = etatAv.split(" ").getOrNull(1)?.getOrNull(0) ?: return false // l'adversaire (il n'a pas encore joué)
      val mien = coups.last()
      // as-tu déjà joué mon conseil sur l'échiquier ? (dans ce cas tu as joué 2 fois de suite à cause de mon erreur)
      val de = Partie.caseDe(mien.substring(0, 2))
      val vers = Partie.caseDe(mien.substring(2, 4))
      val piece = bAv[de]
      val pion = piece == 'P' || piece == 'p'
      val special = mien.length > 4 || ((piece == 'K' || piece == 'k') && Math.abs((de % 8) - (vers % 8)) == 2) ||
          (pion && (de % 8) != (vers % 8) && bAv[vers] == '.')
      val bMien = bAv.copyOf()
      bMien[vers] = piece
      bMien[de] = '.'
      var joue = false
      if (obs != null && !special && piece != '.') {
        val eAv = Partie.ecart(obs, Partie.occupation(bAv))
        val eMien = Partie.ecart(obs, Partie.occupation(bMien))
        joue = eMien < eAv
      }
      refutes.add(prev)
      coupEnAttente = null
      attendMonCoup = false
      if (joue) {
        val fen = Lecteur.fen(bMien, trait)
        if (m.coupsLegaux("position fen $fen").isEmpty()) return false
        baseFen = fen
        coups.clear()
        noter("FAUX COUP enlevé : $prev n'avait pas été joué (je vois $c). Tu as déjà joué $mien : je repars de l'échiquier réel ($fen), j'attends l'adversaire")
        parle("Je me suis trompée, l'adversaire n'avait pas joué. J'attends son coup.")
      } else {
        coups.clear()
        coups.addAll(avant)
        noter("FAUX COUP enlevé : $prev n'avait pas été joué (je vois $c). Tu n'as pas encore joué $mien : je l'enlève, j'attends l'adversaire")
        parle("Je me suis trompée, l'adversaire n'a pas joué. Ne joue pas ce coup, attends son coup.")
      }
      sauver()
      majPartie()
      statut("Je m'étais trompée : l'adversaire n'avait pas joué. J'attends son coup.")
      verifDemandeeA = SystemClock.elapsedRealtime() + 600
      true
    } catch (e: Exception) {
      false
    }
  }

  /**
   * Des lectures nettes montrent encore que rien n'a bougé depuis qu'on a vu ce coup pour la 1re fois (ex. la tour
   * semble aller en f7 sur une image sur deux) : je ne valide pas, même après une longue attente. Il faut ~8 s sans
   * aucune lecture « rien n'a bougé » pour que le coup passe.
   */
  private fun immobileRecent(coup: String): Boolean {
    if (!Reglages.IMMOBILE || lectureVideo) return false
    val maintenant0 = SystemClock.elapsedRealtime()
    // coup deviné sur plusieurs images sans jamais avoir été le meilleur : je regarde les 12 dernières secondes
    val premier = candPremier[coup] ?: (if (Reglages.IMMOBILE_DEVINE) maintenant0 - 12000L else return false)
    val apres = calmes.count { it >= premier }
    val dernier = calmes.lastOrNull() ?: return false
    val maintenant = SystemClock.elapsedRealtime()
    val bloque = apres >= 2 && maintenant - dernier < 8000L
    if (bloque && maintenant - immobileNoteA > 3000L) {
      immobileNoteA = maintenant
      noter("IMMOBILE : $coup pas validé, $apres lecture(s) nette(s) « rien n'a bougé » depuis (il y a ${(maintenant - dernier) / 1000} s)")
    }
    return bloque
  }
  private var immobileNoteA = 0L
  private var diagDemA = 0L
  private var relancesVues = 0

  /**
   * Roque mal vu : le roi qui arrive en c8/g8 est souvent caché par les pièces de devant, et « la tour va en d8/c8 »
   * explique alors presque aussi bien l'image. Quand le roque est possible et colle presque aussi bien (1 case de plus
   * au plus) qu'un coup de cette tour depuis son coin, je mets le roque devant.
   */
  private fun preferRoque(notes: List<Partie.Note>, b: CharArray): List<Partie.Note> {
    if (!Reglages.ROQUE_PREFERE || notes.isEmpty()) return notes
    val n0 = notes[0]
    val c = n0.coup
    if (c.length < 4) return notes
    val coins = mapOf("a8" to "e8c8", "h8" to "e8g8", "a1" to "e1c1", "h1" to "e1g1")
    val roque = coins[c.substring(0, 2)] ?: return notes
    val de = Partie.caseDe(c.substring(0, 2))
    if (b[de].lowercaseChar() != 'r') return notes
    val i = notes.indexOfFirst { it.coup == roque }
    if (i <= 0 || notes[i].ecart > n0.ecart + 1) return notes
    val l = ArrayList<Partie.Note>(notes.size)
    l.add(Partie.Note(n0.ecart, roque, n0.fin - 0.01))
    l.add(Partie.Note(n0.ecart + 1, c, n0.fin + 1.0))
    for ((j, n) in notes.withIndex()) if (j != 0 && j != i) l.add(n)
    l.sortWith(compareBy<Partie.Note>({ it.ecart }, { it.fin }))
    return l
  }

  private var retypeA = 0L

  /**
   * Partie reprise par relecture de l'échiquier (types de pièces lus de loin, parfois faux : dame lue pion…).
   * Le coup de l'adversaire ne s'explique pas : j'essaie de changer le type d'UNE de ses pièces, et je garde le
   * changement si un coup de cette pièce explique alors presque parfaitement l'image.
   */
  private fun retyper(b: CharArray, obs: IntArray, extras: Int, trait: Char): Boolean {
    if (!Reglages.RETYPER || lectureVideo || baseFen == null) return false
    val m = moteur ?: return false
    val maintenant = SystemClock.elapsedRealtime()
    if (maintenant - retypeA < 2000L) return false
    retypeA = maintenant
    val blanc = trait == 'w'
    var bestE = Int.MAX_VALUE
    var best: CharArray? = null
    var bestCoup = ""
    var bestCase = -1
    var nbBons = 0
    try {
      val e0 = Partie.classe(b, m.coupsLegaux("position fen " + Lecteur.fen(b, trait)), obs).firstOrNull()?.ecart ?: 99
      for (sq in 0 until 64) {
        val p = b[sq]
        if (p == '.' || p.lowercaseChar() == 'k' || Character.isUpperCase(p) != blanc) continue
        for (t in "qrbnp") {
          if (t == p.lowercaseChar()) continue
          if (t == 'p' && (sq < 8 || sq >= 56)) continue
          val b2 = b.copyOf()
          b2[sq] = if (blanc) t.uppercaseChar() else t
          if (!Lecteur.valide(b2)) continue
          val leg = m.coupsLegaux("position fen " + Lecteur.fen(b2, trait)).filter { Partie.caseDe(it.substring(0, 2)) == sq }
          if (leg.isEmpty()) continue
          val n = Partie.classe(b2, leg, obs)[0]
          if (n.ecart - extras > 1 || n.ecart > e0 - 3) continue
          if (n.ecart < bestE) { bestE = n.ecart; best = b2; bestCoup = n.coup; bestCase = sq; nbBons = 1 }
          else if (n.ecart == bestE) nbBons++
        }
      }
      val b2 = best ?: return false
      if (nbBons > 1) {
        noter("TYPE douteux : plusieurs pièces possibles pour expliquer l'image, je ne change rien")
        return false
      }
      val nomCase = "${'a' + bestCase % 8}${8 - bestCase / 8}"
      val fen = Lecteur.fen(b2, trait)
      noter("TYPE CORRIGÉ : en $nomCase ce n'est pas ${nomPiece(b[bestCase].lowercaseChar())} mais ${nomPiece(b2[bestCase].lowercaseChar())} (coup vu : $bestCoup, écart $bestE au lieu de $e0) -> $fen")
      baseFen = fen
      coups.clear()
      faiblesIdx.clear()
      coupEnAttente = null
      sauver()
      majPartie()
      parle("Je m'étais trompée sur une pièce : en $nomCase, c'est ${nomPiece(b2[bestCase].lowercaseChar())}.")
      verifDemandeeA = SystemClock.elapsedRealtime() + 300
      return true
    } catch (e: Exception) {
      return false
    }
  }

  /** Fin de partie : la partie n'est plus gardée en mémoire pour un redémarrage (relancer = nouvelle partie). */
  private fun finirPartie() {
    if (!Reglages.FIN_NOUVELLE) return
    partieFinie = true
    noter("FIN DE PARTIE : relancer l'appli ou « Relire le plateau » démarrera une nouvelle partie")
    sauver()
  }

  /** Oublie la partie finie : on attend une nouvelle partie (pièces en position de départ). */
  private fun oublierPartieFinie() {
    coups.clear(); refutes.clear(); faiblesIdx.clear()
    baseFen = null
    partieActive = false
    partieFinie = false
    placementVu.clear()
    placementDit.clear()
    placementAlerte = false
    annonceApresPlacement = null
    departVerifs = 0
    histoMeil.clear(); calmes.clear(); candPremier.clear()
    sauver()
    majPartie()
    noter("NOUVELLE PARTIE après la fin de la précédente : j'attends les pièces en position de départ")
  }

  private fun positionDe(l: List<String>): String {
    val base = baseFen?.let { "position fen $it" } ?: "position startpos"
    return if (l.isEmpty()) base else "$base moves " + l.joinToString(" ")
  }

  private fun position(): String = positionDe(coups)

  // ---------------- modèle ----------------
  private fun chargerModele() {
    val app = getApplication<Application>()
    val octets: ByteArray? =
        try {
          app.assets.open("best.onnx").use { it.readBytes() }
        } catch (e: Exception) {
          val f = File(app.filesDir, "best.onnx")
          if (f.exists()) f.readBytes() else null
        }
    if (octets == null) {
      _etat.update { it.copy(modeleManquant = true) }
      statut("Il manque le fichier best.onnx : appuie sur « Charger le modèle ».")
      return
    }
    try {
      detecteur = Detecteur(octets)
      _etat.update { it.copy(modeleManquant = false) }
    } catch (e: Exception) {
      statut("ERREUR modèle : ${e.message}")
    }
  }

  fun importerModele(uri: Uri) {
    viewModelScope.launch(Dispatchers.IO) {
      try {
        val app = getApplication<Application>()
        app.contentResolver.openInputStream(uri)!!.use { inp ->
          File(app.filesDir, "best.onnx").outputStream().use { inp.copyTo(it) }
        }
        chargerModele()
        if (detecteur != null) statut("Modèle chargé.")
      } catch (e: Exception) {
        statut("ERREUR copie du modèle : ${e.message}")
      }
    }
  }

  // ---------------- voix et affichage ----------------
  private var dernierDit = ""

  /** dit = ce qui est prononcé ("|" = petite pause), ecran = ce qui est écrit. */
  /** Tant que cette heure n'est pas passée, une phrase importante (alerte de placement) est en cours : les suivantes attendent leur tour au lieu de la couper. */
  @Volatile private var voixProtegeeJusqua = 0L

  private fun parleSansCouper(dit: String, dureeMs: Long = 4500L) {
    parle(dit)
    voixProtegeeJusqua = SystemClock.elapsedRealtime() + dureeMs
  }

  private fun parle(dit: String, ecran: String = dit.replace("|", " ")) {
    dernierDit = dit
    noter("PAROLE : $ecran")
    _etat.update { it.copy(dernierePhrase = ecran) }
    if (lectureVideo) return // analyse d'une vidéo : silence, tout va dans le journal
    val t = tts ?: return
    val parts = dit.split("|").map { it.trim() }.filter { it.isNotEmpty() }
    parts.forEachIndexed { i, s ->
      if (i > 0) t.playSilentUtterance(700, TextToSpeech.QUEUE_ADD, "pause$i")
      val couper = i == 0 && SystemClock.elapsedRealtime() >= voixProtegeeJusqua
      t.speak(s, if (couper) TextToSpeech.QUEUE_FLUSH else TextToSpeech.QUEUE_ADD, null, "phrase$i")
    }
  }

  private fun statut(t: String) {
    Log.i(TAG, t)
    noter("statut : $t")
    _etat.update { it.copy(statut = t) }
  }

  private fun majPartie() {
    val m = moteur ?: return
    try {
      val e = m.etat(position())
      val b = Partie.depuisFen(e[0])
      val sb = StringBuilder()
      for (r in 0 until 8) {
        sb.append(8 - r).append("  ")
        for (c in 0 until 8) sb.append(b[r * 8 + c]).append(' ')
        sb.append('\n')
      }
      sb.append("   a b c d e f g h\n")
      sb.append(if (moi == 'w') "Tu joues les blancs" else "Tu joues les noirs")
      sb.append(" — ").append(coups.size).append(" demi-coups")
      _etat.update { it.copy(partie = sb.toString()) }
    } catch (e: Exception) {
      Log.e(TAG, "majPartie", e)
    }
  }

  // ---------------- partie ----------------
  // pièces mal placées au départ (ex. roi et dame inversés) : vu plusieurs fois de suite -> je le dis une fois
  private val placementVu = HashMap<Int, Pair<Char, Int>>()
  private val placementDit = HashSet<Int>()
  @Volatile private var placementAlerte = false
  private var placementBon = 0
  @Volatile private var placementBloqueDepuis = 0L
  private var departVerifs = 0
  private var annonceApresPlacement: (() -> Unit)? = null
  @Volatile private var placementRappelA = 0L

  private fun nomPiece(t: Char): String =
      when (t) { 'k' -> "un roi"; 'q' -> "une dame"; 'r' -> "une tour"; 'b' -> "un fou"; 'n' -> "un cavalier"; else -> "un pion" }

  private fun verifierPlacement(vue: Lecteur.Vue, b: CharArray) {
    // la reconnaissance du type d'une pièce seule n'est pas assez sûre : je ne signale que deux pièces
    // échangées (chacune vue à la place de l'autre), plusieurs lectures de suite
    val vu = CharArray(64) { if (b[it] == '.') ' ' else vue.typeSur(it) }
    val paires = HashSet<Int>()
    for (s1 in 0 until 64) {
      val a1 = b[s1]
      // (les pions ne comptent pas : un pion échangé avec une pièce n'arrive pas en vrai, c'est une erreur de lecture)
      if (a1 == '.' || a1.lowercaseChar() == 'p' || vu[s1] == ' ' || vu[s1] == a1.lowercaseChar()) continue
      for (s2 in s1 + 1 until 64) {
        val a2 = b[s2]
        if (a2 == '.' || a2.lowercaseChar() == 'p' || a1.isUpperCase() != a2.isUpperCase()) continue
        if (vu[s1] == a2.lowercaseChar() && vu[s2] == a1.lowercaseChar()) paires.add(s1 * 64 + s2)
      }
    }
    // une lecture où ces deux cases sont vues avec leur bon type efface peu à peu le soupçon ; une lecture floue (main, tête qui bouge) ne compte pas
    for (k in placementVu.keys.toList()) {
      if (paires.contains(k)) continue
      val n = (placementVu[k]?.second ?: 0) - 1
      if (n <= 0) placementVu.remove(k) else placementVu[k] = Pair(' ', n)
    }
    if (paires.isNotEmpty()) noter("PLACEMENT ? " + paires.joinToString(" ") { "" + ('a' + (it / 64) % 8) + (8 - (it / 64) / 8) + "-" + ('a' + (it % 64) % 8) + (8 - (it % 64) / 8) + "x" + ((placementVu[it]?.second ?: 0) + 1) })
    if (placementAlerte) {
      placementBon = if (paires.isEmpty()) placementBon + 1 else 0
      if (placementBon >= 3) {
        placementAlerte = false
        placementBon = 0
        placementDit.clear()
        incertain = 0
        noter("PLACEMENT : corrigé")
        placementBloqueDepuis = 0L
        parleSansCouper("C'est bon, les pièces sont bien placées.", 3000L)
        val suite = annonceApresPlacement
        annonceApresPlacement = null
        if (suite != null) suite()
      }
    }
    for (k in paires) {
      if (placementDit.contains(k)) continue
      val n = (placementVu[k]?.second ?: 0) + 1
      placementVu[k] = Pair(' ', n)
      // trois lectures concordantes (une lecture de loin peut confondre un fou et un cavalier)
      if (n >= 3) {
        val s1 = k / 64
        val s2 = k % 64
        val camp = if (b[s1].isUpperCase()) -1 else -2 // une seule alerte par camp
        if (placementDit.contains(camp)) continue
        placementDit.add(camp)
        placementDit.add(k)
        placementAlerte = true
        placementBon = 0
        val c1 = "" + ('a' + s1 % 8) + (8 - s1 / 8)
        val c2 = "" + ('a' + s2 % 8) + (8 - s2 / 8)
        noter("PLACEMENT : pièces échangées en $c1 et $c2")
        placementBloqueDepuis = SystemClock.elapsedRealtime()
        placementRappelA = placementBloqueDepuis
        parleSansCouper("Attention : des pièces mal placées ont été repérées chez les ${if (camp == -1) "blancs" else "noirs"}.")
      }
    }
  }

  /** Bouton « Relire le plateau » : même après un échec et mat (ou une erreur), on relit l'échiquier et on continue. */
  fun relireLePlateau() {
    viewModelScope.launch(Dispatchers.Default) {
      relectureForcee = true
      relireEssais = 0
      tamponLectures.clear()
      autoReprise = true
      if (partieFinie && Reglages.FIN_NOUVELLE) {
        // la partie est finie : je repars sur une nouvelle partie (j'attends les pièces en position de départ)
        oublierPartieFinie()
      }
      // je garde l'échiquier que je suis (le chercher à neuf peut échouer en fin de partie) : la relecture se fait
      // dans le suivi, sur les couleurs vues
      if (!(Reglages.RELIRE_SUIVI && partieActive && (coups.isNotEmpty() || baseFen != null))) partieActive = false
      attendMonCoup = false
      coupEnAttente = null
      incertain = 0
      lectureVue = null
      annonceApresPlacement = null
      departVerifs = 0
      statut("Je relis tout l'échiquier…")
      parle("Je relis le plateau.")
    }
  }

  fun nouvellePartie(blancs: Boolean) {
    viewModelScope.launch(Dispatchers.Default) {
      relectureForcee = false
      tamponLectures.clear()
      placementVu.clear()
      placementDit.clear()
      placementAlerte = false
      annonceApresPlacement = null
      departVerifs = 0
      coups.clear(); refutes.clear(); faiblesIdx.clear()
      partieFinie = false
      baseFen = null
      partieActive = true
      autoReprise = true
      attendMonCoup = false
      moi = if (blancs) 'w' else 'b'
      coupEnAttente = null
      incertain = 0
      sauver()
      if (blancs) proposer("Nouvelle partie. ")
      else {
        parle("Nouvelle partie. Tu as les noirs. J'attends le coup des blancs.")
        statut("J'attends le coup des blancs.")
      }
      majPartie()
    }
  }

  /** Annule le dernier coup de l'adversaire (et ma réponse), si je me suis trompé. */
  fun annuler() {
    viewModelScope.launch(Dispatchers.Default) {
      val m = moteur ?: return@launch
      val trait = m.etat(position())[0].split(" ")[1][0]
      // Si c'est au tour de l'adversaire, le dernier coup est le mien : on enlève les 2 derniers.
      val n = if (trait != moi) 2 else 1
      if (coups.size >= n && coups.isNotEmpty()) {
        repeat(n) { coups.removeAt(coups.size - 1) }
        sauver()
        coupEnAttente = null
        attendMonCoup = false
        parle("Coup annulé. Remets les pièces comme avant le coup de l'adversaire.")
        statut("Dernier coup adverse annulé.")
      }
      majPartie()
    }
  }

  /** Coup de l'adversaire tapé à la main (ex. e7e5). */
  fun coupManuel(texte: String) {
    viewModelScope.launch(Dispatchers.Default) {
      val m = moteur ?: return@launch
      val legaux = m.coupsLegaux(position())
      var uci = texte.trim().lowercase()
      if (uci !in legaux && uci.length == 4) {
        // départ et arrivée inversés (ex. a5g5 au lieu de g5a5) : on essaie dans l'autre sens
        val inverse = uci.substring(2, 4) + uci.substring(0, 2)
        if (inverse in legaux) uci = inverse
      }
      if (uci !in legaux) {
        statut("« $texte » n'est pas un coup légal ici. Exemple : e7e5")
        return@launch
      }
      val b = Partie.depuisFen(m.etat(position())[0])
      val phrase = Partie.decrire(b, uci)
      coups.add(uci)
      sauver()
      proposer("Adversaire : $phrase. ")
      majPartie()
    }
  }

  /** Change la façon de dire les cases et fait entendre un exemple. */
  fun changerStyle() {
    val st = (Partie.style + 1) % 4
    Partie.style = st
    prefs.edit().putInt("style_cases", st).apply()
    val b = Partie.depuisFen("rnbqkbnr/pppppppp/8/8/8/8/PPPPPPPP/RNBQKBNR w KQkq - 0 1")
    val essai = Partie.dire(b, "e2e4") + ".|" + Partie.dire(b, "g1f3") + ".|" + Partie.dire(b, "f1b5") + "."
    statut("Façon de dire les cases : n° ${st + 1} sur 4.")
    parle(essai)
  }

  fun repeter() {
    val p = dernierDit
    if (p.isNotBlank()) parle(p, _etat.value.dernierePhrase)
  }

  /** Demande à Stockfish mon coup, l'annonce et l'ajoute à la partie. */
  /** Donne mon coup. Renvoie false (sans rien annoncer) si ce coup est impossible d'après ce que la caméra voit. */
  private fun proposer(prefixe: String, prefixeDit: String = "", vue: Lecteur.Vue? = null): Boolean {
    val m = moteur ?: return true
    val pos = position()
    if (lectureVideo) {
      // analyse d'une vidéo : je ne conseille rien, je dis seulement ce que je vois jouer (blancs ou noirs)
      if (prefixe.isNotBlank()) noter("COUP VU : " + prefixe.replace("Adversaire : ", "").trim())
      return true
    }
    val legaux = m.coupsLegaux(pos)
    if (legaux.isEmpty() && baseFen != null) {
      // la position vient d'une lecture de l'échiquier (pas d'une partie suivie coup par coup) : elle peut être fausse,
      // je ne déclare donc pas la partie terminée
      parle(prefixe + "Je ne trouve plus de coup possible, mais je ne suis pas sûre de la position. Vérifie le plateau, ou lance une nouvelle partie.")
      statut("Position douteuse : aucun coup possible. Vérifie le plateau.")
      return true
    }
    if (legaux.isEmpty()) {
      val echec = m.etat(pos)[1] == "1"
      parle(prefixe + if (echec) "Échec et mat. La partie est finie." else "Pat. Match nul.")
      statut("Partie terminée.")
      partieActive = false
      autoReprise = false
      estimerNiveau()
      finirPartie()
      return true
    }
    val coup = m.meilleurCoup(pos, TEMPS_MOTEUR) ?: return true
    val b = Partie.depuisFen(m.etat(pos)[0])
    var dejaJoue = false
    if (vue != null && coup.length >= 4) {
      // ma pièce ne peut pas aller sur une case où la caméra voit déjà une de mes pièces : la position que j'ai en tête est fausse
      val de = (8 - (coup[1] - '0')) * 8 + (coup[0] - 'a')
      val vers = (8 - (coup[3] - '0')) * 8 + (coup[2] - 'a')
      val couleur = if (Character.isUpperCase(b[de])) 1 else 2
      if (b[vers] == '.' && vue.occupant(vers) == couleur) {
        // ... sauf si tu as déjà joué exactement ce coup (sa case de départ est vide) : j'ai vu le coup adverse en retard
        if (!(Reglages.DEJA_JOUE && vue.occupant(de) == 0 && !vue.hors[de])) return false
        dejaJoue = true
      }
    }
    val phrase = Partie.decrire(b, coup)
    val dite = Partie.dire(b, coup)
    occAvant = Partie.occupation(b)
    noter("PROPOSE $coup (coups avant : ${coups.size}, derniers : ${coups.takeLast(4)})")
    dernierePropA = SystemClock.elapsedRealtime()
    attendMonCoup = true
    attenteVaine = 0
    coups.add(coup)
    attendMonCoupPour = coups.size
    dernierConseil = coup
    dernierConseilA = SystemClock.elapsedRealtime()
    sauver()
    val pos2 = position()
    val fini = m.coupsLegaux(pos2).isEmpty()
    val echec = m.etat(pos2)[1] == "1"
    val douteux = fini && baseFen != null
    if (fini && !douteux) {
      partieActive = false
      autoReprise = false
      estimerNiveau()
      finirPartie()
    }
    val suite =
        when {
          douteux -> " Ça ressemble à un mat, mais ma lecture du plateau n'est pas sûre : vérifie."
          fini && echec -> " Échec et mat, tu as gagné !"
          fini -> " Pat, match nul."
          echec -> " Échec."
          else -> ""
        }
    if (dejaJoue) {
      // tu as déjà joué ce coup pendant que je regardais le coup adverse : je n'attends plus ton coup
      attendMonCoup = false
      noter("DEJA JOUE : $coup")
      parle("${prefixe}Tu as déjà joué : $phrase.$suite", "${prefixe}Tu as déjà joué : $phrase.$suite")
      statut("Tu as déjà joué : $phrase.$suite J'attends l'adversaire.")
      majPartie()
      return true
    }
    parle("$prefixeDit$dite.$suite", "${prefixe}Joue : $phrase.$suite")
    statut("TON COUP : $phrase.$suite")
    majPartie()
    return true
  }


  // ---------------- niveau estimé de l'adversaire (seulement à la fin d'une partie) ----------------
  /** Compare chaque coup de l'adversaire au meilleur coup de Stockfish et en déduit un Elo approximatif. Ne touche à rien d'autre. */
  private fun estimerNiveau() {
    val m = moteur ?: return
    if (lectureVideo) return
    val liste = ArrayList<String>(coups)
    val base = baseFen
    val moiCamp = moi
    viewModelScope.launch(Dispatchers.Default) {
      try {
        // je laisse finir l'annonce de fin de partie
        var att = 0
        while (tts?.isSpeaking == true && att++ < 100) kotlinx.coroutines.delay(200)
        kotlinx.coroutines.delay(1500)
        fun pos(n: Int): String {
          val b = base?.let { "position fen $it" } ?: "position startpos"
          return if (n == 0) b else "$b moves " + liste.subList(0, n).joinToString(" ")
        }
        val pertes = ArrayList<Int>()
        var coupsAdv = 0
        for (i in liste.indices) {
          val trait = m.etat(pos(i))[0].split(" ")[1][0]
          if (trait == moiCamp) continue // c'est un coup à moi
          coupsAdv++
          if (coupsAdv <= 5) continue // les premiers coups sont souvent appris par cœur : ça ne dit rien du niveau
          val avant = m.evaluation(pos(i), 150) // du point de vue de celui qui joue
          val apres = -m.evaluation(pos(i + 1), 150) // idem, après le coup réellement joué
          pertes.add(Math.min(300, Math.max(0, avant - apres)))
        }
        if (pertes.size < 5) {
          noter("NIVEAU : partie trop courte pour estimer (${pertes.size} coups analysés)")
          return@launch
        }
        val acpl = pertes.sum().toDouble() / pertes.size
        fun elo(x: Double): Int = (Math.round(3100.0 * Math.exp(-0.0105 * x) / 50.0) * 50L).toInt().coerceIn(400, 3000)
        val f = 1.0 + 1.5 / Math.sqrt(pertes.size.toDouble())
        val milieu = elo(acpl)
        val bas = elo(acpl * f)
        val haut = elo(acpl / f)
        val grosses = pertes.count { it >= 200 }
        noter("NIVEAU : ${pertes.size} coups analysés, perte moyenne ${"%.0f".format(acpl)} centipions, $grosses grosse(s) erreur(s) -> ~$milieu ($bas à $haut)")
        parle("Niveau estimé de l'adversaire : environ $milieu Elo, entre $bas et $haut.")
        statut("Niveau estimé de l'adversaire : environ $milieu Elo (entre $bas et $haut), d'après ${pertes.size} coups.")
      } catch (e: Exception) {
        noter("NIVEAU : erreur $e")
      }
    }
  }

  private fun partieEnCours(): Boolean {
    val m = moteur ?: return false
    if (!partieActive) return true // on cherche encore la partie
    // pièces mal placées au départ : je continue à regarder (pour dire « C'est bon » puis donner le premier coup)
    if (placementAlerte || annonceApresPlacement != null) return true
    return try {
      val pos = position()
      val trait = m.etat(pos)[0].split(" ")[1][0]
      trait != moi && m.coupsLegaux(pos).isNotEmpty()
    } catch (e: Exception) {
      false
    }
  }

  // ---------------- analyse d'une image ----------------
  /** Photo choisie dans la galerie (pour tester sans les lunettes). */
  fun analyserFichier(uri: Uri) {
    if (!occupe.compareAndSet(false, true)) return
    viewModelScope.launch(Dispatchers.Default) {
      try {
        val octets =
            getApplication<Application>().contentResolver.openInputStream(uri)!!.use { it.readBytes() }
        val bmp = Detecteur.decode(octets)
        idImg = -1L
        if (bmp == null) statut("Image illisible.") else analyser(bmp)
      } catch (e: Exception) {
        statut("ERREUR : ${e.message}")
      } finally {
        occupe.set(false)
      }
    }
  }

  /** Vidéo de la galerie (filmée avec les lunettes ou le téléphone), rejouée en temps réel comme si c'était en direct. */
  @Volatile private var lectureVideo = false

  fun analyserVideo(uri: Uri) {
    statut("Vidéo choisie, je démarre…")
    lectureVideo = true // la caméra en direct se met en pause pendant la vidéo
    viewModelScope.launch(Dispatchers.Default) {
      val r = android.media.MediaMetadataRetriever() // grandes images pour l'analyse
      val r2 = android.media.MediaMetadataRetriever() // petites images pour suivre le plateau
      var pris = false
      val analyseOcc = AtomicBoolean(false)
      try {
        var attente = 0
        while (!occupe.compareAndSet(false, true)) {
          kotlinx.coroutines.delay(100)
          if (++attente > 100) {
            statut("Je suis occupée, réessaie la vidéo dans un instant.")
            return@launch
          }
        }
        pris = true
        // la vidéo repart d'une partie neuve : l'appli reconnaît seule la position de départ
        coups.clear()
        baseFen = null
        partieActive = false
        autoReprise = true
        attendMonCoup = false
        coupEnAttente = null
        incertain = 0
        petitEcart = 0
        sauver()
        majPartie()
        suivi.reset()
        quadAncre = null
        rotVideoSure = false
        votes.clear()
        suiveur = Suiveur(Echiquier.depart())
        idImg = -1L
        dernierAncrage = 0L
        plateauSur = null
        r.setDataSource(getApplication<Application>(), uri)
        r2.setDataSource(getApplication<Application>(), uri)
        val dureeMs = (r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION) ?: "0").toLong()
        if (dureeMs <= 0) {
          statut("Vidéo illisible.")
          return@launch
        }
        statut("Lecture de la vidéo (${dureeMs / 1000} s)…")
        noter("VIDEO : lecture de ${dureeMs / 1000} s")
        val debut = SystemClock.elapsedRealtime()
        var nbPetites = 0
        val nbImages = (r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT) ?: "0").toIntOrNull() ?: 0
        val cadence = if (nbImages > 0) nbImages * 1000.0 / dureeMs else 30.0
        var idx = 0
        var dernierBattement = -2000L
        while (true) {
          val t = SystemClock.elapsedRealtime() - debut
          if (t >= dureeMs) break
          if (t - dernierBattement >= 2000L) {
            dernierBattement = t
            noter("VIDEO : battement t=${t / 1000} s image=$idx analyse=${analyseOcc.get()}")
          }
          val cible = (t * cadence / 1000.0).toInt()
          if (nbImages > 0 && idx >= nbImages) break
          if (idx < cible - 10) idx = cible // en retard : on saute des images (comme une caméra en direct), la vidéo dure toujours 1 minute
          if (idx > cible + 1) {
            kotlinx.coroutines.delay(10)
            continue
          }
          // décodage de plusieurs images de suite (rapide) ; sinon, repli sur une image à la fois
          var lot: List<Bitmap>? = null
          if (nbImages > 0) {
            try {
              lot = r2.getFramesAtIndex(idx, 4)
            } catch (e: Exception) {
              lot = null
            }
          }
          if (lot.isNullOrEmpty()) {
            val un =
                r2.getScaledFrameAtTime(
                    (idx * 1000.0 / cadence * 1000).toLong(),
                    android.media.MediaMetadataRetriever.OPTION_CLOSEST, 1280, 1280)
            lot = if (un != null) listOf(un) else null
            if (lot == null) {
              idx++
              continue
            }
          }
          val images: List<Bitmap> = lot ?: emptyList()
          var dernier: Bitmap? = null
          for (fb in images) {
            // 1) le suivi du plateau reçoit chaque image, comme avec la caméra en direct
            val pw = 320
            val ph = Math.max(1, Math.round(320f * fb.height / fb.width))
            val petit = Bitmap.createScaledBitmap(fb, pw, ph, true)
            val px = IntArray(pw * ph)
            petit.getPixels(px, 0, pw, 0, 0, pw, ph)
            val y = ByteArray(pw * ph)
            for (k in px.indices) {
              val p = px[k]
              y[k] = ((((p shr 16) and 255) + 2 * ((p shr 8) and 255) + (p and 255)) / 4).toByte()
            }
            suivi.frame(y, pw, ph)
            if (petit !== fb) petit.recycle()
            nbPetites++
            idx++
            dernier = fb
          }
          // 2) l'analyse (coups) travaille à son rythme sur la dernière image du lot, avec la position du plateau suivie
          val grande = dernier
          if (grande != null && !analyseOcc.get() && analyseOcc.compareAndSet(false, true)) {
            val id = suivi.id()
            val img = if (grande.width > 1280) Bitmap.createScaledBitmap(grande, 1280, Math.round(1280f * grande.height / grande.width), true) else grande
            launch {
              val t0 = SystemClock.elapsedRealtime()
              try {
                idImg = id
                analyser(img)
              } catch (e: Throwable) {
                Log.w(TAG, "analyse vidéo", e)
                noter("VIDEO : ERREUR analyse : $e")
              } finally {
                val d = SystemClock.elapsedRealtime() - t0
                if (d > 1500L) noter("VIDEO : analyse lente (${d} ms)")
                analyseOcc.set(false)
              }
            }
          }
          for (fb in images) if (fb !== dernier) fb.recycle()
        }
        var att = 0
        while (analyseOcc.get() && att++ < 100) kotlinx.coroutines.delay(100)
        noter("VIDEO : fin, $nbPetites images suivies sur ${nbImages} (cadence ${Math.round(cadence)}/s)")
        statut("Vidéo terminée.")
        ecrireJournal()
      } catch (e: Throwable) {
        noter("VIDEO : ERREUR $e")
        statut("ERREUR vidéo : ${e.message}")
      } finally {
        try { r.release() } catch (e: Exception) {}
        try { r2.release() } catch (e: Exception) {}
        lectureVideo = false
        suiveur = null
        svBase = emptyList()
        idImg = -1L
        suivi.reset()
        if (pris) occupe.set(false)
      }
    }
  }

  private var suiveur: Suiveur? = null

  /**
   * Lecture d'une vidéo : plusieurs historiques de coups sont suivis en parallèle ; celui qui colle le mieux
   * avec toutes les images gagne (un coup raté ou une main devant l'échiquier ne casse plus rien).
   */
  private fun analyserAvecSuiveur(img: Bitmap, det: Detecteur) {
    val sv = suiveur ?: return
    val tDeb = SystemClock.elapsedRealtime()
    val plateauImg = trouverPlateau(img, det)
    val tPlateau = SystemClock.elapsedRealtime() - tDeb
    if (plateauImg == null || !plateauVu) {
      noter("suiveur : image ignorée (pas de plateau)")
      return
    }
    val rc1 = coinsPour(plateauImg, img, rotMem)
    var px1 = Array(4) { doubleArrayOf(rc1.coins[it][0] * img.width, rc1.coins[it][1] * img.height) }
    if (moi == 'b') px1 = arrayOf(px1[2], px1[3], px1[0], px1[1])
    val r0 = det.detecte(img, px1) ?: return
    val vue = Detecteur.vue(r0.pts, px1)
    val nb = vue.nbPieces()
    _etat.update {
      it.copy(
          image = Detecteur.dessine(img, px1, r0.obs),
          details = "pièces vues $nb · coups suivis ${sv.confirmes().size} · rotation $rotMem",
      )
    }
    if (nb < 18) {
      noter("suiveur : image ignorée (pièces vues : $nb)")
      return
    }
    val tSv = SystemClock.elapsedRealtime()
    sv.observe(vue)
    val meil = sv.meilleur()
    val tFin = SystemClock.elapsedRealtime()
    noter(
        "suiveur : vues=$nb meilleur=${meil.historique().takeLast(3)} confirmés=${sv.confirmes().size}" +
            " | ms : plateau=$tPlateau modèle=${det.tpsOrt} prépa=${det.tpsPrep} suiveur=${tFin - tSv} total=${tFin - tDeb} | $diagQs")
    val conf = sv.confirmes()
    if (conf != coups) {
      val avant = ArrayList<String>(coups)
      coups.clear()
      coups.addAll(conf)
      var e = Echiquier.depart()
      for ((i, c) in conf.withIndex()) {
        if (i >= avant.size || avant[i] != c) noter("COUP VU : " + Partie.decrire(e.b, c))
        e = e.jouer(c)
      }
      sauver()
      majPartie()
    }
  }

  private var svBase: List<String> = emptyList()

  /** Suivi de partie par hypothèses, en parallèle de la lecture normale (sert à se recaler après un coup raté). */
  private var svFen: String? = null
  private var echecsPropose = 0

  private fun suiveurPour(): Suiveur {
    val sv = suiveur
    // mon dernier conseil n'est pas encore vu joué : le suivi part de la position d'avant (tu peux jouer autre chose)
    val reel: List<String> = if (Reglages.REMPLACE_CONSEIL && dernierEstMonConseil()) coups.subList(0, coups.size - 1) else coups
    if (sv != null && svFen == baseFen && reel.size >= svBase.size) {
      val conf = ArrayList<String>(svBase)
      conf.addAll(sv.confirmes())
      var k = 0
      while (k < conf.size && k < reel.size && conf[k] == reel[k]) k++
      // la partie suivie reste valable tant que la partie lue ne la contredit pas
      if (k >= minOf(conf.size, reel.size) && k >= svBase.size) return sv
    }
    svBase = ArrayList<String>(reel)
    svFen = baseFen
    var e = baseFen?.let { Echiquier.depuisFen(it) } ?: Echiquier.depart()
    for (c in svBase) e = e.jouer(c)
    val nouveau = Suiveur(e)
    suiveur = nouveau
    return nouveau
  }

  @Volatile private var tPlateauLu = 0L
  @Volatile private var tConv = 0L
  // ---------------- tu as joué un autre coup que celui que je t'ai donné ----------------
  private var autreCoupVu: String? = null
  private var autreCoupN = 0

  /**
   * Le dernier coup de la partie est celui que je t'ai conseillé, mais l'échiquier montre que tu as joué un
   * autre coup : je le reconnais (2 lectures concordantes) et je le prends à la place.
   */
  private fun verifierMonAutreCoup(vue: Lecteur.Vue, actuel: Int, extras: Int): Boolean {
    val m = moteur ?: return false
    if (coups.isEmpty()) return false
    // je viens à peine de te donner ce coup : tu n'as pas eu le temps d'en jouer un autre (c'est la lecture qui flotte)
    if (SystemClock.elapsedRealtime() - dernierConseilA < 4000L) return false
    val prop = coups.last()
    val avant = coups.subList(0, coups.size - 1).toList()
    val posAv = positionDe(avant)
    val eAv = m.etat(posAv)
    if (eAv[0].split(" ")[1][0] != moi) return false // le dernier coup n'est pas le mien
    val bAv = Partie.depuisFen(eAv[0])
    var meil: String? = null
    var eMeil = 99
    var eSecond = 99
    for (mv in m.coupsLegaux(posAv)) {
      if (mv == prop) continue
      val e = vue.ecart(Partie.apres(bAv, mv)) - extras
      if (e < eMeil) { eSecond = eMeil; eMeil = e; meil = mv } else if (e < eSecond) eSecond = e
    }
    val eSans = vue.ecart(bAv) - extras // tu n'as encore rien joué
    // une prise ne change qu'une case de couleur : il faut une image nette (écart 0) ; sinon écart 1 au plus
    val prise = meil != null && bAv[Partie.caseDe(meil.substring(2, 4))] != '.'
    val maxE = if (!Reglages.AUTRE_STRICT) 2 else if (prise) 0 else 1
    if (meil == null || eMeil > maxE || eMeil > actuel - extras - 2 || eMeil > eSans - 2 || eSecond - eMeil < 1) {
      autreCoupN = 0
      autreCoupVu = null
      return false
    }
    autreCoupN = if (autreCoupVu == meil) autreCoupN + 1 else 1
    autreCoupVu = meil
    noter("AUTRE COUP vu : $meil au lieu de $prop (${autreCoupN}e lecture, écart=$eMeil)")
    // un autre coup que celui que je t'ai conseillé change ma mémoire : il faut le voir deux fois de suite
    if (autreCoupN < (if (Reglages.AUTRE_STRICT) 3 else 2)) {
      verifDemandeeA = SystemClock.elapsedRealtime() + 300
      return true
    }
    autreCoupN = 0
    autreCoupVu = null
    coups[coups.size - 1] = meil
    attendMonCoup = false
    coupEnAttente = null
    incertain = 0
    attenteVaine = 0
    dernierePropA = SystemClock.elapsedRealtime()
    noter("TON COUP JOUE : $meil au lieu de $prop")
    sauver()
    majPartie()
    parle("Tu as joué : ${Partie.dire(bAv, meil)}.", "Tu as joué : ${Partie.decrire(bAv, meil)}.")
    statut("Tu as joué : ${Partie.decrire(bAv, meil)}. J'attends l'adversaire.")
    return true
  }

  // ---------------- l'adversaire a joué ET toi aussi, avant que je l'aie annoncé ----------------
  private var deuxCoupsVu: String? = null
  private var deuxCoupsN = 0

  /** Cherche un coup de l'adversaire suivi d'un coup à moi qui expliquent nettement l'image (2 lectures). */
  private fun verifierDeuxCoups(vue: Lecteur.Vue, fen: String, actuel: Int, extras: Int): Boolean {
    if (fen.split(" ")[1][0] == moi) return false
    val e0 = Echiquier.depuisFen(fen)
    var meil: String? = null
    var eMeil = 99
    var eSecond = 99
    for (x in e0.coups()) {
      val e1 = e0.jouer(x)
      for (y in e1.coups()) {
        val ec = vue.ecart(e1.jouer(y).b) - extras
        if (ec < eMeil) { eSecond = eMeil; eMeil = ec; meil = "$x $y" } else if (ec < eSecond) eSecond = ec
      }
    }
    if (meil == null || eMeil > 1 || eMeil > actuel - extras - 3 || eSecond - eMeil < 2) {
      deuxCoupsN = 0
      deuxCoupsVu = null
      return false
    }
    deuxCoupsN = if (deuxCoupsVu == meil) deuxCoupsN + 1 else 1
    deuxCoupsVu = meil
    noter("DEUX COUPS vus : $meil (${deuxCoupsN}e lecture, écart=$eMeil)")
    if (deuxCoupsN < 2) {
      verifDemandeeA = SystemClock.elapsedRealtime() + 300
      return true
    }
    deuxCoupsN = 0
    deuxCoupsVu = null
    val (x, y) = meil.split(" ")
    val b0 = e0.b
    val b1 = e0.jouer(x).b
    coups.add(x)
    coups.add(y)
    attendMonCoup = false
    coupEnAttente = null
    incertain = 0
    attenteVaine = 0
    dernierePropA = SystemClock.elapsedRealtime()
    noter("DEUX COUPS acceptés : adversaire $x, toi $y")
    sauver()
    majPartie()
    parle("Adversaire : ${Partie.dire(b0, x)}.|Tu as joué : ${Partie.dire(b1, y)}.", "Adversaire : ${Partie.decrire(b0, x)}. Tu as joué : ${Partie.decrire(b1, y)}.")
    statut("Tu as joué : ${Partie.decrire(b1, y)}. J'attends l'adversaire.")
    return true
  }

  // ---------------- coup non autorisé ----------------
  @Volatile private var coupInterditVu: String? = null // dernier déplacement interdit vu (ex. "h7h4")
  private var coupInterditN = 0
  private var coupInterditDit: String? = null // déjà annoncé (on ne le répète pas)

  private fun nomCase(k: Int): String = "" + ('a' + k % 8) + (8 - k / 8)

  /**
   * L'adversaire a déplacé une pièce d'une case vers une autre, mais ce déplacement n'est pas permis
   * (pion qui avance de 3 cases, coup qui laisse son roi en échec…) : je le dis et j'attends qu'il la remette.
   * Retourne true si c'est le cas (alors il ne faut pas se plaindre de « coup incompris »).
   */
  /**
   * Tant que mon conseil n'est pas confirmé (attendMonCoup), la partie contient déjà ce coup : si je jugeais l'image par rapport à
   * cette position, je prendrais ton coup (ou une pièce encore dans la main) pour un coup interdit de l'autre camp.
   * Je juge donc par rapport à la position d'AVANT mon conseil, où c'est à moi de jouer.
   */
  private fun verifierInterditSelonEtat(obs: IntArray, b: CharArray, legaux: List<String>, trait: Char, echec: Boolean, vues: Int, attendues: Int): Boolean {
    if (attendMonCoup && coups.isNotEmpty() && coups.last() == dernierConseil) {
      val m = moteur ?: return false
      return try {
        val pre = coups.subList(0, coups.size - 1).toList()
        val pos = positionDe(pre)
        val e = m.etat(pos)
        val bp = Partie.depuisFen(e[0])
        verifierInterdit(obs, bp, m.coupsLegaux(pos), moi, e[1] == "1", vues, bp.count { it != '.' })
      } catch (x: Exception) { false }
    }
    return verifierInterdit(obs, b, legaux, trait, echec, vues, attendues)
  }

  private fun verifierInterdit(obs: IntArray, b: CharArray, legaux: List<String>, trait: Char, echec: Boolean, vues: Int, attendues: Int): Boolean {
    val att = Partie.occupation(b)
    val c = if (trait == 'w') 1 else 2
    val parties = ArrayList<Int>()
    val arrivees = ArrayList<Int>()
    var autres = 0
    for (k in 0 until 64) {
      if (att[k] == obs[k]) continue
      when {
        att[k] == c && obs[k] == 0 -> parties.add(k)
        obs[k] == c && att[k] != c -> arrivees.add(k)
        obs[k] == 0 -> {} // pièce de l'autre camp pas vue (bord de l'image, main) : ça ne change rien au coup
        else -> autres++
      }
    }
    // une main sur l'échiquier ou une lecture brouillée : je ne conclus rien
    val net = parties.size == 1 && arrivees.size == 1 && autres <= 1 && vues >= attendues - 2
    if (!net) {
      coupInterditN = 0
      coupInterditVu = null
      return false
    }
    val coup = nomCase(parties[0]) + nomCase(arrivees[0])
    if (legaux.any { it.startsWith(coup) }) {
      coupInterditVu = null
      return false
    }
    coupInterditN = if (coupInterditVu == coup) coupInterditN + 1 else 1
    coupInterditVu = coup
    noter("INTERDIT vu : $coup (${coupInterditN}e lecture)")
    if (coupInterditN < 2) {
      verifDemandeeA = SystemClock.elapsedRealtime() + 300
      return true
    }
    if (coupInterditDit != coup) {
      coupInterditDit = coup
      val piece = b[parties[0]].lowercaseChar()
      val nom = nomPiece(piece).let { if (it.startsWith("une")) "la " + it.substringAfter(' ') else "le " + it.substringAfter(' ') }
      val remets = if (piece == 'q' || piece == 'r') "Remets-la" else "Remets-le"
      val raison = if (echec) " Le roi est en échec." else ""
      noter("NON AUTORISE : $coup")
      parle(
          "Coup non autorisé.|${Partie.maj(nom)} en ${Partie.caseParlee(parties[0])} ne peut pas aller en ${Partie.caseParlee(arrivees[0])}.$raison|$remets à sa place.",
          "Coup non autorisé : $nom en ${nomCase(parties[0])} ne peut pas aller en ${nomCase(arrivees[0])}.$raison $remets à sa place.")
    }
    statut("Coup non autorisé (${coup}). J'attends que la pièce soit remise.")
    incertain = 0
    verifDemandeeA = SystemClock.elapsedRealtime() + 500
    return true
  }

  private var retourK = 0
  /** Nombre de coups juste après mon dernier conseil (pour savoir si le dernier coup est un conseil pas encore vérifié). */
  private var attendMonCoupPour = -1
  private var dernierConseil = ""
  @Volatile private var dernierConseilA = 0L
  private var retourN = 0

  /** L'image colle nettement mieux avec la partie d'il y a 1 à 4 coups : ces coups n'ont pas eu lieu, je les enlève. */
  private fun revenirEnArriere(vue: Lecteur.Vue, actuel: Int, extras: Int, minK: Int = 1): Boolean {
    val m = moteur ?: return false
    if (coups.isEmpty()) return false
    var mk = 0
    var me = 99
    for (k in minK..minOf(4, coups.size)) {
      val pre = coups.subList(0, coups.size - k).toList()
      val e = try { vue.ecart(Partie.depuisFen(m.etat(positionDe(pre))[0])) - extras } catch (x: Exception) { 99 }
      if (e < me) { me = e; mk = k }
    }
    val attendu = try { vue.attenduesVisibles(Partie.depuisFen(m.etat(position())[0])) } catch (x: Exception) { 0 }
    if (vue.nbPieces() < seuilMain(attendu)) { retourK = 0; return false } // main devant : j'attends
    if (mk == 0 || me > 4 || me > actuel - extras - 2) { retourK = 0; return false }
    if (retourK != mk) { retourK = mk; retourN = 1; return false }
    retourN++
    if (retourN < 2) return false // vu deux fois de suite avant d'agir
    retourK = 0
    val enleves = coups.takeLast(mk)
    val traitAvant = try { m.etat(positionDe(coups.subList(0, coups.size - mk).toList()))[0].split(" ")[1][0] } catch (x: Exception) { ' ' }
    if (mk == 1 && traitAvant == moi && attendMonCoupPour == coups.size && coups.last() == dernierConseil) {
      // c'est seulement le coup que je viens de te conseiller, pas encore joué (ou joué puis remis) :
      // je le garde et je ne le répète pas, j'attends simplement que tu le joues
      attendMonCoup = true
      coupEnAttente = null
      incertain = 0
      attenteVaine = 0
      noter("RETOUR : mon conseil ${enleves} pas encore joué, j'attends (écart=$me, actuel=$actuel)")
      statut("J'attends que tu joues ton coup.")
      return true
    }
    if (Reglages.REFUTES) refutes.addAll(enleves)
    retourA = SystemClock.elapsedRealtime()
    repeat(mk) { coups.removeAt(coups.size - 1) }
    attendMonCoup = false
    coupEnAttente = null
    incertain = 0
    attenteVaine = 0
    noter("RETOUR EN ARRIERE : $mk coup(s) enlevé(s) $enleves (écart=$me, actuel=$actuel)")
    sauver()
    majPartie()
    val trait = m.etat(position())[0].split(" ")[1][0]
    if (trait == moi) {
      // c'est de nouveau à moi : un de mes coups a été enlevé (tu ne l'avais pas joué, ou tu l'as repris)
      if (mk == 1) proposer("Coup annulé. ", "Coup annulé.|") else proposer("")
    } else {
      // le dernier coup de l'adversaire a été enlevé : il a remis sa pièce
      parle("Coup adverse annulé.")
      statut("Coup adverse annulé. J'attends son coup.")
    }
    return true
  }

  // ---------------- preuve accumulée sur plusieurs images ----------------
  private var cumulPour = ""
  private val cumul = HashMap<String, Double>()
  private var cumulN = 0
  private val vuOccupe = IntArray(64) // images (depuis le dernier changement de position) où la case était vue occupée par chaque camp
  private val vuOccupeN = IntArray(64)
  private val derniersObs = ArrayDeque<IntArray>()
  private val videeN = IntArray(64) // images de suite où la case n'a pas la pièce du camp qui joue
  private val indiceN = IntArray(64) // images où une pièce (même mal vue) du camp qui joue apparaît sur cette case vide
  private var arriveeDevinee = false

  private fun videeDepuis(s: Int, camp: Int): Int = videeN[s]

  /**
   * Additionne, image après image, l'écart de chaque coup possible avec ce qu'on voit. Renvoie un coup quand :
   * sa case de départ, vue occupée par la pièce depuis le dernier changement, est vide sur les 3 dernières images
   * (sans main devant), et il explique nettement mieux les images que tout autre coup.
   * (Une pièce mal lue depuis toujours ne « bouge » jamais : il faut l'avoir vue sur sa case puis la voir partir.)
   */
  private fun cumuler(b: CharArray, notes: List<Partie.Note>, actuelFin: Double, obs: IntArray, faible: IntArray, attendues: Int, vues: Int, trait: Char, extras: Int): String? {
    val cle = (baseFen ?: "") + "|" + coups.joinToString(" ")
    if (cle != cumulPour) {
      cumulPour = cle
      cumul.clear()
      cumulN = 0
      videeN.fill(0)
      indiceN.fill(0)
      vuOccupe.fill(0)
      vuOccupeN.fill(0)
      derniersObs.clear()
    }
    if (vues < seuilMain(attendues)) return null // main devant : cette image ne compte pas
    val camp = if (trait == 'w') 1 else 2
    // (pendant que j'attends ton coup, les pièces de l'adversaire n'ont pas bougé : je les note quand même)
    for (s in 0 until 64) if (obs[s] == camp) vuOccupe[s]++ else if (obs[s] >= 0) vuOccupeN[s]++
    for (s in 0 until 64) videeN[s] = if (obs[s] >= 0 && obs[s] != camp) videeN[s] + 1 else if (obs[s] < 0) videeN[s] else 0
    for (s in 0 until 64) if (b[s] == '.' && (obs[s] == camp || faible[s] == camp)) indiceN[s]++
    if (attendMonCoup) return null
    derniersObs.addLast(obs.clone())
    while (derniersObs.size > 3) derniersObs.removeFirst()
    // (écart de chaque coup par rapport au meilleur de cette image : une image floue où tout va mal ne noie pas les autres)
    val minFin = notes.minOfOrNull { it.fin } ?: 0.0
    for (n in notes) cumul[n.coup] = (cumul[n.coup] ?: 0.0) + minOf(n.fin - minFin, 3.0)
    cumulN++
    if (cumulN < 4 || derniersObs.size < 3) return null
    val tri = cumul.entries.sortedBy { it.value }
    if (tri.isEmpty()) return null
    val best = tri[0]
    val second = tri.firstOrNull { it.key.substring(0, 4) != best.key.substring(0, 4) }?.value ?: Double.MAX_VALUE
    if (Reglages.REFUTES && refutes.contains(best.key)) return null // déjà annulé une fois : seule une lecture nette le validera
    val de = Partie.caseDe(best.key.substring(0, 2))
    val videe = derniersObs.all { it[de] >= 0 && it[de] != camp }
    if (Reglages.DEBUG_CUMUL) noter("CUMULDBG n=$cumulN vidée=$videe vuOcc=${vuOccupe[de]} videeN=${videeN[de]} top=" + tri.take(8).joinToString(" ") { "${it.key}:${Math.round(it.value * 10) / 10.0}" })
    if (!videe || vuOccupe[de] < 2) return null
    if (second - best.value < 3.0) {
      // la pièce est bien partie de sa case, mais je vois mal où elle est arrivée (cachée derrière une autre…) :
      // après un moment, je prends parmi ses arrivées possibles celle que Stockfish juge la plus logique
      if (!Reglages.ARRIVEE_PROBABLE) return null
      val dep = best.key.substring(0, 2)
      val memeDepart = tri.filter { it.key.startsWith(dep) && it.value - best.value < 3.0 }.map { it.key }
      // (un coup rival ne compte que si sa case de départ est, elle aussi, vide depuis un moment)
      val autres = tri.any { !it.key.startsWith(dep) && it.value - best.value < 3.0 && videeN[Partie.caseDe(it.key.substring(0, 2))] >= 3 }
      if (autres || memeDepart.size < 2 || memeDepart.size > 6 || videeDepuis(de, camp) < 5) return null
      // d'abord les indices : la pièce, même mal reconnue, a souvent été entrevue sur sa case d'arrivée
      val indices = memeDepart.map { Pair(it, indiceN[Partie.caseDe(it.substring(2, 4))]) }.sortedByDescending { it.second }
      // (l'image actuelle doit coller à ce coup : sinon la partie que j'ai en tête est sans doute fausse ailleurs)
      fun colle(c: String): Boolean = (notes.firstOrNull { it.coup == c }?.ecart ?: 99) - extras <= 3
      if (indices[0].second >= (if (Reglages.IMMOBILE_DEVINE) 3 else 2) && indices[0].second >= (indices.getOrNull(1)?.second ?: 0) + 2 && colle(indices[0].first) && !immobileRecent(indices[0].first)) {
        noter("CUMUL : arrivée mal vue pour $dep, entrevue en ${indices[0].first.substring(2, 4)} (${indices.joinToString { "${it.first.substring(2, 4)}:${it.second}" }})")
        return indices[0].first
      }
      // arrivée cachée : la pièce a quitté sa case depuis un moment ; parmi ses arrivées possibles, celles vues
      // nettement vides sont exclues, et une case juste derrière une pièce aussi haute (ou plus) peut la cacher.
      // S'il en reste UNE seule, c'est là qu'elle est allée.
      if (Reglages.ARRIVEE_CACHEE && videeDepuis(de, camp) >= 8) {
        val haut = mapOf('p' to 1, 'r' to 2, 'n' to 3, 'b' to 4, 'q' to 5, 'k' to 6)
        val hMoi = haut[b[de].lowercaseChar()] ?: 9
        val devant = if (moi == 'w') 8 else -8 // case juste devant, du côté de la caméra
        val possibles = memeDepart.filter { c ->
          val d = Partie.caseDe(c.substring(2, 4))
          val vueVide = derniersObs.all { it[d] == 0 }
          val f = d + devant
          val cache = f in 0..63 && b[f] != '.' && (haut[b[f].lowercaseChar()] ?: 0) >= hMoi
          val entrevue = derniersObs.any { it[d] < 0 || it[d] == camp }
          !vueVide || cache || entrevue
        }
        if (possibles.size == 1 && colle(possibles[0]) && !immobileRecent(possibles[0])) {
          noter("ARRIVÉE CACHÉE : $dep vide depuis ${videeDepuis(de, camp)} images, seule arrivée possible ${possibles[0].substring(2, 4)} (exclues : ${memeDepart.filter { it != possibles[0] }.joinToString { it.substring(2, 4) }})")
          return possibles[0]
        }
      }
      // jamais de coup adverse deviné : si je ne l'ai pas vu clairement, j'attends
      return null
    }
    val nb = notes.firstOrNull { it.coup == best.key } ?: return null
    if (nb.ecart - extras > 3) return null
    // (une pièce de derrière, cachée par celle de devant, « disparaît » sans avoir bougé : il faut AUSSI l'avoir vue arriver)
    val versC = Partie.caseDe(best.key.substring(2, 4))
    val arriveeVue = derniersObs.count { it[versC] == camp } >= 2 || indiceN[versC] >= 3
    if (!arriveeVue) return null
    noter("CUMUL : ${best.key} sur $cumulN images (avance sur le 2e : ${Math.round((second - best.value) * 10) / 10.0}), case $de vue occupée ${vuOccupe[de]} fois puis vide")
    return best.key
  }

  /** Nombre de pièces vues sur les dernières images (pour reconnaître une main devant l'échiquier). */
  private val nbRecents = ArrayDeque<Int>()

  /**
   * En dessous de ce nombre de pièces vues, une main (ou autre chose) cache l'échiquier : je ne valide rien.
   * Certaines pièces ne sont jamais vues depuis cet angle (cachées derrière d'autres, au bord de l'image) : ce qui compte,
   * c'est une baisse soudaine par rapport aux images d'avant, pas l'écart avec le nombre de pièces de la partie.
   */
  private fun seuilMain(attendues: Int): Int {
    if (!Reglages.MAIN_RELATIVE || nbRecents.size < 4) return attendues - 2
    // nombre habituel de pièces vues ces dernières images (médiane : une main qui passe ne la change pas)
    val tri = nbRecents.sorted()
    val habituel = tri[tri.size / 2]
    return minOf(attendues, habituel) - 2
  }

  /** Le dernier coup de la partie est-il mon conseil (pas encore vu joué) ? */
  private fun dernierEstMonConseil(): Boolean {
    if (coups.isEmpty() || coups.last() != dernierConseil) return false
    val m = moteur ?: return false
    return try {
      m.etat(positionDe(coups.subList(0, coups.size - 1)))[0].split(" ")[1][0] == moi
    } catch (e: Exception) {
      false
    }
  }

  /** La lecture normale ne comprend plus : si le suivi par hypothèses a une autre version de la partie, je la prends. */
  private fun recalerSurSuiveur(vue: Lecteur.Vue? = null, actuel: Int = 99): Boolean {
    val sv = suiveur ?: return false
    if (svFen != baseFen) return false
    val conf = ArrayList<String>(svBase)
    conf.addAll(sv.confirmes())
    if (conf == coups) return false
    var k = 0
    while (k < conf.size && k < coups.size && conf[k] == coups[k]) k++
    if (k == conf.size) return false // le suivi est en retard sur la partie : rien de nouveau
    // le suivi ne doit qu'ajouter des coups à la partie (pas réécrire ce qui a été validé), et pas plus de 2 d'un coup.
    // Exception : mon dernier conseil, que tu n'as peut-être pas suivi, peut être remplacé par le coup que tu as vraiment joué
    // (puis la réponse de l'adversaire).
    val remplace = Reglages.REMPLACE_CONSEIL && k == coups.size - 1 && conf.size - k <= 2 && dernierEstMonConseil()
    // le coup de l'adversaire m'a échappé et tu as déjà joué le tien : le suivi ajoute les deux (si l'image colle nettement)
    val deuxAjouts = Reglages.REMPLACE_CONSEIL && k == coups.size && conf.size - coups.size == 2
    var reecrit = false
    if ((k < coups.size && !remplace) || (conf.size - coups.size > 1 && !deuxAjouts)) {
      // ma partie en mémoire est peut-être fausse (faux coups enregistrés) : si, image après image, la version du suivi colle
      // nettement mieux, au bout de 6 lectures de suite je la prends quand même
      var ok = false
      if (vue != null && Reglages.REECRITURE) {
        try {
          val m0 = moteur
          val attendu0 = if (m0 != null) vue.attenduesVisibles(Partie.depuisFen(m0.etat(position())[0])) else 0
          val nv = if (m0 != null) vue.ecart(Partie.depuisFen(m0.etat(positionDe(conf))[0])) else 99
          if (vue.nbPieces() >= seuilMain(attendu0) && nv <= 3 && nv + 3 <= actuel) {
            reecritN++
            ok = reecritN >= 6
          } else reecritN = 0
        } catch (e: Exception) { reecritN = 0 }
      }
      if (!ok) {
        noter("RECALAGE refusé : le suivi réécrit la partie (commun=$k, partie=${coups.size}, suivi=${conf.size})")
        return false
      }
      reecrit = true
      reecritN = 0
      noter("RECALAGE forcé : ma partie en mémoire ne colle plus, je prends celle que je vois (commun=$k)")
    }
    // un coup que je viens d'annuler, ou une annulation il y a moins de 4 s : le suivi ne le remet pas
    if (Reglages.RECALAGE_STRICT) {
      if (SystemClock.elapsedRealtime() - retourA < 4000L) return false
      if (conf.subList(k, conf.size).any { refutes.contains(it) }) {
        noter("RECALAGE refusé : coup déjà annulé une fois ${conf.subList(k, conf.size)}")
        return false
      }
    }
    // le suivi ne peut ajouter qu'un coup de l'adversaire (mes coups, c'est moi qui les donne)
    try {
      val m1 = moteur
      if (!remplace && m1 != null && m1.etat(position())[0].split(" ")[1][0] == moi) {
        noter("RECALAGE refusé : le suivi ajoute un coup de mon camp ${conf.takeLast(1)}")
        return false
      }
    } catch (e: Exception) {}
    // l'image actuelle doit coller nettement mieux avec la partie du suivi qu'avec la mienne (sinon le suivi s'est trompé)
    if (vue != null) {
      val m0 = moteur ?: return false
      // une main sur l'échiquier cache des pièces : je ne valide rien tant qu'elle est là
      val attendu = try { vue.attenduesVisibles(Partie.depuisFen(m0.etat(position())[0])) } catch (e: Exception) { 0 }
      if (vue.nbPieces() < seuilMain(attendu)) {
        noter("RECALAGE refusé : des pièces sont cachées (vues=${vue.nbPieces()}, attendues=$attendu)")
        return false
      }
      val nouvel = try { vue.ecart(Partie.depuisFen(m0.etat(positionDe(conf))[0])) } catch (e: Exception) { 99 }
      val ajout = conf.size - coups.size
      // ajouter un coup adverse sans l'avoir accepté normalement : il faut que l'image colle nettement mieux
      val faible = Reglages.RECALAGE_STRICT && (nouvel > 2 || nouvel + 2 > actuel)
      if (nouvel > 8 || nouvel >= actuel || faible || (ajout >= 2 && nouvel > actuel - 2) || ((remplace || deuxAjouts) && (nouvel > actuel - 3 || nouvel > 5))) {
        noter("RECALAGE refusé : l'image ne colle pas (écart suivi=$nouvel, actuel=$actuel), suivi=${conf.takeLast(3)}")
        return false
      }
    }
    for (i in k until conf.size) faiblesIdx.add(i) // coups venus d'un recalage : validés de justesse
    noter("RECALAGE sur le suivi : ${conf.size} coups (avant : ${coups.size}), dernier : ${conf.takeLast(3)}${if (remplace) " (mon conseil ${coups.last()} remplacé)" else ""}${if (deuxAjouts) " (2 coups ajoutés)" else ""}")
    // ce que je dis : le coup que tu as vraiment joué (si ce n'est pas mon conseil), puis celui de l'adversaire
    var dit = ""
    try {
      val m2 = moteur
      val debut = if (reecrit) maxOf(k, conf.size - 2) else k
      if (m2 != null) {
        // je raconte le trajet net de chaque pièce : un aller-retour (coup faux puis défait) ne se dit pas,
        // et « c6→a5 puis a5→e5 » se dit « c6→e5 »
        val k0 = maxOf(0, debut - 2)
        val fen0 = m2.etat(positionDe(conf.subList(0, k0)))[0]
        val b0 = Partie.depuisFen(fen0)
        var camp = fen0.split(" ")[1][0]
        val nets = ArrayList<Array<Any>>() // camp, de, vers, dernier indice
        for (i in k0 until conf.size) {
          val c = conf[i]
          val de = c.substring(0, 2)
          val prec = nets.lastOrNull { it[0] == camp && it[2] == de }
          if (prec != null) {
            prec[2] = c.substring(2, 4)
            prec[3] = i
          } else nets.add(arrayOf<Any>(camp, de, c.substring(2, 4), i))
          camp = if (camp == 'w') 'b' else 'w'
        }
        for (n in nets) {
          if (n[1] == n[2] || (n[3] as Int) < debut) continue
          val mv = "${n[1]}${n[2]}"
          dit += if (n[0] == moi) "Tu as joué : ${Partie.decrire(b0, mv)}. " else "Adversaire : ${Partie.decrire(b0, mv)}. "
        }
      }
    } catch (e: Exception) {}
    coups.clear()
    coups.addAll(conf)
    coupEnAttente = null
    attendMonCoup = false
    sauver()
    majPartie()
    statut("Je me recale sur la partie que je vois.")
    verifDemandeeA = SystemClock.elapsedRealtime() + 600
    // si c'est maintenant à moi de jouer, je donne le coup tout de suite (sinon plus rien ne se passe : je n'analyse que pendant le tour de l'adversaire)
    try {
      val m = moteur
      if (m != null) {
        val pos = position()
        val trait = m.etat(pos)[0].split(" ")[1][0]
        if (trait == moi && m.coupsLegaux(pos).isNotEmpty()) {
          noter("RECALAGE : c'est à moi, je propose un coup")
          // (je dis toujours quel coup adverse j'ai retrouvé, sinon tu ne sais pas sur quoi je me suis recalé)
          proposer(dit)
        } else if (dit.isNotEmpty()) {
          parle(dit.trim())
          statut(dit.trim() + " J'attends l'adversaire.")
        }
      }
    } catch (e: Exception) {
      noter("RECALAGE : proposition impossible : ${e.message}")
    }
    return true
  }

  private fun analyser(img: Bitmap) {
    val m = moteur ?: return statut("Stockfish n'est pas prêt.")
    val det = detecteur ?: return statut("Le modèle n'est pas chargé.")
    val tDebA = SystemClock.elapsedRealtime()
    _etat.update { it.copy(enAnalyse = true) }
    Lecteur.cadreW = img.width
    Lecteur.cadreH = img.height
    try {
      if (!partieActive) {
        demarrageAuto(img, det, m)
        return
      }
      if (lectureVideo) {
        analyserAvecSuiveur(img, det)
        return
      }
      val pos = position()
      val e = m.etat(pos)
      val trait = e[0].split(" ")[1][0]
      val legaux = m.coupsLegaux(pos)
      if (legaux.isEmpty()) return statut("La partie est terminée. Lance une nouvelle partie.")
      // (en lecture de vidéo, je lis aussi les coups des noirs : celui qui filme joue les deux camps)
      // (pendant l'alerte « pièces mal placées » du départ, je ne donne pas encore de coup : je regarde les pièces)
      if (trait == moi && !lectureVideo && !placementAlerte && annonceApresPlacement == null) {
        // c'est à moi : on n'a pas encore proposé de coup (ex. après une annulation)
        proposer("")
        return
      }

      val b = Partie.depuisFen(e[0])
      // On ne sait pas dans quel sens le téléphone est tenu : on essaie les 4 rotations
      // de l'image et on garde celle où les pièces collent le mieux avec la partie.
      var meil: Lecture? = null
      val candidats = ArrayList<IntArray>()
      candidats.add(Partie.occupation(b))
      for (m1 in legaux) candidats.add(Partie.occupation(Partie.apres(b, m1)))
      val ordre = if (lectureVideo && rotVideoSure) listOf(rotMem) else listOf(rotMem) + listOf(0, 90, 180, 270).filter { it != rotMem }
      val tPl0 = SystemClock.elapsedRealtime()
      fenetreDecalee = false
      val plateauImg = trouverPlateau(img, det)
      tPlateauLu = SystemClock.elapsedRealtime() - tPl0
      if (plateauImg == null) {
        _etat.update { it.copy(image = Detecteur.dessine(img, null, null)) }
        statut("Je cherche l'échiquier…")
        return
      }
      // la caméra vient de bouger et je ne retrouve pas le quadrillage : l'ancien est sans doute faux, j'attends
      if (!plateauVu && SystemClock.elapsedRealtime() - dernierMouvement < 400L) {
        statut("Je cherche l'échiquier…")
        verifDemandeeA = SystemClock.elapsedRealtime() + 800
        return
      }
      for (rot in ordre) {
        // l'image reste droite (les pièces doivent être debout pour être reconnues) : c'est le plateau qu'on
        // tourne, en décalant les coins d'un cran (4 orientations possibles du plateau)
        val im = img
        val rc1 = coinsPour(plateauImg, img, rot)
        var px1 = Array(4) { doubleArrayOf(rc1.coins[it][0] * im.width, rc1.coins[it][1] * im.height) }
        if (moi == 'b') px1 = arrayOf(px1[2], px1[3], px1[0], px1[1])
        val r0 = det.detecte(im, px1) ?: continue
        // plateau coupé par le bord de l'image : le quadrillage trouvé peut être décalé d'une ou deux cases.
        // J'essaie les décalages et je garde celui qui colle à la partie que j'ai en tête (s'il est nettement meilleur).
        if (Reglages.FENETRE) px1 = recalerFenetre(r0.pts, px1, b, legaux)
        // recalage fin des coins grâce aux pièces (la position attendue est connue)
        px1 = Detecteur.raffine(r0.pts, px1, candidats)
        val r1 = Detecteur.Resultat(Detecteur.observer(r0.pts, px1) ?: r0.obs, r0.nbPieces, r0.pts, r0.faibles)
        val vue1 = Detecteur.vue(r0.pts, px1)
        val act1 = vue1.ecart(b)
        val notes1 = preferRoque(Lecteur.classeSouple(vue1, b, legaux), b)
        val q = minOf(act1, notes1[0].ecart)
        if (meil == null || q < meil.qualite) meil = Lecture(rot, im, px1, rc1, r1, act1, notes1, q, r0.obs, vue1)
        if (q <= 6) break
        // partie en cours : l'orientation est connue, essayer les 3 autres coûte 3 analyses de plus pour rien
        if (rot == rotMem && coups.size >= 2 && q <= 14) break
      }
      if (meil == null) {
        _etat.update { it.copy(image = Detecteur.dessine(img, null, null)) }
        statut("Je ne vois pas bien l'échiquier.")
        return
      }
      val choix: Lecture = meil
      // le quadrillage a été recalé grâce à la partie : le suivi image par image repart de là (pas du quadrillage décalé)
      if (Reglages.FENETRE && fenetreDecalee && choix.qualite <= 6) {
        val fr2 = Array(4) { doubleArrayOf(choix.px[it][0] / img.width, choix.px[it][1] / img.height) }
        plateauSur = fr2
        plateauSurA = SystemClock.elapsedRealtime()
        if (idImg >= 0L) {
          suivi.ancre(idImg, fr2)
          quadAncre = fr2
          dernierAncrage = SystemClock.elapsedRealtime()
        }
      }
      if (lectureVideo && choix.qualite <= 4) rotVideoSure = true
      if (!lectureVideo && plateauVu && choix.vue.nbPieces() >= 18) {
        try {
          suiveurPour().observe(choix.vue)
        } catch (e: Exception) {
          Log.w(TAG, "suiveur", e)
        }
      }
      val rc = choix.rc
      val px = choix.px
      val r = choix.r
      val actuel = choix.actuel
      val notes = choix.notes
      val imgOk = choix.im
      val meilleur = notes[0]
      val marge = Partie.marge(notes)
      val margeF = Partie.margeFine(notes)
      // pièces vues en trop (pièces prises posées près de l'échiquier, doublons) : elles gonflent tous les écarts
      // de la même façon, donc on les met de côté pour juger si une lecture est crédible
      // (pièces attendues sur les cases visibles seulement : une case hors du cadre ne compte pas)
      val attendues = choix.vue.attenduesVisibles(b)
      val extras = maxOf(0, choix.vue.nbPieces() - attendues)
      noter(
          "lecture : écart=$actuel meilleur=${meilleur.coup}(${meilleur.ecart}) marge=$marge fine=${Math.round(margeF * 10) / 10.0}" +
              " extras=$extras vues=${choix.vue.nbPieces()} attendues=$attendues hors=${choix.vue.nbHors()} décal=${Math.round(Lecteur.decal * 100) / 100.0} attendMonCoup=$attendMonCoup coups=${coups.size} moi=$moi" +
              " | ms=${SystemClock.elapsedRealtime() - tDebA} plateau=$tPlateauLu${if (plateauRapide) "(rapide)" else ""} conv=$tConv modèle=${det.tpsOrt} prépa=${det.tpsPrep}" +
              " rot=${choix.rot} coins=" + choix.px.joinToString(";") { "${it[0].toInt()},${it[1].toInt()}" })
      // la position est sûre (tout colle) : je règle le décalage des pieds des pièces sur ce que je vois
      if (relectureForcee && partieActive) {
        // bouton « Relire le plateau » pendant la partie : je recale ma mémoire sur les couleurs vues
        relireEssais++
        try {
          val rec = concilier(b, r.obs, revenantHistoire())
          if (rec != null) {
            if (adopter(rec, moi, "C'est repris, j'ai recalé la partie. ")) {
              noter("RELECTURE dans le suivi : partie recalée")
              return
            }
          } else if (relireEssais >= 8) {
            noter("RELECTURE : conciliation impossible, je relis toutes les pièces")
            if (relireTout(choix, true)) { relectureForcee = false; return }
          }
        } catch (e: Exception) {
          Log.w(TAG, "relecture", e)
        }
        if (relireEssais >= 25) relectureForcee = false
        statut("Je relis l'échiquier, ne touche à rien…")
        return
      }
      if (Reglages.DECAL_AUTO && actuel - extras <= 1 && choix.vue.nbPieces() >= attendues - 1 && attendues >= 16 && choix.vue.nbHors() <= 16) {
        val rd = choix.vue.residu(b)
        if (!rd.isNaN()) Lecteur.decal = (Lecteur.decal + 0.3 * rd).coerceIn(-0.15, 0.45)
      }
      nbRecents.addLast(choix.vue.nbPieces())
      while (nbRecents.size > 12) nbRecents.removeFirst()
      // historique des meilleurs coups lus (pour repérer deux coups qui se disputent la même lecture)
      if (histoNb != coups.size) { histoMeil.clear(); calmes.clear(); candPremier.clear(); histoNb = coups.size }
      run {
        val tH = SystemClock.elapsedRealtime()
        histoMeil.add(Triple(tH, meilleur.coup, meilleur.ecart - extras))
        if (!candPremier.containsKey(meilleur.coup)) candPremier[meilleur.coup] = tH
        // lecture nette (toutes les pièces vues ou presque) où la position actuelle colle au moins aussi bien que le meilleur coup :
        // c'est la preuve que rien n'a bougé
        if ((if (Reglages.CALME_STRICT) actuel < meilleur.ecart else actuel <= meilleur.ecart) && choix.vue.nbPieces() >= attendues - 1) {
          calmes.add(tH)
          while (calmes.size > 40) calmes.removeAt(0)
        }
        while (histoMeil.size > 14 || (histoMeil.isNotEmpty() && tH - histoMeil[0].first > 9000L)) histoMeil.removeAt(0)
      }
      // l'échiquier n'est pas (ou mal) dans l'image (tête tournée, main devant) : je ne conclus rien, j'attends
      if (!lectureVideo && choix.vue.nbHors() > 32) doutePlateau = true // quadrillage sans doute faux : recherche à neuf
      if (!lectureVideo && (choix.vue.nbPieces() < attendues * 2 / 3 || choix.vue.nbHors() > 32)) {
        statut("Je ne vois pas bien l'échiquier. Regarde-le en entier.")
        verifDemandeeA = SystemClock.elapsedRealtime() + 600
        return
      }
      if (!lectureVideo && coups.size <= 4 && actuel - extras <= 5 && choix.vue.nbPieces() >= attendues - 2) verifierPlacement(choix.vue, b)
      if (!lectureVideo && placementAlerte && coups.size <= 4) {
        val t = SystemClock.elapsedRealtime()
        if (t - placementBloqueDepuis > 90_000L) {
          // filet de sécurité : si l'alerte était une erreur de lecture, je ne bloque pas la partie pour toujours
          noter("PLACEMENT : alerte levée au bout de 90 s")
          placementAlerte = false
          placementBloqueDepuis = 0L
          val suite = annonceApresPlacement
          annonceApresPlacement = null
          if (suite != null) suite()
        } else {
          statut("Pièces mal placées : remets-les bien en place avant de continuer.")
          if (t - placementRappelA > 14_000L) {
            placementRappelA = t
            parleSansCouper("Remets d'abord les pièces bien en place avant de commencer la partie.", 5000L)
          }
          verifDemandeeA = SystemClock.elapsedRealtime() + 600
          return
        }
      }
      if (forceRelire) {
        relectures++
        if (relectures > 14) {
          forceRelire = false
          relectures = 0
        } else {
          statut("Je relis l'échiquier pour me recaler…")
          verifDemandeeA = SystemClock.elapsedRealtime() + 800
          if (relireTout(choix, relectures >= 6)) {
            forceRelire = false
            relectures = 0
          }
          return
        }
      }
      if (actuel - extras <= 1) enregistrer(imgOk, e[0], px, coups.size)
      _etat.update {
        it.copy(
            image = Detecteur.dessine(imgOk, px, r.obs),
            details =
                "pièces vues ${r.nbPieces} · écart actuel $actuel · meilleur ${meilleur.coup} (${meilleur.ecart})" +
                    " · marge $marge (fine %.1f) · plateau %.2f · rotation ${choix.rot}".format(margeF, rc.score),
        )
      }

      // marge d'un seul cran : acceptée si l'écart fin est net ; le coup est alors confirmé par une 2e photo
      // juste après que je t'ai donné ton coup, l'adversaire n'a pas eu le temps de répondre : on est plus exigeant
      // (un coup « fantôme » dû à une main ou une ombre ne doit pas me faire annoncer un 2e coup de suite)
      val recent = SystemClock.elapsedRealtime() - dernierePropA < 6000L
      // le coup doit coller mieux que « personne n'a joué » : en nombre d'erreurs, ou (à égalité) en précision
      val cActuel = choix.vue.compare(b)
      val actuelFin = cActuel[0] + cActuel[1]
      val mieuxQueRien =
          actuel - meilleur.ecart >= (if (recent) 2 else 1) ||
              actuelFin - meilleur.fin >= (if (recent) 1.6 else 0.7) ||
              (lectureVideo && marge >= 3)
      // en vidéo, la main cache souvent des pièces : on compare surtout aux autres coups possibles
      val plausibleVideo =
          lectureVideo && meilleur.ecart - extras <= 9 && marge >= 1 && margeF >= 1.0 &&
              actuel - meilleur.ecart >= 2 && mieuxQueRien
      val plausible =
          (meilleur.ecart - extras <= 4 && (marge >= 2 || (marge >= 1 && margeF >= 0.25)) && mieuxQueRien) ||
              plausibleVideo
      // vidéo : un coup qui revient souvent en tête avec une marge nette est accepté, même si la main cache des pièces
      if (lectureVideo && !attendMonCoup) {
        if (meilleur.ecart - extras <= 12 && marge >= 2 && choix.vue.nbPieces() >= 20) {
          votes.add(meilleur.coup)
          if (votes.size > 8) votes.removeAt(0)
          val n = votes.count { it == meilleur.coup }
          if (n >= 3) {
            votes.clear()
            coupEnAttente = null
            incertain = 0
            petitEcart = 0
            coinsSauves = rc.coins
            rotMem = choix.rot
            if (annulerFauxCoup(meilleur.coup, r.obs)) return
            noter("ADVERSAIRE accepté (votes) : ${meilleur.coup} (écart=$actuel, marge=$marge)")
            coups.add(meilleur.coup)
            sauver()
            proposer("Adversaire : ${Partie.decrire(b, meilleur.coup)}. ", "", choix.vue)
            return
          }
        }
      }
      if (attendMonCoup) {
        val av = occAvant
        // il a joué son coup : la photo ressemble plus à la position actuelle qu'à celle d'avant,
        // ou bien on reconnaît déjà le coup de l'adversaire (donc il a forcément joué le sien)
        // (une lecture "plausible" ne suffit pas : sinon on pourrait annoncer un 2e coup avant que tu aies joué)
        // (écart d'au moins 2 cases, ou 3 images de suite : une prise ne change qu'une case de couleur, le bruit suffirait à faire croire que tu as joué)
        if (av != null) {
          val eAv0 = Partie.ecart(r.obs, av)
          if (actuel + 2 <= eAv0) { attendMonCoup = false; avisJoue = 0 }
          else if (actuel < eAv0) { if (++avisJoue >= 3) { attendMonCoup = false; avisJoue = 0 } }
          else avisJoue = 0
        }
      }
      // le coup de l'adversaire « colle » à peine (2 cases ou plus qui ne vont pas) : peut-être que TU n'as pas joué le coup que je t'avais conseillé
      // (par exemple le même cavalier, mais en prenant une pièce) ; je regarde si un autre coup de toi + sa réponse explique bien mieux la photo
      if (!lectureVideo && meilleur.ecart - extras >= 2 && verifierInterditSelonEtat(r.obs, b, legaux, trait, e[1] == "1", choix.vue.nbPieces(), attendues)) return
      // je viens de dire « coup non autorisé » : tant que la pièce est encore vue sur la case interdite,
      // je n'accepte pas un coup permis de la même pièce vers une case voisine (lecture trop proche)
      val interdit = coupInterditDit
      if (!lectureVideo && interdit != null && plausible && meilleur.coup.startsWith(interdit.substring(0, 2)) &&
          r.obs[Partie.caseDe(interdit.substring(2, 4))] == (if (trait == 'w') 1 else 2)) {
        statut("Coup non autorisé (${interdit}). J'attends que la pièce soit remise.")
        verifDemandeeA = SystemClock.elapsedRealtime() + 300
        return
      }
      if (!lectureVideo && plausible && meilleur.ecart - extras >= 2 && resynchroniser(choix.vue, meilleur.ecart, extras)) {
        noter("RESYNCHRO avant acceptation : ecart=${meilleur.ecart} extras=$extras coups=${coups.takeLast(3)}")
        return
      }
      // preuve accumulée sur plusieurs images (coup dont la case d'arrivée est mal vue, pièce qui clignote…) :
      // une case qui s'est vidée (on y voyait la pièce sur les images d'avant) + le coup qui l'explique le mieux sur la durée
      if (!lectureVideo && Reglages.CUMUL) {
        val cc = cumuler(b, notes, actuelFin, r.obs, Detecteur.observerFaibles(r, px), attendues, choix.vue.nbPieces(), trait, extras)
        if (cc != null && !plausible && !attendMonCoup && !immobileRecent(cc)) {
          attendMonCoup = false
          incertain = 0
          petitEcart = 0
          coinsSauves = rc.coins
          rotMem = choix.rot
          coupEnAttente = null
          coupInterditDit = null
          if (annulerFauxCoup(cc, r.obs)) return
          noter("ADVERSAIRE accepté (preuve sur plusieurs images) : $cc (écart=$actuel)")
          faiblesIdx.add(coups.size)
          val devine = arriveeDevinee
          arriveeDevinee = false
          coups.add(cc)
          sauver()
          enregistrer(imgOk, m.etat(position())[0], px, coups.size)
          if (!proposer("Adversaire : ${Partie.decrire(b, cc)}${if (devine) ", je crois" else ""}. ", "", choix.vue)) {
            coups.removeAt(coups.size - 1)
            sauver()
            majPartie()
            verifDemandeeA = SystemClock.elapsedRealtime() + 800
          }
          return
        }
      }
      if (!plausible) {
        if (lectureVideo) {
          // en vidéo, un coup en attente survit à une mauvaise image (main devant) pendant 10 s
          if (SystemClock.elapsedRealtime() - coupEnAttenteA > 10000L) coupEnAttente = null
        } else if (verifierMonAutreCoup(choix.vue, actuel, extras)) {
          return
        } else if (actuel - extras >= 3 && verifierDeuxCoups(choix.vue, e[0], actuel, extras)) {
          return
        } else if (coupEnAttente != null) {
          // une lecture ratée (main, reflet, pièce mal vue) n'annule pas le coup en attente : seules deux lectures
          // qui montrent nettement la position d'avant (pièce remise, fausse alerte) l'annulent
          if (actuel - extras <= 1 && choix.vue.nbPieces() >= attendues - 1) {
            contreCoup++
            if (contreCoup >= 2) {
              coupEnAttente = null
              contreCoup = 0
            }
          }
        }
        if (attendMonCoup) {
          // On attend que le joueur joue son coup : on ne se plaint pas pendant qu'il joue.
          val av = occAvant
          val eAv = if (av != null) Partie.ecart(r.obs, av) else 99
          if (eAv - extras > 3 && actuel - extras > 3) {
            attenteVaine++
            if (!lectureVideo && revenirEnArriere(choix.vue, actuel, extras, 2)) return
            if (!lectureVideo && recalerSurSuiveur(choix.vue, actuel)) {
              attenteVaine = 0
              return
            }
            if (attenteVaine >= 2) {
              // la photo ne ressemble ni à avant ni à maintenant : les deux ont dû jouer, on relit normalement
              attendMonCoup = false
              attenteVaine = 0
            }
          } else {
            attenteVaine = 0
          }
          if (attendMonCoup) {
            statut("J'attends que tu joues ton coup.")
            verifDemandeeA = SystemClock.elapsedRealtime() + 1200
            return
          }
        }
        if (!lectureVideo && verifierInterditSelonEtat(r.obs, b, legaux, trait, e[1] == "1", choix.vue.nbPieces(), attendues)) return
        if (actuel - extras >= 2) petitEcart++ else petitEcart = 0
        if (actuel - extras >= 4) {
          incertain++
          if (incertain == 3 || incertain == 8) doutePlateau = true // le quadrillage est peut-être décalé
          if (lectureVideo && incertain >= 3 && rattraper(choix.vue, b, legaux, choix.r.obs, actuel, extras)) {
            incertain = 0
            return
          }
          if (!lectureVideo && revenirEnArriere(choix.vue, actuel, extras)) return
          if (!lectureVideo && incertain >= 1 && recalerSurSuiveur(choix.vue, actuel)) {
            incertain = 0
            return
          }
          if (incertain >= 2 && resynchroniser(choix.vue, meilleur.ecart, extras)) {
            incertain = 0
            return
          }
          if (incertain >= 3 && retyper(b, r.obs, extras, trait)) {
            incertain = 0
            return
          }
          if (incertain >= 4 && relireTout(choix, incertain >= 12)) {
            incertain = 0
            return
          }
          statut("Je ne reconnais pas le coup (essai $incertain).")
          // avec les lunettes, l'image est moins nette : je laisse plus d'essais avant de me plaindre
          val plainte = if (telephone || lectureVideo) 4 else 10
          if (incertain == plainte && coups.size <= 1 && placementAlerte) {
            parle("Remets d'abord les pièces bien en place avant de commencer la partie.")
          } else if (incertain == plainte) statut("Je ne comprends pas le coup de l'adversaire. Vérifie que ses pièces sont bien dans leur case.")
          if (incertain == plainte * 3) parle("Tape le coup de l'adversaire dans la case en bas de l'écran.")
          verifDemandeeA = SystemClock.elapsedRealtime() + 800
        } else if (petitEcart >= 6 && resynchroniser(choix.vue, meilleur.ecart, extras)) {
          // la photo ne change plus mais ne colle pas tout à fait avec la partie : je cherche ce qui s'est passé
          petitEcart = 0
          incertain = 0
        } else {
          incertain = 0
          coupInterditDit = null
          statut("Pas de nouveau coup. J'attends l'adversaire.")
        }
        return
      }
      attendMonCoup = false
      incertain = 0
      petitEcart = 0
      coinsSauves = rc.coins
      rotMem = choix.rot
      val fort = (marge >= 3 && actuel - meilleur.ecart >= 4) || (meilleur.ecart - extras <= 1 && marge >= 2 && actuel - meilleur.ecart >= 2) ||
          (lectureVideo && marge >= 3 && margeF >= 2.0 && meilleur.ecart - extras <= 3)
      if ((!fort || recent) && coupEnAttente != meilleur.coup) {
        coupEnAttente = meilleur.coup
        coupEnAttenteA = SystemClock.elapsedRealtime()
        confirmeCoup = 0
        contreCoup = 0
        statut("Coup probable : ${Partie.decrire(b, meilleur.coup)}. Je vérifie…")
        verifDemandeeA = SystemClock.elapsedRealtime() + 300
        return
      }
      if (!fort && !lectureVideo) {
        // coup peu net : la main de l'adversaire est peut-être encore sur la pièce -> je laisse passer du temps et des lectures concordantes
        val delaiConf = SystemClock.elapsedRealtime() - coupEnAttenteA
        val refute = Reglages.REFUTES && refutes.contains(meilleur.coup)
        val voulu = if (refute) 8 else if (meilleur.ecart - extras >= 3) 3 else 2
        // une main posée sur l'échiquier cache des pièces : tant qu'il en manque, je ne valide pas
        val mainDessus = choix.vue.nbPieces() < seuilMain(attendues)
        // un autre coup revient aussi souvent comme meilleur choix (ex. la dame a bougé mais un pion semble avoir bougé aussi) : j'attends que ça se décante
        val monEc = meilleur.ecart - extras
        val rivaux = histoMeil.filter { it.second != meilleur.coup && it.third <= monEc + 1 }.groupBy { it.second }.mapValues { it.value.size }
        val rivalN = rivaux.values.maxOrNull() ?: 0
        val monN = histoMeil.count { it.second == meilleur.coup }
        val ambigu = rivalN >= 2 && !(delaiConf > 6000L && monN >= 2 * rivalN)
        val immobile = immobileRecent(meilleur.coup)
        if (immobile) {
          statut("Je ne suis pas sûre que l'adversaire ait joué. Je vérifie…")
          verifDemandeeA = SystemClock.elapsedRealtime() + 300
          return
        }
        if (ambigu) noter("AMBIGU : ${meilleur.coup} (x$monN) contre ${rivaux.maxByOrNull { it.value }?.key} (x$rivalN), j'attends")
        if (!mainDessus && !ambigu) confirmeCoup++
        // lecture nette (toutes les pièces vues, le coup colle presque parfaitement) : moins d'attente
        val net = choix.vue.nbPieces() >= attendues - 1 && meilleur.ecart - extras <= 1
        if (mainDessus || ambigu || confirmeCoup < voulu || delaiConf < (if (refute) 5000L else if (net) 700L else 1200L)) {
          verifDemandeeA = SystemClock.elapsedRealtime() + 300
          statut("Coup probable : ${Partie.decrire(b, meilleur.coup)}. Je vérifie…")
          return
        }
      }
      coupEnAttente = null
      coupInterditDit = null
      val phrase = Partie.decrire(b, meilleur.coup)
      if (annulerFauxCoup(meilleur.coup, r.obs)) return
      noter("ADVERSAIRE accepté : ${meilleur.coup} (écart=$actuel, marge=$marge, fort=$fort, récent=$recent)")
      if (!fort) faiblesIdx.add(coups.size) else faiblesIdx.remove(coups.size)
      coups.add(meilleur.coup)
      sauver()
      enregistrer(imgOk, m.etat(position())[0], px, coups.size)
      if (!proposer("Adversaire : $phrase. ", "", choix.vue)) {
        // le coup que je voulais te donner est impossible sur l'échiquier réel : je me suis trompé plus tôt
        coups.removeAt(coups.size - 1)
        sauver()
        majPartie()
        echecsPropose++
        verifDemandeeA = SystemClock.elapsedRealtime() + 800
        if (echecsPropose >= 3) {
          echecsPropose = 0
          forceRelire = true
          relectures = 0
          parle("Je ne suis plus sûr de la position. Je relis l'échiquier. Ne touche à rien.")
          statut("Je relis l'échiquier pour me recaler…")
        }
      }
    } catch (ex: Exception) {
      Log.e(TAG, "analyse", ex)
      statut("ERREUR analyse : ${ex.message}")
    } finally {
      val dureeA = SystemClock.elapsedRealtime() - tDebA
      if (dureeA > 2500L) noter("ANALYSE lente : $dureeA ms (partieActive=$partieActive)")
      val rl = moteur?.relances ?: 0
      if (rl != relancesVues) { relancesVues = rl; noter("STOCKFISH ne répondait plus : relancé ($rl fois)") }
      _etat.update { it.copy(enAnalyse = false) }
    }
  }

  // ---------------- démarrage et reprise automatiques ----------------
  private class Cas(
      val rot: Int,
      val rc: Coins.Resultat,
      val px: Array<DoubleArray>,
      val r: Detecteur.Resultat,
  )

  // dernière position sûre du plateau (fractions de l'image non tournée) : sert quand une image est mauvaise
  private var plateauSur: Array<DoubleArray>? = null
  private var plateauSurA = 0L
  private var doutePlateau = false
  private var plateauVu = true // false quand le quadrillage n'a pas été retrouvé sur la dernière image

  private fun dansQuad(q: Array<DoubleArray>, x: Double, y: Double): Boolean {
    var pos = 0
    var neg = 0
    for (i in 0..3) {
      val a = q[i]
      val b = q[(i + 1) % 4]
      val c = (b[0] - a[0]) * (y - a[1]) - (b[1] - a[1]) * (x - a[0])
      if (c >= 0) pos++ else neg++
    }
    return pos == 4 || neg == 4
  }

  private fun fractionDedans(q: Array<DoubleArray>, pieds: List<DoubleArray>): Double {
    if (pieds.isEmpty()) return 1.0
    var n = 0
    for (p in pieds) if (dansQuad(q, p[0], p[1] - 3.0)) n++
    return n.toDouble() / pieds.size
  }

  /**
   * Repère l'échiquier par son quadrillage (aidé par les pieds des pièces). Si l'image est mauvaise
   * (main devant, pièces qui cachent), on garde la dernière position sûre : le téléphone ne bouge pas.
   */
  private fun trouverPlateau(img: Bitmap, det: Detecteur): Array<DoubleArray>? {
    val maintenant = SystemClock.elapsedRealtime()
    val sur = plateauSur
    // si la lecture est mauvaise depuis un moment, on refait la recherche à neuf (sans a priori ni pieds des pièces)
    val doute = doutePlateau
    doutePlateau = false
    // le suivi image par image donne déjà la position du plateau sur cette image
    val qs: Array<DoubleArray>? = if (idImg >= 0L && suivi.sain()) suivi.quadA(idImg) else null
    // (le suivi sert entre deux recherches ; le quadrillage trouvé le recale à chaque fois, car il est plus précis)
    // sur trépied : on ne refait pas toute la recherche à chaque image
    // (pas de raccourci si ça bouge : le plateau a pu changer de place dans l'image)
    if (!doute && !lectureVideo && sur != null && telephone && maintenant - plateauSurA < 6000L && maintenant - dernierMouvement > 1500L) {
      plateauVu = true
      return sur
    }
    // le suivi image par image tient le plateau et le quadrillage a été retrouvé il y a peu : je saute la recherche
    // du quadrillage (la partie la plus lente de l'analyse), je la refais seulement toutes les ~2,5 s pour recaler
    diagQs = if (qs == null) "qs=non(idImg=$idImg sain=${suivi.sain()} ${suivi.diag()})" else "qs=ok contredit=$contredit age=${maintenant - dernierAncrage}"
    if (!doute && qs != null && partieActive) {
      sautes++
      // je refais la recherche du quadrillage seulement 1 fois sur 3 (ou si elle est très ancienne)
      val qa = quadAncre
      var depl = 1.0
      if (qa != null) {
        depl = 0.0
        for (i in 0 until 4) depl = Math.max(depl, Math.hypot(qs[i][0] - qa[i][0], qs[i][1] - qa[i][1]))
      }
      // simulation sur la vidéo des lunettes : dès que le plateau a bougé de plus de ~2 % de l'image depuis le dernier quadrillage trouvé, le suivi seul dérive trop (jusqu'à une demi-case) : je refais la recherche
      val (seuilDepl, ageMax) = if (telephone || lectureVideo) Pair(0.02, 3000L) else Pair(0.03, 2000L)
      if (depl < seuilDepl && maintenant - dernierAncrage < ageMax) {
        plateauSur = qs
        plateauSurA = maintenant
        plateauVu = true
        return qs
      }
    }
    try {
      val g = Detecteur.gris1000(img)
      val toute = arrayOf(
          doubleArrayOf(0.0, 0.0),
          doubleArrayOf(img.width.toDouble(), 0.0),
          doubleArrayOf(img.width.toDouble(), img.height.toDouble()),
          doubleArrayOf(0.0, img.height.toDouble()),
      )
      // le plateau ne saute pas d'une case entre deux photos : on favorise la position trouvée juste avant
      val ref = qs ?: sur
      val avant: Array<DoubleArray>? =
          if (doute || ref == null || contredit > 0) null else Array(4) { doubleArrayOf(ref[it][0] * g.w, ref[it][1] * g.h) }
      // recherche rapide : je recale le plateau d'avant sur les croisements de cette image (5 fois plus rapide que
      // la recherche complète, essayé sur tes photos : même résultat dans 9 cas sur 10, sinon je fais la complète)
      var res: Lattice.Res? = null
      plateauRapide = false
      if (avant != null && partieActive) {
        val rs = Lattice.suivre(g, avant)
        if (rs != null && rs.v >= Lattice.SEUIL && procheDe(rs.px, avant)) {
          res = rs
          plateauRapide = true
        }
      }
      val pieds = ArrayList<DoubleArray>()
      if (res == null) {
        // en vidéo, quand le suivi tient le plateau, je saute cette première détection (lente) : les pieds ne servent qu'à guider la recherche
        val pts = if ((lectureVideo || !telephone) && qs != null && partieActive) emptyList() else (det.detecte(img, toute)?.pts ?: emptyList())
        val s = g.w.toDouble() / img.width
        for (p in pts) if (p.conf > 0.4) pieds.add(doubleArrayOf(p.x * s, p.y * s))
        res = Lattice.trouve(g, if (doute) ArrayList<DoubleArray>() else pieds, avant)
      }
      // au départ d'une partie, toutes les pièces sont sur le plateau : un quadrillage qui n'en contient que la moitié est faux
      if (res != null && res.v >= Lattice.SEUIL &&
          (partieActive || doute || pieds.size < 12 || fractionDedans(res.px, pieds) >= 0.6 ||
              // pièces prises posées à côté de l'échiquier (fin de partie) : assez de pièces dans le quadrillage suffit
              (Reglages.PRISES_A_COTE && fractionDedans(res.px, pieds) * pieds.size >= 10 && fractionDedans(res.px, pieds) >= 0.3))) {
        var fr = Array(4) { doubleArrayOf(res.px[it][0] / g.w, res.px[it][1] / g.h) }
        if (qs != null) fr = aligner(fr, qs)
        if (qs != null && !doute && ecartCoins(fr, qs, img) > 0.7) {
          // le quadrillage contredit le suivi : une fois, je garde le suivi ; deux fois de suite, le suivi a dérivé
          contredit++
          if (contredit < 2) {
            plateauSur = qs
            plateauSurA = maintenant
            plateauVu = true
            return qs
          }
        }
        contredit = 0
        plateauSur = fr
        plateauSurA = maintenant
        plateauVu = true
        dernierAncrage = maintenant
        if (idImg >= 0L) {
          suivi.ancre(idImg, fr)
          quadAncre = fr
        }
        return fr
      }
    } catch (e: Exception) {
      Log.w(TAG, "repérage du plateau : $e")
    }
    if (qs != null) {
      // pas de quadrillage trouvé cette fois, mais le suivi tient toujours le plateau
      plateauSur = qs
      plateauSurA = maintenant
      plateauVu = true
      return qs
    }
    plateauVu = false
    return sur
  }

  private var contredit = 0
  private var sautes = 0
  @Volatile private var plateauRapide = false

  private var fenetreDecalee = false

  /** Coins du plateau décalé de (du, dv) cases, dans le repère du plateau. */
  private fun decaleCoins(px: Array<DoubleArray>, du: Int, dv: Int): Array<DoubleArray>? {
    val hi = Coins.homographie(Coins.SQ, px) ?: return null
    return Array(4) {
      val p = Coins.applique(hi, Coins.SQ[it][0] + du, Coins.SQ[it][1] + dv)
      doubleArrayOf(p[0], p[1])
    }
  }

  /**
   * Le quadrillage colle mal à la partie : j'essaie de le décaler de -2 à +2 cases dans chaque sens. Une pièce vue qui
   * tombe hors du plateau décalé compte comme une erreur (sinon décaler le plateau hors de l'image « effacerait » les erreurs).
   */
  private fun recalerFenetre(pts: List<Detecteur.Pt>, px: Array<DoubleArray>, b: CharArray, legaux: List<String>): Array<DoubleArray> {
    val v0 = Detecteur.vue(pts, px)
    val n0 = v0.nbPieces()
    // (une pièce attendue sur une case hors du cadre compte pour une demi-erreur : sinon pousser le plateau hors de
    // l'image « effacerait » toutes les erreurs)
    fun cachees(v: Lecteur.Vue): Int = (0 until 64).count { b[it] != '.' && v.hors[it] }
    fun note(v: Lecteur.Vue): Int {
      var m = v.ecart(b)
      for (n in Lecteur.classeSouple(v, b, legaux).take(1)) m = minOf(m, n.ecart)
      return m + maxOf(0, n0 - v.nbPieces()) + cachees(v) / 2
    }
    val q0 = note(v0)
    if (q0 < 4) return px
    var bq = q0
    var bp = px
    var bd = ""
    // 1er tri rapide (écart avec la position actuelle seulement), puis note complète pour les 4 meilleurs décalages
    val essais = ArrayList<Triple<Int, Array<DoubleArray>, String>>()
    for (du in -2..2) for (dv in -2..2) {
      if (du == 0 && dv == 0) continue
      val ps = decaleCoins(px, du, dv) ?: continue
      val v = Detecteur.vue(pts, ps)
      if (v.nbHors() > 24) continue
      essais.add(Triple(v.ecart(b) + maxOf(0, n0 - v.nbPieces()) + cachees(v) / 2, ps, "$du,$dv"))
    }
    for ((_, ps, nom) in essais.sortedBy { it.first }.take(4)) {
      val qs = note(Detecteur.vue(pts, ps))
      if (qs < bq) { bq = qs; bp = ps; bd = nom }
    }
    if (bq <= q0 - 3) {
      noter("FENETRE décalée de $bd cases (écart $q0 -> $bq)")
      fenetreDecalee = true
      return bp
    }
    return px
  }

  /** Les coins trouvés sont-ils à moins de ~0,7 case des coins d'avant ? */
  private fun procheDe(q: Array<DoubleArray>, a: Array<DoubleArray>): Boolean {
    var per = 0.0
    for (i in 0 until 4) per += Math.hypot(a[(i + 1) % 4][0] - a[i][0], a[(i + 1) % 4][1] - a[i][1])
    val case = per / 32.0
    var tot = 0.0
    for (p in q) {
      var dm = Double.MAX_VALUE
      for (c in a) dm = Math.min(dm, Math.hypot(p[0] - c[0], p[1] - c[1]))
      tot += dm
    }
    return tot / 4.0 < 0.7 * case
  }
  @Volatile private var diagQs = ""

  /** Remet les 4 coins de a dans l'ordre de b (décalage circulaire le plus proche). */
  private fun aligner(a: Array<DoubleArray>, b: Array<DoubleArray>): Array<DoubleArray> {
    var meilleur = 0
    var mini = Double.MAX_VALUE
    for (d in 0 until 4) {
      var t = 0.0
      for (i in 0 until 4) {
        val k = (i + d) % 4
        t += Math.hypot(a[k][0] - b[i][0], a[k][1] - b[i][1])
      }
      if (t < mini) { mini = t; meilleur = d }
    }
    return Array(4) { a[(it + meilleur) % 4] }
  }

  /** Écart maximal entre deux positions du plateau, en nombre de cases (on essaie les 4 décalages de coins). */
  private fun ecartCoins(a: Array<DoubleArray>, b: Array<DoubleArray>, img: Bitmap): Double {
    val w = img.width.toDouble()
    val h = img.height.toDouble()
    var cote = 0.0
    for (i in 0 until 4) {
      val j = (i + 1) % 4
      cote += Math.hypot((b[i][0] - b[j][0]) * w, (b[i][1] - b[j][1]) * h)
    }
    val caseTaille = Math.max(cote / 4 / 8, 1.0)
    var mini = Double.MAX_VALUE
    for (d in 0 until 4) {
      var mx = 0.0
      for (i in 0 until 4) {
        val k = (i + d) % 4
        mx = Math.max(mx, Math.hypot((a[k][0] - b[i][0]) * w, (a[k][1] - b[i][1]) * h))
      }
      mini = Math.min(mini, mx)
    }
    return mini / caseTaille
  }

  /**
   * Les 4 coins du plateau (fractions de l'image), décalés de rot/90 crans : on ne sait pas de quel côté
   * sont les blancs. Ordre de base : haut-gauche, haut-droit, bas-droit, bas-gauche de l'image.
   */
  private fun coinsPour(fr: Array<DoubleArray>, img: Bitmap, rot: Int): Coins.Resultat {
    val px = Array(4) { doubleArrayOf(fr[it][0] * img.width, fr[it][1] * img.height) }
    val base = Lattice.pourRotation(px, img.width, img.height, 0)
    val dec = (rot / 90) % 4
    return Coins.Resultat(Array(4) { base[(it + dec) % 4] }, 1.0)
  }

  private fun tourner(img: Bitmap, rot: Int): Bitmap =
      if (rot == 0) img
      else Bitmap.createBitmap(img, 0, 0, img.width, img.height, Matrix().apply { postRotate(rot.toFloat()) }, true)

  /** Quand aucune partie n'est suivie : reconnaît une nouvelle partie, reprend la partie en cours, ou relit tout l'échiquier. */
  /** Au départ : la dame et un fou d'un même camp sont-ils échangés ? (je le dis, ça ne change pas le jeu) */
  private fun avertirInversion(pts: List<Detecteur.Pt>, px: Array<DoubleArray>) {
    try {
      val lu = Detecteur.lire(pts, px)
      var ref = Partie.depuisFen(Lecteur.FEN_DEPART)
      if (moi == 'b') ref = Lecteur.tourne180(ref)
      for (i in 0 until 64) {
        val q = ref[i]
        if (q != 'q' && q != 'Q') continue
        val f = if (q == 'q') 'b' else 'B'
        if (lu[i] != f) continue
        for (j in 0 until 64) {
          if (ref[j] == f && lu[j] == q) {
            val camp = if (q == 'q') "noirs" else "blancs"
            noter("INVERSION au départ : dame et fou $camp")
            parle("Attention, la dame et un fou $camp sont inversés au départ.")
            return
          }
        }
      }
    } catch (e: Exception) {
    }
  }

  private fun demarrageAuto(img: Bitmap, det: Detecteur, m: Moteur) {
    val occDepart = Partie.occupation(Partie.depuisFen(Lecteur.FEN_DEPART))
    val occDepartInv = Partie.occupation(Lecteur.tourne180(Partie.depuisFen(Lecteur.FEN_DEPART)))
    val candDepart = listOf(occDepart, occDepartInv)
    val cas = ArrayList<Cas>()
    val ordre = listOf(rotMem) + listOf(0, 90, 180, 270).filter { it != rotMem }
    val plateauImg = trouverPlateau(img, det)
    if (plateauImg == null || (!plateauVu && SystemClock.elapsedRealtime() - dernierMouvement < 400L)) {
      statut("Je cherche l'échiquier…")
      return
    }
    for (rot in ordre) {
      val im = img
      val rc1 = coinsPour(plateauImg, img, rot)
      val px1 = Array(4) { doubleArrayOf(rc1.coins[it][0] * im.width, rc1.coins[it][1] * im.height) }
      val r0 = det.detecte(im, px1) ?: continue
      val pxR = Detecteur.raffine(r0.pts, px1, candDepart)
      val o = Detecteur.observer(r0.pts, pxR) ?: continue
      // pour reconnaître le départ, il faut voir presque tout l'échiquier : au plus 2 rangées ou colonnes hors du cadre,
      // et assez de pièces de chaque camp (une case hors du cadre ne prouve rien)
      val nHors = Lecteur.horsChamp(pxR).count { it }
      val assezDepart = o.count { it == 1 } >= 10 && o.count { it == 2 } >= 10
      if (Reglages.REPRISE_MILIEU) {
        // reprise d'une partie en cours (milieu ou fin de partie, pièces prises posées à côté) : l'échiquier vu sert aussi
        // quand il reste peu de pièces ; seule la reconnaissance du DÉPART demande 10 pièces de chaque camp
        if (nHors > 16 || o.count { it == 1 } < 1 || o.count { it == 2 } < 1) continue
        cas.add(Cas(rot, rc1, pxR, Detecteur.Resultat(o, r0.nbPieces, r0.pts)))
        if (!assezDepart) continue
      } else if (nHors > 16 || !assezDepart) continue
      val eW = Partie.ecart(o, occDepart) + (if (nHors > 0) 1 else 0)
      val eB = Partie.ecart(o, occDepartInv) + (if (nHors > 0) 1 else 0)
      if (!Reglages.REPRISE_MILIEU) cas.add(Cas(rot, rc1, pxR, Detecteur.Resultat(o, r0.nbPieces, r0.pts)))
      if (minOf(eW, eB) <= 3) {
        // nouvelle partie : les pièces sont en position de départ.
        // Le côté de l'échiquier le plus proche de la caméra (bas de l'image) est le mien : avec le plateau lu
        // « à l'envers » (rotation 180), c'est la même lecture qu'à l'endroit mais avec l'autre couleur. Je la
        // ramène à l'endroit, sinon je croirais que tu as les noirs alors que tu as les blancs (ou l'inverse).
        _etat.update { it.copy(image = Detecteur.dessine(im, pxR, o)) }
        var rotOk = rot
        var rcOk = rc1
        moi = if (eW <= eB) 'w' else 'b'
        if (rot == 180) {
          rotOk = 0
          rcOk = coinsPour(plateauImg, img, 0)
          moi = if (moi == 'w') 'b' else 'w'
        }
        baseFen = null
        coups.clear()
        if (departVerifs == 0) {
          placementVu.clear()
          placementDit.clear()
          placementAlerte = false
        }
        // première lecture des pièces échangées (cavalier à la place du fou, etc.)
        try {
          val dep = Partie.depuisFen(Lecteur.FEN_DEPART)
          verifierPlacement(Detecteur.vue(r0.pts, pxR), if (eW <= eB) dep else Lecteur.tourne180(dep))
        } catch (x: Exception) {}
        // un doute sur le placement : je regarde encore quelques images AVANT d'annoncer la partie
        if (!placementAlerte && placementVu.isNotEmpty() && departVerifs < 5) {
          departVerifs++
          statut("Je vérifie que les pièces sont bien placées…")
          return
        }
        departVerifs = 0
        rotMem = rotOk
        coinsSauves = rcOk.coins
        partieActive = true; partieFinie = false
        autoReprise = true
        attendMonCoup = false
        coupEnAttente = null
        incertain = 0
        lectureVue = null
        sauver()
        majPartie()
        avertirInversion(r0.pts, pxR)
        val annonce: () -> Unit = {
          if (moi == 'w') proposer("Nouvelle partie reconnue. ", "Nouvelle partie. ")
          else {
            statut("Nouvelle partie reconnue : tu as les noirs. J'attends le coup des blancs.")
            parle("Nouvelle partie. Tu as les noirs. J'attends le coup des blancs.")
          }
        }
        if (placementAlerte) {
          // pièces mal placées : d'abord l'alerte, puis "C'est bon" une fois corrigé, et seulement ensuite le premier coup
          annonceApresPlacement = annonce
        } else annonce()
        return
      }
    }
    run {
      val t = SystemClock.elapsedRealtime()
      if (t - diagDemA > 5000L) {
        diagDemA = t
        noter("DÉMARRAGE : ${cas.size} lecture(s) du plateau" + cas.joinToString("") { c -> " [rot=${c.rot} blancs=${c.r.obs.count { it == 1 }} noirs=${c.r.obs.count { it == 2 }} hors=${Lecteur.horsChamp(c.px).count { it }}]" } +
            " partie gardée=${coups.size} coups relecture=$relectureForcee reprise=$autoReprise")
      }
    }
    if (cas.isEmpty()) {
      statut("Je cherche l'échiquier…")
      return
    }
    if (!autoReprise) {
      statut("Partie terminée. Remets les pièces en place pour une nouvelle partie.")
      return
    }

    // Relecture forcée : j'ai la partie en tête, je la recale sur les couleurs vues (sans deviner les types de pièces)
    if (relectureForcee && (coups.isNotEmpty() || baseFen != null)) {
      try {
        val ref0 = Partie.depuisFen(m.etat(position())[0])
        for (c in cas) {
          var pxT = c.px
          if (moi == 'b') pxT = arrayOf(pxT[2], pxT[3], pxT[0], pxT[1])
          pxT = Detecteur.raffine(c.r.pts, pxT, listOf(Partie.occupation(ref0)))
          val o = Detecteur.observer(c.r.pts, pxT) ?: continue
          val rec = concilier(ref0, o) ?: continue
          if (adopter(rec, moi, "C'est repris, j'ai recalé la partie. ")) {
            rotMem = c.rot
            coinsSauves = c.rc.coins
            sauver()
          }
          return
        }
      } catch (e: Exception) {
      }
    }

    // La partie sauvegardée correspond-elle à ce qu'on voit ? Alors on la reprend.
    if (coups.isNotEmpty() || baseFen != null) {
      val pos = position()
      val b = Partie.depuisFen(m.etat(pos)[0])
      val legaux = m.coupsLegaux(pos)
      if (legaux.isNotEmpty()) {
        val cands = ArrayList<IntArray>()
        cands.add(Partie.occupation(b))
        for (mv in legaux) cands.add(Partie.occupation(Partie.apres(b, mv)))
        for (c in cas) {
          var pxT = c.px
          if (moi == 'b') pxT = arrayOf(pxT[2], pxT[3], pxT[0], pxT[1])
          pxT = Detecteur.raffine(c.r.pts, pxT, cands)
          val o = Detecteur.observer(c.r.pts, pxT) ?: continue
          val ec = Partie.ecart(o, cands[0])
          val ne = Partie.classe(b, legaux, o)[0].ecart
          if (minOf(ec, ne) <= (if (relectureForcee) 8 else 4)) {
            relectureForcee = false
            rotMem = c.rot
            coinsSauves = c.rc.coins
            partieActive = true; partieFinie = false
            incertain = 0
            lectureVue = null
            statut("Partie reprise.")
            parle("Partie reprise.")
            majPartie()
            return
          }
        }
      }
    }

    // Sinon : on relit toutes les pièces de l'échiquier.
    var meilleurPlateau: CharArray? = null
    var meilleurScore = Int.MIN_VALUE
    var joueur = 'w'
    var rotChoisie = 0
    var rcChoisi: Coins.Resultat? = null
    // relecture forcée : les types lus de loin (roi/dame/fou…) se trompent souvent, je garde ceux de la dernière position
    // connue quand la couleur de la case est la même
    var ref: CharArray? = null
    if (relectureForcee && (coups.isNotEmpty() || baseFen != null)) {
      try {
        ref = Partie.depuisFen(m.etat(position())[0])
      } catch (e: Exception) {
      }
    }
    for (c in cas) {
      if (Lecteur.horsChamp(c.px).any { it }) continue // une partie de l'échiquier est hors du cadre : je ne peux pas tout relire
      val lu = lectureVotee(c.rot, Detecteur.lire(c.r.pts, c.px))
      for (inverse in listOf(false, true)) {
        val p0 = if (inverse) Lecteur.tourne180(lu) else lu
        var plateau = p0
        var accord = 0
        if (ref != null) {
          val f = p0.copyOf()
          for (i in 0 until 64) {
            val a0 = ref[i]
            if (p0[i] == '.') continue
            if (a0 != '.' && Character.isUpperCase(a0) == Character.isUpperCase(p0[i])) {
              f[i] = a0
              accord++
            } else accord--
          }
          plateau = f
        }
        if (!Lecteur.valide(plateau)) continue
        val sc = if (ref != null) accord else Lecteur.scoreOrientation(plateau)
        if (sc > meilleurScore) {
          meilleurScore = sc
          meilleurPlateau = plateau
          joueur = if (inverse) 'b' else 'w'
          rotChoisie = c.rot
          rcChoisi = c.rc
        }
      }
    }
    val plateau = meilleurPlateau
    if (SystemClock.elapsedRealtime() - diagDemA < 100L) noter("DÉMARRAGE : relecture de toutes les pièces, score=$meilleurScore" + (plateau?.let { " " + Lecteur.fen(it, joueur) } ?: " (aucune lecture valable)"))
    if (plateau == null || meilleurScore < 6) {
      lectureVue = null
      statut("Je n'arrive pas à reconnaître toutes les pièces.")
      return
    }
    if (Reglages.REPRISE_SURE && ref == null && voteSur[rotChoisie] != true) {
      // les types de pièces ne sont pas encore sûrs (ex. cavalier lu pion sur certaines images) : je continue à lire
      lectureVue = null
      statut("Je lis l'échiquier, regarde-le sans bouger…")
      return
    }
    if (adopter(plateau, joueur, "Partie reconnue. ")) {
      rotMem = rotChoisie
      coinsSauves = rcChoisi?.coins
      sauver()
    }
  }

  /** Quand le suivi est perdu : on relit tout l'échiquier pour se recaler. */
  private fun relireTout(choix: Lecture, sansGarde: Boolean = false): Boolean {
    if (choix.vue.nbHors() > 0) {
      statut("Regarde tout l'échiquier pour que je me recale.")
      return false
    }
    // les coins de la lecture sont déjà retournés quand je joue les noirs : le plateau est dans le bon sens
    val lu = Detecteur.lire(choix.r.pts, choix.px)
    // Des pièces cachées derrière d'autres peuvent manquer à la lecture : on ne remplace pas une partie suivie
    // par une lecture à qui il manque des pièces (sauf si on est perdu depuis longtemps).
    val m = moteur
    if ((!sansGarde || Reglages.MAIN_RELATIVE) && m != null && (coups.isNotEmpty() || baseFen != null)) {
      try {
        val suivi = m.etat(position())[0].substringBefore(' ').count { it.isLetter() }
        val vues = lu.count { it != '.' }
        if (vues < suivi - 3) {
          statut("Je ne vois pas toutes les pièces (certaines sont cachées). Je réessaie.")
          return false
        }
      } catch (e: Exception) {
      }
    }
    // les types de pièces lus de loin (fou, cavalier, tour…) changent d'une image à l'autre : je garde ceux de la partie
    // quand la couleur de la case n'a pas changé, et je ne prends la lecture que là où ce qu'on voit est différent
    var fusion = lu
    if (m != null && (coups.isNotEmpty() || baseFen != null)) {
      try {
        val att = Partie.depuisFen(m.etat(position())[0])
        val f = lu.copyOf()
        for (i in 0 until 64) {
          val l = lu[i]
          if (l == '.') continue
          val a0 = att[i]
          if (a0 != '.' && Character.isUpperCase(a0) == Character.isUpperCase(l)) f[i] = a0
        }
        fusion = f
      } catch (e: Exception) {
      }
    }
    return adopter(fusion, moi, "Je me suis recalé sur l'échiquier. ")
  }

  /** Adopte une position lue sur l'échiquier (2 lectures identiques de suite) et donne mon coup. */
  private fun adopter(plateau: CharArray, joueur: Char, intro: String): Boolean {
    val m = moteur ?: return false
    if (!Lecteur.valide(plateau)) {
      lectureVue = null
      statut("Je n'arrive pas à reconnaître toutes les pièces.")
      return false
    }
    val fen = Lecteur.fen(plateau, joueur)
    if (lectureVue != fen) {
      lectureVue = fen
      statut("Je lis l'échiquier…")
      return false
    }
    lectureVue = null
    relectureForcee = false
    tamponLectures.clear()
    val ancienneBase = baseFen
    val anciensCoups = ArrayList(coups)
    baseFen = fen
    coups.clear()
    val ok =
        try {
          val autre = Lecteur.fen(plateau, if (joueur == 'w') 'b' else 'w')
          val horsJeu = m.etat("position fen $autre")[1] == "1" // le camp qui ne joue pas ne peut pas être en échec
          !horsJeu && m.coupsLegaux(position()).isNotEmpty()
        } catch (e: Exception) {
          false
        }
    if (!ok) {
      baseFen = ancienneBase
      coups.clear()
      coups.addAll(anciensCoups)
      statut("La position lue n'est pas possible aux échecs. Je réessaie.")
      return false
    }
    moi = joueur
    partieActive = true; partieFinie = false
    autoReprise = true
    attendMonCoup = false
    coupEnAttente = null
    incertain = 0
    sauver()
    majPartie()
    var dire = intro
    if (Reglages.DIRE_PIECES) {
      // je dis les pièces lues (hors pions et rois) : si une est fausse, tu le vois tout de suite
      val l = ArrayList<String>()
      for (camp in listOf(true, false)) {
        val parts = ArrayList<String>()
        for (sq in 0 until 64) {
          val p = plateau[sq]
          if (p == '.' || Character.isUpperCase(p) != camp || p.lowercaseChar() == 'p' || p.lowercaseChar() == 'k') continue
          parts.add(nomPiece(p.lowercaseChar()).substringAfter(' ') + " en ${'a' + sq % 8}${8 - sq / 8}")
        }
        if (parts.isNotEmpty()) l.add((if (camp) "Blancs : " else "Noirs : ") + parts.joinToString(", "))
      }
      if (l.isNotEmpty()) {
        noter("PIÈCES LUES : " + l.joinToString(". "))
        dire = intro + "Je vois. " + l.joinToString(". ") + ". Si une pièce est fausse, appuie sur Relire le plateau. "
      }
    }
    proposer(intro, dire)
    return true
  }

  /**
   * Le joueur a peut-être joué autre chose que le coup conseillé (et l'adversaire a peut-être déjà répondu).
   * On essaie tous ces cas et on garde celui qui colle le mieux avec ce que la caméra voit.
   */
  private var rattrapeVu: String? = null
  private val votes = ArrayList<String>()
  private var rattrapeA = 0L

  /**
   * Vidéo seulement (celui qui filme joue les deux camps, souvent plusieurs coups d'affilée) :
   * si aucun coup seul ne colle, je cherche une suite de 1 à 4 coups qui explique ce que je vois.
   * Seuls les coups qui touchent des cases où ça ne colle pas sont essayés ; la suite doit être vue deux fois de suite.
   */
  private fun rattraper(vue: Lecteur.Vue, b: CharArray, legaux: List<String>, obs: IntArray, actuel: Int, extras: Int): Boolean {
    val m = moteur ?: return false
    if (vue.nbPieces() < 20) return false
    val maintenant = SystemClock.elapsedRealtime()
    if (maintenant - rattrapeA < 2500L) return false
    rattrapeA = maintenant
    class Noeud(val b: CharArray, val seq: List<String>, val touche: Set<Int>, val ecart: Int, val occ: IntArray)
    fun cases(mv: String): IntArray =
        intArrayOf((8 - (mv[1] - '0')) * 8 + (mv[0] - 'a'), (8 - (mv[3] - '0')) * 8 + (mv[2] - 'a'))
    val occ0 = Partie.occupation(b)
    val d0 = HashSet<Int>()
    for (i in 0 until 64) if (occ0[i] != obs[i]) d0.add(i)
    val resultats = ArrayList<Noeud>()
    var faisceau: List<Noeud> = listOf(Noeud(b, emptyList(), d0, actuel, occ0))
    for (prof in 1..6) {
      val suivants = ArrayList<Noeud>()
      for (n in faisceau) {
        val l = if (prof == 1) legaux else m.coupsLegaux(positionDe(ArrayList<String>(coups).apply { addAll(n.seq) }))
        for (mv in l) {
          val c = cases(mv)
          if (!(c[0] in n.touche || c[1] in n.touche)) continue
          val bn = Partie.apres(n.b, mv)
          suivants.add(Noeud(bn, n.seq + mv, n.touche + c[0] + c[1], vue.ecart(bn), Partie.occupation(bn)))
        }
      }
      suivants.sortBy { it.ecart }
      resultats.addAll(suivants)
      faisceau = suivants.take(10)
      if (faisceau.isEmpty()) break
    }
    resultats.sortWith(compareBy({ it.ecart }, { it.seq.size }))
    val best = resultats.firstOrNull() ?: return false
    val autre = resultats.firstOrNull { !it.occ.contentEquals(best.occ) }
    val marge = (autre?.ecart ?: 99) - best.ecart
    if (best.ecart - extras > 3 || marge < 2 || actuel - best.ecart < 4) {
      rattrapeVu = null
      return false
    }
    val cle = best.seq.joinToString(" ")
    if (rattrapeVu != cle) {
      rattrapeVu = cle
      return false
    }
    rattrapeVu = null
    var bb = b
    for (c in best.seq) {
      noter("COUP VU : " + Partie.decrire(bb, c) + " (rattrapage)")
      bb = Partie.apres(bb, c)
      coups.add(c)
    }
    noter("RATTRAPAGE : ${best.seq} (écart=${best.ecart}, marge=$marge)")
    sauver()
    majPartie()
    return true
  }

  private fun resynchroniser(vue: Lecteur.Vue, ecartNormal: Int, extras: Int = 0): Boolean {
    val m = moteur ?: return false
    if (coups.isEmpty()) return false
    val dernier = coups.last()
    val avant = ArrayList<String>(coups.subList(0, coups.size - 1))
    val bAvant = Partie.depuisFen(m.etat(positionDe(avant))[0])
    class Cand(val ecart: Int, val seq: List<String>, val occ: IntArray)
    val cands = ArrayList<Cand>()
    fun note(b: CharArray, seq: List<String>) {
      cands.add(Cand(vue.ecart(b), seq, Partie.occupation(b)))
    }
    for (alt in m.coupsLegaux(positionDe(avant))) {
      if (alt == dernier) continue
      val bAlt = Partie.apres(bAvant, alt)
      note(bAlt, listOf(alt))
      for (rep in m.coupsLegaux(positionDe(avant + alt))) note(Partie.apres(bAlt, rep), listOf(alt, rep))
    }
    cands.sortBy { it.ecart }
    val best = cands.firstOrNull() ?: return false
    val autre = cands.firstOrNull { !it.occ.contentEquals(best.occ) }
    val marge = (autre?.ecart ?: 99) - best.ecart
    if (best.ecart - extras > 2 || marge < 2 || best.ecart >= ecartNormal) return false

    val seq = best.seq
    val phraseMoi = Partie.decrire(bAvant, seq[0])
    coups.clear()
    coups.addAll(avant)
    coups.add(seq[0])
    coupEnAttente = null
    attendMonCoup = false
    if (seq.size == 1) {
      sauver()
      majPartie()
      statut("Tu as joué : $phraseMoi. J'attends l'adversaire.")
      return true
    }
    val bAlt = Partie.apres(bAvant, seq[0])
    val phraseOpp = Partie.decrire(bAlt, seq[1])
    coups.add(seq[1])
    sauver()
    proposer("Tu as joué : $phraseMoi. Adversaire : $phraseOpp. ", "Je m'adapte. | ")
    return true
  }

  // ---------------- lunettes ----------------
  fun sdkInitialise() {
    if (sdkPret) return
    sdkPret = true
    viewModelScope.launch {
      Wearables.registrationState.collect { st ->
        noter("LUNETTES enregistrement : $st")
        _etat.update {
          it.copy(enregistrement = st.toString(), estEnregistre = st == RegistrationState.REGISTERED)
        }
      }
    }
  }

  fun demarrerCamera(demande: suspend (Permission) -> PermissionStatus) {
    if (session != null) return
    viewModelScope.launch {
      var ok = false
      Wearables.checkPermissionStatus(Permission.CAMERA)
          .onSuccess { st -> ok = st == PermissionStatus.Granted }
          .onFailure { err, _ -> statut("Permission : ${err.description}") }
      if (!ok) ok = demande(Permission.CAMERA) == PermissionStatus.Granted
      if (!ok) {
        statut("La caméra des lunettes n'est pas autorisée.")
        return@launch
      }
      noter("LUNETTES permission caméra accordée, ouverture de la session")
      ouvrirSession()
    }
  }

  private fun ouvrirSession() {
    Wearables.createSession(AutoDeviceSelector())
        .onSuccess { s ->
          session = s
          viewModelScope.launch {
            s.errors.collect { err -> statut("Lunettes : ${err.description}") }
          }
          viewModelScope.launch {
            s.state.collect { st ->
              noter("LUNETTES session : $st")
              _etat.update { it.copy(lunettes = st.toString()) }
              if (st == DeviceSessionState.STARTED && camera == null) ajouterCamera(s)
              if (st == DeviceSessionState.STOPPED) {
                session = null
                camera = null
                flux = null
              }
            }
          }
          s.start()
        }
        .onFailure { err, _ -> statut("Connexion impossible : ${err.description}") }
  }

  private fun ajouterCamera(s: DeviceSession) {
    s.addCamera(StreamConfiguration(videoQuality = VideoQuality.HIGH, frameRate = 7))
        .onSuccess { cam ->
          camera = cam
          val st = cam.stream
          flux = st
          viewModelScope.launch(fileImages) { st.videoStream.collect { surImage(it) } }
          viewModelScope.launch { st.state.collect { v -> noter("LUNETTES vidéo : $v"); _etat.update { it.copy(flux = v.toString()) }; surEtatVideo(v.toString()) } }
          // les lunettes prennent le relais : la caméra du téléphone (démarrée toute seule à l'ouverture) doit s'arrêter
          if (telephone) arreterTelephone()
          imagesLunettes = 0
          debutFlux = System.currentTimeMillis()
          viewModelScope.launch { st.errorStream.collect { err -> statut("Vidéo : ${err.description}") } }
          st.start().onFailure { err, _ -> statut("Vidéo impossible : ${err.description}") }
          statut("Caméra des lunettes démarrée. Regarde l'échiquier.")
        }
        .onFailure { err, _ -> statut("Caméra impossible : ${err.description}") }
  }

  @Volatile private var videoCoupeeA = 0L

  /** La vidéo des lunettes se coupe parfois 2-3 s puis repart seule : après la reprise, je repars de zéro sur ce que je vois. */
  private fun surEtatVideo(v: String) {
    val now = SystemClock.elapsedRealtime()
    if (v.contains("STOPPED") && session != null) { videoCoupeeA = now; return }
    if (v.contains("STREAMING") && videoCoupeeA > 0L) {
      noter("LUNETTES vidéo reprise après ${now - videoCoupeeA} ms : je relis l'échiquier calmement")
      videoCoupeeA = 0L
      coupEnAttente = null
      confirmeCoup = 0
      contreCoup = 0
      histoMeil.clear()
      precedent = null
      suivi.reset()
      dernierMouvement = now
      aBouge = true
    }
  }

  fun arreterCamera() {
    session?.stop()
  }

  @Volatile private var imagesLunettes = 0
  @Volatile private var debutFlux = 0L
  @Volatile private var dernierYuv: ByteArray? = null
  @Volatile private var dernierYuvW = 0
  @Volatile private var dernierYuvH = 0

  /** U et V entrelacés (NV12/NV21) ou en deux plans (I420) ? les voisins diffèrent plus s'ils sont entrelacés. */
  private fun estEntrelace(d: ByteArray, w: Int, h: Int): Boolean {
    val n = w * h
    var d1 = 0L
    var d2 = 0L
    val lim = minOf(n / 2 - 4, 40000)
    var i = 0
    while (i < lim) {
      val a = d[n + i].toInt() and 255
      d1 += abs(a - (d[n + i + 1].toInt() and 255))
      d2 += abs(a - (d[n + i + 2].toInt() and 255))
      i += 2
    }
    return d1 > d2 * 3 / 2
  }

  // enregistrement de ce que voient les lunettes (pour rejouer la partie sur ordinateur)
  private val enregistreur = Enregistreur(getApplication<Application>().contentResolver) { noter(it) }
  @Volatile private var entrelaceVu = false

  fun basculerEnregistrement() {
    if (enregistreur.actif) {
      enregistreur.arreter()
      statut("Enregistrement arrêté. Les vidéos sont dans Téléchargements, dossier echecs-photos.")
    } else {
      enregistreur.demarrer()
      statut("J'enregistre ce que voient les lunettes.")
    }
    _etat.update { it.copy(enregistre = enregistreur.actif) }
    ecrireJournal()
  }

  /** Image en couleur à partir d'une image vidéo des lunettes (YUV 4:2:0, plans séparés ou entrelacés). */
  private fun yuvVersBitmap(d: ByteArray, w: Int, h: Int): Bitmap? {
    try {
      val n = w * h
      if (w <= 0 || h <= 0 || d.size < n + n / 2) return null
      val entrelace = estEntrelace(d, w, h)
      val px = IntArray(n)
      val cw = w / 2
      for (r in 0 until h) {
        val ligne = (r / 2) * cw
        for (c in 0 until w) {
          val yy = d[r * w + c].toInt() and 255
          val ci = ligne + c / 2
          val u: Int
          val v: Int
          if (entrelace) {
            u = (d[n + 2 * ci].toInt() and 255) - 128
            v = (d[n + 2 * ci + 1].toInt() and 255) - 128
          } else {
            u = (d[n + ci].toInt() and 255) - 128
            v = (d[n + n / 4 + ci].toInt() and 255) - 128
          }
          val rr = (yy + ((359 * v) shr 8)).coerceIn(0, 255)
          val gg = (yy - ((88 * u + 183 * v) shr 8)).coerceIn(0, 255)
          val bb = (yy + ((454 * u) shr 8)).coerceIn(0, 255)
          px[r * w + c] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
        }
      }
      return Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
    } catch (e: Exception) {
      return null
    }
  }
  @Volatile private var dernierApercu = 0L

  private fun surImage(f: VideoFrame) {
    imagesLunettes++
    if (imagesLunettes == 1 || imagesLunettes % 100 == 0)
      noter("LUNETTES image n°$imagesLunettes : ${f.width}x${f.height} compressée=${f.isCompressed} octets=${f.buffer.remaining()} débit=${"%.1f".format(imagesLunettes * 1000.0 / maxOf(1L, System.currentTimeMillis() - debutFlux))} images/s")
    if (f.isCompressed) return
    if (telephone) return // le téléphone filme encore : je ne mélange pas les deux caméras
    val w = f.width
    val h = f.height
    val buf = f.buffer.duplicate()
    if (w <= 0 || h <= 0 || buf.remaining() < w * h) return
    val tout = ByteArray(buf.remaining())
    buf.get(tout)
    val y = tout.copyOfRange(0, w * h)
    dernierYuv = tout
    dernierYuvW = w
    dernierYuvH = h
    if (enregistreur.actif && tout.size >= w * h * 3 / 2) {
      if (imagesLunettes % 50 == 1) entrelaceVu = estEntrelace(tout, w, h)
      enregistreur.image(tout, w, h, entrelaceVu)
    }
    // petit aperçu de ce que voient les lunettes, une fois par seconde
    val now = SystemClock.elapsedRealtime()
    if (now - dernierApercu > 1000L) {
      dernierApercu = now
      try {
        val ap = yuvVersBitmap(tout, w, h) ?: Detecteur.depuisY(y, w, h)
        _etat.update { it.copy(apercuLunettes = ap) }
      } catch (e: Exception) {
        noter("LUNETTES aperçu impossible : ${e.message}")
      }
    }
    surY(y, w, h)
  }

  /** Reçoit le plan de luminosité d'une image (lunettes ou téléphone) et décide s'il faut analyser. */
  private fun surY(y: ByteArray, w: Int, h: Int, suiviFait: Boolean = false) {
    if (!suiviFait) suivi.frame(y, w, h)
    dernierY = y
    dernierYw = w
    dernierYh = h

    // mini image 32x32 pour mesurer le mouvement
    val n = 32
    val mini = FloatArray(n * n)
    for (j in 0 until n) for (i in 0 until n) {
      mini[j * n + i] = (y[(j * h / n) * w + i * w / n].toInt() and 255).toFloat()
    }
    val p = precedent
    precedent = mini
    if (p == null) return
    var d = 0f
    for (k in mini.indices) d += abs(mini[k] - p[k])
    d /= mini.size
    _etat.update { it.copy(mouvement = d) }

    val maintenant = SystemClock.elapsedRealtime()
    if (d > MOUVEMENT) {
      aBouge = true
      dernierMouvement = maintenant
    }
    val calme = maintenant - dernierMouvement > CALME_MS
    if (occupe.get() || lectureVideo) return
    val verif = verifDemandeeA in 1..maintenant
    // téléphone tenu à la main ou lunettes sur la tête : l'image bouge tout le temps, je regarde souvent
    val periodique = maintenant - derniereCapture > (if (maintenant - dernierMouvement > 3000L) 2500L else 600L)
    // Téléphone tenu à la main : l'image ne se calme jamais, on regarde quand même de temps en temps.
    // un coup est en cours de vérification : je relis vite pour l'annoncer sans traîner
    val presse = coupEnAttente != null || coupInterditVu != null
    val force = !calme && maintenant - derniereCapture > (if (presse) 150L else 500L)
    if (((calme && (aBouge || verif || periodique)) || force) && partieEnCours()) {
      aBouge = false
      verifDemandeeA = 0
      capturer()
    }
  }

  // ---------------- caméra du téléphone ----------------
  fun demarrerTelephone(owner: LifecycleOwner, vue: PreviewView) {
    // les lunettes filment déjà : la caméra du téléphone ne doit surtout pas repartir (sinon elle ferait ignorer les lunettes)
    if (flux != null) { noter("caméra du téléphone non démarrée : les lunettes filment déjà"); return }
    val ctx = getApplication<Application>()
    val futur = ProcessCameraProvider.getInstance(ctx)
    futur.addListener(
        {
          try {
            if (flux != null) return@addListener
            val prov = futur.get()
            fournisseur = prov
            val apercu = Preview.Builder().build().also { it.setSurfaceProvider(vue.surfaceProvider) }
            val analyse =
                ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                    .setResolutionSelector(
                        ResolutionSelector.Builder()
                            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER))
                            .build())
                    .build()
            analyseCam = analyse
            analyse.setAnalyzer(execAnalyse) { img -> analyserTel(img) }
            val photo =
                ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
            capturePhoto = photo
            // la photo suit la position réelle du téléphone (vertical ou horizontal)
            capteurOrientation?.disable()
            capteurOrientation =
                object : OrientationEventListener(ctx) {
                  override fun onOrientationChanged(deg: Int) {
                    if (deg == ORIENTATION_UNKNOWN) return
                    val rot =
                        when {
                          deg in 45..134 -> Surface.ROTATION_270
                          deg in 135..224 -> Surface.ROTATION_180
                          deg in 225..314 -> Surface.ROTATION_90
                          else -> Surface.ROTATION_0
                        }
                    capturePhoto?.targetRotation = rot
                    analyseCam?.targetRotation = rot
                  }
                }.also { it.enable() }
            prov.unbindAll()
            prov.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, apercu, analyse, photo)
            telephone = true
            precedent = null
            suivi.reset()
            statut("Caméra du téléphone démarrée. Pose le téléphone face à l'échiquier.")
            _etat.update { it.copy(flux = "téléphone") }
          } catch (e: Exception) {
            Log.e(TAG, "caméra téléphone", e)
            statut("ERREUR caméra du téléphone : ${e.message}")
          }
        },
        ContextCompat.getMainExecutor(ctx),
    )
  }

  fun arreterTelephone() {
    capteurOrientation?.disable()
    fournisseur?.unbindAll()
    telephone = false
    capturePhoto = null
    suivi.reset()
    _etat.update { it.copy(flux = "") }
    statut("Caméra du téléphone arrêtée.")
  }

  private val suivi = Suivi() // suit le plateau d'une image à l'autre (quadrillage collé pendant les mouvements)
  @Volatile private var idImg = -1L // numéro d'image du suivi correspondant à l'image analysée (-1 = aucun)
  @Volatile private var dernierAncrage = 0L
  @Volatile private var quadAncre: Array<DoubleArray>? = null
  @Volatile private var dernierSuivi = 0L
  @Volatile private var imageDirectId = -1L
  @Volatile private var analyseCam: ImageAnalysis? = null
  @Volatile private var imageDirect: Bitmap? = null
  @Volatile private var imageDirectA = 0L

  private fun analyserTel(img: ImageProxy) {
    try {
      // pendant la lecture d'une vidéo, la caméra ne doit pas alimenter le suivi (sinon les formes d'image alternent et le suivi se remet à zéro)
      if (lectureVideo) return
      val rot = img.imageInfo.rotationDegrees
      val maintenant = SystemClock.elapsedRealtime()
      val plan = img.planes[0]
      val w0 = img.width
      val h0 = img.height
      // luminosité (320x240), remise à l'endroit : sert au suivi du plateau et à mesurer le mouvement
      val vertical = rot == 90 || rot == 270
      val w = if (vertical) 240 else 320
      val h = if (vertical) 320 else 240
      val buf = plan.buffer
      val stride = plan.rowStride
      val pix = plan.pixelStride
      val y = ByteArray(w * h)
      for (r in 0 until h) for (c in 0 until w) {
        val u = (c + 0.5) / w
        val v = (r + 0.5) / h
        val a: Double
        val b: Double
        when (rot) {
          90 -> { a = v; b = 1 - u }
          180 -> { a = 1 - u; b = 1 - v }
          270 -> { a = 1 - v; b = u }
          else -> { a = u; b = v }
        }
        val sx = (a * w0).toInt().coerceIn(0, w0 - 1)
        val sy = (b * h0).toInt().coerceIn(0, h0 - 1)
        val o = sy * stride + sx * pix
        y[r * w + c] = (((buf.get(o).toInt() and 255) + 2 * (buf.get(o + 1).toInt() and 255) + (buf.get(o + 2).toInt() and 255)) / 4).toByte()
      }
      // le suivi ne travaille que quand ça bouge (ou de temps en temps) : ça économise la batterie
      val bouge = maintenant - dernierMouvement < 600L
      if (bouge || maintenant - dernierSuivi > 500L) {
        suivi.frame(y, w, h)
        dernierSuivi = maintenant
      }
      // pendant un mouvement on garde l'image vidéo (couleur) : pas besoin d'attendre une photo
      if (bouge && !occupe.get()) {
        var b = img.toBitmap()
        if (rot != 0) {
          val m = Matrix().apply { postRotate(rot.toFloat()) }
          b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
        }
        imageDirect = b
        imageDirectId = suivi.id()
        imageDirectA = maintenant
      }
      surY(y, w, h, true)
    } catch (e: Exception) {
      Log.w(TAG, "analyse tel", e)
    } finally {
      img.close()
    }
  }

  /** Photo nette avec la caméra du téléphone, remise à l'endroit. */
  private suspend fun photoTelephone(): Bitmap? {
    val cap = capturePhoto ?: return null
    val brut: Pair<ByteArray, Int>? =
        suspendCancellableCoroutine { c ->
          cap.takePicture(
              ContextCompat.getMainExecutor(getApplication<Application>()),
              object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                  try {
                    val b = image.planes[0].buffer
                    val octets = ByteArray(b.remaining())
                    b.get(octets)
                    val rot = image.imageInfo.rotationDegrees
                    image.close()
                    c.resume(Pair(octets, rot))
                  } catch (e: Exception) {
                    image.close()
                    c.resume(null)
                  }
                }

                override fun onError(exception: ImageCaptureException) {
                  Log.w(TAG, "photo tel", exception)
                  c.resume(null)
                }
              },
          )
        }
    if (brut == null) return null
    return withContext(Dispatchers.Default) {
      val bmp = Detecteur.decodeBrut(brut.first) ?: return@withContext null
      if (brut.second == 0) bmp
      else {
        val m = Matrix().apply { postRotate(brut.second.toFloat()) }
        Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
      }
    }
  }

  /** Prend une photo nette avec les lunettes et l'analyse. */
  fun capturer() {
    if (!occupe.compareAndSet(false, true)) return
    viewModelScope.launch {
      try {
        var img: Bitmap? = null
        idImg = -1L
        if (telephone) {
          val d = imageDirect
          val now = SystemClock.elapsedRealtime()
          if (d != null && now - imageDirectA < 300L && now - dernierMouvement < 600L) {
            img = d
            idImg = imageDirectId
            imageDirect = null
          } else {
            val idAvant = suivi.id()
            img = photoTelephone()
            if (img != null) idImg = idAvant
          }
        }
        // pas de vraie photo avec les lunettes (bruit d'appareil photo à chaque fois) : j'utilise l'image de la vidéo
        val st: Stream? = null
        if (st != null) {
          var photo: PhotoData? = null
          st.capturePhoto()
              .onSuccess { photo = it }
              .onFailure { err, _ -> Log.w(TAG, "photo : ${err.description}") }
          val ph = photo
          if (ph != null) {
            img =
                withContext(Dispatchers.Default) {
                  when (ph) {
                    is PhotoData.Bitmap -> ph.bitmap
                    is PhotoData.HEIC -> {
                      val bb = ph.data.duplicate().apply { rewind() }
                      val octets = ByteArray(bb.remaining())
                      bb.get(octets)
                      Detecteur.decode(octets)
                    }
                  }
                }
          }
        }
        if (img == null && !telephone) {
          val y = dernierY
          if (y != null) {
            idImg = suivi.id()
            val c = dernierYuv
            val tc0 = SystemClock.elapsedRealtime()
            img = (if (c != null) withContext(Dispatchers.Default) { yuvVersBitmap(c, dernierYuvW, dernierYuvH) } else null)
                ?: Detecteur.depuisY(y, dernierYw, dernierYh)
            tConv = SystemClock.elapsedRealtime() - tc0
          }
        }
        if (img == null) {
          statut("Pas d'image. Démarre la caméra (lunettes ou téléphone).")
        } else {
          val i = img
          withContext(Dispatchers.Default) { analyser(i) }
        }
      } catch (e: Exception) {
        Log.e(TAG, "capture", e)
        statut("ERREUR capture : ${e.message}")
      } finally {
        derniereCapture = SystemClock.elapsedRealtime()
        occupe.set(false)
      }
    }
  }

  override fun onCleared() {
    super.onCleared()
    session?.stop()
    moteur?.ferme()
    tts?.shutdown()
  }
}
