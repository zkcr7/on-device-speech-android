package expo.modules.whisperstream

import android.content.Context
import android.os.SystemClock
import android.util.Base64
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * NAIVE pipeline: copies the mistakes we most often see in apps that crash with OOM, so the
 * demo can show the problem next to the fix. DO NOT use this code in production.
 *
 *  BUG 1  Whole session kept in an ArrayList<Short>: boxed, ~16-20 bytes per sample, grows forever.
 *  BUG 2  Raw audio sent to JS as base64 every 100 ms (bridge churn + JS heap growth).
 *  BUG 3  Every 3 s the ENTIRE recording is transcribed again: work and memory grow with time.
 *  BUG 4  No backpressure: passes queue up behind each other while the phone falls behind.
 *  BUG 5  Model file read into a Java byte[] each pass (tens of MB on the Java heap).
 *  BUG 6  A new whisper context per pass that is never freed: native memory climbs
 *         until Android's low-memory killer closes the app.
 */
internal class NaiveTranscriber(
  appContext: Context,
  store: ModelStore,
  model: ModelStore.Model,
  listener: TranscriberListener,
) : Transcriber(appContext, store, model, listener) {

  private val allAudio = ArrayList<Short>()             // BUG 1
  private val leakedContexts = ArrayList<Long>()        // BUG 6
  private var samplesSinceLastPass = 0

  override fun onAudio(samples: ShortArray, count: Int) {
    synchronized(allAudio) { for (i in 0 until count) allAudio.add(samples[i]) }

    val bytes = ByteBuffer.allocate(count * 2).order(ByteOrder.LITTLE_ENDIAN)   // BUG 2
    for (i in 0 until count) bytes.putShort(samples[i])
    listener.onAudioForJs(Base64.encodeToString(bytes.array(), Base64.NO_WRAP))

    samplesSinceLastPass += count
    if (samplesSinceLastPass >= SAMPLE_RATE * 3) {
      samplesSinceLastPass = 0
      InferenceThread.submit { transcribeEverything() }                   // BUG 4
    }
  }

  private fun transcribeEverything() {
    try {
      val modelBytes = store.file(model).readBytes()                      // BUG 5
      val ctx = WhisperNative.initFromBuffer(modelBytes)                  // BUG 6
      if (ctx == 0L) throw IllegalStateException("model load failed")
      synchronized(leakedContexts) { leakedContexts.add(ctx) }

      val audio = synchronized(allAudio) {                                // BUG 3
        FloatArray(allAudio.size) { allAudio[it] / 32768f }
      }
      val t0 = SystemClock.elapsedRealtime()
      val text = WhisperNative.transcribe(ctx, audio, audio.size, inferenceThreads, "en").trim()
      listener.onText(text, replace = true, audioSec = audio.size / SAMPLE_RATE.toDouble(),
        inferenceMs = SystemClock.elapsedRealtime() - t0)
      listener.onStatus("leak", mapOf("leakedContexts" to synchronized(leakedContexts) { leakedContexts.size }))
    } catch (oom: OutOfMemoryError) {
      listener.onError("OutOfMemoryError: ${oom.message}")
    } catch (t: Throwable) {
      listener.onError("Naive pass failed: ${t.message}")
    }
  }

  override fun stop() {
    super.stop()
    // Not part of the "bug": clean up only so the demo can keep running after you press Stop.
    WhisperNative.setAbort(true)
    InferenceThread.submit {
      synchronized(leakedContexts) {
        leakedContexts.forEach { WhisperNative.free(it) }
        leakedContexts.clear()
      }
      synchronized(allAudio) { allAudio.clear(); allAudio.trimToSize() }
      WhisperNative.setAbort(false)
    }
  }
}
