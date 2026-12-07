// Thin JNI bridge to whisper.cpp.
//
// Memory rules this file follows:
//  * The model is loaded by native code straight from its file path. It is never copied
//    through the Java heap (that copy is what blows the ~256-512 MB Java heap limit).
//  * Audio arrives as a float[] that Kotlin reuses; we only borrow it for one call
//    (JNI_ABORT = no copy-back) and never keep a reference.
//  * Only the final text crosses back to Kotlin/JS.
//  * An abort flag lets Kotlin stop a long inference quickly (stop/background/low memory).

#include <jni.h>
#include <atomic>
#include <string>
#include <thread>
#include <vector>

#include "whisper.h"

#ifdef __ANDROID__
#include <android/log.h>
#define LOG_TAG "WhisperJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)
#else
#include <cstdio>
#define LOGI(...) (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#define LOGW(...) (fprintf(stderr, __VA_ARGS__), fputc('\n', stderr))
#endif

namespace {

std::atomic<bool> g_abort{false};

bool abort_cb(void * /*user_data*/) { return g_abort.load(std::memory_order_relaxed); }

whisper_context_params make_ctx_params() {
    whisper_context_params p = whisper_context_default_params();
    p.use_gpu = false;      // CPU only: predictable memory on every Android device
    p.flash_attn = true;    // smaller attention buffers, faster on ARM
    return p;
}

void log_cb(ggml_log_level level, const char * text, void * /*user_data*/) {
    if (level >= GGML_LOG_LEVEL_WARN) LOGW("%s", text);
}

jstring to_jstring(JNIEnv * env, const std::string & s) {
    // whisper can return a token that splits a multi-byte UTF-8 character; NewStringUTF
    // would abort on invalid "modified UTF-8", so build the string from bytes instead.
    jbyteArray bytes = env->NewByteArray(static_cast<jsize>(s.size()));
    env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(s.size()),
                            reinterpret_cast<const jbyte *>(s.data()));
    jclass str_cls = env->FindClass("java/lang/String");
    jmethodID ctor = env->GetMethodID(str_cls, "<init>", "([BLjava/lang/String;)V");
    jstring charset = env->NewStringUTF("UTF-8");
    auto out = static_cast<jstring>(env->NewObject(str_cls, ctor, bytes, charset));
    env->DeleteLocalRef(bytes);
    env->DeleteLocalRef(charset);
    env->DeleteLocalRef(str_cls);
    return out;
}

}  // namespace

#define JNI_FN(name) Java_expo_modules_whisperstream_WhisperNative_##name

extern "C" {

JNIEXPORT jlong JNICALL JNI_FN(initFromFile)(JNIEnv * env, jobject, jstring jpath) {
    whisper_log_set(log_cb, nullptr);
    const char * path = env->GetStringUTFChars(jpath, nullptr);
    whisper_context * ctx = whisper_init_from_file_with_params(path, make_ctx_params());
    if (!ctx) LOGW("failed to load model: %s", path);
    env->ReleaseStringUTFChars(jpath, path);
    return reinterpret_cast<jlong>(ctx);
}

// Used ONLY by the "naive" mode to reproduce the common bug: model bytes read into
// a Java byte[] (Java heap) and copied again into native memory.
JNIEXPORT jlong JNICALL JNI_FN(initFromBuffer)(JNIEnv * env, jobject, jbyteArray jbuf) {
    whisper_log_set(log_cb, nullptr);
    const jsize len = env->GetArrayLength(jbuf);
    jbyte * data = env->GetByteArrayElements(jbuf, nullptr);
    whisper_context * ctx = whisper_init_from_buffer_with_params(data, static_cast<size_t>(len),
                                                                 make_ctx_params());
    env->ReleaseByteArrayElements(jbuf, data, JNI_ABORT);
    return reinterpret_cast<jlong>(ctx);
}

JNIEXPORT void JNICALL JNI_FN(free)(JNIEnv *, jobject, jlong ptr) {
    if (ptr != 0) whisper_free(reinterpret_cast<whisper_context *>(ptr));
}

JNIEXPORT void JNICALL JNI_FN(setAbort)(JNIEnv *, jobject, jboolean value) {
    g_abort.store(value == JNI_TRUE, std::memory_order_relaxed);
}

JNIEXPORT jstring JNICALL JNI_FN(transcribe)(JNIEnv * env, jobject, jlong ptr, jfloatArray jsamples,
                                             jint num_samples, jint n_threads, jstring jlang) {
    auto * ctx = reinterpret_cast<whisper_context *>(ptr);
    if (!ctx || num_samples <= 0) return env->NewStringUTF("");

    const jsize capacity = env->GetArrayLength(jsamples);
    if (num_samples > capacity) num_samples = capacity;

    const char * lang = env->GetStringUTFChars(jlang, nullptr);

    whisper_full_params p = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    p.n_threads        = n_threads > 0 ? n_threads : 4;
    p.language         = lang;
    p.translate        = false;
    p.no_context       = true;   // each chunk stands alone -> no growing prompt state
    p.no_timestamps    = true;
    p.single_segment   = false;
    p.print_progress   = false;
    p.print_realtime   = false;
    p.print_special    = false;
    p.print_timestamps = false;
    p.suppress_blank   = true;
    p.suppress_nst     = true;   // drop "[music]", "(coughs)" etc.
    p.temperature_inc  = 0.0f;   // no fallback re-decoding -> bounded time per chunk
    p.abort_callback   = abort_cb;
    p.abort_callback_user_data = nullptr;

    // Borrow the Java array. JNI_ABORT on release = nothing is copied back.
    jfloat * samples = env->GetFloatArrayElements(jsamples, nullptr);
    const int rc = whisper_full(ctx, p, samples, num_samples);
    env->ReleaseFloatArrayElements(jsamples, samples, JNI_ABORT);
    env->ReleaseStringUTFChars(jlang, lang);

    if (rc != 0) {
        if (!g_abort.load()) LOGW("whisper_full failed: %d", rc);
        return env->NewStringUTF("");
    }

    std::string text;
    const int n = whisper_full_n_segments(ctx);
    for (int i = 0; i < n; ++i) {
        const char * seg = whisper_full_get_segment_text(ctx, i);
        if (seg) text += seg;
    }
    return to_jstring(env, text);
}

JNIEXPORT jstring JNICALL JNI_FN(systemInfo)(JNIEnv * env, jobject) {
    return env->NewStringUTF(whisper_print_system_info());
}

}  // extern "C"
