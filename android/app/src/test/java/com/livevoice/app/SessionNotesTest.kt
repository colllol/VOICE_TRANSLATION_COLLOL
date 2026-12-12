package com.livevoice.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Ghi chú trạng thái là thứ người dùng đọc trên panel nổi; sai ở đây là sai thông tin
 * "app có đang lỗi hay không", nên phải khoá hành vi bằng test.
 */
class SessionNotesTest {

    private val ttsNote = "Chưa đọc thành tiếng được: máy chưa có gói ngôn ngữ 'vi-VN' cho TTS."
    private val noAudioNote =
        "Chưa nghe thấy âm thanh từ cuộc gọi. Android chỉ chia sẻ tiếng của ứng dụng phát " +
            "theo dạng media/game; tiếng cuộc gọi (Telegram, Zalo, Messenger…) bị chặn nên " +
            "app không bao giờ nhận được. Hãy bật loa ngoài rồi chuyển nguồn sang " +
            "“Micro của máy”."

    @Test
    fun `ghi chu dau tien khong co xuong dong thua`() {
        assertEquals(ttsNote, SessionNotes.append(null, ttsNote))
        assertEquals(ttsNote, SessionNotes.append("   ", ttsNote))
    }

    @Test
    fun `moi ghi chu mot dong`() {
        assertEquals("$ttsNote\n$noAudioNote", SessionNotes.append(ttsNote, noAudioNote))
    }

    @Test
    fun `go dung canh bao trong khi giu canh bao khac`() {
        val all = SessionNotes.append(ttsNote, noAudioNote)

        // Đây là ca thật trên máy: tiếng cuộc gọi đã tới, cảnh báo "chưa nghe thấy" phải biến mất
        // nhưng thiếu gói vi-VN thì vẫn còn đúng nên phải giữ nguyên.
        assertEquals(ttsNote, SessionNotes.remove(all, noAudioNote))
    }

    @Test
    fun `go ghi chu duy nhat tra ve null`() {
        assertNull(SessionNotes.remove(noAudioNote, noAudioNote))
    }

    @Test
    fun `go ghi chu khong ton tai thi giu nguyen chuoi`() {
        val all = SessionNotes.append(ttsNote, noAudioNote)
        assertEquals(all, SessionNotes.remove(all, "cảnh báo không có trong danh sách"))
    }

    @Test
    fun `khoang trang thua van so khop`() {
        assertEquals(ttsNote, SessionNotes.remove("$ttsNote\n  $noAudioNote  ", noAudioNote))
    }
}