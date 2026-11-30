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

    private const val SYSTEM = """Bạn là thư ký ghi biên bản cuộc hội thoại được phiên dịch trực tiếp.
Nhiệm vụ: đọc phần hội thoại (câu gốc và bản dịch tiếng Việt) rồi viết bản tóm tắt bằng tiếng Việt.
Quy tắc bắt buộc:
- Chỉ dùng thông tin có trong hội thoại, không suy đoán, không thêm kiến thức bên ngoài.
- Nếu hội thoại không nêu rõ ai làm gì, ghi "không rõ người phụ trách" thay vì tự gán.
- Chỗ nào bản dịch tối nghĩa thì dựa vào câu gốc; vẫn tối nghĩa thì ghi nguyên văn và đánh dấu (?) .
- Không nhận xét về chất lượng bản dịch, không thêm lời chào hỏi hay kết luận thừa.
Định dạng trả về, đúng bốn mục, tiêu đề giữ nguyên:
## Tóm tắt
(3-6 gạch đầu dòng nội dung chính, theo trình tự thời gian)
## Quyết định
(gạch đầu dòng các điểm đã chốt; nếu không có thì ghi "Không có")
## Việc cần làm
(gạch đầu dòng, mỗi dòng "việc — người phụ trách — thời hạn" nếu hội thoại có nêu; nếu không có thì ghi "Không có")
## Còn bỏ ngỏ
(câu hỏi chưa được trả lời hoặc thông tin còn thiếu; nếu không có thì ghi "Không có")"""

    /** Định dạng một dòng hội thoại: "12. [03:07] EN: ... | VI: ..." */
    fun formatLine(line: TranscriptLine): String {
        val mm = line.atMs / 60_000
        val ss = (line.atMs % 60_000) / 1000
        val stamp = "%02d:%02d".format(mm, ss)
        val src = line.source.ifBlank { "(không nghe rõ)" }
        val dst = line.translated.ifBlank { "(chưa dịch được)" }
        return "${line.seq}. [$stamp] EN: $src | VI: $dst"
    }

    /**
     * Ghép các dòng thành khối hội thoại, cắt bớt từ đầu nếu quá [MAX_TRANSCRIPT_CHARS].
     *
     * Cắt từ đầu vì phần cuối là phần người dùng vừa nghe và quan tâm nhất.
     */
    fun buildTranscriptBlock(lines: List<TranscriptLine>): String {
        if (lines.isEmpty()) return ""
        val kept = ArrayDeque<String>()
        var used = 0
        for (line in lines.asReversed()) {
            val text = formatLine(line)
            if (used + text.length + 1 > MAX_TRANSCRIPT_CHARS) break
            kept.addFirst(text)
            used += text.length + 1
        }
        val dropped = lines.size - kept.size
        val head = if (dropped > 0) "(đã lược bỏ $dropped câu đầu tiên vì quá dài)\n" else ""
        return head + kept.joinToString("\n")
    }

    /** Nội dung `user` message. */
    fun buildUserMessage(lines: List<TranscriptLine>): String =
        "Hội thoại cần tóm tắt:\n\n" + buildTranscriptBlock(lines)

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
    fun buildRequestBody(model: String, lines: List<TranscriptLine>): String = buildString {
        append("{\"model\":\"").append(jsonEscape(model)).append("\",")
        append("\"temperature\":0.2,")
        append("\"stream\":false,")
        append("\"messages\":[")
        append("{\"role\":\"system\",\"content\":\"").append(jsonEscape(SYSTEM)).append("\"},")
        append("{\"role\":\"user\",\"content\":\"").append(jsonEscape(buildUserMessage(lines))).append("\"}")
        append("]}")
    }
}
