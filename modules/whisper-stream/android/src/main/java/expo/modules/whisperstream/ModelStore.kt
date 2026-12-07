package expo.modules.whisperstream

import android.content.Context
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Downloads quantized (q5_1) Whisper models and keeps ONE loaded context for the whole app.
 *
 * Quantized q5_1 models are about 3x smaller in memory than the default f16 ones,
 * with almost the same accuracy.
 */
internal class ModelStore(private val context: Context) {

  enum class Model(val id: String, val fileName: String, val approxBytes: Long) {
    TINY_EN("tiny.en", "ggml-tiny.en-q5_1.bin", 32_000_000L),
    BASE_EN("base.en", "ggml-base.en-q5_1.bin", 60_000_000L);

    val url get() = "https://huggingface.co/ggerganov/whisper.cpp/resolve/main/$fileName"

    companion object {
      fun from(id: String) = entries.firstOrNull { it.id == id }
        ?: throw IllegalArgumentException("Unknown model '$id'. Use tiny.en or base.en")
    }
  }

  private val dir = File(context.filesDir, "whisper-models").apply { mkdirs() }

  fun file(model: Model) = File(dir, model.fileName)

  fun isDownloaded(model: Model) = file(model).let { it.exists() && it.length() > model.approxBytes / 2 }

  /** Streams to disk in 64 KB pieces, so a 60 MB download uses 64 KB of RAM, not 60 MB. */
  fun download(model: Model, onProgress: (received: Long, total: Long) -> Unit): File {
    val target = file(model)
    if (isDownloaded(model)) return target
    val part = File(dir, model.fileName + ".part")

    var url = URL(model.url)
    var conn: HttpURLConnection
    var redirects = 0
    while (true) { // follow Hugging Face's cross-host redirects to its CDN
      conn = (url.openConnection() as HttpURLConnection).apply {
        connectTimeout = 15_000
        readTimeout = 30_000
        instanceFollowRedirects = false
      }
      val code = conn.responseCode
      if (code in 300..399 && redirects < 5) {
        url = URL(url, conn.getHeaderField("Location"))
        conn.disconnect()
        redirects++
        continue
      }
      if (code != 200) throw IOException("Model download failed: HTTP $code")
      break
    }

    val expected = conn.contentLengthLong
    val total = expected.takeIf { it > 0 } ?: model.approxBytes
    var received = 0L
    var lastReport = 0L
    try {
      conn.inputStream.use { input ->
        part.outputStream().use { output ->
          val buf = ByteArray(64 * 1024)
          while (true) {
            val n = input.read(buf)
            if (n < 0) break
            output.write(buf, 0, n)
            received += n
            if (received - lastReport > 512 * 1024) {
              lastReport = received
              onProgress(received, total)
            }
          }
        }
      }
    } finally {
      conn.disconnect()
    }
    if (expected > 0 && received != expected) {
      part.delete()
      throw IOException("Download incomplete ($received of $expected bytes)")
    }
    if (!part.renameTo(target)) throw IOException("Could not save model file")
    onProgress(received, received)
    return target
  }

  // ---- The single shared context -------------------------------------------------------

  @Volatile private var ctx: Long = 0
  @Volatile private var loadedPath: String? = null

  val isLoaded get() = ctx != 0L

  /** Loads the model once and reuses it. Must be called on [InferenceThread]. */
  fun acquire(model: Model): Long {
    val path = file(model).absolutePath
    if (ctx != 0L && loadedPath == path) return ctx
    release()
    if (!isDownloaded(model)) throw IllegalStateException("Model ${model.id} is not downloaded")
    ctx = WhisperNative.initFromFile(path)
    if (ctx == 0L) throw IllegalStateException("Failed to load ${model.fileName} (file corrupt?)")
    loadedPath = path
    return ctx
  }

  /** Frees the native model memory. Must be called on [InferenceThread]. */
  fun release() {
    if (ctx != 0L) {
      WhisperNative.free(ctx)
      ctx = 0
      loadedPath = null
    }
  }
}
