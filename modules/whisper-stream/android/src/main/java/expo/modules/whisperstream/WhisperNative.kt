package expo.modules.whisperstream

/** JNI bindings to whisper_jni.cpp. Context pointers are only touched from [InferenceThread]. */
internal object WhisperNative {
  init {
    System.loadLibrary("whisper_jni")
  }

  external fun initFromFile(path: String): Long
  external fun initFromBuffer(buffer: ByteArray): Long
  external fun free(ctx: Long)
  external fun setAbort(value: Boolean)
  external fun transcribe(ctx: Long, samples: FloatArray, numSamples: Int, nThreads: Int, language: String): String
  external fun systemInfo(): String
}
