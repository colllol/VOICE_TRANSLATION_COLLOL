package com.livevoice.app.asr

/**
 * Cầu JNI tới whisper.cpp (xem android/app/src/main/cpp/whisper_jni.cpp).
 *
 * Chỉ dùng nội bộ; lớp công khai là [WhisperAsr] để chỗ gọi không phải tự quản
 * con trỏ native.
 */
internal object WhisperJni {

    init {
        System.loadLibrary("whisperjni")
    }

    external fun nativeVersion(): String

    /** Trả về con trỏ context, 0 nếu nạp model thất bại. */
    external fun nativeInit(modelPath: String, useGpu: Boolean): Long

    /**
     * PCM float32 mono 16 kHz. Trả về chuỗi đã ghép segment, rỗng nếu lỗi.
     *
     * [prompt] đưa ngữ cảnh vào decode (xem `initial_prompt` trong whisper.cpp):
     * rỗng nghĩa là chạy không ngữ cảnh như cũ.
     */
    external fun nativeTranscribe(
        handle: Long,
        pcm: FloatArray,
        language: String,
        threads: Int,
        prompt: String,
    ): String

    external fun nativeFree(handle: Long)
}