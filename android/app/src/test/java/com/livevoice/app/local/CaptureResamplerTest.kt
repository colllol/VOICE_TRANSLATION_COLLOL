package com.livevoice.app.local

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sin
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test cho [CaptureResampler] — mắt nối giữa playback capture (48 kHz) và whisper (16 kHz).
 *
 * Vì sao phải test riêng: resampler sai không crash, chỉ làm câu nói bị méo hoặc lệch pha dần,
 * và biểu hiện duy nhất là "dịch sai" — rất khó quy về đúng chỗ. Ba tính chất dưới đây là thứ
 * phải giữ: đúng số mẫu, không lệch khi chia block, và giữ nguyên tần số/âm lượng.
 */
class CaptureResamplerTest {

    /** Sinh PCM16LE từ danh sách mẫu float trong khoảng [-1, 1]. */
    private fun toPcm(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, v ->
            val s = (v * 32767f).roundToInt().coerceIn(-32768, 32767)
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    /** Số mẫu PCM16 trong một mảng byte. */
    private fun count(pcm: ByteArray) = pcm.size / 2

    @Test
    fun ha_48k_xuong_16k_dung_so_mau() {
        // 1 giây ở 48 kHz phải ra ~1 giây ở 16 kHz. Mỗi block bị bỏ mẫu cuối cùng (chưa nội
        // suy được) nên cho phép lệch vài mẫu, nhưng lệch 1% là dấu hiệu công thức step sai.
        val src = toPcm(FloatArray(48_000) { 0.5f })
        val block = 960 // 20 ms — đúng kích thước service đọc
        val rs = CaptureResampler(48_000, 16_000)
        var total = 0
        var off = 0
        while (off < src.size) {
            val n = minOf(block * 2, src.size - off)
            total += count(rs.feed(src, n, off))
            off += n
        }
        assertTrue("ra $total mẫu, mong đợi ~16000", abs(total - 16_000) <= 32)
    }

    @Test
    fun chia_block_khong_lam_lech_ket_qua() {
        // Cùng một tín hiệu, đưa một lần và đưa từng block 20 ms phải cho ra đúng cùng byte.
        // Nếu phần dư giữa hai block bị tính sai, kết quả sẽ trôi dần và test này bắt được.
        val src = toPcm(FloatArray(9_600) { i -> (sin(2 * PI * 440.0 * i / 48_000.0) * 0.6).toFloat() })

        val motLan = CaptureResampler(48_000, 16_000)
        val expected = motLan.feed(src, src.size)

        val nhieuLan = CaptureResampler(48_000, 16_000)
        val out = java.io.ByteArrayOutputStream()
        var off = 0
        while (off < src.size) {
            val n = minOf(1_920, src.size - off) // 960 mẫu = 20 ms
            out.write(nhieuLan.feed(src, n, off))
            off += n
        }
        assertArrayEquals(expected, out.toByteArray())
    }

    @Test
    fun giu_dung_tan_so_va_am_luong() {
        // Sine 1 kHz biên độ 0.9: sau khi hạ tần số vẫn phải là sine 1 kHz (2 lần cắt 0 mỗi
        // chu kỳ) và đỉnh ~0.9 — nếu decimate thay vì nội suy thì đỉnh tụt và tần số alias.
        val freq = 1_000.0
        val amp = 0.9
        val src = toPcm(FloatArray(48_000) { i -> (sin(2 * PI * freq * i / 48_000.0) * amp).toFloat() })

        val rs = CaptureResampler(48_000, 16_000)
        val out = rs.feed(src, src.size)
        assertEquals(16_000.0, count(out).toDouble(), 32.0)

        var zeroCross = 0
        var prev = 0
        var peak = 0
        var i = 0
        while (i < out.size - 1) {
            val s = ((out[i + 1].toInt() shl 8) or (out[i].toInt() and 0xFF)).toShort().toInt()
            if (i > 0 && ((prev < 0 && s >= 0) || (prev >= 0 && s < 0))) zeroCross++
            peak = maxOf(peak, abs(s))
            prev = s
            i += 2
        }
        // 1 giây tín hiệu 1 kHz → ~2000 lần cắt 0.
        assertEquals(2_000.0, zeroCross.toDouble(), 40.0)
        assertTrue("đỉnh $peak quá thấp so với 0.9*32767", peak > 0.95 * amp * 32767)
    }

    @Test
    fun im_lang_van_ra_im_lang() {
        // Toàn số 0 vào phải ra toàn số 0: nếu có DC offset, VAD coi như có tiếng nói và
        // service gửi những "câu" rỗng lên model, tốn pin mà không ra chữ nào.
        val src = ByteArray(1_920)
        val out = CaptureResampler(48_000, 16_000).feed(src, src.size)
        assertTrue(out.isNotEmpty())
        assertTrue(out.all { it == 0.toByte() })
    }
}
