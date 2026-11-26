package com.livevoice.mt

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import java.io.File
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * Decode loop OPUS-MT int8: encoder + decoder merged có `use_cache_branch`.
 *
 * Chuyển nguyên ngữ nghĩa từ `tools/mt_desktop_check.py` — bản đã cho kết quả đúng trên
 * desktop (`4fc5042`):
 *  - bước 0: `use_cache_branch = false`, past rỗng; cross-attention KV sinh ra ở bước này
 *    và phải giữ nguyên tới hết câu;
 *  - bước n: `use_cache_branch = true`, chỉ cập nhật `past_key_values.*.decoder.*` — nhánh
 *    có cache trả tensor rỗng cho nhóm `.encoder.`, ghi đè sẽ làm hỏng câu dịch;
 *  - greedy argmax, dừng khi gặp `eos`.
 *
 * Vòng đời tensor: ORT Java giải phóng tensor khi đóng `Result` sở hữu nó, nên chỉ giữ
 * sống hai kết quả — bước 0 (cross-attention) và bước gần nhất (KV decoder tích luỹ).
 * `encoder_hidden_states` cũng thuộc `Result` của encoder nên kết quả đó phải sống tới
 * hết vòng decode.
 */
class MarianMt(
    private val dir: File,
    threads: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 4),
) : AutoCloseable {

    data class Result(
        val text: String,
        val srcTokens: Int,
        val outTokens: Int,
        val encMs: Long,
        val decMs: Long,
        val totalMs: Long,
    ) {
        val msPerToken: Double get() = if (outTokens > 0) decMs.toDouble() / outTokens else 0.0
    }

    val tokenizer: UnigramTokenizer = UnigramTokenizer.load(File(dir, "tok.txt"))

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val opts: OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
    }

    private var encoderRef: OrtSession? = null
    private var decoderRef: OrtSession? = null

    private val encoder: OrtSession
        get() = encoderRef ?: env.createSession(
            File(dir, "encoder_model_quantized.onnx").absolutePath, opts).also { encoderRef = it }

    private val decoder: OrtSession
        get() = decoderRef ?: env.createSession(
            File(dir, "decoder_model_merged_quantized.onnx").absolutePath, opts).also { decoderRef = it }

    private val pastInputNames: List<String> by lazy {
        decoder.inputNames.filter { it.startsWith("past_key_values.") }
    }
    private val presentNames: List<String> by lazy {
        decoder.outputNames.filter { it.startsWith("present.") }
    }

    fun translate(text: String, maxNew: Int = 128): Result {
        val ids = tokenizer.encode(text, addEos = true)
        require(ids.isNotEmpty()) { "Câu nguồn rỗng" }
        val seqLen = ids.size.toLong()

        val mask = OnnxTensor.createTensor(
            env, LongBuffer.wrap(LongArray(ids.size) { 1L }), longArrayOf(1, seqLen))
        val srcTensor = OnnxTensor.createTensor(
            env, LongBuffer.wrap(LongArray(ids.size) { ids[it].toLong() }), longArrayOf(1, seqLen))

        var encResult: OrtSession.Result? = null
        var firstResult: OrtSession.Result? = null
        var latestResult: OrtSession.Result? = null
        val zeros = ArrayList<OnnxTensor>(pastInputNames.size)
        val outIds = ArrayList<Int>(maxNew)
        var decNanos = 0L

        try {
            val tEnc0 = System.nanoTime()
            encResult = encoder.run(mapOf("input_ids" to srcTensor, "attention_mask" to mask))
            val hidden = encResult.get("last_hidden_state").get() as OnnxTensor
            val encMs = (System.nanoTime() - tEnc0) / 1_000_000

            // Bước 0 nhận past rỗng [1, heads, 0, headDim].
            val past = HashMap<String, OnnxTensor>(pastInputNames.size + 4)
            for (name in pastInputNames) {
                val z = OnnxTensor.createTensor(
                    env, FloatBuffer.allocate(0),
                    longArrayOf(1, tokenizer.heads.toLong(), 0, tokenizer.headDim.toLong()))
                zeros.add(z)
                past[name] = z
            }

            var cur = intArrayOf(tokenizer.startId)
            var step = 0
            while (step < maxNew) {
                val curTensor = OnnxTensor.createTensor(
                    env, LongBuffer.wrap(LongArray(cur.size) { cur[it].toLong() }),
                    longArrayOf(1, cur.size.toLong()))
                val useCache = OnnxTensor.createTensor(
                    env, java.nio.ByteBuffer.allocate(1).put(0, if (step > 0) 1 else 0),
                    longArrayOf(1), ai.onnxruntime.OnnxJavaType.BOOL)

                val t0 = System.nanoTime()
                val feed = HashMap<String, OnnxTensor>(pastInputNames.size + 4)
                feed["input_ids"] = curTensor
                feed["encoder_attention_mask"] = mask
                feed["encoder_hidden_states"] = hidden
                feed["use_cache_branch"] = useCache
                feed.putAll(past)
                val res = decoder.run(feed)
                decNanos += System.nanoTime() - t0

                curTensor.close()
                useCache.close()

                val logits = res.get("logits").get() as OnnxTensor
                val next = argMax(logits.floatBuffer)

                if (step == 0) firstResult = res
                val nextPast = HashMap<String, OnnxTensor>(pastInputNames.size)
                for (name in presentNames) {
                    val key = name.replaceFirst("present", "past_key_values")
                    if (name.contains(".decoder.")) {
                        nextPast[key] = res.get(name).get() as OnnxTensor
                    } else {
                        // Cross-attention: chỉ bước 0 sinh dữ liệu thật.
                        val owner = if (step == 0) res else firstResult!!
                        nextPast[key] = owner.get(name).get() as OnnxTensor
                    }
                }
                past.clear()
                past.putAll(nextPast)

                if (latestResult != null && latestResult !== firstResult) latestResult.close()
                latestResult = res

                step++
                if (next == tokenizer.eosId) break
                outIds.add(next)
                cur = intArrayOf(next)
            }

            val decMs = decNanos / 1_000_000
            return Result(
                text = tokenizer.decode(outIds.toIntArray()),
                srcTokens = ids.size,
                outTokens = outIds.size,
                encMs = encMs,
                decMs = decMs,
                totalMs = encMs + decMs,
            )
        } finally {
            if (latestResult != null && latestResult !== firstResult) latestResult.close()
            firstResult?.close()
            encResult?.close()
            for (z in zeros) z.close()
            srcTensor.close()
            mask.close()
        }
    }

    private fun argMax(buf: FloatBuffer): Int {
        var best = 0
        var bestVal = buf.get(0)
        for (i in 1 until buf.capacity()) {
            val v = buf.get(i)
            if (v > bestVal) {
                bestVal = v
                best = i
            }
        }
        return best
    }

    override fun close() {
        decoderRef?.close()
        encoderRef?.close()
        opts.close()
    }
}