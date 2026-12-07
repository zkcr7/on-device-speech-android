package expo.modules.whisperstream

import android.content.Context
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * OPTIMIZED pipeline: memory stays flat no matter how long you record.
 *
 *  1. Fixed buffers, allocated once: 10 s of pending audio + 10 s for inference (~1.3 MB total).
 *  2. Audio is cut into 4-10 s chunks at a natural pause, so words aren't split.
 *  3. Silent chunks are skipped (no inference = no CPU, no hallucinated text).
 *  4. Backpressure: one chunk in flight at a time. If the phone is too slow, the OLDEST audio is
 *     dropped and reported. Memory never grows and the queue never piles up.
 *  5. One shared whisper context, used only on [InferenceThread]; only text goes to JS.
 */
internal class StreamingTranscriber(
  appContext: Context,
  store: ModelStore,
  model: ModelStore.Model,
  listener: TranscriberListener,
) : Transcriber(appContext, store, model, listener) {

  private companion object {
    const val MIN_CHUNK = SAMPLE_RATE * 4       // look for a pause after 4 s
    const val MAX_CHUNK = SAMPLE_RATE * 10      // force a cut at 10 s
    const val MIN_USEFUL = SAMPLE_RATE / 2      // ignore < 0.5 s leftovers
    const val FRAME = SAMPLE_RATE / 50          // 20 ms analysis frames
    const val SEARCH = SAMPLE_RATE * 3 / 2      // search last 1.5 s for a pause
    const val PAUSE_RMS = 0.015f                // frame quieter than this = pause
    const val SILENCE_RMS = 0.004f              // whole chunk quieter than this = skip
  }

  private val pending = FloatArray(MAX_CHUNK)   // written by mic thread only
  private var pendingLen = 0
  private val inferBuf = FloatArray(MAX_CHUNK)  // read by inference thread while busy
  private val busy = AtomicBoolean(false)
  private var droppedSamples = 0L

  override fun onAudio(samples: ShortArray, count: Int) {
    val overflow = pendingLen + count - MAX_CHUNK
    if (overflow > 0) {
      // Inference is behind. Drop the oldest audio instead of growing memory.
      System.arraycopy(pending, overflow, pending, 0, pendingLen - overflow)
      pendingLen -= overflow
      val before = droppedSamples / SAMPLE_RATE
      droppedSamples += overflow
      if (droppedSamples / SAMPLE_RATE != before) { // report once per dropped second
        listener.onStatus("dropping", mapOf("droppedSec" to droppedSamples / SAMPLE_RATE.toDouble()))
      }
    }
    for (i in 0 until count) pending[pendingLen + i] = samples[i] / 32768f
    pendingLen += count
    maybeDispatch(final = false)
  }

  override fun onMicStopped() {
    // Let the in-flight chunk finish, then transcribe whatever is left.
    val deadline = SystemClock.elapsedRealtime() + 15_000
    while (busy.get() && SystemClock.elapsedRealtime() < deadline) SystemClock.sleep(20)
    maybeDispatch(final = true)
  }

  private fun maybeDispatch(final: Boolean) {
    if (busy.get()) return
    if (!final && pendingLen < MIN_CHUNK) return
    if (pendingLen < MIN_USEFUL) {
      if (final) pendingLen = 0
      return
    }

    val cut = when {
      final -> pendingLen
      else -> findPause() ?: if (pendingLen >= MAX_CHUNK - READ_SAMPLES) quietestPoint() else return
    }

    System.arraycopy(pending, 0, inferBuf, 0, cut)
    val remain = pendingLen - cut
    System.arraycopy(pending, cut, pending, 0, remain)
    pendingLen = remain

    if (rms(inferBuf, 0, cut) < SILENCE_RMS) return // silence: skip inference entirely

    busy.set(true)
    InferenceThread.submit {
      try {
        val ctx = store.acquire(model) // already loaded -> returns the shared context
        val t0 = SystemClock.elapsedRealtime()
        val text = WhisperNative.transcribe(ctx, inferBuf, cut, inferenceThreads, "en").trim()
        val ms = SystemClock.elapsedRealtime() - t0
        if (text.isNotEmpty()) listener.onText(text, replace = false, audioSec = cut / SAMPLE_RATE.toDouble(), inferenceMs = ms)
      } catch (t: Throwable) {
        listener.onError("Transcription failed: ${t.message}")
      } finally {
        busy.set(false)
      }
    }
  }

  /** End of the last quiet 20 ms frame in the last 1.5 s, or null if the speaker hasn't paused. */
  private fun findPause(): Int? {
    var pos = pendingLen - FRAME
    val stop = maxOf(MIN_CHUNK - SEARCH, pendingLen - SEARCH)
    while (pos >= stop) {
      if (rms(pending, pos, FRAME) < PAUSE_RMS) return pos + FRAME / 2
      pos -= FRAME
    }
    return null
  }

  private fun quietestPoint(): Int {
    var best = pendingLen
    var bestRms = Float.MAX_VALUE
    var pos = pendingLen - FRAME
    while (pos >= pendingLen - SEARCH) {
      val r = rms(pending, pos, FRAME)
      if (r < bestRms) { bestRms = r; best = pos + FRAME / 2 }
      pos -= FRAME
    }
    return best
  }

  private fun rms(buf: FloatArray, from: Int, len: Int): Float {
    var sum = 0.0
    for (i in from until from + len) sum += buf[i] * buf[i]
    return sqrt(sum / len).toFloat()
  }
}
