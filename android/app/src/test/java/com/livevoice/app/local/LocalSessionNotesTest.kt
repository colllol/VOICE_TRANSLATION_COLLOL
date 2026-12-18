package com.livevoice.app.local

import org.junit.Assert.*
import org.junit.Test

class LocalSessionNotesTest {
    @Test fun `MT warning không che ASR fallback hoặc TTS`() {
        val note = LocalSessionNotes.build("vi", "en", false, listOf("encoder"), true, "whisper-base-q5_1", "TTS chưa sẵn sàng")!!
        assertEquals(3, note.lines().size)
        assertTrue(note.contains("Thiếu model dịch vi-en"))
        assertTrue(note.contains("whisper-base-q5_1"))
        assertTrue(note.contains("TTS chưa sẵn sàng"))
    }

    @Test fun `không cảnh báo khi model ưu tiên và MT sẵn sàng`() {
        assertNull(LocalSessionNotes.build("vi", "en", true, emptyList(), false, "phowhisper-base-q5_1"))
    }

    @Test fun `MT sẵn sàng vẫn hiển thị fallback`() {
        val note = LocalSessionNotes.build("vi", "en", true, emptyList(), true, "whisper-base-q5_1")!!
        assertEquals(1, note.lines().size)
        assertTrue(note.contains("Không có model ưu tiên"))
    }
}
