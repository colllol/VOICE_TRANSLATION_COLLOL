package com.livevoice.app.local

internal object SpokenTime {
    private val en = "one two three four five six seven eight nine ten eleven twelve".split(' ')
    private val vi = "một|hai|ba|bốn|năm|sáu|bảy|tám|chín|mười|mười một|mười hai".split('|')
    private const val NUMBER = "[1-9]|1[0-2]"
    private val clock = Regex("""\bo['’]?clock\b""", RegexOption.IGNORE_CASE)
    // JDK 21 dùng biên từ ASCII theo mặc định, không coi “ờ” là ký tự từ như Android.
    private val hour = Regex("""(?<![\p{L}\p{N}])giờ(?![\p{L}\p{N}])""", RegexOption.IGNORE_CASE)
    private val digits = Regex("""\d+""")
    // Không nhặt riêng “ba giờ” từ “hai mươi ba giờ” hoặc “mười ba giờ”.
    private val compoundPrefix = Regex("""(?<!\p{L})(?:mười|mươi|trăm|linh|lẻ)\s*$""", RegexOption.IGNORE_CASE)
    private val ambiguous = Regex("""\b(half|quarter|past|minutes?|today|yesterday|tonight|noon|midnight)\b""", RegexOption.IGNORE_CASE)
    private val dated = Regex("""(?<!\p{L})(hôm|nay|mai|qua|kia|ngày|thứ|tuần|tháng|chủ nhật)(?!\p{L})""", RegexOption.IGNORE_CASE)
    private val input = Regex(
        """\b($NUMBER|${en.joinToString("|")})\s+o['’]?clock\s+to[-‐‑]?morrow\s+(morning|afternoon|evening)[.!?]*\s*$""",
        RegexOption.IGNORE_CASE,
    )
    private val output = Regex(
        """(?<![\p{L}\p{M}\p{N}])(($NUMBER|${vi.joinToString("|")})\s+giờ)(?:\s+(?:sáng|trưa|chiều|tối|đêm))?([.!?]*\s*)$""",
        RegexOption.IGNORE_CASE,
    )

    // Chỉ bù ngày và buổi cho một giờ tròn duy nhất, không đoán hoặc đổi số giờ.
    fun restore(source: String, out: String, src: String, tgt: String): String {
        if (src != "en" || tgt != "vi") return out
        val a = input.find(source) ?: return out
        val b = output.find(out) ?: return out
        if (clock.findAll(source).count() != 1 || hour.findAll(out).count() != 1) return out
        val before = source.take(a.range.first)
        val prefix = out.take(b.range.first)
        if (ambiguous.containsMatchIn(before) || dated.containsMatchIn(prefix) ||
            digits.containsMatchIn(before) || digits.containsMatchIn(prefix) ||
            compoundPrefix.containsMatchIn(prefix)) return out
        fun value(s: String, words: List<String>) = s.toIntOrNull() ?: (words.indexOf(s.lowercase()) + 1)
        if (value(a.groupValues[1], en) != value(b.groupValues[2], vi)) return out
        val period = when (a.groupValues[2].lowercase()) {
            "morning" -> "sáng"
            "afternoon" -> "chiều"
            "evening" -> "tối"
            else -> return out
        }
        return "$prefix${b.groupValues[1]} $period mai${b.groupValues[3]}"
    }
}
