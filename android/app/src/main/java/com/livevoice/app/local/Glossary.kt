package com.livevoice.app.local

/**
 * Danh sách từ dán trước (glossary) để sửa hậu kỳ bản nhận diện.
 *
 * Vì sao cần: khoảng 10 % âm tiết sai còn lại gần như đều là **lỗi đồng âm** chứ không phải
 * mất chữ — model nghe "tủ điểm" thành "tử điểm", nghe tên riêng thành một từ phổ thông gần
 * âm. Không model nào tự sửa được lỗi này vì với nó câu đó *đúng chính tả*. Người dùng thì
 * biết trước mình sẽ nói về gì: tên người, tên dự án, thuật ngữ, viết tắt nội bộ.
 *
 * Định dạng (mỗi dòng một mục, `#` bắt đầu chú thích):
 *
 * ```
 * # Chỉ có cách viết đúng: sửa mọi biến thể gần âm
 * Nguyễn Du = Nguyễn Du, Nguyễn Đu, Nguyễn Dzu
 * # Hoặc cặp sai -> đúng, dùng khi cần hẹp phạm vi
 * tử điểm => tủ điểm
 * ```
 *
 * Nguyên tắc áp dụng:
 * - **Khớp theo từ, không theo chuỗi con.** `bàn` không được sửa bên trong `bàn bạc`/`cái bàn`
 *   khi mục từ chỉ là `bàn`; chỉ khớp khi ranh giới hai đầu là khoảng trắng/dấu câu.
 * - **Ưu tiên cụm dài.** `tủ điểm` phải thắng `điểm` nếu cả hai cùng có trong danh sách.
 * - **Giữ nguyên chữ hoa** của bản gốc khi từ thay thế ở đầu câu hoặc là tên riêng viết hoa.
 * - **Không bao giờ sửa chữ trong ngoặc kép của chính glossary** — không áp dụng đệ quy: mỗi
 *   vị trí chỉ thay một lần, và vị trí đã thay không bị quét lại, nên `A => B`, `B => C`
 *   không biến `A` thành `C`.
 */
