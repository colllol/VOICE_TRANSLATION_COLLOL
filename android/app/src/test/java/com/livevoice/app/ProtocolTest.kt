package com.livevoice.app

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Hợp đồng JSON với engine (docs/CONTRACT.md).
 *
 * `tMs` / `t` là mili-giây từ `SystemClock.elapsedRealtime()` — một `Long` đếm từ lúc máy
 * khởi động, nên vượt `Int.MAX_VALUE` (2 147 483 647 ms ≈ 24,8 ngày) là chuyện bình thường
 * với máy không reboot. Cắt về `Int` làm mọi số latency trong log thành số vô nghĩa mà
 * không có lỗi nào nổi lên, nên khoá bằng test.
 */
class ProtocolTest {

    @Test
    fun audioFrameKeepsMillisecondTimestampBeyondIntRange() {
        val json = JSONObject(jsonAudioFrame("s1", "mic", 7, 7_000_000_000L, true, ByteArray(640)))
        assertEquals(7_000_000_000L, json.getLong("tMs"))
        assertTrue(json.get("tMs") is java.lang.Long)
    }

    @Test
    fun pingKeepsMillisecondTimestampBeyondIntRange() {
        assertEquals(7_000_000_000L, JSONObject(jsonPing(7_000_000_000L)).getLong("t"))
    }

    /**
     * Đổi `android.util.Base64.NO_WRAP` sang `java.util.Base64` để unit test JVM dựng nổi
     * frame; engine giải mã bằng `base64.b64decode(..., validate=True)` nên phải còn đúng
     * base64 chuẩn có đệm '=' — test này là chốt cho lần đổi đó (640 byte PCM thật).
     */
    @Test
    fun pcmStaysStandardBase64AfterEncoderSwap() {
        val pcm = ByteArray(BYTES_PER_FRAME) { (it * 7 + 3).toByte() }
        val encoded = JSONObject(jsonAudioFrame("s1", "mic", 0, 1_000L, false, pcm)).getString("pcm")
        assertArrayEquals(pcm, java.util.Base64.getDecoder().decode(encoded))
    }
}
