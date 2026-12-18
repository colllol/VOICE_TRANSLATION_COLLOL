package com.livevoice.app.summary

/**
 * Dựng prompt + body JSON cho endpoint `/chat/completions`.
 *
 * Tách khỏi [Summarizer] vì đây là phần duy nhất sai được mà không cần mạng: nếu prompt hỏng
 * hoặc JSON hỏng thì mọi lần gọi đều hỏng như nhau. Nhờ tách ra, unit test trên JVM kiểm được
 * nó mà không cần thiết bị (org.json trong android.jar là stub khi chạy test JVM).
 */
object SummaryPrompt {

    /**
     * Trần ký tự của phần hội thoại đưa vào prompt.
     *
     * Vì sao cắt: hội thoại dài làm prompt vượt context của model nhỏ (:free / 7B) và tốn tiền
     * với model trả phí. 12k ký tự ≈ 3–4k token, vừa đủ vài chục phút nói chuyện.
     */
    const val MAX_TRANSCRIPT_CHARS = 12_000

    /**
     * Prompt hệ thống. Ngôn ngữ của hai cột được nêu theo phiên: bản dịch không phải lúc nào
     * cũng là tiếng Việt (người dùng có thể dịch vi→en), nên câu mô tả phải bám theo cặp thật.
     */
    private fun systemPrompt(srcTag: String, dstTag: String): String = """Bạn là thư ký ghi biên bản cuộc hội thoại được phiên dịch trực tiếp.
Nhiệm vụ: đọc phần hội thoại (cột $srcTag là câu gốc, cột $dstTag là bản dịch) rồi viết bản tóm tắt bằng tiếng Việt.
Quy tắc bắt buộc:
- Chỉ dùng thông tin có trong hội thoại, không suy đoán, không thêm kiến thức bên ngoài.
- Nếu hội thoại không nêu rõ ai làm gì, ghi "không rõ người phụ trách" thay vì tự gán.
- Chỗ nào bản dịch tối nghĩa thì dựa vào câu gốc; vẫn tối nghĩa thì ghi nguyên văn và đánh dấu (?) .
- Không nhận xét về chất lượng bản dịch, không thêm lời chào hỏi hay kết luận thừa.
- Bản tóm tắt luôn viết bằng tiếng Việt, kể cả khi cột $dstTag là tiếng Anh hay ngôn ngữ khác.
Định dạng trả về, đúng bốn mục, tiêu đề giữ nguyên:
## Tóm tắt
(3-6 gạch đầu dòng nội dung chính, theo trình tự thời gian)
## Quyết định
(gạch đầu dòng các điểm đã chốt; nếu không có thì ghi "Không có")
## Việc cần làm
(gạch đầu dòng, mỗi dòng "việc — người phụ trách — thời hạn" nếu hội thoại có nêu; nếu không có thì ghi "Không có")
## Còn bỏ ngỏ
(câu hỏi chưa được trả lời hoặc thông tin còn thiếu; nếu không có thì ghi "Không có")"""

    /**
     * Nhãn ngắn cho một mã ngôn ngữ: "vi-VN" -> "VI", "" -> "?", "auto" -> "AUTO".
     *
     * Vì sao không hard-code EN/VI: chiều dịch do người dùng chọn, nên nhãn phải theo phiên.
     * Dán nhãn ngược (câu tiếng Việt ghi "EN:") làm model hiểu sai ai đang nói gì và viết sai
     * biên bản; lỗi này không lộ ra ở phần dịch mà chỉ ở bản tóm tắt.
     */
    fun langTag(code: String): String {
        val base = code.trim().substringBefore('-').substringBefore('_').lowercase()
        return if (base.isEmpty()) "?" else base.uppercase()
    }

    /**
     * Định dạng một dòng hội thoại: "12. [03:07] EN: ... | VI: ...".
     *
     * Hai tham số ngôn ngữ có mặc định chỉ để giữ tương thích cho lời gọi cũ; luồng thật luôn
     * truyền cặp ngôn ngữ của phiên đang chạy.
     */
    fun formatLine(
        line: TranscriptLine,
        sourceLang: String = "en",
        targetLang: String = "vi",
    ): String {
        val mm = line.atMs / 60_000
        val ss = (line.atMs % 60_000) / 1000
        val stamp = "%02d:%02d".format(mm, ss)
        val src = line.source.ifBlank { "(không nghe rõ)" }
        val dst = line.translated.ifBlank { "(chưa dịch được)" }
        return "${line.seq}. [$stamp] ${langTag(sourceLang)}: $src | ${langTag(targetLang)}: $dst"
    }

