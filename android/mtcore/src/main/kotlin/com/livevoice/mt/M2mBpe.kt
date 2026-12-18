package com.livevoice.mt

import java.io.File
import java.text.Normalizer

/** M2M100 uses a SentencePiece BPE vocabulary, not OPUS Unigram. */
internal class M2mBpe(file: File) {
    private val pieces = ArrayList<String>(128112)
    private val ids = HashMap<String, Int>(175000)
    private val ranks = HashMap<String, Int>(320000)

    init {
        file.forEachLine { line ->
            val split = line.indexOf('\t')
            if (split < 0) ranks[line] = ranks.size else {
                require(line.substring(0, split).toInt() == pieces.size)
                val piece = line.substring(split + 1)
                ids[piece] = pieces.size
                pieces.add(piece)
            }
        }
        require(pieces.size == 128112 && ranks.isNotEmpty())
    }

    fun language(code: String) = ids.getValue("__${code}__")

    fun encode(text: String, source: String): IntArray {
        val result = arrayListOf(language(source))
        val words = Normalizer.normalize(text, Normalizer.Form.NFKC).trim().split(Regex("\\s+"))
        for (word in words) {
            val parts = arrayListOf("▁")
            word.codePoints().forEach { parts.add(String(Character.toChars(it))) }
            while (parts.size > 1) {
                var best = Int.MAX_VALUE
                var at = -1
                for (i in 0 until parts.lastIndex) {
                    val rank = ranks[parts[i] + " " + parts[i + 1]] ?: continue
                    if (rank < best) { best = rank; at = i }
                }
                if (at < 0) break
                parts[at] = parts[at] + parts.removeAt(at + 1)
            }
            for (part in parts) result.add(ids[part] ?: 3)
        }
        result.add(2)
        return result.toIntArray()
    }

    fun decode(tokens: IntArray) = tokens.filter { it in 4 until 128004 }
        .joinToString("") { pieces[it] }.replace('▁', ' ').trim()
}
