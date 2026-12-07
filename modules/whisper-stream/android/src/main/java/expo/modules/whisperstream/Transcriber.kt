package expo.modules.whisperstream

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Process

internal interface TranscriberListener {
  /** [replace] = true means [text] is the whole transcript, not a new piece to append. */
  fun onText(text: String, replace: Boolean, audioSec: Double, inferenceMs: Long)
  fun onStatus(status: String, detail: Map<String, Any?> = emptyMap())
  fun onAudioForJs(base64Pcm: String)
  fun onError(message: String)
}

internal abstract class Transcriber(
  protected val appContext: Context,
  protected val store: ModelStore,
  protected val model: ModelStore.Model,
  protected val listener: TranscriberListener,
) {
  companion object {
    const val SAMPLE_RATE = 16_000
    const val READ_SAMPLES = SAMPLE_RATE / 10 // 100 ms per mic read

    val inferenceThreads: Int by lazy {
      val cores = Runtime.getRuntime().availableProcessors()
      // 4 threads is the sweet spot on 8-core big.LITTLE phones; more threads land on
      // slow cores and make it slower. On small CPUs leave one core for mic + UI.
      if (cores >= 6) 4 else (cores - 1).coerceAtLeast(1)
    }
  }

  @Volatile var isRunning = false
    protected set

  private var micThread: Thread? = null

  fun start() {
    check(!isRunning) { "Already recording" }
    val granted = appContext.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
      PackageManager.PERMISSION_GRANTED
    check(granted) { "Microphone permission not granted" }
    WhisperNative.setAbort(false)
    isRunning = true
    micThread = Thread({ micLoop() }, "mic-capture").apply { start() }
  }

  /** Stops the mic and waits briefly for the capture thread to finish cleanly. */
  open fun stop() {
    isRunning = false
    micThread?.join(3_000)
    micThread = null
  }

  @SuppressLint("MissingPermission") // checked in start()
  private fun micLoop() {
    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
    val minBuf = AudioRecord.getMinBufferSize(
      SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
    )
    val recorder = AudioRecord(
      MediaRecorder.AudioSource.VOICE_RECOGNITION,
      SAMPLE_RATE,
      AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT,
      maxOf(minBuf, READ_SAMPLES * 2 * 4) // room for 400 ms if we're briefly late
    )
    if (recorder.state != AudioRecord.STATE_INITIALIZED) {
      recorder.release()
      isRunning = false
      listener.onError("Could not open the microphone (is another app using it?)")
      return
    }

    val shorts = ShortArray(READ_SAMPLES) // allocated ONCE, reused for every read
    try {
      recorder.startRecording()
      listener.onStatus("listening")
      while (isRunning) {
        val n = recorder.read(shorts, 0, READ_SAMPLES)
        if (n < 0) {
          listener.onError("Microphone read error $n")
          break
        }
        if (n > 0) onAudio(shorts, n)
      }
    } catch (t: Throwable) {
      listener.onError("Recording failed: ${t.message}")
    } finally {
      try { recorder.stop() } catch (_: IllegalStateException) {}
      recorder.release() // the mic is always released, even after an error
      isRunning = false
      onMicStopped()
      listener.onStatus("stopped")
    }
  }

  /** Called on the mic thread for every 100 ms of audio. */
  protected abstract fun onAudio(samples: ShortArray, count: Int)

  /** Called on the mic thread after the recorder is released. */
  protected open fun onMicStopped() {}
}
