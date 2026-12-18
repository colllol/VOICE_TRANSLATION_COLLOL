package com.livevoice.mt

import java.io.File

/**
 * Unigram tokenizer (SentencePiece) viết lại cho Android — không cần thư viện Rust.
 *
 * Vì sao phải tự viết: model OPUS-MT đã convert có embedding 53.739 mảnh, trong khi
 * `source.spm`/`target.spm` đi kèm chỉ có 32.000 mảnh và cho ra câu rác. Nguồn chân lý là
 * `tokenizer.json` (Unigram, 53.739) — đã kiểm chứng trên desktop ở `4fc5042`.
 *
 * Thuật toán đúng bằng Unigram: tách theo khoảng trắng, thay ' ' bằng '▁', thêm tiền tố
 * '▁', rồi Viterbi trên điểm log-xác suất của từng mảnh. Ký tự không có trong vocab nhận
 * một mảnh `unk` dài 1 codepoint với điểm `min(score) - 10`.
 */
class UnigramTokenizer private constructor(private val f: TokenizerFile) {

    val startId: Int get() = f.startId
    val eosId: Int get() = f.eosId
    val unkId: Int get() = f.unkId
    val padId: Int get() = f.padId
    val heads: Int get() = f.heads
    val headDim: Int get() = f.headDim
    val layers: Int get() = f.layers
    val vocabSize: Int get() = f.pieces.size

    private val maxPieceChars: Int = f.pieces.maxOf { it.codePointCount(0, it.length) }

    fun encode(text: String, addEos: Boolean = true): IntArray {
        val normalized = normalize(text)
        val ids = if (normalized.isEmpty()) IntArray(0) else viterbi(normalized)
        return if (addEos) ids + eosId else ids
    }

    /** Chuẩn hoá: gộp khoảng trắng, cắt hai đầu, ' ' → '▁', thêm tiền tố '▁'. */
    private fun normalize(text: String): String {
        val sb = StringBuilder(text.length + 2)
        var pendingSpace = false
        var started = false
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                if (started) pendingSpace = true
                continue
            }
            if (pendingSpace) {
                sb.append('\u2581')
                pendingSpace = false
            }
            if (!started) {
                sb.append('\u2581')
                started = true
            }
            sb.appendCodePoint(cp)
        }
        return sb.toString()
    }

    private fun viterbi(s: String): IntArray {
        val cps = IntArray(s.codePointCount(0, s.length))
        var k = 0
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            cps[k++] = cp
            i += Character.charCount(cp)
        }

        val n = cps.size
        val best = FloatArray(n + 1) { Float.NEGATIVE_INFINITY }
        val backLen = IntArray(n + 1)
        val backId = IntArray(n + 1) { -1 }
        best[0] = 0f

        val key = StringBuilder(maxPieceChars * 2)
        val idx = f.index
        val scores = f.scores
        for (pos in 0 until n) {
            val base = best[pos]
            if (base == Float.NEGATIVE_INFINITY) continue
            key.setLength(0)
            val limit = minOf(maxPieceChars, n - pos)
            for (len in 1..limit) {
                key.appendCodePoint(cps[pos + len - 1])
                val id = idx[key.toString()] ?: continue
                val cand = base + scores[id]
                if (cand > best[pos + len]) {
                    best[pos + len] = cand
                    backLen[pos + len] = len
                    backId[pos + len] = id
                }
            }
            // Ký tự lạ: chỉ khi bước này chưa có mảnh nào phủ được codepoint hiện tại.
            if (backId[pos + 1] < 0) {
                val cand = base + f.unkScore
                if (cand > best[pos + 1]) {
                    best[pos + 1] = cand
                    backLen[pos + 1] = 1
                    backId[pos + 1] = f.unkId
                }
            }
        }

        require(backId[n] >= 0) { "Không tách được chuỗi thành mảnh vocab" }
        val out = ArrayList<Int>(n)
        var p = n
        while (p > 0) {
            out.add(backId[p])
            p -= backLen[p]
        }
        out.reverse()
        return out.toIntArray()
    }

    fun decode(ids: IntArray): String {
        val sb = StringBuilder(ids.size * 4)
        for (id in ids) {
            if (id == eosId || id == padId || id < 0 || id >= f.pieces.size) continue
            sb.append(f.pieces[id])
        }
        var text = sb.toString().replace('\u2581', ' ')
        // Metaspace decoder bỏ dấu cách do tiền tố '▁' sinh ra ở đầu câu.
        if (text.startsWith(' ')) text = text.substring(1)
        return text
    }

    fun piece(id: Int): String = if (id in f.pieces.indices) f.pieces[id] else ""

    companion object {
        fun load(file: File): UnigramTokenizer = UnigramTokenizer(TokenizerFile.load(file))
    }
}