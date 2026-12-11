package com.livevoice.app.call

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test cho [PcmResampler] — mắt nối giữa PCM của track remote (48 kHz stereo) và whisper
 * (16 kHz mono, frame 20 ms).
 *
 * Vì sao phải kiểm riêng: sai downmix hay sai cỡ frame **không crash**. Nó chỉ làm câu nói méo,
 * mất tiếng một bên tai, hoặc lệch pha dần — và biểu hiện duy nhất người dùng thấy là "dịch sai",
 * gần như không thể quy về đúng chỗ. Bốn tính chất dưới đây là thứ phải giữ.
 */
class PcmResamplerTest {

    /** PCM16LE mono từ mẫu float trong [-1, 1]. */
    private fun mono(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, v -> put(out, i, v) }
        return out
    }

    /** PCM16LE stereo interleaved từ hai kênh. */
    private fun stereo(left: FloatArray, right: FloatArray): ByteArray {
        val n = minOf(left.size, right.size)
        val out = ByteArray(n * 4)
        var i = 0
        while (i < n) {
            put16(out, i * 4, left[i])
            put16(out, i * 4 + 2, right[i])
            i++
        }
        return out
    }

    private fun put(out: ByteArray, index: Int, v: Float) {
        val s = (v * 32767f).roundToInt().coerceIn(-32768, 32767)
        out[index * 2] = (s and 0xFF).toByte()
        out[index * 2 + 1] = ((s shr 8) and 0xFF).toByte()
    }

    private fun put16(out: ByteArray, byteIndex: Int, v: Float) {
        val s = (v * 32767f).roundToInt().coerceIn(-32768, 32767)
        out[byteIndex] = (s and 0xFF).toByte()
        out[byteIndex + 1] = ((s shr 8) and 0xFF).toByte()
    }

    private fun shortAt(pcm: ByteArray, byteIndex: Int): Int {
        val lo = pcm[byteIndex].toInt() and 0xFF
        val hi = pcm[byteIndex + 1].toInt()
        return ((hi shl 8) or lo).toShort().toInt()
    }

    private fun peak(pcm: ByteArray): Int {
        var max = 0
        var i = 0
        while (i + 1 < pcm.size) {
            max = maxOf(max, abs(shortAt(pcm, i)))
            i += 2
        }
        return max
    }

    private fun samples(pcm: ByteArray) = pcm.size / 2

    private fun sine(freq: Double, amp: Double, rate: Int, count: Int) =
        FloatArray(count) { i -> (sin(2 * PI * freq * i / rate) * amp).toFloat() }

    // ---------------------------------------------------------------- test

    @Test
    fun mono_48k_block_10ms_dung_nhu_may_that() {
        // Hình dạng đo được trên Redmi K70 (t8): PCM remote là 16-bit / 48 000 Hz / **1 kênh**,
        // mỗi callback `onData` 480 mẫu = 960 byte = 10 ms, 8 giây cho 811 callback và
        // 97 320 B/s (lý thuyết 96 000). Đây là cấu hình thật của đường đang chạy, nên phải có
        // test bám đúng nó — không chỉ bám giả định stereo ban đầu.
        val rate = 48_000
        val blockBytes = 480 * 2 // mono 16-bit, 10 ms
        val pcm = mono(sine(440.0, 0.5, rate, rate * 8)) // 8 giây
        val rs = PcmResampler()
        val frames = ArrayList<ByteArray>()
        var off = 0
        var callbacks = 0
        while (off < pcm.size) {
            val n = minOf(blockBytes, pcm.size - off)
            frames += rs.feed(pcm, rate, 1, n, off)
            off += n
            callbacks++
        }
        frames += rs.flush()

        assertEquals("phải đúng 800 callback cho 8 s ở 10 ms", 800, callbacks)
        frames.dropLast(1).forEach { assertEquals(640, it.size) }
        val total = frames.sumOf { samples(it) }
        // 8 s × 16 000 mẫu/s, sai số cho phép bằng một frame.
        assertTrue("ra $total mẫu, mong đợi ~128000", abs(total - 128_000) <= 320)
        assertEquals("không được có frame rỗng", 0, frames.count { it.isEmpty() })
        // Tín hiệu phải còn tiếng: mất sạch mẫu (bug downmix/mono) sẽ ra toàn 0.
        val flat = frames.reduce { a, b -> a + b }
        assertTrue("đỉnh ${peak(flat)} — tín hiệu bị mất", peak(flat) > 0.3 * 32767)
    }

    @Test
    fun frame_dung_320_mau_va_khong_mat_mau() {
        // 1 giây 48 kHz stereo → 1 giây 16 kHz mono, chia đúng frame 20 ms (320 mẫu = 640 byte).
        // Đây là kích thước UtteranceSegmenter/PcmFrames đang dùng cho đường micro; lệch cỡ
        // frame là VAD đếm sai thời gian im lặng.
        val pcm = stereo(
            sine(440.0, 0.5, 48_000, 48_000),
            sine(440.0, 0.5, 48_000, 48_000),
        )
        val rs = PcmResampler()
        val frames = ArrayList<ByteArray>()
        var off = 0
        while (off < pcm.size) {
            val n = minOf(BLOCK_BYTES, pcm.size - off) // 10 ms một block, như onData
            frames += rs.feed(pcm, 48_000, 2, n, off)
            off += n
        }
        frames += rs.flush()

        assertTrue("không ra frame nào", frames.isNotEmpty())
        // Mọi frame trừ frame cuối (nếu lẻ) phải đúng 640 byte.
        frames.dropLast(1).forEach { assertEquals(640, it.size) }
        assertTrue("frame cuối dài quá: ${frames.last().size}", frames.last().size <= 640)

        val total = frames.sumOf { samples(it) }
        assertTrue("ra $total mẫu, mong đợi ~16000", abs(total - 16_000) <= 32)
        assertEquals("số frame phải là $total/320", total / 320, frames.count { it.size == 640 })
    }

    @Test
    fun downmix_lay_trung_binh_hai_kenh() {
        // Tiếng chỉ nằm ở kênh trái (nguồn mono bị đẩy sang một bên): downmix trung bình cộng
        // cho nửa biên độ. Lấy kênh trái sẽ to gấp đôi, lấy kênh phải sẽ ra im lặng.
        val left = sine(1_000.0, 0.9, 48_000, 48_000)
        val right = FloatArray(48_000)
        val rs = PcmResampler()
        val out = rs.feed(stereo(left, right), 48_000, 2) + rs.flush()
        val flat = out.reduce { a, b -> a + b }
        val p = peak(flat)
        assertTrue("đỉnh $p, mong đợi ~0.45*32767", abs(p - 0.45 * 32767) < 0.05 * 32767)
    }

    @Test
    fun hai_kenh_giong_nhau_giu_nguyen_am_luong() {
        // Cùng tín hiệu ở hai kênh: trung bình cộng phải bằng chính nó, không bị giảm nửa.
        val s = sine(1_000.0, 0.9, 48_000, 48_000)
        val rs = PcmResampler()
        val flat = (rs.feed(stereo(s, s), 48_000, 2) + rs.flush()).reduce { a, b -> a + b }
        val p = peak(flat)
        assertTrue("đỉnh $p quá thấp so với 0.9*32767", p > 0.95 * 0.9 * 32767)
    }

    @Test
    fun mono_khong_bi_nhan_doi() {
        // Track mono (một số máy/opus cấu hình mono): đường mono phải đi thẳng, không nhân 2.
        val rs = PcmResampler()
        val flat = (rs.feed(mono(sine(1_000.0, 0.9, 48_000, 48_000)), 48_000, 1) + rs.flush())
            .reduce { a, b -> a + b }
        val p = peak(flat)
        assertTrue("đỉnh $p, mong đợi ~0.9*32767", abs(p - 0.9 * 32767) < 0.05 * 32767)
    }

    @Test
    fun hang_so_giu_nguyen_gia_tri() {
        // Tín hiệu một chiều 0.5: sau hạ tần số vẫn phải là 0.5 ở mọi mẫu. Nếu công thức nội
        // suy sai (đọc lệch mẫu, chia sai step) thì giá trị sẽ nhấp nhô ngay cả với hằng số.
        val rs = PcmResampler()
        val frames = rs.feed(mono(FloatArray(4_800) { 0.5f }), 48_000, 1) + rs.flush()
        assertTrue(frames.isNotEmpty())
        frames.forEach { f ->
            var i = 0
            while (i + 1 < f.size) {
                val v = shortAt(f, i)
                assertTrue("mẫu lệch: $v", abs(v - 16_383) <= 2)
                i += 2
            }
        }
    }

    @Test
    fun chia_block_khong_lam_lech_ket_qua() {
        // Cùng một tín hiệu, đưa một lần và đưa từng block 10 ms (như onData) phải ra đúng cùng
        // byte. Phần dư giữa hai block tính sai thì kết quả trôi dần và test này bắt được.
        val pcm = stereo(
            sine(440.0, 0.6, 48_000, 9_600),
            sine(660.0, 0.4, 48_000, 9_600),
        )
        val motLan = PcmResampler()
        val expected = (motLan.feed(pcm, 48_000, 2) + motLan.flush()).reduce { a, b -> a + b }

        val nhieuLan = PcmResampler()
        val acc = java.io.ByteArrayOutputStream()
        var off = 0
        while (off < pcm.size) {
            val n = minOf(BLOCK_BYTES, pcm.size - off)
            nhieuLan.feed(pcm, 48_000, 2, n, off).forEach { acc.write(it) }
            off += n
        }
        nhieuLan.flush().forEach { acc.write(it) }

        assertArrayEquals(expected, acc.toByteArray())
    }

    @Test
    fun flush_tra_phan_le_dung_do_dai_that() {
        // 10 ms ở 48 kHz → 160 mẫu ở 16 kHz, chưa đủ 320: feed không trả frame nào, flush trả
        // đúng 320 byte. Đệm số 0 vào cho đủ 640 sẽ thêm 10 ms im lặng giả vào câu.
        val rs = PcmResampler()
        val fed = rs.feed(mono(FloatArray(480) { 0.5f }), 48_000, 1)
        assertTrue("chưa đủ frame mà đã trả: ${fed.size}", fed.isEmpty())

        val tail = rs.flush()
        assertEquals(1, tail.size)
        assertEquals(320, tail[0].size)
        assertTrue("flush lần hai phải rỗng", rs.flush().isEmpty())
    }

    @Test
    fun giu_dung_tan_so() {
        // Sine 1 kHz: sau hạ tần số vẫn phải là 1 kHz — 1 giây có ~2000 lần cắt 0. Nếu decimate
        // thay vì nội suy thì tần số alias và số lần cắt 0 sẽ sai rõ rệt.
        val rs = PcmResampler()
        val flat = (rs.feed(mono(sine(1_000.0, 0.9, 48_000, 48_000)), 48_000, 1) + rs.flush())
            .reduce { a, b -> a + b }
        var zeroCross = 0
        var prev = 0
        var i = 0
        while (i + 1 < flat.size) {
            val s = shortAt(flat, i)
            if (i > 0 && ((prev < 0 && s >= 0) || (prev >= 0 && s < 0))) zeroCross++
            prev = s
            i += 2
        }
        assertEquals(2_000.0, zeroCross.toDouble(), 40.0)
    }

    private companion object {
        /** 10 ms ở 48 kHz stereo 16-bit — đúng cỡ một block libwebrtc đẩy vào `onData`. */
        const val BLOCK_BYTES = 48_000 / 100 * 2 * 2
    }
}
