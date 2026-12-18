package com.livevoice.app.local

/**
 * Gom các mảnh ASR liền nhau thành **một câu** trước khi đưa vào MT.
 *
 * Vì sao cần: [com.livevoice.app.asr.UtteranceSegmenter] chốt câu theo khoảng lặng 700 ms, nên
 * khi người nói liên tục nó trả về nhiều mảnh của **cùng một câu** — "hôm qua thì...", "cái đó
 * ở...", "Hà Nội". Marian dịch từng mảnh như vậy sẽ ra rác vì mảnh không đủ chủ ngữ/vị ngữ, và
 * cái rác đó lại được đọc lên bằng TTS: người dùng nghe thấy "dịch sai" dù ASR đúng. Gom lại
 * vừa tăng chất lượng dịch vừa **giảm** số lần chạy MT (một câu dài rẻ hơn ba câu ngắn).
 *
 * Vì sao vẫn phải có trần: nếu không, một người nói liên tục mà ASR không chèn dấu câu sẽ dồn
 * thành một khối, bản dịch hiện ra quá muộn để còn dùng được.
 *
 * Hàm thuần, không đọc đồng hồ và không phụ thuộc Android: **thời gian chờ do tầng gọi quyết
 * định** (xem `TranslationService` hẹn giờ flush khi người nói ngừng), nhờ vậy test chạy trên
 * JVM mà không cần sleep.
 *
 * Không thread-safe — chỉ dùng từ luồng xử lý của pipeline.
 */
class SentenceBuffer(
    /** Trần ký tự của một câu gom; chạm trần thì nhả ra dịch ngay. */
    private val maxChars: Int = 200,
    /** Trần số mảnh gom; chạm trần thì nhả ra dịch ngay dù chưa có dấu kết câu. */
    private val maxFragments: Int = 3,
) {
    /**
     * Một câu đã sẵn sàng dịch.
     *
     * Giữ cả [raw] vì glossary sửa ở mức từng mảnh: khi cần đối chiếu "model nghe gì" với "đã
     * sửa gì" thì bản thô của cả nhóm phải còn, không chỉ bản đã sửa.
     */
    data class Group(
        val text: String,
        val raw: String,
        val fragments: Int,
        val glossaryFixes: Int,
        val asrMs: Long = 0,
    )

    private val parts = ArrayList<String>(maxFragments)
    private val raws = ArrayList<String>(maxFragments)
    private var chars = 0
    private var fixes = 0
    private var recognitionMs = 0L

    /** Văn bản đang chờ dịch — dùng để hiện chữ đang nghe được lên HUD. */
    val pending: String get() = join(parts)

    val isEmpty: Boolean get() = parts.isEmpty()

    /**
     * Thêm một mảnh ASR đã qua glossary.
     *
     * Trả về nhóm cần dịch, hoặc `null` nghĩa là **phải chờ** mảnh tiếp theo. Mảnh rỗng bị bỏ
     * qua và trả `null` — không tạo nhóm rỗng để MT phải xử lý.
     */
    fun add(text: String, raw: String, glossaryFixes: Int, asrMs: Long = 0): Group? {
        val clean = text.trim().replace(WHITESPACE, " ")
        if (clean.isEmpty()) return null

        parts.add(clean)
        raws.add(raw.trim().replace(WHITESPACE, " "))
        chars += clean.length
        fixes += glossaryFixes
        recognitionMs += asrMs

        val complete = endsSentence(clean) || chars >= maxChars || parts.size >= maxFragments
        return if (complete) drain() else null
    }

    /**
     * Lấy nhóm đang chờ để dịch **bây giờ**, dù chưa chạm trần.
     *
     * Dùng khi người nói đã ngừng quá lâu: nếu không lấy ra, một câu ngắn mà ASR không chèn dấu
     * câu sẽ nằm chờ mãi và người dùng không bao giờ thấy bản dịch.
     */
    fun flush(): Group? = if (parts.isEmpty()) null else drain()

    fun reset() {
        parts.clear()
        raws.clear()
        chars = 0
        fixes = 0
        recognitionMs = 0
    }

    private fun drain(): Group {
        val group = Group(
            text = join(parts),
            raw = join(raws),
            fragments = parts.size,
            glossaryFixes = fixes,
            asrMs = recognitionMs,
        )
        reset()
        return group
    }

    private fun endsSentence(fragment: String): Boolean =
        fragment.lastOrNull()?.let { it in TERMINALS } == true

    /**
     * Nối các mảnh thành một câu.
     *
     * Không dùng `joinToString(" ")` được: tiếng Trung/Nhật **không** ngăn cách từ bằng dấu
     * cách, nên "昨天我" + "去了河内。" mà chèn dấu cách sẽ thành đầu vào lạ với Marian và bản
     * dịch ra chữ Hán lẫn khoảng trắng. Giữa hai chữ Hán/Kana thì nối liền; mọi ranh giới khác
     * (Việt, Anh, Hàn — tiếng Hàn có dấu cách giữa từ) vẫn chèn đúng một dấu cách.
     */
    private fun join(items: List<String>): String {
        if (items.isEmpty()) return ""
        val sb = StringBuilder(items[0])
        for (i in 1 until items.size) {
            val prev = items[i - 1].lastOrNull()
            val next = items[i].firstOrNull()
            if (prev != null && next != null && isCjk(prev) && isCjk(next)) {
                sb.append(items[i])
            } else {
                sb.append(' ').append(items[i])
            }
        }
        return sb.toString()
    }

    /** Chữ Hán, Hiragana, Katakana và dấu câu CJK — nhóm không dùng dấu cách giữa từ. */
    private fun isCjk(ch: Char): Boolean = when (ch.code) {
        in 0x3040..0x30FF -> true // Hiragana + Katakana
        in 0x3400..0x4DBF -> true // CJK Ext A
        in 0x4E00..0x9FFF -> true // CJK Unified
        in 0xF900..0xFAFF -> true // CJK Compatibility
        in 0x3000..0x303F -> true // dấu câu CJK (。、…)
        in 0xFF00..0xFFEF -> true // dạng fullwidth
        else -> false
    }

    companion object {
        /**
         * Dấu kết câu của cả 6 ngôn ngữ trong sản phẩm: La-tinh, Trung (。！？), Nhật/Hàn dùng
         * chung dấu CJK. Dấu phẩy và chấm phẩy **không** tính — chúng chỉ ngăn mệnh đề, cắt ở đó
         * lại đúng kiểu mảnh vụn mà lớp này sinh ra để tránh.
         */
        private const val TERMINALS = ".!?…。！？"

        private val WHITESPACE = Regex("\\s+")
    }
}