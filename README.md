# On-Device Speech: memory-safe Whisper for React Native (Expo) on Android

Offline speech-to-text that runs **whisper.cpp on the phone** through a **Kotlin + C++ (JNI)** Expo module.
It is built to stay inside the memory limits of low-end 4 GB phones.

The app has two pipelines you can switch between live:

| | **Naive** (reproduces the OOM) | **Optimized** (the fix) |
|---|---|---|
| Audio storage | Whole session in `ArrayList<Short>`, grows forever | Two fixed 10 s buffers (~1.3 MB), allocated once |
| Audio → JS | base64 every 100 ms over the bridge | Never. Only text crosses to JS |
| Model loading | File read into a Java `byte[]`, new context each pass, never freed | Loaded once by native code from the file path, shared |
| Work per pass | Re-transcribes the *entire* recording every 3 s | 4–10 s chunks cut at speech pauses |
| Slow phone | Passes queue up, memory and latency explode | Backpressure: one chunk in flight; oldest audio dropped and reported |
| Silence | Transcribed anyway | Skipped (saves CPU, avoids made-up text) |
| Memory pressure | Ignored until the low-memory killer closes the app | `onTrimMemory`: model released when idle in background |
| Threading | Context can be freed mid-inference (native crash) | One inference thread owns every context |

Desktop check of the native code (same JNI library, 6 passes): **naive memory grew 112 → 457 MB; optimized stayed at 111–116 MB.**

## Where the code is

```
modules/whisper-stream/
  android/src/main/cpp/whisper_jni.cpp        JNI bridge (load from path, borrow audio, abort flag)
  android/src/main/cpp/CMakeLists.txt         static whisper+ggml, arm64 fp16/dotprod, 16 KB pages
  android/src/main/java/expo/modules/whisperstream/
    WhisperStreamModule.kt   Expo module API, memory stats, onTrimMemory, lifecycle
    Transcriber.kt           AudioRecord capture thread (reused buffer, always released)
    StreamingTranscriber.kt  OPTIMIZED pipeline
    NaiveTranscriber.kt      NAIVE pipeline (the bugs, labelled BUG 1-6)
    ModelStore.kt            streaming model download + single shared context
    InferenceThread.kt       one thread owns all native contexts
  third_party/whisper.cpp    whisper.cpp v1.9.6, vendored (GPU backends removed)
App.tsx                      UI: model, pipeline switch, live memory chart, transcript
```

## Build the shareable APK (Windows)

1. Install [Node.js LTS](https://nodejs.org) and [Git](https://git-scm.com).
2. In this folder:
   ```
   npm install
   npm install -g eas-cli
   eas login
   eas build -p android --profile preview
   ```
   The first time, answer **Yes** to creating the project and generating a keystore.
3. After about 15–25 minutes you get an **expo.dev link + QR code**. Open it on the phone and install.

Expo Go will **not** work: the app has custom native code.

## Demo script (for the screen recording)

1. Download **Tiny** → Load. Note the load time and the memory.
2. **Optimized**: record 5+ minutes of speech. The memory chart stays flat.
3. Stop. Switch to **Naive** and record. Memory climbs every 3 s until Android kills the app
   (usually under a minute on a 4 GB phone).
4. For the profiler: USB debugging on → Android Studio → **Profiler** → select the app → **Memory**.
   Note: memory profiling of a release APK needs a "profileable" or debug build; the in-app chart
   (PSS) works in any build and is what Android's low-memory killer looks at.

## Notes

- Models: `ggml-tiny.en-q5_1` (32 MB) and `ggml-base.en-q5_1` (60 MB), downloaded on first use
  from Hugging Face and stored in app storage. English only (swap to multilingual models for others).
- arm64-v8a only with ARMv8.2 fp16 + dot-product kernels (all phones since about 2019, incl. Galaxy A0x,
  Redmi Note 10 series). Very old ARMv8.0 phones would need a plain `armv8-a` build.
- Mic recording stops when the app goes to background. Background recording on Android 14+
  needs a foreground service of type `microphone`. It's easy to add, but left out of this demo.
