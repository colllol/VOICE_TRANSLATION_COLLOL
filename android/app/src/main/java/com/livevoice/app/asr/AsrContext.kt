package com.livevoice.app.asr

/**
 * Ngữ cảnh cuộn cho `initial_prompt` của whisper.
 *
 * Vì sao: mỗi câu được decode trong một lần `whisper_full` riêng, nên model **mù hoàn toàn**
 * với câu trước — nó nghe tên riêng, thuật ngữ, viết tắt thành từ phổ thông gần âm, và không
 * có cách nào tự sửa vì với nó câu đó đúng chính tả. Đưa 1–2 câu trước + danh sách từ vào
 * prompt là cách rẻ nhất để model biết "người này đang nói về cái gì".
 *
 * Ngân sách phải nhỏ: prompt bị decode như tiền tố của audio, dài quá thì mỗi câu chậm thêm
 * và tăng nguy cơ model nhại lại chính prompt. Trần [maxChars] giữ chi phí cố định.
 *
 * Không thread-safe — chỉ gọi từ luồng ASR duy nhất.
 */
class AsrContext(
    private val maxChars: Int = 240,
    private val maxTerms: Int = 24,
    private val maxLines: Int = 6,
) {

    /** Các mảnh đã nhận diện, cũ nhất ở đầu. */
    private val recent = ArrayDeque<String>()

    /**
     * Chuỗi đưa vào `initial_prompt`. Rỗng nghĩa là chạy không ngữ cảnh.
     *
     * Thứ tự: thuật ngữ trước, câu gần nhất sau cùng — prompt nằm ngay trước audio nên phần
     * cuối là phần model "nhớ" rõ nhất.
     */
    fun prompt(glossaryTerms: List<String> = emptyList()): String {
        val terms = glossaryTerms.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(maxTerms)
            .toList()

        val sb = StringBuilder()
        if (terms.isNotEmpty()) sb.append(terms.joinToString(", ")).append(". ")
        sb.append(recent.joinToString(" "))
        return trimHead(sb.toString().trim(), maxChars)
    }

    /** Ghi nhận một mảnh đã nhận diện để dùng làm ngữ cảnh cho các câu sau. */
    fun observe(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        recent.addLast(clean)
        while (recent.size > maxLines) recent.removeFirst()
        // Cắt từ đầu cho tới khi vừa ngân sách; giữ lại ít nhất câu gần nhất.
        while (recent.size > 1 && joinedLength() > maxChars) recent.removeFirst()
    }

    fun reset() = recent.clear()

    /** Độ dài phần câu (không tính thuật ngữ) — dùng cho vòng cắt ở [observe]. */
    private fun joinedLength(): Int = recent.sumOf { it.length + 1 }

    /**
     * Cắt bớt phần đầu cho vừa [limit], cắt ở ranh giới từ để không đưa vào prompt một
     * mảnh từ cụt (model dễ nhại lại đúng mảnh cụt đó).
     */
    private fun trimHead(text: String, limit: Int): String {
        if (text.length <= limit) return text
        val start = text.length - limit
        val space = text.indexOf(' ', start)
        return if (space in start until text.length) text.substring(space + 1) else text.substring(start)
    }
}
