package com.livevoice.app.bench

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.livevoice.app.asr.PcmFrames
import com.livevoice.app.asr.UtteranceSegmenter
import com.livevoice.app.local.GlossaryStore
import com.livevoice.app.local.OnDevicePipeline
import com.livevoice.app.mt.MtTranslator
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Harness chạy **trọn đường on-device** trên file WAV, chỉ có trong bản debug.
 *
 * Khác [AsrBenchActivity]: activity kia đo riêng ASR, còn cái này chạy đúng chuỗi mà
 * [com.livevoice.app.TranslationService] chạy khi `EXTRA_MODE = "local"`:
 *
 *   PCM16 640 B/frame → [PcmFrames.hasSpeech] → [UtteranceSegmenter] → [OnDevicePipeline]
 *
 * Nó **không** thay thế được bài đo micro thật (vẫn thiếu `AudioRecord`), nhưng nó chứng
 * minh phần còn lại của đường chạy: cắt câu, nhận dạng, dịch, và việc nạp model từ bộ nhớ
 * riêng của app. Mọi phép tính VAD/đổi mẫu đều gọi **cùng** object [PcmFrames] như service,
 * nên không có bản sao nào lệch được.
 *
 *   adb shell am start -W -n com.livevoice.app/.bench.LocalBenchActivity \
 *     --es wavdir /sdcard/.../wav --es src en --es tgt vi \
 *     --es out /sdcard/.../local_bench.json
 *
 * `--es modeldir` / `--es mtroot` mặc định là bộ nhớ riêng của app
 * (`files/models/whisper`, `files/models/opus`) — đúng chỗ app đọc lúc chạy thật.
 */
class LocalBenchActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val wavDir = intent.getStringExtra("wavdir")
        val src = intent.getStringExtra("src") ?: "en"
        val tgt = intent.getStringExtra("tgt") ?: "vi"
        val outPath = intent.getStringExtra("out")
        val modelDir = intent.getStringExtra("modeldir")?.let(::File)
            ?: OnDevicePipeline.asrDir(filesDir)
        val mtRoot = intent.getStringExtra("mtroot")?.let(::File)
            ?: MtTranslator.rootDir(filesDir)
        // Bench A/B cần chỉ định đúng model; không chỉ định thì dùng quy tắc chọn theo ngôn ngữ.
        val asrModel = intent.getStringExtra("asr_model")

        if (wavDir == null || outPath == null) {
            Log.e(TAG, "thiếu tham số: wavdir/out là bắt buộc")
            finish()
            return
        }

        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                val result = run(File(wavDir), src, tgt, modelDir, mtRoot, asrModel)
                // Ghi .part rồi rename — cùng lý do như AsrBenchActivity: tránh pull về file dở.
                val requested = File(outPath)
                // Thư mục ngoài do `adb shell` tạo thuộc UID shell ⇒ app không ghi được
                // (EACCES). Lùi về bộ nhớ riêng rồi `run-as cat` ra là đường chắc chắn chạy.
                val out = if (requested.parentFile?.canWrite() == true) requested
                else File(filesDir, requested.name)
                val part = File("${out.absolutePath}.part")
                part.writeText(result.toString(2))
                if (!part.renameTo(out)) {
                    out.delete()
                    check(part.renameTo(out)) { "không rename được $part -> $out" }
                }
                Log.i(TAG, "RESULT $outPath")
                Log.i(TAG, result.toString())
            } catch (t: Throwable) {
                Log.e(TAG, "bench lỗi: ${t.message}", t)
            } finally {
                runOnUiThread { finish() }
            }
        }
    }

    private fun run(
        wavDir: File,
        src: String,
        tgt: String,
        modelDir: File,
        mtRoot: File,
        asrModel: String?,
    ): JSONObject {
        val wavs = wavDir.listFiles { f -> f.isFile && f.name.endsWith(".wav", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?: emptyList()

        val root = JSONObject()
            .put("src", src)
            .put("tgt", tgt)
            .put("model_dir", modelDir.absolutePath)
            .put("mt_root", mtRoot.absolutePath)
            .put("wav_count", wavs.size)
            .put("frame_bytes", FRAME_BYTES)
            .put("asr_model_requested", asrModel ?: "auto")

        // Đọc file thì glossary gần như không dùng (bản đọc file vốn sạch), nhưng vẫn nạp để
        // hai harness đi cùng một đường code.
        val pipeline = OnDevicePipeline(modelDir, mtRoot, src, tgt, GlossaryStore.load(filesDir), asrModel)
        val report = pipeline.load()
        root.put(
            "load",
            JSONObject()
                .put("asr_ok", report.asrOk)
                .put("asr_model", report.asrModelId)
                .put("asr_fallback", report.asrFallback)
                .put("mt_ok", report.mtOk)
                .put("mt_missing", JSONArray(report.mtMissing)),
        )
        if (!report.asrOk) {
            pipeline.close()
            root.put("runs", JSONArray())
            return root
        }

        val runs = JSONArray()
        for (wav in wavs) {
            val entry = JSONObject().put("file", wav.name)
            try {
                val pcm = WavReader.read(wav)
                entry.put("audio_ms", pcm.size * 1000L / SAMPLE_RATE)
                val utterances = segment(entry, pcm)
                val texts = JSONArray()
                var asrTotal = 0L
                var mtTotal = 0L
                for (u in utterances) {
                    val outcome = pipeline.process(u) ?: continue
                    asrTotal += outcome.asrMs
                    mtTotal += outcome.mtMs
                    texts.put(
                        JSONObject()
                            .put("audio_ms", u.size * 1000L / SAMPLE_RATE)
                            .put("text", outcome.sourceText)
                            // Bản thô + số chỗ đã sửa: không có hai khoá này thì không đo được
                            // glossary có tác dụng hay chỉ phá câu vốn đúng.
                            .put("raw", outcome.rawText)
                            .put("glossary_fixes", outcome.glossaryFixes)
                            .put("translated", outcome.translated ?: JSONObject.NULL)
                            .put("asr_ms", outcome.asrMs)
                            .put("mt_ms", outcome.mtMs)
                            .put("mt_available", outcome.mtAvailable),
                    )
                }
                entry.put("utterances", texts)
                    .put("utterance_count", texts.length())
                    .put("asr_ms_total", asrTotal)
                    .put("mt_ms_total", mtTotal)
            } catch (e: Exception) {
                entry.put("error", e.message ?: e::class.java.simpleName)
            }
            runs.put(entry)
        }

        pipeline.close()
        root.put("runs", runs)
        return root
    }

    /**
     * Chạy đúng vòng lặp frame của service trên một mảng float có sẵn.
     *
     * Float → PCM16 byte → VAD/đổi mẫu lại bằng [PcmFrames] để đường đo và đường chạy thật
     * dùng chung một phép tính, kể cả sai số lượng tử.
     */
    private fun segment(entry: JSONObject, pcm: FloatArray): List<FloatArray> {
        val segmenter = UtteranceSegmenter()
        val out = ArrayList<FloatArray>()
        val bytes = ByteArray(FRAME_BYTES)
        val floats = FloatArray(FRAME_BYTES / 2)

        var offset = 0
        var frames = 0
        while (offset < pcm.size) {
            val n = minOf(FRAME_BYTES / 2, pcm.size - offset)
            var i = 0
            while (i < n) {
                val s = (pcm[offset + i] * 32767f).toInt().coerceIn(-32768, 32767)
                bytes[i * 2] = (s and 0xFF).toByte()
                bytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
                i++
            }
            val byteCount = n * 2
            PcmFrames.pcm16ToFloat(bytes, byteCount, floats)
            val vad = PcmFrames.hasSpeech(bytes, byteCount)
            val frame = if (n == floats.size) floats.copyOf() else floats.copyOf(n)
            segmenter.accept(frame, vad)?.let { out.add(it) }
            frames++
            offset += n
        }
        segmenter.flush()?.let { out.add(it) }
        entry.put("frames", frames).put("dropped_short", segmenter.droppedCount)
        return out
    }

    companion object {
        private const val TAG = "LOCAL_BENCH"
        private const val SAMPLE_RATE = 16_000

        /** 20 ms @ 16 kHz mono PCM16 — khớp `BYTES_PER_FRAME` của service. */
        private const val FRAME_BYTES = 640
    }
}