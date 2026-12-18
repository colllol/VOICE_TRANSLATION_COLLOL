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
     * Ngưỡng giữ câu đang mở — **thấp hơn** [VAD_THRESHOLD], dùng khi câu đã bắt đầu.
     *
     * Vì sao cần hai ngưỡng: VAD một ngưỡng duy nhất không phân biệt "bắt đầu nói" với
     * "đang nói". Phụ âm cuối tiếng Việt ("-c, -t, -p, -ch"), âm gió /s/ /f/, và đoạn ngập
     * ngừng giữa cụm đều tụt xuống dưới 1500 trong 1–3 frame. Với một ngưỡng, mỗi lần tụt
     * như vậy bộ đếm im lặng chạy tiếp và câu bị cắt **giữa từ**; phần đuôi rơi vào câu sau
     * hoặc bị bỏ vì ngắn — đúng kiểu "mất chữ" người dùng thấy khi nói dài.
     *
     * 800 ≈ 2,4 % thang đầy đủ, vẫn cao gấp đôi nền phòng yên tĩnh đo được (200–400) nên
     * không giữ câu mở bằng tiếng quạt. Chỉ dùng để *giữ*, không dùng để *mở*: nếu dùng 800
     * để mở câu thì tạp âm cũng kích hoạt VAD và mọi thứ dính thành một câu dài.
     */
    const val SOFT_THRESHOLD: Int = 800

    /**
     * PCM16LE → float32 trong [-1, 1], ghi đè lên [out].
     *
     * Ghi đè tại chỗ thay vì cấp phát mảng mới: hàm này chạy 50 lần/giây suốt phiên, cấp phát
     * đều đặn ở đây chỉ tạo rác cho GC và gây khựng âm thanh.
     *
     * @param byteCount số byte hợp lệ trong [pcm] (frame cuối có thể ngắn hơn)
     * @param offset byte bắt đầu của frame trong [pcm]; 0 khi [pcm] đúng là một frame
     * @param out phải dài ít nhất `byteCount / 2`
     */
    fun pcm16ToFloat(pcm: ByteArray, byteCount: Int, out: FloatArray, offset: Int = 0) {
        val n = byteCount / 2
        var i = 0
        while (i < n) {
            val j = offset + i * 2
            val lo = pcm[j].toInt() and 0xFF
            val hi = pcm[j + 1].toInt()
            out[i] = ((hi shl 8) or lo).toShort() / 32768f
            i++
        }
    }

    /**
     * Biên độ đỉnh (giá trị tuyệt đối lớn nhất) của [byteCount] byte PCM16LE bắt đầu từ [offset].
     *
     * [offset] phải có mặt vì bộ đệm thu là một mảng dài chứa nhiều frame. Thiếu tham số này
     * thì mọi lần gọi đều đọc 640 byte **đầu tiên** — im lặng — nên VAD trả false cho toàn bộ
     * file mà không báo lỗi. Đó là lỗi thật đã xảy ra ở `MicLoopBenchActivity` và nó không
     * hiện ra ở service vì service đưa vào đúng một frame mỗi lần.
     */
    fun peak(pcm: ByteArray, byteCount: Int = pcm.size, offset: Int = 0): Int {
        var peak = 0
        val end = minOf(offset + byteCount, pcm.size)
        var i = offset
        while (i + 1 < end) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val s = ((hi shl 8) or lo).toShort().toInt()
            val abs = if (s < 0) -s else s
            if (abs > peak) peak = abs
            i += 2
        }
        return peak
    }

    /**
     * true nếu frame vượt [threshold] — dùng chung cho cả đường WS và đường local.
     *
     * [threshold] có mặt để chỗ gọi áp được **trễ danh nghĩa** (hysteresis): mở câu bằng
     * [VAD_THRESHOLD], giữ câu bằng [SOFT_THRESHOLD]. Mặc định giữ nguyên hành vi cũ nên
     * harness và test cũ không phải sửa.
     */
    fun hasSpeech(
        pcm: ByteArray,
        byteCount: Int = pcm.size,
        offset: Int = 0,
        threshold: Int = VAD_THRESHOLD,
    ): Boolean = peak(pcm, byteCount, offset) > threshold

    /** Biên độ đỉnh của frame thứ [index] khi [pcm] là bộ đệm thu liên tục dài [frameBytes]. */
    fun framePeak(pcm: ByteArray, frameBytes: Int, index: Int): Int =
        peak(pcm, frameBytes, index * frameBytes)
}
