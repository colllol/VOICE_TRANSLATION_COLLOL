package com.livevoice.app.asr

import android.util.Log
import java.io.File
import java.io.Closeable

/**
 * ASR on-device bằng whisper.cpp.
 *
 * Vòng đời: [load] một lần cho mỗi model, [transcribe] nhiều lần, [close] khi đổi model
 * hoặc khi service dừng. Model nạp lại tốn hàng trăm ms, nên giữ instance sống qua
 * nhiều utterance.
 *
 * Không thread-safe: mỗi lúc chỉ một lần [transcribe] trên một instance.
 */
class WhisperAsr(private val modelPath: String, private val useGpu: Boolean = false) : Closeable {

    private var handle: Long = 0L

    val isLoaded: Boolean get() = handle != 0L

    /** Nạp model. Trả về true nếu thành công. */
    fun load(): Boolean {
        if (handle != 0L) return true
        val file = File(modelPath)
        if (!file.isFile) {
            Log.e(TAG, "không thấy file model: $modelPath")
            return false
        }
        val t0 = System.nanoTime()
        handle = WhisperJni.nativeInit(file.absolutePath, useGpu)
        val ms = (System.nanoTime() - t0) / 1_000_000
        if (handle == 0L) {
            Log.e(TAG, "nạp model thất bại sau ${ms}ms: $modelPath")
            return false
        }
        Log.i(TAG, "nạp model ${file.name} (${file.length() / 1024} KB) trong ${ms}ms")
        return true
    }

    /**
     * @param pcm mẫu float32 mono 16 kHz, biên độ [-1, 1]
     * @param language "" để tự nhận diện, hoặc "vi"/"en"
     * @param prompt ngữ cảnh đưa vào decode; rỗng nghĩa là chạy như cũ
     * @return văn bản nhận được, hoặc "" nếu chưa nạp model / lỗi
     */
    fun transcribe(
        pcm: FloatArray,
        language: String = "",
        threads: Int = defaultThreads(),
        prompt: String = "",
    ): String {
        if (handle == 0L) {
            Log.e(TAG, "transcribe gọi khi chưa nạp model")
            return ""
        }
        if (pcm.isEmpty()) return ""
        return WhisperJni.nativeTranscribe(handle, pcm, language, threads, prompt)
    }

    override fun close() {
        if (handle != 0L) {
            WhisperJni.nativeFree(handle)
            handle = 0L
        }
    }

    companion object {
        private const val TAG = "WhisperAsr"

        val version: String by lazy { WhisperJni.nativeVersion() }

        /**
         * 4 luồng là điểm cân bằng đo được trên máy tầm trung: whisper.cpp không scale
         * tuyến tính, và trên big.LITTLE dùng hết 8 nhân thường chậm hơn do tranh chấp
         * cache. OD-7 sẽ đo lại theo từng tier.
         */
        fun defaultThreads(): Int =
            (Runtime.getRuntime().availableProcessors() / 2).coerceIn(2, 4)
    }
}