    /**
     * Số câu đầu luôn được giữ dù hội thoại dài.
     *
     * Vì sao giữ đầu: phần mở đầu chứa thứ mà phần cuối không còn nhắc lại — chủ đề cuộc nói
     * chuyện, ai tham gia, bối cảnh. Cắt sạch đầu thì bản tóm tắt mất chủ ngữ và model phải
     * suy đoán, đúng thứ prompt này cấm.
     */
    const val HEAD_LINES = 6

    /**
     * Ghép các dòng thành khối hội thoại, giữ đầu + cuối và lược phần giữa khi quá dài.
     *
     * Trần chia hai phần: [HEAD_LINES] câu đầu lấy tối đa 1/5 ngân sách, phần còn lại dành cho
     * các câu cuối — nơi người dùng vừa nghe và thường chứa việc cần làm.
     */
    fun buildTranscriptBlock(
        lines: List<TranscriptLine>,
        sourceLang: String = "en",
        targetLang: String = "vi",
    ): String {
        if (lines.isEmpty()) return ""
        val headBudget = MAX_TRANSCRIPT_CHARS / 5
        val head = ArrayList<String>()
        var headUsed = 0
        for (line in lines.take(HEAD_LINES)) {
            val text = formatLine(line, sourceLang, targetLang)
            if (headUsed + text.length + 1 > headBudget) break
            head += text
            headUsed += text.length + 1
        }
        val tailBudget = MAX_TRANSCRIPT_CHARS - headUsed - 64
        val kept = ArrayDeque<String>()
        var used = 0
        for (line in lines.asReversed()) {
            // Không lặp lại các câu đã nằm trong phần đầu.
            if (lines.size - kept.size <= head.size) break
            val text = formatLine(line, sourceLang, targetLang)
            if (used + text.length + 1 > tailBudget) break
            kept.addFirst(text)
            used += text.length + 1
        }
        val dropped = lines.size - head.size - kept.size
        val gap = if (dropped > 0) "(… đã lược bỏ $dropped câu ở giữa …)" else null
        return (head + listOfNotNull(gap) + kept).joinToString("\n")
    }

    /** Nội dung `user` message. */
    fun buildUserMessage(
        lines: List<TranscriptLine>,
        sourceLang: String = "en",
        targetLang: String = "vi",
    ): String = "Hội thoại cần tóm tắt:\n\n" + buildTranscriptBlock(lines, sourceLang, targetLang)

    /** Escape tối thiểu theo chuẩn JSON cho một chuỗi. */
    fun jsonEscape(s: String): String {
        val sb = StringBuilder(s.length + 16)
        for (ch in s) {
            when (ch) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                else ->
                    // Ký tự điều khiển khác phải ở dạng \uXXXX, còn lại giữ nguyên (UTF-8 thật).
                    if (ch < ' ') sb.append("\\u%04x".format(ch.code)) else sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * Body JSON của request. `temperature` thấp vì đây là biên bản, không phải sáng tác.
     * `stream=false` để đọc một lần cho đơn giản — tóm tắt ngắn, không cần chữ chạy.
     */
    fun buildRequestBody(
        model: String,
        lines: List<TranscriptLine>,
        sourceLang: String = "en",
        targetLang: String = "vi",
    ): String = buildString {
        val srcTag = langTag(sourceLang)
        val dstTag = langTag(targetLang)
        append("{\"model\":\"").append(jsonEscape(model)).append("\",")
        append("\"temperature\":0.2,")
        append("\"stream\":false,")
        append("\"messages\":[")
        append("{\"role\":\"system\",\"content\":\"")
        append(jsonEscape(systemPrompt(srcTag, dstTag))).append("\"},")
        append("{\"role\":\"user\",\"content\":\"")
        append(jsonEscape(buildUserMessage(lines, sourceLang, targetLang))).append("\"}")
        append("]}")
    }
}
