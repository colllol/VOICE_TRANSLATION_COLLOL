package com.livevoice.app

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Frame rơi khi buffer WS đầy là loại mất mát im lặng: người dùng chỉ thấy "dịch thiếu chữ",
 * không có con số nào để truy. [FrameStats] phải đếm được cả hai phía, và `summary()` là chuỗi
 * duy nhất đi vào log nên định dạng của nó cũng là hợp đồng.
 */
class FrameStatsTest {

    @Test
    fun countsDroppedFrames() {
        val s = FrameStats()
        repeat(3) { s.onSend(true) }
        s.onSend(false)
        assertEquals(3L, s.sent)
        assertEquals(1L, s.dropped)
    }

    @Test
    fun summaryHasBothCounters() {
        val s = FrameStats()
        repeat(3) { s.onSend(true) }
        s.onSend(false)
        assertEquals("sent=3 dropped=1", s.summary())
    }
}
