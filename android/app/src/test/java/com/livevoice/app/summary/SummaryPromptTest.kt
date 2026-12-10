package com.livevoice.app.summary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Kiểm phần dựng prompt/JSON — thứ duy nhất trong luồng tóm tắt sai được mà không cần mạng.
 * Chạy trên JVM: `./gradlew :app:testDebugUnitTest --tests '*SummaryPromptTest'`.
 */
class SummaryPromptTest {

    private fun line(seq: Int, atMs: Long, src: String, dst: String) =
        TranscriptLine(seq = seq, atMs = atMs, source = src, translated = dst)

    @Test
    fun `moc thoi gian hien thi dang phut giay`() {
        assertEquals("1. [00:00] EN: hello | VI: xin chào", SummaryPrompt.formatLine(line(1, 0, "hello", "xin chào")))
        assertEquals(
            "7. [03:07] EN: a | VI: b",
            SummaryPrompt.formatLine(line(7, 3 * 60_000L + 7_000L, "a", "b")),
        )
    }

    @Test
    fun `nhan ngon ngu theo chieu cua phien`() {
        val viToEn = line(1, 0, "chào buổi sáng", "good morning")
        assertEquals(
            "1. [00:00] VI: chào buổi sáng | EN: good morning",
            SummaryPrompt.formatLine(viToEn, "vi", "en"),
        )
        assertEquals(
            "1. [00:00] EN: hello | VI: xin chào",
            SummaryPrompt.formatLine(line(1, 0, "hello", "xin chào"), "en", "vi"),
        )
        // Mã vùng/thường không được lọt vào nhãn: engine chuẩn hoá trước khi gửi sang app.
        assertEquals("VI", SummaryPrompt.langTag("vi-VN"))
        assertEquals("EN", SummaryPrompt.langTag("EN_us"))
        assertEquals("?", SummaryPrompt.langTag(""))
    }

    @Test
    fun `body tóm tat dung chieu dich vi sang en`() {
        val body = SummaryPrompt.buildRequestBody(
            "m",
            listOf(line(1, 0, "chào buổi sáng", "good morning")),
            "vi",
            "en",
        )
        assertTrue(body.contains("VI: chào buổi sáng | EN: good morning"))
        assertTrue(body.contains("cột VI là câu gốc"))
        assertTrue(body.contains("cột EN là bản dịch"))
        // Dù dịch sang tiếng Anh, biên bản vẫn bằng tiếng Việt.
        assertTrue(body.contains("Bản tóm tắt luôn viết bằng tiếng Việt"))
    }

    @Test
    fun `cau thieu ban dich duoc danh dau ro`() {
        val text = SummaryPrompt.formatLine(line(1, 0, "hello", ""))
        assertTrue(text.contains("(chưa dịch được)"))
        val noAsr = SummaryPrompt.formatLine(line(2, 0, "", "xin chào"))
        assertTrue(noAsr.contains("(không nghe rõ)"))
    }

    @Test
    fun `hoi thoai qua dai giu ca dau va cuoi`() {
        // Mỗi dòng ~40 ký tự; 400 dòng vượt trần 12.000 ký tự nên phần giữa phải bị lược.
        val lines = (1..400).map { line(it, it * 1000L, "sentence number $it", "câu số $it") }
        val block = SummaryPrompt.buildTranscriptBlock(lines)
        assertTrue("phải có ghi chú lược bỏ", block.contains("đã lược bỏ"))
        assertTrue("câu cuối phải còn", block.contains("câu số 400"))
        // Phần mở đầu chứa chủ đề/người tham gia, không được cắt như bản cũ.
        assertTrue("câu đầu phải còn", block.contains("EN: sentence number 1 |"))
        assertTrue("không được vượt trần", block.length < SummaryPrompt.MAX_TRANSCRIPT_CHARS + 200)
        // Câu ở giữa (sau 6 câu đầu, trước phần đuôi) phải bị lược, không được lặp.
        val occurrences = Regex("(?:sentence number|câu số) 50\\b").findAll(block).count()
        assertEquals(0, occurrences)
    }

    @Test
    fun `hoi thoai rong tra chuoi rong`() {
        assertEquals("", SummaryPrompt.buildTranscriptBlock(emptyList()))
    }

    @Test
    fun `khong cat khi hoi thoai ngan`() {
        val lines = (1..3).map { line(it, 0, "a$it", "b$it") }
        val block = SummaryPrompt.buildTranscriptBlock(lines)
        assertFalse(block.contains("đã lược bỏ"))
        assertEquals(3, block.lines().size)
    }

    @Test
    fun `escape json khong lam hong body`() {
        val raw = "quote\" back\\slash\nnewline\ttab"
        assertEquals("quote\\\" back\\\\slash\\nnewline\\ttab", SummaryPrompt.jsonEscape(raw))
        // Ký tự điều khiển phải thành \uXXXX, nếu không JSON sẽ hỏng khi gửi đi.
        assertEquals("\\u0001", SummaryPrompt.jsonEscape("\u0001"))
    }

    @Test
    fun `body json dung cau truc va chua ca cau goc lan ban dich`() {
        val lines = listOf(line(1, 0, "we ship on friday", "chúng tôi giao hàng thứ Sáu"))
        val body = SummaryPrompt.buildRequestBody("test-model", lines)
        assertTrue(body.startsWith("{\"model\":\"test-model\","))
        assertTrue(body.contains("\"stream\":false"))
        assertTrue(body.contains("\"role\":\"system\""))
        assertTrue(body.contains("\"role\":\"user\""))
        assertTrue(body.contains("we ship on friday"))
        assertTrue(body.contains("chúng tôi giao hàng thứ Sáu"))
        // Ngoặc nhọn cân bằng là dấu hiệu rẻ tiền nhất cho JSON hỏng.
        assertEquals(
            body.count { it == '{' },
            body.count { it == '}' },
        )
        assertEquals(
            body.count { it == '[' },
            body.count { it == ']' },
        )
    }

    @Test
    fun `prompt cam model khong bia thong tin`() {
        val body = SummaryPrompt.buildRequestBody("m", listOf(line(1, 0, "a", "b")))
        assertTrue(body.contains("không suy đoán"))
        assertTrue(body.contains("## Việc cần làm"))
    }
}
