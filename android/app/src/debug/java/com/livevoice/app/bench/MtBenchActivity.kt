package com.livevoice.app.bench

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.livevoice.mt.MarianMt
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Harness đo MT on-device (OPUS-MT int8, ORT Mobile), chỉ có trong bản debug.
 *
 * Không có UI: chạy bằng adb, ghi JSON ra file rồi `adb pull` về máy dev.
 *
 *   adb shell am start -W -n com.livevoice.app/.bench.MtBenchActivity \
 *     --es dir /sdcard/lv-models/opus/vi-en --es pair vi-en \
 *     --es text "Cảm ơn bạn rất nhiều.|Hôm nay trời đẹp quá." \
 *     --ei warmup 2 --ei repeat 5 --es out /sdcard/lv-models/mt_bench.json
 *
 * `--es text` ngăn cách các câu bằng dấu `|`. Bỏ trống thì dùng bộ câu mặc định.
 *
 * Số đo tách rõ: `load_ms` (nạp session ORT, chỉ một lần) khỏi `runs` (từng câu), và
 * `warmup` bị loại khỏi thống kê. Ghi cả `rss_kb` để đối chiếu ngưỡng tier ở ADR-006.
 */
class MtBenchActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dir = intent.getStringExtra("dir")
        val outPath = intent.getStringExtra("out")
        if (dir == null || outPath == null) {
            Log.e(TAG, "thiếu tham số: dir và out là bắt buộc")
            finish()
            return
        }
        val pair = intent.getStringExtra("pair") ?: File(dir).name
        val texts = intent.getStringExtra("text")
            ?.split('|')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?: DEFAULT_SENTENCES
        val warmup = intent.getIntExtra("warmup", 1)
        val repeat = intent.getIntExtra("repeat", 3)

        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                val result = run(File(dir), pair, texts, warmup, repeat)
                File(outPath).writeText(result.toString(2))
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
        dir: File,
        pair: String,
        texts: List<String>,
        warmup: Int,
        repeat: Int,
    ): JSONObject {
        val root = JSONObject()
            .put("pair", pair)
            .put("dir", dir.absolutePath)
            .put("cpu_count", Runtime.getRuntime().availableProcessors())
            .put("warmup", warmup)
            .put("repeat", repeat)

        val required = listOf(
            "tok.txt", "encoder_model_quantized.onnx", "decoder_model_merged_quantized.onnx",
        )
        val missing = required.filterNot { File(dir, it).isFile }
        if (missing.isNotEmpty()) {
            return root.put("error", "missing_files").put("missing", JSONArray(missing))
        }

        val loadStart = System.nanoTime()
        val mt = MarianMt(dir)
        val loadMs = (System.nanoTime() - loadStart) / 1_000_000
        root.put("load_ms", loadMs)
            .put("model_bytes", required.sumOf { File(dir, it).length() })
            .put("threads", Runtime.getRuntime().availableProcessors().coerceIn(1, 4))

        // Bản dịch đầu tiên chạm mọi trọng số (page-in + JIT) → đo riêng, không tính.
        repeat(warmup) { mt.translate(texts.first()) }

        val runs = JSONArray()
        for (text in texts) {
            val samples = ArrayList<Long>(repeat)
            var lastText = ""
            var srcTokens = 0
            var outTokens = 0
            var encMs = 0L
            repeat(repeat) {
                val r = mt.translate(text)
                samples.add(r.totalMs)
                lastText = r.text
                srcTokens = r.srcTokens
                outTokens = r.outTokens
                encMs = r.encMs
            }
            val sorted = samples.sorted()
            runs.put(
                JSONObject()
                    .put("src", text)
                    .put("text", lastText)
                    .put("src_tokens", srcTokens)
                    .put("out_tokens", outTokens)
                    .put("enc_ms", encMs)
                    .put("min_ms", sorted.first())
                    .put("median_ms", median(sorted))
                    .put("max_ms", sorted.last())
                    .put("ms_per_token", if (outTokens > 0) median(sorted).toDouble() / outTokens else 0.0)
                    .put("samples", JSONArray(samples)),
            )
        }
        mt.close()

        root.put("runs", runs)
            .put("rss_kb", procStatusKb("VmRSS:"))
            .put("peak_rss_kb", procStatusKb("VmHWM:"))
        return root
    }

    private fun median(sorted: List<Long>): Long =
        if (sorted.isEmpty()) 0L else sorted[sorted.size / 2]

    /**
     * Đọc VmRSS/VmHWM từ /proc/self/status — RSS thật của tiến trình (gồm cả trang
     * native của ORT), không phải heap JVM. `Runtime.totalMemory()` bỏ qua phần lớn
     * bộ nhớ model nên không dùng được để đối chiếu ngưỡng tier.
     */
    private fun procStatusKb(key: String): Long = try {
        File("/proc/self/status").readLines()
            .firstOrNull { it.startsWith(key) }
            ?.filter { it.isDigit() }
            ?.toLongOrNull() ?: 0L
    } catch (_: Exception) {
        0L
    }

    companion object {
        private const val TAG = "MT_BENCH"

        private val DEFAULT_SENTENCES = listOf(
            "Cảm ơn bạn rất nhiều.",
            "Hôm nay trời đẹp quá.",
            "Tôi muốn đặt một bàn cho hai người.",
            "Xin chào, rất vui được gặp bạn.",
        )
    }
}
