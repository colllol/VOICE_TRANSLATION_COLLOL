package com.livevoice.app.bench

import android.app.Activity
import android.os.Bundle
import android.util.Log
import com.livevoice.app.asr.AsrModels
import com.livevoice.app.asr.WhisperAsr
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Harness đo ASR on-device, chỉ có trong bản debug (xem src/debug/AndroidManifest.xml).
 *
 * Không có UI: chạy bằng adb, ghi JSON ra file rồi `adb pull` về máy dev.
 *
 *   adb shell am start -W -n com.livevoice.app/.bench.AsrBenchActivity \
 *     --es model /sdcard/.../ggml-tiny-q5_1.bin \
 *     --es wavdir /sdcard/.../wav --es language vi --ei threads 4 \
 *     --es out /sdcard/.../asr_bench.json
 *
 * `--es model` nhận nhiều đường dẫn ngăn cách bằng dấu phẩy để so sánh trong một lần chạy.
 *
 * `--es model auto` thì **không** truyền đường dẫn: harness tự chọn model theo ngôn ngữ của
 * từng file qua [AsrModels] (tiếng Việt -> PhoWhisper, còn lại -> whisper-base), đúng như
 * app sẽ làm. Khi đó thư mục model lấy từ `--es modeldir`, mặc định là `../models` cạnh
 * thư mục wav.
 */
class AsrBenchActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val models = intent.getStringExtra("model")?.split(',')?.filter { it.isNotBlank() } ?: emptyList()
        val wavDir = intent.getStringExtra("wavdir")
        val language = intent.getStringExtra("language") ?: ""
        val threads = intent.getIntExtra("threads", 0)
        val outPath = intent.getStringExtra("out")
        val modelDir = intent.getStringExtra("modeldir")

        if (models.isEmpty() || wavDir == null || outPath == null) {
            Log.e(TAG, "thiếu tham số: model/wavdir/out là bắt buộc")
            finish()
            return
        }

        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            try {
                val result = run(models, File(wavDir), language, threads, modelDir?.let(::File))
                // Ghi ra .part rồi rename: writeText tạo file ngay và ghi dần qua buffer,
                // nên script bên ngoài thấy file "đã tồn tại" khi nội dung còn dở và pull
                // về JSON bị cắt (1942 B). rename trên cùng filesystem là nguyên tử.
                val out = File(outPath)
                val part = File("$outPath.part")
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
        models: List<String>,
        wavDir: File,
        language: String,
        threads: Int,
        modelDir: File?,
    ): JSONObject {
        if (models.size == 1 && models[0].equals("auto", ignoreCase = true)) {
            return runAuto(wavDir, language, threads, modelDir ?: File(wavDir.parentFile, "models"))
        }

        val wavs = wavDir.listFiles { f -> f.isFile && f.name.endsWith(".wav", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?: emptyList()

        val threadCount = if (threads > 0) threads else WhisperAsr.defaultThreads()
        val root = JSONObject()
            .put("whisper_version", WhisperAsr.version)
            .put("language", language)
            .put("threads", threadCount)
            .put("cpu_count", Runtime.getRuntime().availableProcessors())
            .put("wav_count", wavs.size)

        val runs = JSONArray()
        for (modelPath in models) {
            val file = File(modelPath)
            val asr = WhisperAsr(modelPath)
            val loadStart = System.nanoTime()
            val loaded = asr.load()
            val loadMs = (System.nanoTime() - loadStart) / 1_000_000
            if (!loaded) {
                runs.put(
                    JSONObject()
                        .put("model", file.name)
                        .put("error", "load_failed")
                        .put("path", modelPath)
                        .put("exists", file.isFile)
                        .put("bytes", if (file.isFile) file.length() else 0L)
                        .put("load_ms", loadMs)
                )
                continue
            }

            for (wav in wavs) {
                val entry = JSONObject()
                    .put("model", file.name)
                    .put("model_bytes", file.length())
                    .put("load_ms", loadMs)
                    .put("file", wav.name)
                // language=auto: lấy theo tiền tố tên file (en_ / vi_), để một lượt chạy
                // đo được cả hai thứ tiếng mà không phải chạy hai lần.
                val lang = if (language == "auto") languageForFile(wav.name) else language
                entry.put("language", if (lang.isBlank()) "detect" else lang)
                try {
                    val pcm = WavReader.read(wav)
                    val audioMs = pcm.size * 1000L / 16_000L
                    val t0 = System.nanoTime()
                    val text = asr.transcribe(pcm, lang, threadCount)
                    val asrMs = (System.nanoTime() - t0) / 1_000_000
                    entry.put("audio_ms", audioMs)
                        .put("asr_ms", asrMs)
                        .put("rtf", if (audioMs > 0) (asrMs.toDouble() / audioMs) else 0.0)
                        .put("text", text.trim())
                } catch (e: Exception) {
                    entry.put("error", e.message ?: e::class.java.simpleName)
                }
                runs.put(entry)
            }
            asr.close()
        }
        root.put("runs", runs)
        return root
    }

    /**
     * Chế độ `--es model auto`: chọn model theo ngôn ngữ của **từng file**, giống hệt đường
     * chạy thật của app. Mỗi model chỉ nạp một lần rồi dùng lại cho các file cùng ngôn ngữ,
     * nên `load_ms` trong JSON là thời gian nạp thật của lần đầu.
     */
    private fun runAuto(wavDir: File, language: String, threads: Int, modelDir: File): JSONObject {
        val wavs = wavDir.listFiles { f -> f.isFile && f.name.endsWith(".wav", ignoreCase = true) }
            ?.sortedBy { it.name }
            ?: emptyList()

        val threadCount = if (threads > 0) threads else WhisperAsr.defaultThreads()
        val root = JSONObject()
            .put("whisper_version", WhisperAsr.version)
            .put("language", language)
            .put("threads", threadCount)
            .put("cpu_count", Runtime.getRuntime().availableProcessors())
            .put("wav_count", wavs.size)
            .put("model_selection", "auto")
            .put("model_dir", modelDir.absolutePath)

        val runs = JSONArray()
        // path -> (asr, load_ms); null = đã thử nạp và thất bại, khỏi thử lại từng file.
        val loaded = HashMap<String, Pair<WhisperAsr, Long>?>()

        for (wav in wavs) {
            val lang = if (language == "auto") languageForFile(wav.name) else language
            val resolved = AsrModels.resolve(modelDir, lang)
            if (resolved == null) {
                runs.put(
                    JSONObject()
                        .put("file", wav.name)
                        .put("language", if (lang.isBlank()) "detect" else lang)
                        .put("error", "no_model")
                        .put("model_dir", modelDir.absolutePath),
                )
                continue
            }

            val entry = JSONObject()
                .put("file", wav.name)
                .put("language", if (lang.isBlank()) "detect" else lang)
                .put("model", resolved.model.fileName)
                .put("model_id", resolved.model.id)
                .put("model_bytes", resolved.model.bytes)
                .put("fallback", resolved.fallback)

            val pair = loaded.getOrPut(resolved.path) {
                val asr = WhisperAsr(resolved.path)
                val t0 = System.nanoTime()
                if (asr.load()) asr to (System.nanoTime() - t0) / 1_000_000 else null
            }
            if (pair == null) {
                entry.put("error", "load_failed")
                runs.put(entry)
                continue
            }

            val (asr, loadMs) = pair
            entry.put("load_ms", loadMs)
            try {
                val pcm = WavReader.read(wav)
                val audioMs = pcm.size * 1000L / 16_000L
                val t0 = System.nanoTime()
                val text = asr.transcribe(pcm, lang, threadCount)
                val asrMs = (System.nanoTime() - t0) / 1_000_000
                entry.put("audio_ms", audioMs)
                    .put("asr_ms", asrMs)
                    .put("rtf", if (audioMs > 0) (asrMs.toDouble() / audioMs) else 0.0)
                    .put("text", text.trim())
            } catch (e: Exception) {
                entry.put("error", e.message ?: e::class.java.simpleName)
            }
            runs.put(entry)
        }

        loaded.values.filterNotNull().forEach { (asr, _) -> asr.close() }
        root.put("runs", runs)
        return root
    }

    companion object {
        private const val TAG = "ASR_BENCH"

        /** en_01.wav -> "en", vi_02.wav -> "vi", tên khác -> "" (để whisper tự nhận). */
        private fun languageForFile(name: String): String = when {
            name.startsWith("en_", ignoreCase = true) -> "en"
            name.startsWith("vi_", ignoreCase = true) -> "vi"
            else -> ""
        }
    }
}