package com.livevoice.app.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test cho [PlaybackReadGuard] — chốt hành vi "không chết im lặng" của nguồn Âm ứng dụng.
 */
class PlaybackReadGuardTest {

    @Test
    fun `loi doc lap lien tiep bao stream chet dung mot lan`() {
        val guard = PlaybackReadGuard(errorLimit = 3)
        assertFalse(guard.onReadError())
        assertFalse(guard.onReadError())
        assertTrue("lần lỗi thứ 3 phải báo", guard.onReadError())
        assertFalse("không được spam cảnh báo lần sau", guard.onReadError())
        assertTrue(guard.signalledStreamDeath)
    }

    @Test
    fun `doc thanh cong reset chuoi loi`() {
        val guard = PlaybackReadGuard(errorLimit = 3)
        guard.onReadError()
        guard.onReadError()
        guard.onReadOk()
        assertEquals(0, guard.consecutiveErrors)
        assertFalse(guard.onReadError())
        assertFalse(guard.onReadError())
        assertTrue(guard.onReadError())
    }

    @Test
    fun `da nghe duoc tieng thi khong ket luan stream chet`() {
        val guard = PlaybackReadGuard(errorLimit = 3)
        guard.onAudioHeard()
        repeat(10) { assertFalse(guard.onReadError()) }
        assertFalse(guard.signalledStreamDeath)
        assertTrue(guard.heardAudio)
    }

    @Test
    fun `mac dinh la 125 lan loi`() {
        val guard = PlaybackReadGuard()
        repeat(PlaybackReadGuard.DEFAULT_ERROR_LIMIT - 1) { assertFalse(guard.onReadError()) }
        assertTrue(guard.onReadError())
    }
}
