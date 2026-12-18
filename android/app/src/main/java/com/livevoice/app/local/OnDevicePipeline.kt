package com.livevoice.app.local

import android.util.Log
import com.livevoice.app.asr.AsrContext
import com.livevoice.app.asr.AsrModels
import com.livevoice.app.asr.WhisperAsr
import com.livevoice.app.mt.MtTranslator
import java.io.Closeable
import java.io.File

/**
 * Đường chạy **hoàn toàn trên máy**: PCM → ASR (whisper.cpp) → MT (Marian ONNX) → chữ.
 *
 * Khác đường `WsClient`: không có socket, không có server, không có TTS. Đây là giới hạn
 * thật của bản này và phải nói rõ với người dùng: **có chữ, chưa có tiếng**. TTS on-device
 * chưa có model nào được đo, nên không được giả vờ là đã có.
 *
 * Model lấy từ bộ nhớ riêng của app:
 * - `filesDir/models/whisper/<ggml-*.bin>` — chọn theo ngôn ngữ qua [AsrModels].
 * - `filesDir/models/opus/<src>-<tgt>/` — qua [MtTranslator].
 *
 * Nạp một lần, dùng cho nhiều câu: nạp whisper-base tốn ~85 ms nhưng nạp Marian ONNX tốn
 * hàng trăm ms, nạp lại mỗi câu sẽ làm hỏng trải nghiệm.
 *
 * Không thread-safe — gọi từ một luồng xử lý duy nhất.
 */
