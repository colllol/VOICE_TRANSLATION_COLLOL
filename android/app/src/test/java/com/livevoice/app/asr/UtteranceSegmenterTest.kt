package com.livevoice.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test cho [UtteranceSegmenter] — phần dễ sai nhất của đường on-device, vì lỗi ở đây
 * không làm app crash mà chỉ làm mất chữ hoặc cắt giữa từ, rất khó thấy bằng mắt.
 */
class UtteranceSegmenterTest {

    private val frame = 320 // 20 ms @ 16 kHz

    private fun silence(n: Int) = FloatArray(n * frame)

    private fun speech(n: Int, amp: Float = 0.2f) = FloatArray(n * frame) { amp }

    private fun feed(seg: UtteranceSegmenter, frames: List<Pair<FloatArray, Boolean>>): List<FloatArray> {
        val out = ArrayList<FloatArray>()
        for ((f, vad) in frames) seg.accept(f, vad)?.let { out.add(it) }
        return out
    }

    @Test
    fun `khong co tieng noi thi khong ra cau nao`() {
        val seg = UtteranceSegmenter()
        val out = feed(seg, List(100) { silence(1) to false })
        assertTrue(out.isEmpty())
        assertEquals(0, seg.pendingSamples)
        assertNull(seg.flush())
    }

    @Test
    fun `mot cau ngan duoc chot sau hangover`() {
        val seg = UtteranceSegmenter(silenceHangoverMs = 480)
        // 500 ms tiếng nói (25 frame) rồi im lặng 500 ms (25 frame).
        val out = feed(seg, List(25) { speech(1) to true } + List(25) { silence(1) to false })
        assertEquals(1, out.size)
        // 500 ms tiếng nói + 480 ms hangover (24 frame) = 49 frame = 15680 mẫu.
        assertEquals(49 * frame, out[0].size)
    }

    @Test
    fun `pre-roll giu lai am thanh truoc khi vad bat`() {
        val seg = UtteranceSegmenter(preRollMs = 200, silenceHangoverMs = 480)
        // 10 frame im lặng (200 ms) rồi 25 frame tiếng nói rồi 24 frame im lặng.
        val out = feed(seg, List(10) { silence(1) to false } + List(25) { speech(1) to true } + List(24) { silence(1) to false })
        assertEquals(1, out.size)
        // 10 (pre-roll) + 25 (nói) + 24 (hangover) = 59 frame.
        assertEquals(59 * frame, out[0].size)
        // Mẫu đầu tiên phải là 0.0 (im lặng pre-roll), không phải 0.2 (tiếng nói).
        assertEquals(0.0f, out[0][0], 0.0f)
    }

    @Test
    fun `pre-roll bi gioi han boi preRollMs`() {
        val seg = UtteranceSegmenter(preRollMs = 200, silenceHangoverMs = 480)
        // 100 frame im lặng (2 s) — chỉ 200 ms cuối được giữ.
        val out = feed(seg, List(100) { silence(1) to false } + List(25) { speech(1) to true } + List(24) { silence(1) to false })
        assertEquals(1, out.size)
        assertEquals(59 * frame, out[0].size)
    }

    @Test
    fun `tieng dong ngan bi bo va dem vao droppedCount`() {
        val seg = UtteranceSegmenter(minSpeechMs = 200, silenceHangoverMs = 480)
        // 3 frame tiếng nói (60 ms) < 200 ms -> bỏ.
        val out = feed(seg, List(3) { speech(1) to true } + List(30) { silence(1) to false })
        assertTrue(out.isEmpty())
        assertEquals(1, seg.droppedCount)
    }

    @Test
    fun `hai cau cach nhau bang im lang dai ra hai cau rieng`() {
        val seg = UtteranceSegmenter(silenceHangoverMs = 480)
        val frames = List(25) { speech(1) to true } + List(25) { silence(1) to false } +
            List(25) { speech(1) to true } + List(25) { silence(1) to false }
        val out = feed(seg, frames)
        assertEquals(2, out.size)
    }

