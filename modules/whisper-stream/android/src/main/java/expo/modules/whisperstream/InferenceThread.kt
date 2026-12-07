package expo.modules.whisperstream

import android.os.Process
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * ONE thread owns every whisper context: load, transcribe and free all run here in order.
 * So a context can never be freed while it is still transcribing (a classic native crash),
 * and work can't pile up in parallel and multiply memory use.
 */
internal object InferenceThread {
  private val executor: ExecutorService = Executors.newSingleThreadExecutor { r ->
    Thread({
      // Normal priority: heavy compute must not starve the mic thread or the UI.
      Process.setThreadPriority(Process.THREAD_PRIORITY_DEFAULT)
      r.run()
    }, "whisper-inference").apply { isDaemon = true }
  }

  fun <T> submit(task: () -> T): Future<T> = executor.submit(Callable { task() })

  fun <T> run(task: () -> T): T = submit(task).get()
}
