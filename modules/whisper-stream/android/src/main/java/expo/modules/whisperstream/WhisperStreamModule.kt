package expo.modules.whisperstream

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Debug
import expo.modules.kotlin.exception.CodedException
import expo.modules.kotlin.functions.Coroutine
import expo.modules.kotlin.modules.Module
import expo.modules.kotlin.modules.ModuleDefinition
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class WhisperStreamModule : Module() {

  private val context: Context
    get() = appContext.reactContext?.applicationContext ?: throw CodedException("NO_CONTEXT", "React context lost", null)

  private val store by lazy { ModelStore(context) }
  private var transcriber: Transcriber? = null

  private val listener = object : TranscriberListener {
    override fun onText(text: String, replace: Boolean, audioSec: Double, inferenceMs: Long) =
      sendEvent("onTranscript", mapOf(
        "text" to text, "replace" to replace, "audioSec" to audioSec, "inferenceMs" to inferenceMs
      ))

    override fun onStatus(status: String, detail: Map<String, Any?>) =
      sendEvent("onStatus", detail + ("status" to status))

    override fun onAudioForJs(base64Pcm: String) = sendEvent("onAudioData", mapOf("pcm" to base64Pcm))

    override fun onError(message: String) = sendEvent("onError", mapOf("message" to message))
  }

  /** Reacts to Android's memory-pressure signals instead of waiting to be killed. */
  private val memoryCallbacks = object : ComponentCallbacks2 {
    @Suppress("DEPRECATION")
    override fun onTrimMemory(level: Int) {
      sendEvent("onMemoryWarning", mapOf("level" to level))
      if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND && transcriber?.isRunning != true) {
        // App is in the background and idle: give the model memory back. It reloads on next use.
        InferenceThread.submit { store.release() }
        sendEvent("onStatus", mapOf("status" to "modelReleased"))
      }
    }
    override fun onConfigurationChanged(newConfig: Configuration) {}
    @Deprecated("Deprecated in Java")
    override fun onLowMemory() = onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
  }

  override fun definition() = ModuleDefinition {
    Name("WhisperStream")

    Events("onTranscript", "onStatus", "onAudioData", "onDownloadProgress", "onMemoryWarning", "onError")

    OnCreate { context.registerComponentCallbacks(memoryCallbacks) }

    OnDestroy {
      transcriber?.stop()
      transcriber = null
      WhisperNative.setAbort(true)
      InferenceThread.submit { store.release(); WhisperNative.setAbort(false) }
      try { context.unregisterComponentCallbacks(memoryCallbacks) } catch (_: Throwable) {}
    }

    // Recording the mic in the background needs a foreground service on Android 14+.
    // This demo stops cleanly instead of being cut off by the system.
    OnActivityEntersBackground {
      if (transcriber?.isRunning == true) {
        transcriber?.stop()
        sendEvent("onStatus", mapOf("status" to "stoppedInBackground"))
      }
    }

    AsyncFunction("isModelDownloaded") { model: String ->
      store.isDownloaded(ModelStore.Model.from(model))
    }

    AsyncFunction("downloadModel") Coroutine { model: String ->
      val m = ModelStore.Model.from(model)
      withContext(Dispatchers.IO) {
        store.download(m) { received, total ->
          sendEvent("onDownloadProgress", mapOf("model" to model, "received" to received, "total" to total))
        }.absolutePath
      }
    }

    AsyncFunction("loadModel") Coroutine { model: String ->
      val m = ModelStore.Model.from(model)
      withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        InferenceThread.run { store.acquire(m) }
        System.currentTimeMillis() - t0
      }
    }

    AsyncFunction("unloadModel") Coroutine { ->
      withContext(Dispatchers.IO) { InferenceThread.run { store.release() } }
    }

    /** mode: "optimized" | "naive" */
    AsyncFunction("start") Coroutine { model: String, mode: String ->
      val m = ModelStore.Model.from(model)
      withContext(Dispatchers.IO) {
        if (transcriber?.isRunning == true) throw CodedException("BUSY", "Already recording", null)
        if (mode == "optimized") InferenceThread.run { store.acquire(m) } // load once, up front
        val t = if (mode == "naive") NaiveTranscriber(context, store, m, listener)
                else StreamingTranscriber(context, store, m, listener)
        transcriber = t
        t.start()
      }
    }

    AsyncFunction("stop") Coroutine { ->
      withContext(Dispatchers.IO) {
        transcriber?.stop()
        transcriber = null
      }
    }

    /** Process memory, polled by the UI once a second. */
    AsyncFunction("getMemoryInfo") Coroutine { ->
      withContext(Dispatchers.Default) {
        val rt = Runtime.getRuntime()
        val mi = Debug.MemoryInfo().also { Debug.getMemoryInfo(it) }
        val am = context.getSystemService(ActivityManager::class.java)
        val sys = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val mb = 1024.0 * 1024.0
        mapOf(
          "pssMB" to mi.totalPss / 1024.0,
          "javaHeapMB" to (rt.totalMemory() - rt.freeMemory()) / mb,
          "javaHeapMaxMB" to rt.maxMemory() / mb,
          "nativeHeapMB" to Debug.getNativeHeapAllocatedSize() / mb,
          "deviceAvailMB" to sys.availMem / mb,
          "deviceTotalMB" to sys.totalMem / mb,
          "lowMemory" to sys.lowMemory,
          "modelLoaded" to store.isLoaded,
        )
      }
    }

    Function("getSystemInfo") {
      mapOf(
        "whisper" to WhisperNative.systemInfo(),
        "cores" to Runtime.getRuntime().availableProcessors(),
        "inferenceThreads" to Transcriber.inferenceThreads,
      )
    }
  }
}
