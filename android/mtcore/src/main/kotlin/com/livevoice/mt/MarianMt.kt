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
        /**
         * true khi vòng decode chạm trần token mà **chưa** gặp `eos` — nghĩa là câu đích bị
         * cụt. Phải báo ra thay vì im lặng: một câu cụt trông y như câu dịch xong.
         */
        val capped: Boolean = false,
        val repeated: Boolean = false,
    ) {
        val msPerToken: Double get() = if (outTokens > 0) decMs.toDouble() / outTokens else 0.0
    }

    private val bpe = File(dir, "bpe.tsv").takeIf { it.isFile }?.let { M2mBpe(it) }
    private val tokenizer = if (bpe == null) UnigramTokenizer.load(File(dir, "tok.txt")) else null

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val opts: OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setIntraOpNumThreads(threads)
        // The merged M2M graph shares quantization scales across subgraphs.
        setOptimizationLevel(if (bpe == null) OrtSession.SessionOptions.OptLevel.ALL_OPT
            else OrtSession.SessionOptions.OptLevel.BASIC_OPT)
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

    /**
     * Dịch một câu.
     *
     * [maxNew] > 0 là trần cứng người gọi tự đặt (dùng cho bench). Mặc định **0 nghĩa là tự
     * suy ra từ độ dài câu nguồn** — xem [outputCap]. Trần cố định 128 cũ cắt cụt câu dài:
     * một câu 24 s (trần mới của [UtteranceSegmenter]) có thể vượt 128 token đích, và bản
     * dịch cụt trông y hệt bản dịch xong nên người dùng chỉ thấy "dịch sai".
     */
    fun translate(text: String, maxNew: Int = 0, source: String = "", target: String = ""): Result {
        val ids = bpe?.encode(text, source) ?: tokenizer!!.encode(text, addEos = true)
        val forced = bpe?.language(target)
        require(ids.isNotEmpty()) { "Câu nguồn rỗng" }
        val cap = if (maxNew > 0) maxNew else outputCap(ids.size)
        val seqLen = ids.size.toLong()

        val mask = OnnxTensor.createTensor(
            env, LongBuffer.wrap(LongArray(ids.size) { 1L }), longArrayOf(1, seqLen))
        val srcTensor = OnnxTensor.createTensor(
            env, LongBuffer.wrap(LongArray(ids.size) { ids[it].toLong() }), longArrayOf(1, seqLen))

        var encResult: OrtSession.Result? = null
        var firstResult: OrtSession.Result? = null
        var latestResult: OrtSession.Result? = null
        val zeros = ArrayList<OnnxTensor>(pastInputNames.size)
        val outIds = ArrayList<Int>(minOf(cap, 64))
        var decNanos = 0L
        var hitEos = false
        var hitRepeat = false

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
                    longArrayOf(1, (tokenizer?.heads ?: 16).toLong(), 0, (tokenizer?.headDim ?: 64).toLong()))
                zeros.add(z)
                past[name] = z
            }

            var cur = intArrayOf(tokenizer?.startId ?: 2)
            var step = 0
            while (step < cap) {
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
                val res = try { decoder.run(feed) } finally { curTensor.close(); useCache.close() }
                decNanos += System.nanoTime() - t0

                val logits = res.get("logits").get() as OnnxTensor
                val next = if (step == 0 && forced != null) forced else argMax(logits.floatBuffer)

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
                if (step == 1 && forced != null) {
                    cur = intArrayOf(next)
                    continue
                }
                if (next == (tokenizer?.eosId ?: 2)) {
                    hitEos = true
                    break
                }
                outIds.add(next)
                // Vòng decode greedy không có ràng buộc lặp: khi logits rơi vào chu trình,
                // nó phát cùng một cụm tới hết trần token. Cắt ngay khi phát hiện chu trình
                // rẻ hơn nhiều so với việc chờ trần và trả về một câu đầy chữ lặp.
                val repeated = loopLength(outIds)
                if (repeated > 0) {
                    repeat(repeated) { outIds.removeAt(outIds.lastIndex) }
                    hitRepeat = true
                    break
                }
                cur = intArrayOf(next)
            }

            val decMs = decNanos / 1_000_000
            return Result(
                text = bpe?.decode(outIds.toIntArray()) ?: tokenizer!!.decode(outIds.toIntArray()),
                srcTokens = ids.size,
                outTokens = outIds.size,
                encMs = encMs,
                decMs = decMs,
                totalMs = encMs + decMs,
                capped = !hitEos && step >= cap,
                repeated = hitRepeat,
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

/**
 * Trần số token đích suy từ số token nguồn.
 *
 * Vì sao không dùng một hằng số: câu nguồn 4 token không cần 128 token đích, còn câu 24 s
 * (~100 token) **vượt** 128 — trần cố định cũ vừa lãng phí thời gian cho câu ngắn, vừa cắt
 * cụt câu dài. Hệ số 3 là biên rộng: OPUS-MT đổi ngôn ngữ thường nở 1,2–1,6 lần, hiếm khi
 * quá 2 lần. Trần trên 320 chặn trường hợp mô hình mất `eos` và chạy tới vô hạn.
 */
internal fun outputCap(srcTokens: Int): Int =
    (srcTokens * OUT_TOKENS_PER_SRC).coerceIn(MIN_NEW_TOKENS, MAX_NEW_TOKENS)

internal const val OUT_TOKENS_PER_SRC = 3
internal const val MIN_NEW_TOKENS = 48
internal const val MAX_NEW_TOKENS = 320

/** Chu trình dài nhất còn nhận ra được; dài hơn thì coi là câu bình thường. */
internal const val MAX_LOOP_PERIOD = 8

/**
 * Độ dài chu trình lặp ở **đuôi** [ids], hoặc `0` nếu đuôi chưa lặp.
 *
 * Vì sao phải đòi nhiều vòng lặp hơn với chu trình ngắn: tiếng Việt và tiếng Anh đều có lặp
 * từ để nhấn mạnh ("rất rất đẹp", "no no no"). Hai bản sao của một token là cách nói bình
 * thường; **ba** bản sao liên tiếp thì gần như luôn là lỗi giải mã. Với chu trình dài từ 3
 * token trở lên, hai vòng đã là dấu hiệu đủ mạnh vì một cụm 3–8 token trùng khít hai lần
 * liên tiếp không phải hiện tượng của ngôn ngữ tự nhiên trong một câu ngắn.
 *
 * Hàm thuần: không phụ thuộc ONNX, test được trên JVM không cần model.
 */
internal fun loopLength(ids: List<Int>): Int {
    val n = ids.size
    for (p in 1..MAX_LOOP_PERIOD) {
        val need = p * if (p <= 2) 3 else 2
        if (n < need) continue
        var same = true
        for (k in 0 until need - p) {
            if (ids[n - 1 - k] != ids[n - 1 - k - p]) {
                same = false
                break
            }
        }
        if (same) return p
    }
    return 0
}