# v1.0.0 - On-Device Speech Demo (Android APK)

Offline Whisper speech-to-text running fully on the phone. React Native (Expo SDK 58) with a native
Kotlin + C++ (JNI) audio pipeline, tuned to stay within memory limits on 4 GB Android devices.

**Download:** [Latest release](https://github.com/zkcr7/on-device-speech-android/releases/latest)

## Install
1. Download `on-device-speech.apk` on your Android phone (arm64, Android 7+).
2. Open it and allow **Install unknown apps** if prompted.
3. If Play Protect warns you, tap **More details -> Install anyway** (the app isn't from the Play Store).

## How to test
1. Choose **Tiny** -> **Download model** (32 MB, one-time, needs internet) -> **Load model**.
2. Keep **Optimized** selected -> **Start recording** -> speak. Text appears after each pause.
3. Watch the **live memory chart**: it stays flat for as long as you record.
4. Switch to **Naive** to see the out-of-memory problem reproduced: memory climbs until Android kills the app.

Tip: if you screen-record the test, set the recorder's sound to **None** or **Media**, not the
microphone. Otherwise the recorder and the app compete for the mic.

## Results (4 GB phone, Tiny model)
| Metric | Result |
|---|---|
| App memory, model loaded, idle | ~145 MB |
| App memory while transcribing | 187-196 MB, flat |
| Java heap | 7-12 MB of 256 MB |
| Speed | ~4 s of audio in 1.6-1.8 s (about 2.2-2.5x faster than real time) |

## What's inside
- whisper.cpp v1.9.6 with quantized (q5_1) models, ARMv8.2 fp16 + dot-product kernels
- Kotlin `AudioRecord` streaming with fixed, reused buffers. No audio crosses the JS bridge
- One shared model context, owned by a single inference thread
- Speech-pause chunking, silence skipping and backpressure on slow devices
- `onTrimMemory` handling: model memory released when the app is idle in the background
- 16 KB page-size compatible (Android 15+)

Audio never leaves the device.