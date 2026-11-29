package com.livevoice.app.asr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Test cho [PcmFrames] — object dùng chung giữa service `ws`/`local` và harness đo.
 *
 * Chỗ dễ sai nhất là ranh giới `>` so với `>=` ở VAD: đổi một dấu là câu nói nhỏ bị bỏ
 * hoặc tạp âm nền bị nhận là tiếng nói, và cả hai lỗi đều không crash nên không ai thấy.
 */
class PcmFramesTest {

    private fun pcm16(vararg samples: Int): ByteArray {
        val out = ByteArray(samples.size * 2)
        samples.forEachIndexed { i, s ->
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    @Test
    fun doi_mau_dung_chieu_am_va_duong() {
        val bytes = pcm16(0, 32767, -32768, 16384)
        val out = FloatArray(4)
        PcmFrames.pcm16ToFloat(bytes, bytes.size, out)

        assertEquals(0f, out[0], 0.0001f)
        assertEquals(0.9999f, out[1], 0.001f)
        assertEquals(-1f, out[2], 0.0001f)
        assertEquals(0.5f, out[3], 0.0001f)
    }

    @Test
    fun bien_do_peak_lay_gia_tri_tuyet_doi_lon_nhat() {
        val bytes = pcm16(100, -2000, 900, -300)
        assertEquals(2000, PcmFrames.peak(bytes))
    }

    @Test
    fun peak_bo_qua_byte_le_khong_hop_le() {
        // 3 byte: chỉ đọc được đúng 1 mẫu.
        val bytes = byteArrayOf(0x00, 0x10, 0x55)
        assertEquals(0x1000, PcmFrames.peak(bytes, 3))
    }

    @Test
    fun vad_dung_o_nguong_1500_khong_nhan_nham() {
        // Đúng bằng ngưỡng: KHÔNG tính là có tiếng nói (so sánh >).
        assertFalse(PcmFrames.hasSpeech(pcm16(1500, -1500)))
        assertFalse(PcmFrames.hasSpeech(pcm16(1499, 0)))
        // Vượt 1 đơn vị: có tiếng nói.
        assertTrue(PcmFrames.hasSpeech(pcm16(1501)))
        assertTrue(PcmFrames.hasSpeech(pcm16(0, -3000)))
    }

    @Test
    fun vad_tren_pcm_im_lang_toan_so_khong() {
        assertFalse(PcmFrames.hasSpeech(ByteArray(640)))
    }

    @Test
    fun chuyen_doi_chi_cham_toi_byteCount() {
        val bytes = pcm16(1000, 2000, 3000)
        val out = FloatArray(3)
        PcmFrames.pcm16ToFloat(bytes, 4, out) // chỉ 2 mẫu
        assertEquals(1000f / 32768f, out[0], 0.0001f)
        assertEquals(2000f / 32768f, out[1], 0.0001f)
        assertEquals(0f, out[2], 0.0001f) // mẫu thứ ba không được ghi
    }

    @Test
    fun doc_theo_offset_khong_phai_luon_tu_dau_mang() {
        // Bộ đệm thu 2 frame: frame 0 im lặng, frame 1 có tiếng.
        val buf = ByteArray(1280)
        val speech = ByteArray(640)
        pcm16(8000, -8000).copyInto(speech)
        speech.copyInto(buf, 640)

        assertFalse(PcmFrames.hasSpeech(buf, 640, 0))
        assertTrue(PcmFrames.hasSpeech(buf, 640, 640))
        assertEquals(8000, PcmFrames.framePeak(buf, 640, 1))

        val out = FloatArray(320)
        PcmFrames.pcm16ToFloat(buf, 640, out, 640)
        assertEquals(8000f / 32768f, out[0], 0.0001f)
        assertEquals(-8000f / 32768f, out[1], 0.0001f)
    }

    @Test
    fun offset_qua_cuoi_mang_khong_crash() {
        val buf = pcm16(100, 200)
        assertEquals(0, PcmFrames.peak(buf, 640, 4))
        assertFalse(PcmFrames.hasSpeech(buf, 640, 4))
    }
}
