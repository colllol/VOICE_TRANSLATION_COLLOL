package com.livevoice.app.mt

import android.util.Log
import com.livevoice.mt.MarianMt
import java.io.Closeable
import java.io.File

/**
 * Cầu nối giữa app và `:mtcore` (Kotlin/JVM thuần, không phụ thuộc Android API).
 *
 * Nhiệm vụ duy nhất: ánh xạ cặp ngôn ngữ → thư mục model trên thiết bị, và giữ một
 * [MarianMt] sống qua nhiều câu (nạp session ORT tốn hàng trăm ms, không nạp lại mỗi câu).
 *
 * Thư mục model đặt ở `filesDir/models/opus/<src>-<tgt>/` gồm 4 file:
 * `tok.txt`, `encoder_model_quantized.onnx`, `decoder_model_merged_quantized.onnx`,
 * `tokenizer_plain.json` (file cuối chỉ để tra cứu, app không đọc).
 *
 * Không thread-safe — mỗi lúc chỉ một lần [translate].
 */
class MtTranslator(
    private val root: File,
    private val sourceLang: String,
    private val targetLang: String,
) : Closeable {

    private var impl: MarianMt? = null

    val pair: String get() = "$sourceLang-$targetLang"

    val modelDir: File get() = File(root, pair)

    /** Các file bắt buộc phải có trước khi nạp; trả về danh sách file thiếu. */
    fun missingFiles(): List<String> = REQUIRED.filterNot { File(modelDir, it).isFile }

    /** Nạp model. Trả về false kèm log rõ nếu thiếu file hoặc ORT lỗi. */
    fun load(): Boolean {
        if (impl != null) return true
        val missing = missingFiles()
        if (missing.isNotEmpty()) {
            Log.e(TAG, "thiếu file model trong ${modelDir.absolutePath}: $missing")
            return false
        }
        return try {
            val t0 = System.nanoTime()
            impl = MarianMt(modelDir)
            Log.i(TAG, "nạp MT $pair trong ${(System.nanoTime() - t0) / 1_000_000}ms")
            true
        } catch (t: Throwable) {
            Log.e(TAG, "nạp MT $pair thất bại: ${t.message}", t)
            false
        }
    }

    /**
     * Dịch một câu. Trả về null nếu chưa nạp được model — người gọi phải xử lý
     * (rơi về WS transport hoặc báo lỗi), không im lặng trả chuỗi rỗng.
     */
    fun translate(text: String): MarianMt.Result? {
        val mt = impl ?: return null
        if (text.isBlank()) return null
        val r = mt.translate(text)
        // Câu cụt và câu có vòng lặp đều trông như câu dịch xong trên màn hình, nên phải
        // để lại dấu vết trong log — nếu không, "dịch sai" sẽ bị quy cho model hoặc cho ASR.
        if (r.capped) Log.w(TAG, "bản dịch chạm trần token (${r.outTokens}): ${r.text.take(80)}")
        if (r.repeated) Log.w(TAG, "bản dịch bị cắt vì lặp cụm (${r.outTokens}): ${r.text.take(80)}")
        return r
    }

    override fun close() {
        impl?.close()
        impl = null
    }

    companion object {
        private const val TAG = "LiveVoice/Mt"

        private val REQUIRED = listOf(
            "tok.txt",
            "encoder_model_quantized.onnx",
            "decoder_model_merged_quantized.onnx",
        )

        /** Thư mục gốc chứa các cặp model, nằm trong bộ nhớ riêng của app. */
        fun rootDir(filesDir: File): File = File(filesDir, "models/opus")

        /** Cặp có model sẵn trên máy (dùng để quyết định `auto` chạy local hay WS). */
        fun availablePairs(filesDir: File): List<String> {
            val root = rootDir(filesDir)
            val dirs = root.listFiles { f -> f.isDirectory } ?: return emptyList()
            return dirs.filter { d -> REQUIRED.all { File(d, it).isFile } }
                .map { it.name }
                .sorted()
        }
    }
}
