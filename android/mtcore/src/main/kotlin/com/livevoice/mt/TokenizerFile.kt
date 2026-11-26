package com.livevoice.mt

import java.io.File

/**
 * Tài nguyên tokenizer phẳng do `scripts/export_mt_assets.py` sinh ra.
 *
 * Dòng đầu là header `MT1 pair=... start=... eos=... unk=... pad=... heads=... headdim=...
 * layers=... vocab=... maxlen=...`; các dòng sau là `<mảnh>\t<điểm>`, id = số thứ tự.
 *
 * Không đọc JSON lúc chạy: `tokenizer.json` nặng 1,9 MB, có trường `normalizer` rỗng và
 * cần thư viện Rust. Dạng phẳng chỉ cần đọc dòng và dựng bảng tra.
 */
class TokenizerFile private constructor(
    val startId: Int,
    val eosId: Int,
    val unkId: Int,
    val padId: Int,
    val heads: Int,
    val headDim: Int,
    val layers: Int,
    val pieces: Array<String>,
    val scores: FloatArray,
    val index: HashMap<String, Int>,
    val unkScore: Float,
) {
    companion object {
        fun load(file: File): TokenizerFile {
            require(file.isFile) { "Thiếu file tokenizer: ${file.absolutePath}" }
            var meta: Map<String, String> = emptyMap()
            val pieces = ArrayList<String>(56_000)
            val scores = ArrayList<Float>(56_000)
            val index = HashMap<String, Int>(96_000)

            file.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEachIndexed { n, raw ->
                    val line = raw.removeSuffix("\r")
                    if (n == 0) {
                        require(line.startsWith("MT1 ")) { "Header tokenizer không hợp lệ: $line" }
                        meta = line.removePrefix("MT1 ").trim().split(' ')
                            .mapNotNull { kv ->
                                val i = kv.indexOf('=')
                                if (i <= 0) null else kv.substring(0, i) to kv.substring(i + 1)
                            }.toMap()
                        return@forEachIndexed
                    }
                    if (line.isEmpty()) return@forEachIndexed
                    val tab = line.indexOf('\t')
                    require(tab > 0) { "Dòng ${n + 1} thiếu dấu tab" }
                    val piece = line.substring(0, tab)
                    val id = pieces.size
                    pieces.add(piece)
                    scores.add(line.substring(tab + 1).toFloat())
                    index[piece] = id
                }
            }

            fun m(key: String): Int =
                meta[key]?.toIntOrNull() ?: error("Header thiếu `$key`: $meta")

            val vocab = m("vocab")
            require(vocab == pieces.size) { "Header ghi vocab=$vocab nhưng đọc được ${pieces.size}" }

            return TokenizerFile(
                startId = m("start"),
                eosId = m("eos"),
                unkId = m("unk"),
                padId = m("pad"),
                heads = m("heads"),
                headDim = m("headdim"),
                layers = m("layers"),
                pieces = pieces.toTypedArray(),
                scores = scores.toFloatArray(),
                index = index,
                // SentencePiece/Rust tokenizers dùng min(score) - 10 cho ký tự lạ.
                unkScore = (scores.minOrNull() ?: 0f) - 10f,
            )
        }
    }
}