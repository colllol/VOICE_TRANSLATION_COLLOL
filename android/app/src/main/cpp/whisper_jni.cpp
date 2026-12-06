#include <jni.h>
#include <android/log.h>

#include <string>
#include <vector>

#include "whisper.h"

#define TAG "WhisperJni"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

// ggml ghi log rất nhiều (mỗi backend, mỗi lần nạp model). Trên Android logcat
// bị đầy chỉ vì vài dòng khởi tạo, nên giữ lại mức lỗi.
void android_log_callback(enum ggml_log_level level, const char * text, void * /*user_data*/) {
    if (text == nullptr) return;
    if (level == GGML_LOG_LEVEL_ERROR) {
        LOGE("%s", text);
    } else if (level == GGML_LOG_LEVEL_WARN) {
        __android_log_print(ANDROID_LOG_WARN, TAG, "%s", text);
    }
}

std::string jstring_to_utf8(JNIEnv * env, jstring s) {
    if (s == nullptr) return {};
    const char * raw = env->GetStringUTFChars(s, nullptr);
    if (raw == nullptr) return {};
    std::string out(raw);
    env->ReleaseStringUTFChars(s, raw);
    return out;
}

} // namespace

extern "C" {

JNIEXPORT jstring JNICALL
Java_com_livevoice_app_asr_WhisperJni_nativeVersion(JNIEnv * env, jobject /*thiz*/) {
    return env->NewStringUTF(whisper_version());
}

/**
 * Nạp model từ đường dẫn tuyệt đối trong filesDir.
 * Trả về con trỏ context dưới dạng jlong, hoặc 0 nếu thất bại.
 */
JNIEXPORT jlong JNICALL
Java_com_livevoice_app_asr_WhisperJni_nativeInit(JNIEnv * env, jobject /*thiz*/,
                                                 jstring modelPath, jboolean useGpu) {
    const std::string path = jstring_to_utf8(env, modelPath);
    if (path.empty()) {
        LOGE("modelPath rỗng");
        return 0;
    }

    whisper_log_set(android_log_callback, nullptr);

    whisper_context_params cparams = whisper_context_default_params();
    // Mặc định tắt GPU: trên Android đường GPU chỉ có khi build kèm Vulkan/OpenCL,
    // baseline của dự án là CPU. Cờ này giữ lại cho giai đoạn accelerator.
    cparams.use_gpu = useGpu == JNI_TRUE;

    whisper_context * ctx = whisper_init_from_file_with_params(path.c_str(), cparams);
    if (ctx == nullptr) {
        LOGE("whisper_init_from_file_with_params thất bại: %s", path.c_str());
        return 0;
    }
    LOGI("nạp model xong: %s", path.c_str());
    return reinterpret_cast<jlong>(ctx);
}

/**
 * Chạy ASR trên PCM float32 mono 16 kHz.
 * language = "" → tự nhận diện; ngược lại dùng mã ISO như "vi", "en".
 * Trả về chuỗi đã ghép các segment, hoặc chuỗi rỗng nếu lỗi.
 */
JNIEXPORT jstring JNICALL
Java_com_livevoice_app_asr_WhisperJni_nativeTranscribe(JNIEnv * env, jobject /*thiz*/,
                                                       jlong handle, jfloatArray pcm,
                                                       jstring language, jint threads,
                                                       jstring prompt) {
    auto * ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx == nullptr) return env->NewStringUTF("");
    if (pcm == nullptr) return env->NewStringUTF("");

    const jsize n = env->GetArrayLength(pcm);
    if (n <= 0) return env->NewStringUTF("");

    std::vector<float> samples(static_cast<size_t>(n));
    env->GetFloatArrayRegion(pcm, 0, n, samples.data());

    const std::string lang = jstring_to_utf8(env, language);
    const std::string initial_prompt = jstring_to_utf8(env, prompt);

    whisper_full_params wparams = whisper_full_default_params(WHISPER_SAMPLING_GREEDY);
    wparams.print_realtime       = false;
    wparams.print_progress       = false;
    wparams.print_timestamps     = false;
    wparams.print_special        = false;
    wparams.translate            = false;
    wparams.n_threads            = threads > 0 ? threads : 4;
    wparams.language             = lang.empty() ? nullptr : lang.c_str();
    wparams.detect_language      = lang.empty();
    wparams.single_segment       = false;
    // no_timestamps = true: đường ASR chỉ cần chữ, không cần mốc thời gian.
    // Đây không phải tuỳ chọn thẩm mỹ — bật timestamp làm model chèn một token
    // ảo giác vào đầu mỗi câu trên audio cắt sát tiếng nói (VIVOS). Đo trên 40 câu
    // VIVOS cùng model PhoWhisper-base-q5_1: bật timestamp ra "gold/game/by" +
    // mất âm tiết đầu, WER 19,92 %; tắt timestamp sạch đầu câu, WER 9,96 % (desktop).
    wparams.no_timestamps        = true;
    // Giữ ngữ cảnh ngắn giữa các mảnh liên tiếp để ổn định tên riêng/thuật ngữ.
    // `no_context = true` là cố ý: whisper.cpp mặc định tự nối `prompt_past` qua mọi
    // lần gọi trên cùng context, nên prompt phình dần và mỗi câu sau chậm thêm mà
    // không ai chặn. Ở đây ngữ cảnh do phía Kotlin ([AsrContext], trần 240 ký tự)
    // quyết định, nên phải tắt tích luỹ ngầm để chi phí decode là hằng số.
    wparams.initial_prompt       = initial_prompt.empty() ? nullptr : initial_prompt.c_str();
    wparams.no_context           = true;

    if (whisper_full(ctx, wparams, samples.data(), static_cast<int>(samples.size())) != 0) {
        LOGE("whisper_full lỗi");
        return env->NewStringUTF("");
    }

    std::string out;
    const int n_seg = whisper_full_n_segments(ctx);
    for (int i = 0; i < n_seg; ++i) {
        const char * text = whisper_full_get_segment_text(ctx, i);
        if (text != nullptr) out += text;
    }

    return env->NewStringUTF(out.c_str());
}

JNIEXPORT void JNICALL
Java_com_livevoice_app_asr_WhisperJni_nativeFree(JNIEnv * /*env*/, jobject /*thiz*/, jlong handle) {
    auto * ctx = reinterpret_cast<whisper_context *>(handle);
    if (ctx != nullptr) {
        whisper_free(ctx);
        LOGI("giải phóng context");
    }
}

} // extern "C"