class OnDevicePipeline(
    private val modelsDir: File,
    private val mtRoot: File,
    private val sourceLang: String,
    private val targetLang: String,
    /** Danh sách từ dán trước để sửa hậu kỳ bản nhận diện. Rỗng thì không làm gì. */
    private val glossary: Glossary = Glossary.EMPTY,
    /**
     * Chỉ định đúng một model ASR, bỏ qua quy tắc chọn theo ngôn ngữ. Dùng cho bench A/B.
     *
     * File thiếu/sai kích thước thì ASR **không nạp** và report nói rõ — không lùi về model
     * mặc định, vì lúc đó nhãn "đang đo model X" là sai.
     */
    private val asrModelId: String? = null,
    private val bundledAsr: File? = null,
) : Closeable {

    /** Kết quả một câu. `translated == null` nghĩa là MT không chạy được, không phải "rỗng". */
    data class Outcome(
        val sourceText: String,
        val translated: String?,
        val asrMs: Long,
        val mtMs: Long,
        val modelId: String,
        val asrFallback: Boolean,
        val mtAvailable: Boolean,
        /** Bản nhận diện thô, trước khi glossary sửa. Bằng [sourceText] khi không sửa gì. */
        val rawText: String = sourceText,
        /** Số chỗ glossary đã sửa. 0 nghĩa là không sửa gì. */
        val glossaryFixes: Int = 0,
        /** true khi text mới là mảnh đang chờ gom, chưa chạy MT/TTS. */
        val pending: Boolean = false,
    )

    /** Trạng thái nạp, dùng để báo lỗi rõ ràng thay vì im lặng chạy sai. */
    data class LoadReport(
        val asrOk: Boolean,
        val asrModelId: String,
        val asrFallback: Boolean,
        val mtOk: Boolean,
        val asrMissing: String?,
        val mtMissing: List<String>,
    )

    private var asr: WhisperAsr? = null
    private var mt: MtTranslator? = null
    private var report: LoadReport? = null

    val loaded: Boolean get() = asr?.isLoaded == true

    /** Nạp model. Gọi lại nhiều lần vô hại — lần sau trả report cũ. */
    fun load(): LoadReport {
        report?.let { return it }

        val resolved = if (asrModelId == null) {
            AsrModels.resolve(modelsDir, sourceLang, bundledAsr)
        } else {
            val model = AsrModels.byId(asrModelId)
            if (model == null) {
                Log.e(TAG, "model ASR '$asrModelId' không có trong danh mục")
                null
            } else {
                AsrModels.resolveExact(modelsDir, model)?.also {
                    Log.i(TAG, "dùng đúng model chỉ định: ${it.model.id}")
                } ?: run {
                    Log.e(TAG, "thiếu ${model.fileName} (cần ${model.bytes} byte) trong ${modelsDir.absolutePath}")
                    null
                }
            }
        }
        var asrOk = false
        if (resolved != null) {
            val engine = WhisperAsr(resolved.path)
            asrOk = engine.load()
            if (asrOk) asr = engine else engine.close()
        } else {
            Log.e(TAG, "không có model ASR cho '$sourceLang'${asrModelId?.let { " (chỉ định: $it)" } ?: ""} trong ${modelsDir.absolutePath}")
        }

        val translator = MtTranslator(mtRoot, sourceLang, targetLang)
        val missing = translator.missingFiles()
        val mtOk = if (missing.isEmpty()) {
            translator.load().also { if (it) mt = translator else translator.close() }
        } else {
            Log.w(TAG, "thiếu model MT ${translator.modelDir.absolutePath}: $missing")
            false
        }

        val r = LoadReport(
            asrOk = asrOk,
            asrModelId = resolved?.model?.id ?: "",
            asrFallback = resolved?.fallback ?: false,
            mtOk = mtOk,
            asrMissing = if (resolved == null) modelsDir.absolutePath else null,
            mtMissing = missing,
        )
        report = r
        Log.i(TAG, "nạp xong: asr=${r.asrModelId}($asrOk, fallback=${r.asrFallback}) mt=$mtOk")
        return r
    }

    /**
     * Câu đang gom dở để đưa vào MT. Xem [SentenceBuffer] để biết vì sao phải gom.
     *
     * Chỉ chứa **text đã qua glossary**, chưa dịch: mỗi mảnh ASR về ngay (HUD hiện được chữ
     * đang nghe), còn MT chỉ chạy khi câu đã trọn — nhờ vậy Marian nhận câu đủ chủ ngữ/vị ngữ
     * thay vì mảnh vụn, và số lần chạy MT giảm.
     */
    private val sentences = SentenceBuffer()

    /** Ngữ cảnh cuộn đưa vào ASR: 1–2 câu trước + thuật ngữ, để whisper sửa đồng âm đúng hơn. */
    private val context = AsrContext()

    /** Chữ đang chờ dịch, để tầng trên hiện lên khi chưa có bản dịch. */
    val pendingText: String get() = sentences.pending

    /**
     * Nhận diện một câu. Trả `null` khi ASR chưa nạp hoặc audio rỗng.
     *
     * MT lỗi **không** làm mất bản nhận diện: trả `translated = null` để tầng trên vẫn hiện
     * được chữ gốc. Nuốt cả hai vì "dịch hỏng" là cách nhanh nhất để người dùng mất niềm tin.
     *
     * Kết quả có [Outcome.pending] = true khi mảnh vừa nhận diện **chưa** đủ thành câu: khi đó
     * `translated` là null và tầng trên không được đọc lên hay ghi vào nhật ký hội thoại.
     * Người gọi phải hẹn gọi [flushPending] khi người nói ngừng, nếu không câu ngắn không có
     * dấu chấm sẽ nằm chờ mãi.
     */
    fun process(pcm: FloatArray): Outcome? {
        val engine = asr ?: return null
        if (pcm.isEmpty()) return null

        val t0 = System.nanoTime()
        val prompt = context.prompt(glossary.terms)
        val raw = engine.transcribe(pcm, sourceLang, WhisperAsr.defaultThreads(), prompt).trim()
        val asrMs = (System.nanoTime() - t0) / 1_000_000
        if (raw.isEmpty()) {
            val r = report
            return Outcome("", null, asrMs, 0, r?.asrModelId ?: "", r?.asrFallback ?: false, mt != null)
        }

        // Nhớ mảnh đã nhận diện để câu sau có ngữ cảnh (sửa đồng âm/tên riêng).
        context.observe(raw)

        // Sửa hậu kỳ **trước** MT: dịch một câu đã sửa thì bản dịch cũng đúng theo, còn sửa sau
        // thì phải sửa lại cả bản dịch và không còn đối chiếu được với audio.
        val fixed = glossary.apply(raw)
        val group = sentences.add(fixed.text, raw, fixed.fixes.size, asrMs)
            ?: return Outcome(
                sourceText = sentences.pending,
                translated = null,
                asrMs = asrMs,
                mtMs = 0,
                modelId = report?.asrModelId ?: "",
                asrFallback = report?.asrFallback ?: false,
                mtAvailable = mt != null,
                rawText = raw,
                glossaryFixes = fixed.fixes.size,
                pending = true,
            )

        return translate(group, group.asrMs)
    }

    /**
     * Dịch phần đang chờ, dù câu chưa có dấu kết. Trả `null` khi không có gì chờ.
     *
     * Gọi khi người nói đã ngừng quá lâu (xem `TranslationService.IDLE_FLUSH_MS`). Nếu bỏ qua
     * bước này, câu ngắn mà ASR không chèn dấu chấm sẽ không bao giờ được dịch.
     */
    fun flushPending(): Outcome? {
        val group = sentences.flush() ?: return null
        return translate(group, group.asrMs)
    }

    private fun translate(group: SentenceBuffer.Group, asrMs: Long): Outcome {
        val translator = mt
        var translated: String? = null
        var mtMs = 0L
        if (translator != null) {
            val t1 = System.nanoTime()
            translated = try {
                translator.translate(group.text)?.text?.trim()?.let {
                    SpokenTime.restore(group.text, it, sourceLang, targetLang)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "MT lỗi: ${t.message}", t)
                null
            }
            mtMs = (System.nanoTime() - t1) / 1_000_000
        }

        return Outcome(
            sourceText = group.text,
            translated = translated,
            asrMs = asrMs,
            mtMs = mtMs,
            modelId = report?.asrModelId ?: "",
            asrFallback = report?.asrFallback ?: false,
            mtAvailable = translator != null,
            rawText = group.raw,
            glossaryFixes = group.glossaryFixes,
        )
    }

    override fun close() {
        sentences.reset()
        context.reset()
        asr?.close(); asr = null
        mt?.close(); mt = null
        report = null
    }

    companion object {
        private const val TAG = "LiveVoice/Local"

        /** Thư mục model ASR trong bộ nhớ riêng của app. */
        fun asrDir(filesDir: File): File = File(filesDir, "models/whisper")
    }
}