# On-Device Speech: memory-safe Whisper for React Native (Expo) on Android

Offline speech-to-text that runs **whisper.cpp on the phone** through a **Kotlin + C++ (JNI)** Expo module.
It is built to stay inside the memory limits of low-end 4 GB Android phones. No server; audio never leaves the device.

**[Download the APK](https://github.com/zkcr7/on-device-speech-android/releases/latest)** | Android 7+, arm64

<p align="center">
  <img src="docs/demo-optimized.gif" width="260" alt="Live transcription with flat memory chart" />
  &nbsp;&nbsp;
  <img src="docs/optimized-recording.png" width="260" alt="Optimized pipeline: 188 MB, transcript" />
</p>

## Demo videos

**Optimized pipeline: live transcription, memory stays flat**

[Watch on Google Drive](https://drive.google.com/file/d/1MJxG1R03cqpJmwaJbiTgM8R2916WAB2k/view?usp=sharing)

**App ready: model loaded once and kept, idle memory**

[Watch on Google Drive](https://drive.google.com/file/d/1WO7xq8_15ueSej3WAgvYYB8JRbjHUWsK/view?usp=sharing)

## Results on a real device

Tested on a 4 GB RAM Android phone (8-core CPU), Tiny English model (q5_1), screen-recorded above:

| Metric | Result |
|---|---|
| App memory (PSS), model loaded, idle | **~145 MB** |
| App memory (PSS) while transcribing continuous speech | **187-196 MB, flat** (peak 196 MB) |
| Java heap | 7-12 MB of 256 MB: audio never touches the JS/Java heap |
| Speed | 3.5-3.9 s of audio transcribed in **1.6-1.8 s** (about 2.2-2.5x faster than real time, 4 threads) |
| Phone free RAM during the test | 640-750 MB |
| Accuracy | Podcast speech transcribed word for word (see screenshot) |

The **Naive** mode (switch in the app) reproduces the out-of-memory crash on the same phone.
In a desktop run of the same native library, naive memory grew **112 -> 457 MB in 6 passes**,
while optimized stayed at **111-116 MB**.

## What causes the OOM and how it's fixed

The app has two pipelines you can switch between live:

| | **Naive** (reproduces the OOM) | **Optimized** (the fix) |
|---|---|---|
| Audio storage | Whole session in `ArrayList<Short>`, grows forever | Two fixed 10 s buffers (~1.3 MB), allocated once |
| Audio -> JS | base64 every 100 ms over the bridge | Never. Only text crosses to JS |
| Model loading | File read into a Java `byte[]`, new context each pass, never freed | Loaded once by native code from the file path, shared |
| Work per pass | Re-transcribes the *entire* recording every 3 s | 4-10 s chunks cut at speech pauses |
| Slow phone | Passes queue up, memory and latency explode | Backpressure: one chunk in flight; oldest audio dropped and reported |
| Silence | Transcribed anyway | Skipped (saves CPU, avoids made-up text) |
| Memory pressure | Ignored until the low-memory killer closes the app | `onTrimMemory`: model released when idle in background |
| Threading | Context can be freed mid-inference (native crash) | One inference thread owns every context |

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

## Release notes & test guide

See [docs/README.md](docs/README.md).

## Build it yourself

```
npm install
npm install -g eas-cli
eas login
eas build -p android --profile preview
```

You get an expo.dev link + QR code for installing. Expo Go will **not** work: the app has custom native code.

## Notes

- **Reading the memory panel:** **PSS** is the RAM the app really uses, and what Android's low-memory
  killer looks at. **Native** shows native heap *allocated*: whisper.cpp reserves its working buffers up front,
  and most of those pages are never touched, so this number is higher than PSS.
  **Memory warnings** counts every `onTrimMemory` signal, including harmless "UI hidden" events
  when an overlay like the screen recorder appears.
- Models: `ggml-tiny.en-q5_1` (32 MB) and `ggml-base.en-q5_1` (60 MB), downloaded on first use and
  stored in app storage. English only (swap to multilingual models for others).
- arm64-v8a with ARMv8.2 fp16 + dot-product kernels (phones since about 2019). Very old ARMv8.0 devices
  would need a plain `armv8-a` build.
- Recording stops when the app goes to background. Background recording on Android 14+ needs a
  foreground service of type `microphone`, which is left out of this demo.