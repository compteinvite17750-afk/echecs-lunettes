package fr.echecs.lunettes

import android.content.ContentResolver
import android.content.ContentValues
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

/**
 * Enregistre en MP4 léger (H.264, ~7 images/s, ~500 kbit/s) les images exactement telles que l'appli les reçoit
 * des lunettes, pour pouvoir rejouer une partie sur ordinateur. Un nouveau fichier toutes les 3 minutes.
 * Les images arrivent en YUV 4:2:0 (plans séparés ou U/V entrelacés).
 */
class Enregistreur(private val res: ContentResolver, private val noter: (String) -> Unit) {
  private val fil = Executors.newSingleThreadExecutor()
  @Volatile var actif = false
    private set
  @Volatile private var occupe = false

  private var codec: MediaCodec? = null
  private var muxer: MediaMuxer? = null
  private var pfd: ParcelFileDescriptor? = null
  private var piste = -1
  private var demarre = false
  private var w = 0
  private var h = 0
  private var t0Ns = 0L
  private var debutFichierNs = 0L
  private var nbImages = 0
  private var numero = 0
  private val base = "claude-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.FRANCE).format(Date())

  fun demarrer() {
    actif = true
    numero = 0
    noter("ENREGISTREMENT démarré ($base)")
  }

  fun arreter() {
    actif = false
    fil.execute { fermer() }
  }

  /** Appelé à chaque image des lunettes. Si l'encodeur est encore occupé, l'image est sautée. */
  fun image(d: ByteArray, iw: Int, ih: Int, entrelace: Boolean) {
    if (!actif || occupe) return
    occupe = true
    fil.execute {
      try {
        val now = System.nanoTime()
        if (codec != null && (iw != w || ih != h || now - debutFichierNs > 180_000_000_000L)) fermer()
        if (codec == null) ouvrir(iw, ih, now)
        val c = codec ?: return@execute
        val idx = c.dequeueInputBuffer(20_000)
        if (idx >= 0) {
          val im = c.getInputImage(idx)
          if (im != null) {
            copier(d, iw, ih, entrelace, im)
            c.queueInputBuffer(idx, 0, iw * ih * 3 / 2, (now - t0Ns) / 1000, 0)
            nbImages++
          } else {
            c.queueInputBuffer(idx, 0, 0, (now - t0Ns) / 1000, 0)
          }
        }
        vider(false)
      } catch (e: Exception) {
        Log.w("Enregistreur", "image : $e")
        noter("ENREGISTREMENT erreur : ${e.message}")
        try { fermer() } catch (x: Exception) {}
      } finally {
        occupe = false
      }
    }
  }

  private fun copier(d: ByteArray, iw: Int, ih: Int, entrelace: Boolean, im: android.media.Image) {
    val n = iw * ih
    val pl = im.planes
    // Y
    val by = pl[0].buffer
    val rsY = pl[0].rowStride
    for (r in 0 until ih) {
      by.position(r * rsY)
      by.put(d, r * iw, iw)
    }
    // U et V
    val cw = iw / 2
    val chh = ih / 2
    for (p in 1..2) {
      val b = pl[p].buffer
      val rs = pl[p].rowStride
      val ps = pl[p].pixelStride
      for (r in 0 until chh) {
        for (c in 0 until cw) {
          val ci = r * cw + c
          val v = if (entrelace) d[n + 2 * ci + (p - 1)] else d[n + (p - 1) * (n / 4) + ci]
          val pos = r * rs + c * ps
          if (pos < b.capacity()) b.put(pos, v)
        }
      }
    }
  }

  private fun ouvrir(iw: Int, ih: Int, now: Long) {
    w = iw
    h = ih
    numero++
    val nom = "$base-${"%02d".format(numero)}.mp4"
    val cv = ContentValues()
    cv.put(MediaStore.MediaColumns.DISPLAY_NAME, nom)
    cv.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4")
    cv.put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/echecs-photos")
    val uri: Uri = res.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: throw IllegalStateException("fichier impossible")
    val f = res.openFileDescriptor(uri, "rw") ?: throw IllegalStateException("fichier impossible")
    pfd = f
    muxer = MediaMuxer(f.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, iw, ih)
    fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
    fmt.setInteger(MediaFormat.KEY_BIT_RATE, 500_000)
    fmt.setInteger(MediaFormat.KEY_FRAME_RATE, 7)
    fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
    val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    c.start()
    codec = c
    piste = -1
    demarre = false
    t0Ns = now
    debutFichierNs = now
    nbImages = 0
    noter("ENREGISTREMENT fichier $nom (${iw}x$ih)")
  }

  private fun vider(fin: Boolean) {
    val c = codec ?: return
    val info = MediaCodec.BufferInfo()
    var attente = 0
    while (true) {
      val o = c.dequeueOutputBuffer(info, if (fin) 20_000 else 0)
      if (o == MediaCodec.INFO_TRY_AGAIN_LATER) {
        if (!fin || ++attente > 50) return else continue
      }
      if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
        val m = muxer ?: return
        piste = m.addTrack(c.outputFormat)
        m.start()
        demarre = true
        continue
      }
      if (o < 0) continue
      val buf = c.getOutputBuffer(o)
      if (buf != null && info.size > 0 && demarre && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
        buf.position(info.offset)
        buf.limit(info.offset + info.size)
        muxer?.writeSampleData(piste, buf, info)
      }
      c.releaseOutputBuffer(o, false)
      if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return
    }
  }

  private fun fermer() {
    val c = codec ?: return
    try {
      val idx = c.dequeueInputBuffer(50_000)
      if (idx >= 0) c.queueInputBuffer(idx, 0, 0, (System.nanoTime() - t0Ns) / 1000, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
      vider(true)
    } catch (e: Exception) {
      Log.w("Enregistreur", "fin : $e")
    }
    try { c.stop() } catch (e: Exception) {}
    try { c.release() } catch (e: Exception) {}
    try { if (demarre) muxer?.stop() } catch (e: Exception) {}
    try { muxer?.release() } catch (e: Exception) {}
    try { pfd?.close() } catch (e: Exception) {}
    noter("ENREGISTREMENT fichier fermé ($nbImages images)")
    codec = null
    muxer = null
    pfd = null
  }
}
