#include <jni.h>
#include <android/log.h>

#include "whisper.h"
#include "ggml.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <sstream>
#include <string>
#include <unordered_map>
#include <vector>

#define LOG_TAG "WhisperJNI"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::mutex g_inference_mutex;
std::mutex g_handle_mutex;
std::unordered_map<jlong, struct whisper_context *> g_contexts;
jlong g_next_handle = 1L;
std::atomic<bool> g_cancel_requested{false};
std::mutex g_error_mutex;
std::string g_last_error;

void set_last_error(const std::string & msg) {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    g_last_error = msg;
}

std::string get_last_error() {
    std::lock_guard<std::mutex> lock(g_error_mutex);
    return g_last_error;
}

struct whisper_context * lookup_context(jlong handle) {
    if (handle <= 0L) return nullptr;
    std::lock_guard<std::mutex> lock(g_handle_mutex);
    auto it = g_contexts.find(handle);
    return (it != g_contexts.end()) ? it->second : nullptr;
}

std::string json_escape(const char * input) {
    if (!input) return "";
    std::string out;
    out.reserve(std::strlen(input) + 16);
    for (const unsigned char * p = reinterpret_cast<const unsigned char *>(input); *p != '\0'; ++p) {
        const unsigned char c = *p;
        switch (c) {
            case '"':  out += "\\\""; break;
            case '\\': out += "\\\\"; break;
            case '\b': out += "\\b";  break;
            case '\f': out += "\\f";  break;
            case '\n': out += "\\n";  break;
            case '\r': out += "\\r";  break;
            case '\t': out += "\\t";  break;
            default:
                if (c < 0x20) {
                    char buf[7];
                    std::snprintf(buf, sizeof(buf), "\\u%04x", c);
                    out += buf;
                } else {
                    out += static_cast<char>(c);
                }
                break;
        }
    }
    return out;
}

std::string json_error(const std::string & status, const std::string & message) {
    std::ostringstream oss;
    oss << "{\"status\":\"" << json_escape(status.c_str())
        << "\",\"errorMessage\":\"" << json_escape(message.c_str())
        << "\",\"detectedLanguage\":\"\",\"detectedLanguageName\":\"\",\"languageProbability\":0.0"
        << ",\"translated\":false,\"segments\":[]}";
    return oss.str();
}

struct CallbackState {
    JNIEnv * env = nullptr;
    jobject callback = nullptr;
    jmethodID on_progress = nullptr;
    int last_reported = -1;
};

void emit_progress(CallbackState & state, int progress, const char * stage) {
    if (!state.env || !state.callback || !state.on_progress) return;
    const int clamped = std::max(0, std::min(100, progress));
    if (clamped == state.last_reported && stage == nullptr) return;
    state.last_reported = clamped;
    jstring jstage = state.env->NewStringUTF(stage ? stage : "");
    state.env->CallVoidMethod(state.callback, state.on_progress, static_cast<jint>(clamped), jstage);
    if (jstage) state.env->DeleteLocalRef(jstage);
    if (state.env->ExceptionCheck()) {
        state.env->ExceptionClear();
    }
}

void whisper_progress_trampoline(struct whisper_context * /*ctx*/, struct whisper_state * /*state*/, int progress, void * user_data) {
    auto * cb = static_cast<CallbackState *>(user_data);
    if (!cb) return;
    // Map Whisper's 0..100 decode progress into overall 18..96% range
    const int mapped = 18 + (std::max(0, std::min(100, progress)) * 78) / 100;
    if (mapped != cb->last_reported) {
        emit_progress(*cb, mapped, nullptr);
    }
}

bool whisper_abort_trampoline(void * /*user_data*/) {
    return g_cancel_requested.load(std::memory_order_relaxed);
}

/**
 * Finds the best 30-second audio window offset (in milliseconds) with meaningful speech energy
 * so leading silence or music intros don't skew automatic spoken-language detection.
 */
int pick_language_detection_samples(const float * samples, int n_samples, const float ** out_ptr) {
    constexpr int kSampleRate = WHISPER_SAMPLE_RATE; // 16000 Hz
    constexpr int kWindowSamples = 30 * kSampleRate; // 30s
    constexpr int kStepSamples = 5 * kSampleRate;    // 5s stride
    if (n_samples <= kWindowSamples) {
        *out_ptr = samples;
        return n_samples;
    }

    int best_offset = 0;
    double best_rms = -1.0;
    // Sample up to first 2 minutes to keep detection instantaneous while skipping dead air
    const int max_search = std::min(n_samples - kWindowSamples, 90 * kSampleRate);
    for (int offset = 0; offset <= max_search; offset += kStepSamples) {
        double sum_sq = 0.0;
        const int stride = 8; // fast energy estimate
        int count = 0;
        for (int i = 0; i < kWindowSamples; i += stride) {
            const double v = samples[offset + i];
            sum_sq += v * v;
            ++count;
        }
        const double rms = (count > 0) ? std::sqrt(sum_sq / count) : 0.0;
        if (rms > 0.015) {
            // Take the first clearly audible window
            *out_ptr = samples + offset;
            return kWindowSamples;
        }
        if (rms > best_rms) {
            best_rms = rms;
            best_offset = offset;
        }
    }
    *out_ptr = samples + best_offset;
    return kWindowSamples;
}

