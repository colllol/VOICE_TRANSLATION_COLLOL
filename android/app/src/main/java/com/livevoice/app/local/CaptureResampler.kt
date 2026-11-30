package com.livevoice.app.local

/**
 * Đưa âm thanh cuộc gọi về 16 kHz mono PCM16 để whisper dùng được.
 *
 * Vì sao cần: [android.media.AudioRecord] bắt âm thanh phát ra (playback capture) luôn chạy ở
 * tần số của thiết bị — trên Redmi K70 đo được 48 kHz — trong khi model ASR chỉ nhận 16 kHz.
 * Lấy mẫu thẳng (bỏ 2 trong 3 mẫu) sẽ gây méo tiếng do alias; ở đây trung bình cộng các mẫu
 * nằm trong mỗi ô 1/16000 s, vừa hạ tần số vừa lọc thông thấp.
 *
 * Dùng nội suy tuyến tính thay vì chỉ số nguyên: 44100/16000 không chia hết, nên phải xử lý
 * phần dư giữa hai lần đọc, nếu không mỗi block sẽ lệch pha và tích luỹ thành tiếng rè.
 */
class CaptureResampler(private val inRate: Int, private val outRate: Int = 16_000) {

    /** Khoảng cách (tính theo mẫu đầu vào) giữa hai mẫu đầu ra liên tiếp. */
    private val step = inRate.toDouble() / outRate

    /** Mẫu đầu vào còn dư của lần [feed] trước, chưa đủ để nội suy. */
    private var rest = FloatArray(0)

    /** Vị trí mẫu kế tiếp cần lấy, tính trong hệ toạ độ của [rest] + block mới. */
    private var pos = 0.0

    /**
     * Nạp một block PCM16LE và trả về phần đã hạ xuống [outRate] dạng PCM16LE.
     * Kết quả có thể rỗng (block quá ngắn) — bên gọi phải tự gom lại.
     */
    fun feed(pcm: ByteArray, len: Int, offset: Int = 0): ByteArray {
        val count = len / 2
        if (count <= 0) return ByteArray(0)

        val src = FloatArray(rest.size + count)
        rest.copyInto(src)
        var i = 0
        while (i < count) {
            val j = offset + i * 2
            val lo = pcm[j].toInt() and 0xFF
            val hi = pcm[j + 1].toInt()
            src[rest.size + i] = ((hi shl 8) or lo).toShort() / 32768f
            i++
        }

        val last = src.size - 1
        var outCount = 0
        var p = pos
        while (p <= last) {
            outCount++
            p += step
        }
        if (outCount == 0) {
            // Chưa đủ mẫu: giữ nguyên, lần sau nối tiếp.
            rest = src
            return ByteArray(0)
        }

        val out = ByteArray(outCount * 2)
        p = pos
        var k = 0
        while (k < outCount) {
            val idx = p.toInt()
            val frac = (p - idx).toFloat()
            val a = src[idx]
            val b = if (idx < last) src[idx + 1] else a
            val v = a + (b - a) * frac
            val s = (v * 32767f).toInt().coerceIn(-32768, 32767)
            out[k * 2] = (s and 0xFF).toByte()
            out[k * 2 + 1] = ((s shr 8) and 0xFF).toByte()
            k++
            p += step
        }

        // Giữ lại đúng phần chưa dùng tới để block sau nối liền, không lặp mẫu.
        val keepFrom = p.toInt().coerceAtMost(src.size)
        rest = src.copyOfRange(keepFrom, src.size)
        pos = p - keepFrom
        return out
    }
}
