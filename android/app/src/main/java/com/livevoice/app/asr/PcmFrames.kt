package com.livevoice.app.asr

/**
 * Chuyển đổi PCM16 và quyết định VAD — tách khỏi [com.livevoice.app.TranslationService]
 * để harness debug chạy lại được **đúng** phép tính của service, không phải bản sao dễ lệch.
 *
 * Vì sao quan trọng: nếu harness tự viết lại công thức VAD/đổi mẫu thì con số đo được không
 * nói gì về đường chạy thật. Tách ra một chỗ duy nhất thì hai bên buộc phải giống nhau.
 */
object PcmFrames {

    /**
     * Ngưỡng biên độ đỉnh để coi một frame 20 ms là có tiếng nói.
     *
     * 1500/32768 ≈ 4,6 % thang đầy đủ. Đo trên máy thật: phòng yên tĩnh nền ~200–400, giọng
     * nói cách mic 30 cm ~3000–9000. Đặt thấp hơn nữa thì quạt máy/quạt điều hoà cũng kích
     * hoạt VAD, cắt câu rác liên tục; cao hơn thì mất câu nói nhỏ.
     */
    const val VAD_THRESHOLD: Int = 1500

    /**
     * PCM16LE → float32 trong [-1, 1], ghi đè lên [out].
     *
     * Ghi đè tại chỗ thay vì cấp phát mảng mới: hàm này chạy 50 lần/giây suốt phiên, cấp phát
     * đều đặn ở đây chỉ tạo rác cho GC và gây khựng âm thanh.
     *
     * @param byteCount số byte hợp lệ trong [pcm] (frame cuối có thể ngắn hơn)
     * @param out phải dài ít nhất `byteCount / 2`
     */
    fun pcm16ToFloat(pcm: ByteArray, byteCount: Int, out: FloatArray) {
        val n = byteCount / 2
        var i = 0
        while (i < n) {
            val lo = pcm[i * 2].toInt() and 0xFF
            val hi = pcm[i * 2 + 1].toInt()
            out[i] = ((hi shl 8) or lo).toShort() / 32768f
            i++
        }
    }

    /** Biên độ đỉnh (giá trị tuyệt đối lớn nhất) của [byteCount] byte PCM16LE đầu tiên. */
    fun peak(pcm: ByteArray, byteCount: Int = pcm.size): Int {
        var peak = 0
        var i = 0
        while (i + 1 < byteCount) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toInt()
            val abs = if (s < 0) -s else s
            if (abs > peak) peak = abs
            i += 2
        }
        return peak
    }

    /** true nếu frame vượt [VAD_THRESHOLD] — dùng chung cho cả đường WS và đường local. */
    fun hasSpeech(pcm: ByteArray, byteCount: Int = pcm.size): Boolean =
        peak(pcm, byteCount) > VAD_THRESHOLD
}