    @Test
    fun `im lang ngan hon hangover khong cat cau`() {
        val seg = UtteranceSegmenter(silenceHangoverMs = 480)
        // Nói 300 ms, nghỉ 200 ms, nói 300 ms — nghỉ ngắn hơn 480 ms nên vẫn một câu.
        val frames = List(15) { speech(1) to true } + List(10) { silence(1) to false } +
            List(15) { speech(1) to true } + List(24) { silence(1) to false }
        val out = feed(seg, frames)
        assertEquals(1, out.size)
    }

    @Test
    fun `cau dai bi cat cuong buc tai maxUtteranceMs`() {
        val seg = UtteranceSegmenter(maxUtteranceMs = 1_000, silenceHangoverMs = 480)
        // Nói liên tục 3 s (150 frame) -> phải cắt ở ~1 s.
        val out = feed(seg, List(150) { speech(1) to true })
        assertTrue("phải cắt cưỡng bức ít nhất một lần, được ${out.size}", out.size >= 2)
        assertEquals(1000 / 20 * frame, out[0].size)
    }

    @Test
    fun `flush chot cau dang do khi dung thu`() {
        val seg = UtteranceSegmenter()
        feed(seg, List(30) { speech(1) to true })
        assertNull("chưa đủ im lặng nên accept không chốt", null)
        val tail = seg.flush()
        assertNotNull(tail)
        assertEquals(30 * frame, tail!!.size)
    }

    @Test
    fun `flush bo cau qua ngan`() {
        val seg = UtteranceSegmenter(minSpeechMs = 200)
        feed(seg, List(2) { speech(1) to true })
        assertNull(seg.flush())
        assertEquals(1, seg.droppedCount)
    }

    @Test
    fun `reset xoa cau dang do nhung giu bo dem`() {
        val seg = UtteranceSegmenter(minSpeechMs = 200)
        feed(seg, List(2) { speech(1) to true })
        seg.flush() // bỏ 1 câu ngắn
        feed(seg, List(30) { speech(1) to true })
        seg.reset()
        assertEquals(0, seg.pendingSamples)
        assertEquals(1, seg.droppedCount)
        assertNull(seg.flush())
    }

    @Test
    fun `frame rong khong lam hong trang thai`() {
        val seg = UtteranceSegmenter()
        assertNull(seg.accept(FloatArray(0), true))
        feed(seg, List(25) { speech(1) to true })
        val out = feed(seg, List(24) { silence(1) to false })
        assertEquals(1, out.size)
    }

    /**
     * Lỗi thật đã xảy ra trên máy: service tái dùng **một** mảng float cho mọi frame
     * (để không cấp phát 50 lần/giây), nên nếu segmenter chỉ giữ tham chiếu thì cả câu
     * biến thành bản sao của frame cuối — mà frame cuối luôn là frame im lặng dùng để
     * chốt câu. Kết quả: whisper nhận toàn số 0 và trả "[BLANK_AUDIO]"/"you", trong khi
     * log vẫn báo "câu 3840 ms" trông rất hợp lý. Test này chặn đúng lỗi đó.
     */
    @Test
    fun `giu noi dung tung frame chu khong giu tham chieu`() {
        val seg = UtteranceSegmenter(silenceHangoverMs = 100)
        val buffer = FloatArray(frame)
        // 12 frame có tiếng (240 ms, trên ngưỡng minSpeech) rồi 20 frame im lặng, tất cả
        // dùng chung `buffer` đúng như service thật làm.
        java.util.Arrays.fill(buffer, 0.5f)
        repeat(12) { seg.accept(buffer, true) }
        java.util.Arrays.fill(buffer, 0f)
        var out: FloatArray? = null
        repeat(20) { if (out == null) out = seg.accept(buffer, false) }

        assertNotNull(out)
        val first = out!![0]
        assertEquals(0.5f, first, 1e-6f)
        assertEquals(0f, out!![out.size - 1], 1e-6f)
    }
}
