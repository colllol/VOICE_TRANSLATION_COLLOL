package com.livevoice.app.summary

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class TranscriptTest {

    @Before
    fun reset() {
        Transcript.clear()
    }

    @Test
    fun `bo qua cau rong`() {
        assertNull(Transcript.append("", "   "))
        assertEquals(0, Transcript.size())
    }

    @Test
    fun `so thu tu tang dan va giu ca hai phia`() {
        val a = Transcript.append("hello", "xin chào")
        val b = Transcript.append("bye", "tạm biệt")
        assertNotNull(a)
        assertEquals(1, a!!.seq)
        assertEquals(2, b!!.seq)
        assertEquals("hello", a.source)
        assertEquals("xin chào", a.translated)
        assertEquals(2, Transcript.size())
        assertEquals(2, Transcript.lines.value.size)
    }

    @Test
    fun `cat bot cau cu nhat khi vuot tran`() {
        repeat(Transcript.MAX_LINES + 25) { i -> Transcript.append("s$i", "t$i") }
        val snap = Transcript.snapshot()
        assertEquals(Transcript.MAX_LINES, snap.size)
        // 25 câu đầu đã bị bỏ, nên câu đầu tiên còn lại là s25.
        assertEquals("s25", snap.first().source)
        assertEquals("s${Transcript.MAX_LINES + 24}", snap.last().source)
    }

    @Test
    fun `start xoa sach phien truoc`() {
        Transcript.append("a", "b")
        Transcript.start()
        assertEquals(0, Transcript.size())
        // Đánh số phải quay về 1 để bản tóm tắt mới không bắt đầu từ số 7.
        val first = Transcript.append("c", "d")
        assertEquals(1, first!!.seq)
    }

    @Test
    fun `moc thoi gian la tuong doi so voi dau phien`() {
        Transcript.start()
        val line = Transcript.append("a", "b")!!
        assertTrue("atMs phải nhỏ và không âm", line.atMs in 0..5_000)
    }
}