void whisper_android_log(enum ggml_log_level level, const char * text, void * /*user_data*/) {
    if (!text) return;
    if (level == GGML_LOG_LEVEL_ERROR) {
        LOGE("%s", text);
        std::string line(text);
        while (!line.empty() && (line.back() == '\n' || line.back() == '\r')) {
            line.pop_back();
        }
        if (!line.empty()) {
            set_last_error(line);
        }
    } else if (level == GGML_LOG_LEVEL_WARN || level == GGML_LOG_LEVEL_INFO) {
        LOGI("%s", text);
    }
}

} // namespace

extern "C" {

JNIEXPORT void JNICALL
Java_com_example_features_caption_WhisperNativeBridge_nativeSetLoggingEnabled(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jboolean enabled
) {
    if (enabled) {
        whisper_log_set(whisper_android_log, nullptr);
    } else {
        whisper_log_set([](enum ggml_log_level, const char *, void *) {}, nullptr);
    }
}

JNIEXPORT jstring JNICALL
Java_com_example_features_caption_WhisperNativeBridge_nativeGetLastError(
    JNIEnv * env,
    jobject /*thiz*/
) {
    const std::string err = get_last_error();
    return env->NewStringUTF(err.c_str());
}

JNIEXPORT jlong JNICALL
Java_com_example_features_caption_WhisperNativeBridge_nativeInitContext(
    JNIEnv * env,
    jobject /*thiz*/,
    jstring j_model_path
) {
    if (!j_model_path) {
        set_last_error("Model path is empty.");
        return 0L;
    }
    std::lock_guard<std::mutex> lock(g_inference_mutex);

    set_last_error("");
    whisper_log_set(whisper_android_log, nullptr);

    const char * model_path = env->GetStringUTFChars(j_model_path, nullptr);
    if (!model_path) {
        set_last_error("Unable to read model path.");
        return 0L;
    }

    struct whisper_context_params cparams = whisper_context_default_params();
    cparams.use_gpu = false;
    cparams.flash_attn = false;

    LOGI("Loading Whisper model from: %s", model_path);
    struct whisper_context * ctx = whisper_init_from_file_with_params(model_path, cparams);
    env->ReleaseStringUTFChars(j_model_path, model_path);

    if (!ctx) {
        LOGE("Failed to initialize whisper_context from model file: %s", get_last_error().c_str());
        if (get_last_error().empty()) {
            set_last_error("whisper_init_from_file_with_params returned null.");
        }
        return 0L;
    }

    if (!whisper_is_multilingual(ctx)) {
        LOGE("Loaded Whisper model is NOT multilingual; rejecting English-only model");
        whisper_free(ctx);
        set_last_error("This model is English-only. Use the multilingual ggml-small.bin model for automatic language detection and translation.");
        return -1L; // sentinel: incompatible non-multilingual model
    }

    LOGI("Whisper context initialized (multilingual=true, n_audio_ctx=%d, n_vocab=%d)",
         whisper_model_n_audio_ctx(ctx), whisper_model_n_vocab(ctx));

    // Store raw pointer in native map and return strictly positive handle ID to avoid
    // ARM64 Scudo/MTE top-byte pointer tags turning jlong negative in Kotlin/Java.
    std::lock_guard<std::mutex> hlock(g_handle_mutex);
    const jlong handle = g_next_handle++;
    g_contexts[handle] = ctx;
    return handle;
}

JNIEXPORT void JNICALL
Java_com_example_features_caption_WhisperNativeBridge_nativeFreeContext(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    if (handle <= 0L) return;
    std::lock_guard<std::mutex> lock(g_inference_mutex);
    struct whisper_context * ctx = nullptr;
    {
        std::lock_guard<std::mutex> hlock(g_handle_mutex);
        auto it = g_contexts.find(handle);
        if (it != g_contexts.end()) {
            ctx = it->second;
            g_contexts.erase(it);
        }
    }
    if (ctx) {
        whisper_free(ctx);
        LOGI("Whisper context freed (handle=%lld)", static_cast<long long>(handle));
    }
}

JNIEXPORT jboolean JNICALL
Java_com_example_features_caption_WhisperNativeBridge_nativeIsMultilingual(
    JNIEnv * /*env*/,
    jobject /*thiz*/,
    jlong handle
) {
    struct whisper_context * ctx = lookup_context(handle);
    if (!ctx) return JNI_FALSE;
    return whisper_is_multilingual(ctx) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_example_features_caption_WhisperNativeBridge_nativeGetSystemInfo(
    JNIEnv * env,
    jobject /*thiz*/
) {
    const char * info = whisper_print_system_info();
    return env->NewStringUTF(info ? info : "whisper.cpp 1.9.6 CPU");
}

JNIEXPORT void JNICALL
Java_com_example_features_caption_WhisperNativeBridge_nativeRequestCancel(
    JNIEnv * /*env*/,
    jobject /*thiz*/
) {
    g_cancel_requested.store(true, std::memory_order_relaxed);
    LOGI("Cancellation requested");
}

JNIEXPORT void JNICALL
Java_com_example_features_caption_WhisperNativeBridge_nativeClearCancel(
    JNIEnv * /*env*/,
    jobject /*thiz*/
) {
    g_cancel_requested.store(false, std::memory_order_relaxed);
}

JNIEXPORT jstring JNICALL
Java_com_example_features_caption_WhisperNativeBridge_nativeProcessAudio(
    JNIEnv * env,
    jobject /*thiz*/,
    jlong handle,
    jfloatArray j_samples,
    jint j_num_threads,
    jobject j_callback
) {
    struct whisper_context * ctx = lookup_context(handle);
    if (!ctx) {
        return env->NewStringUTF(json_error("error", "Whisper model is not loaded.").c_str());
    }
    if (!j_samples) {
        return env->NewStringUTF(json_error("error", "Audio buffer is empty.").c_str());
    }

    std::unique_lock<std::mutex> lock(g_inference_mutex, std::try_to_lock);
    if (!lock.owns_lock()) {
        return env->NewStringUTF(json_error("busy", "Another caption job is already running.").c_str());
    }

    g_cancel_requested.store(false, std::memory_order_relaxed);

    if (!whisper_is_multilingual(ctx)) {
        return env->NewStringUTF(json_error("error", "Loaded model is not multilingual Whisper Small.").c_str());
    }

    const jsize n_samples = env->GetArrayLength(j_samples);
    if (n_samples < 1600) { // < 0.1s
        return env->NewStringUTF(json_error("error", "Audio is too short to transcribe.").c_str());
    }

    CallbackState cb_state;
    cb_state.env = env;
    cb_state.callback = j_callback;
    if (j_callback) {
        jclass cls = env->GetObjectClass(j_callback);
        if (cls) {
            cb_state.on_progress = env->GetMethodID(cls, "onProgress", "(ILjava/lang/String;)V");
            env->DeleteLocalRef(cls);
        }
    }

    jfloat * raw_samples = env->GetFloatArrayElements(j_samples, nullptr);
    if (!raw_samples) {
        return env->NewStringUTF(json_error("error", "Unable to read decoded PCM audio samples.").c_str());
    }

    const int n_threads = std::max(1, std::min(static_cast<int>(j_num_threads), 8));

    // Step 1: Automatic spoken language detection on first active speech window
    emit_progress(cb_state, 6, "Detecting spoken language…");

    const float * detect_ptr = nullptr;
    const int detect_len = pick_language_detection_samples(raw_samples, static_cast<int>(n_samples), &detect_ptr);

    if (g_cancel_requested.load(std::memory_order_relaxed)) {
        env->ReleaseFloatArrayElements(j_samples, raw_samples, JNI_ABORT);
        return env->NewStringUTF(json_error("cancelled", "Processing cancelled.").c_str());
    }

    const int mel_rc = whisper_pcm_to_mel(ctx, detect_ptr, detect_len, n_threads);
    if (mel_rc != 0) {
        env->ReleaseFloatArrayElements(j_samples, raw_samples, JNI_ABORT);
        return env->NewStringUTF(json_error("error", "Failed to compute log-mel spectrogram for language detection.").c_str());
    }

    const int max_lang_id = whisper_lang_max_id();
    std::vector<float> lang_probs(static_cast<size_t>(max_lang_id + 1), 0.0f);
    const int detected_lang_id = whisper_lang_auto_detect(ctx, 0, n_threads, lang_probs.data());

    if (g_cancel_requested.load(std::memory_order_relaxed)) {
        env->ReleaseFloatArrayElements(j_samples, raw_samples, JNI_ABORT);
        return env->NewStringUTF(json_error("cancelled", "Processing cancelled.").c_str());
    }

    if (detected_lang_id < 0) {
        env->ReleaseFloatArrayElements(j_samples, raw_samples, JNI_ABORT);
        return env->NewStringUTF(json_error("error", "Automatic language detection failed.").c_str());
    }

    const char * detected_code_c = whisper_lang_str(detected_lang_id);
    const char * detected_name_c = whisper_lang_str_full(detected_lang_id);
    const std::string detected_code = detected_code_c ? detected_code_c : "en";
    const std::string detected_name = detected_name_c ? detected_name_c : detected_code;
    const float detected_prob = (detected_lang_id >= 0 && detected_lang_id < static_cast<int>(lang_probs.size()))
        ? lang_probs[detected_lang_id]
        : 0.0f;

    const bool is_english = (detected_code == "en");
    const bool should_translate = !is_english;

    LOGI("Detected language: %s (%s) prob=%.3f -> mode=%s",
         detected_code.c_str(),
         detected_name.c_str(),
         detected_prob,
         should_translate ? "translate-to-en" : "direct-en-transcribe");

    emit_progress(
        cb_state,
        16,
        should_translate ? "Translating speech to English…" : "Transcribing English speech…"
    );

    // Step 2: Run full Whisper inference with exact timestamps
    struct whisper_full_params wparams = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wparams.n_threads = n_threads;
    wparams.translate = should_translate;
    wparams.detect_language = false;
    wparams.language = detected_code.c_str();
    wparams.no_context = true;
    wparams.single_segment = false;
    wparams.print_realtime = false;
    wparams.print_progress = false;
    wparams.print_timestamps = false;
    wparams.print_special = false;
    wparams.suppress_blank = true;
    wparams.suppress_nst = true;
    wparams.temperature = 0.0f;
    wparams.temperature_inc = 0.2f;
    wparams.no_speech_thold = 0.6f;
    wparams.token_timestamps = false;
    wparams.max_len = 0;
    wparams.progress_callback = whisper_progress_trampoline;
    wparams.progress_callback_user_data = &cb_state;
    wparams.abort_callback = whisper_abort_trampoline;
    wparams.abort_callback_user_data = nullptr;

    const int rc = whisper_full(ctx, wparams, raw_samples, static_cast<int>(n_samples));
    env->ReleaseFloatArrayElements(j_samples, raw_samples, JNI_ABORT);

    if (g_cancel_requested.load(std::memory_order_relaxed)) {
        return env->NewStringUTF(json_error("cancelled", "Processing cancelled.").c_str());
    }
    if (rc != 0) {
        return env->NewStringUTF(json_error("error", "Whisper inference failed while decoding audio.").c_str());
    }

    emit_progress(cb_state, 98, "Formatting SRT subtitles…");

    const int n_segments = whisper_full_n_segments(ctx);
    std::ostringstream oss;
    oss << "{\"status\":\"ok\",\"errorMessage\":\"\""
        << ",\"detectedLanguage\":\"" << json_escape(detected_code.c_str()) << "\""
        << ",\"detectedLanguageName\":\"" << json_escape(detected_name.c_str()) << "\""
        << ",\"languageProbability\":" << detected_prob
        << ",\"translated\":" << (should_translate ? "true" : "false")
        << ",\"segments\":[";

    bool first = true;
    for (int i = 0; i < n_segments; ++i) {
        const char * text = whisper_full_get_segment_text(ctx, i);
        if (!text) continue;
        // Skip empty / whitespace-only segments
        std::string trimmed(text);
        const size_t start = trimmed.find_first_not_of(" \t\r\n");
        if (start == std::string::npos) continue;
        const size_t end = trimmed.find_last_not_of(" \t\r\n");
        trimmed = trimmed.substr(start, end - start + 1);

        const int64_t t0_ms = std::max<int64_t>(0, whisper_full_get_segment_t0(ctx, i) * 10L);
        const int64_t t1_ms = std::max<int64_t>(t0_ms + 100L, whisper_full_get_segment_t1(ctx, i) * 10L);
        const float no_speech = whisper_full_get_segment_no_speech_prob(ctx, i);

        if (!first) oss << ",";
        first = false;
        oss << "{\"startMs\":" << t0_ms
            << ",\"endMs\":" << t1_ms
            << ",\"text\":\"" << json_escape(trimmed.c_str()) << "\""
            << ",\"noSpeechProb\":" << no_speech << "}";
    }
    oss << "]}";

    emit_progress(cb_state, 100, "Complete");
    return env->NewStringUTF(oss.str().c_str());
}

} // extern "C"
