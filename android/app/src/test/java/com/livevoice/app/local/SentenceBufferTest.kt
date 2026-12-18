package com.livevoice.app.local

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test cho [SentenceBuffer].
 *
 * Lỗi ở lớp này không làm app crash: nó chỉ làm bản dịch ra sớm (mảnh vụn) hoặc ra muộn
 * (người dùng đã nói sang câu khác). Vì vậy các ca dưới đây bám đúng ba ranh giới quyết định
 * thời điểm nhả câu: dấu kết câu, trần ký tự, trần số mảnh.
 */
class SentenceBufferTest {

    @Test
    fun `manh chua co dau ket cau thi phai cho`() {
        val buf = SentenceBuffer()
        assertNull(buf.add("hôm qua thì", "hôm qua thì", 0))
        assertEquals("hôm qua thì", buf.pending)
    }

    @Test
    fun `gap dau cham thi nha ca cum da gom`() {
        val buf = SentenceBuffer()
        assertNull(buf.add("hôm qua thì", "hôm qua thì", 0))
        val group = buf.add("tôi ở Hà Nội.", "tôi ở Hà Nội.", 0)
        assertEquals("hôm qua thì tôi ở Hà Nội.", group?.text)
        assertEquals(2, group?.fragments)
        assertTrue(buf.isEmpty)
    }

    @Test
    fun `dau ket cau CJK cung chot duoc cau`() {
        val buf = SentenceBuffer()
        assertNull(buf.add("昨天我", "昨天我", 0))
        assertEquals("昨天我去了河内。", buf.add("去了河内。", "去了河内。", 0)?.text)
    }

    @Test
    fun `cham tran so manh thi nha du chua co dau cham`() {
        val buf = SentenceBuffer(maxFragments = 3)
        assertNull(buf.add("một", "một", 0))
        assertNull(buf.add("hai", "hai", 0))
        val group = buf.add("ba", "ba", 0)
        assertEquals("một hai ba", group?.text)
        assertEquals(3, group?.fragments)
    }

    @Test
    fun `cham tran ky tu thi nha ngay`() {
        val buf = SentenceBuffer(maxChars = 12)
        assertNull(buf.add("abcdefgh", "abcdefgh", 0))
        val group = buf.add("ijkl", "ijkl", 0)
        assertEquals("abcdefgh ijkl", group?.text)
    }

    @Test
    fun `flush lay ra phan dang cho roi lam rong`() {
        val buf = SentenceBuffer()
        buf.add("câu chưa hết", "câu chưa hết", 2)
        val group = buf.flush()
        assertEquals("câu chưa hết", group?.text)
        assertEquals(2, group?.glossaryFixes)
        assertTrue(buf.isEmpty)
        assertNull(buf.flush())
    }

    @Test
    fun `manh rong bi bo qua va khong tao nhom`() {
        val buf = SentenceBuffer()
        assertNull(buf.add("   ", "", 0))
        assertNull(buf.flush())
        assertTrue(buf.isEmpty)
    }

    @Test
    fun `khoang trang thua duoc chuan hoa`() {
        val buf = SentenceBuffer()
        val group = buf.add("  xin   chào.  ", "  xin   chào.  ", 0)
        assertEquals("xin chào.", group?.text)
    }

    @Test
    fun `reset xoa ca ban dang cho`() {
        val buf = SentenceBuffer()
        buf.add("còn dở", "còn dở", 1)
        buf.reset()
        assertTrue(buf.isEmpty)
        assertEquals("", buf.pending)
    }
}