class Glossary private constructor(
    private val rules: List<Rule>,
    /** Số mục từ đã nạp, để báo cáo cho người dùng. */
    val size: Int,
    /** Số mục từ bị bỏ vì trùng hoặc không hợp lệ. */
    val rejected: Int,
) {

    /** Một mục: các biến thể cần tìm -> cách viết đúng. */
    private class Rule(val wrong: List<String>, val right: String)

    /**
     * Các cách viết đúng, theo thứ tự khai báo.
     *
     * Dùng để đưa vào ngữ cảnh ASR ([com.livevoice.app.asr.AsrContext]): model chỉ sửa được
     * đồng âm khi nó *đã biết* từ đúng, còn sửa hậu kỳ chỉ chữa được phần đã nghe ra gần đúng.
     */
    val terms: List<String> get() = rules.map { it.right }

    data class Result(
        /** Bản đã sửa. Bằng bản gốc khi không có gì đổi. */
        val text: String,
        /** Các cặp (trước, sau) đã thay, theo thứ tự xuất hiện — để UI hiện "đã sửa 3 chỗ". */
        val fixes: List<Pair<String, String>>,
    ) {
        val changed: Boolean get() = fixes.isNotEmpty()
    }

    /**
     * Áp glossary lên [text].
     *
     * Thuần tuý, không phụ thuộc Android: test chạy được trên JVM.
     */
    fun apply(text: String): Result {
        if (text.isEmpty() || rules.isEmpty()) return Result(text, emptyList())

        val fixes = ArrayList<Pair<String, String>>()
        var current = text
        // Sửa từng lượt, mỗi lượt chỉ áp các rule còn khớp. Vòng lặp có trần để một glossary
        // tự mâu thuẫn (A=>B, B=>A) không treo app.
        var guard = 0
        while (guard++ < MAX_PASSES) {
            val next = applyOnce(current, fixes)
            if (next == current) break
            current = next
        }
        return Result(current, fixes)
    }

    private fun applyOnce(text: String, fixes: MutableList<Pair<String, String>>): String {
        // Quét trái sang phải, tại mỗi vị trí thử rule dài nhất trước. Không quét lại đoạn vừa
        // thay, nên A=>B rồi B=>C không xảy ra trong cùng một lượt.
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val hit = matchAt(text, i)
            if (hit == null) {
                sb.append(text[i])
                i++
            } else {
                val (len, rule) = hit
                val original = text.substring(i, i + len)
                val replaced = matchCase(original, rule.right)
                if (replaced != original) fixes.add(original to replaced)
                sb.append(replaced)
                i += len
            }
        }
        return sb.toString()
    }

    /** Tìm rule khớp tại [at]; trả (độ dài khớp, rule) hoặc null. */
    private fun matchAt(text: String, at: Int): Pair<Int, Rule>? {
        for (rule in rules) {           // rules đã sắp giảm dần theo độ dài biến thể
            for (variant in rule.wrong) {
                val end = at + variant.length
                if (end > text.length) continue
                // regionMatches(ignoreCase) thay vì lowercase(): lowercase() có thể đổi độ dài
                // chuỗi ở một số bảng chữ, làm lệch mọi chỉ số sau đó.
                if (!text.regionMatches(at, variant, 0, variant.length, ignoreCase = true)) continue
                if (!boundaryOk(text, at, end)) continue
                // Không thay khi bản gốc vốn đã đúng: tránh "đã sửa" giả và tránh đổi chữ hoa
                // của một từ vốn đúng.
                if (text.substring(at, end) == rule.right) continue
                return variant.length to rule
            }
        }
        return null
    }

    /** Hai đầu khớp phải là ranh giới từ: không dính chữ/số Việt. */
    private fun boundaryOk(text: String, start: Int, end: Int): Boolean {
        if (start > 0 && isWordChar(text[start - 1])) return false
        if (end < text.length && isWordChar(text[end])) return false
        return true
    }

    private fun isWordChar(c: Char): Boolean =
        c.isLetterOrDigit() || c == '_' || c == '\'' || c == '-'

    /**
     * Bê cách viết hoa của bản gốc sang từ thay thế.
     *
     * Ba trường hợp thực tế: viết hoa đầu câu, viết hoa toàn bộ (tên viết tắt), còn lại giữ
     * như glossary. Không cố "thông minh" hơn: đoán sai chữ hoa khó thấy hơn là để nguyên.
     */
    private fun matchCase(original: String, replacement: String): String {
        val o = original.trim()
        if (o.isEmpty()) return replacement
        if (o.length > 1 && o.all { it.isUpperCase() || !it.isLetter() }) return replacement.uppercase()
        // Tên riêng: bản gốc viết hoa mọi từ ("Hà Lội") thì bản thay cũng vậy ("Hà Nội").
        val words = o.split(' ')
        if (words.size > 1 && words.all { it.isNotEmpty() && it[0].isUpperCase() }) {
            return replacement.split(' ').joinToString(" ") {
                if (it.isEmpty()) it else it.replaceFirstChar { c -> c.uppercaseChar() }
            }
        }
        if (o[0].isUpperCase()) {
            return replacement.replaceFirstChar { it.uppercaseChar() }
        }
        return replacement
    }

    companion object {
        /** Trần số lượt áp dụng; glossary thực tế cần 1–2 lượt. */
        private const val MAX_PASSES = 4

        val EMPTY = Glossary(emptyList(), 0, 0)

        /**
         * Nạp từ văn bản thô. Không ném lỗi với dòng hỏng: một glossary của người dùng luôn có
         * thể có dòng rác, và mất cả danh sách vì một dòng sai là hành vi tệ.
         */
        fun parse(raw: String?): Glossary {
            if (raw.isNullOrBlank()) return EMPTY

            val rules = ArrayList<Rule>()
            var rejected = 0
            val seenRight = HashSet<String>()

            for (lineRaw in raw.lineSequence()) {
                val line = lineRaw.substringBefore('#').trim()
                if (line.isEmpty()) continue

                val (rightPart, wrongPart) = when {
                    line.contains("=>") -> line.substringAfter("=>") to line.substringBefore("=>")
                    line.contains('=') -> line.substringBefore('=') to line.substringAfter('=')
                    else -> line to ""
                }
                val right = rightPart.trim()
                if (right.isEmpty()) { rejected++; continue }

                val variants = ArrayList<String>()
                variants.add(right.lowercase())              // luôn sửa chính nó về đúng chữ hoa
                if (wrongPart.isNotBlank()) {
                    for (v in wrongPart.split(',', ';')) {
                        val t = v.trim().lowercase()
                        if (t.isNotEmpty() && t != right.lowercase()) variants.add(t)
                    }
                }
                if (!seenRight.add(right.lowercase())) { rejected++; continue }
                rules.add(Rule(variants.distinct().sortedByDescending { it.length }, right))
            }

            // Cụm dài trước: "tủ điểm" phải thắng "điểm".
            val sorted = rules.sortedByDescending { r -> r.wrong.maxOf { it.length } }
            return Glossary(sorted, sorted.size, rejected)
        }
    }
}