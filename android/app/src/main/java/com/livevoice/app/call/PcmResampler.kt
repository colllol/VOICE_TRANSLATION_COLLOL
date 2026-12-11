package com.livevoice.app.call

import com.livevoice.app.local.CaptureResampler

/**
 * PCM của track remote (libwebrtc trả 16-bit, thường 48 kHz **stereo**) → 16 kHz **mono**
 * PCM16LE, chia sẵn thành frame 20 ms = 320 mẫu = 640 byte, đúng kích thước mà
 * [com.livevoice.app.asr.PcmFrames] và `UtteranceSegmenter` đang dùng cho đường micro.
 *
 * Ba việc, theo đúng thứ tự:
 * 1. **Downmix** N kênh → 1 kênh bằng trung bình cộng. Không lấy kênh trái: libwebrtc có thể
 *    trả stereo với tiếng chỉ nằm ở một kênh (nguồn mono được đẩy sang một bên), lấy một kênh
 *    sẽ mất tiếng hoặc giảm nửa âm lượng.
 * 2. **Hạ tần số** bằng [CaptureResampler] — **không** viết bộ nội suy thứ hai. Class đó đã
 *    được kiểm bằng `CaptureResamplerTest` và đang chạy cho playback capture; dùng lại thì
 *    chất lượng và cách xử lý phần dư chỉ có một chỗ để sửa.
 * 3. **Gom frame** 20 ms: `feed()` chỉ trả frame đã đủ 640 byte, phần lẻ giữ lại cho lần sau;
 *    `flush()` trả nốt phần lẻ với **độ dài thật** (không đệm số 0) để không mất mẫu cuối câu.
 *
 * Thuần Kotlin (chỉ `java.*` + [CaptureResampler]) nên chạy được unit test trên JVM —
 * xem `PcmResamplerTest`.
 *
 * Không thread-safe: mỗi luồng đọc dùng một instance riêng (service tạo một cái trong
 * `captureLoopRemote`).
 */
class PcmResampler(
    private val outRate: Int = OUT_RATE,
    private val frameSamples: Int = FRAME_SAMPLES,
) {

    private val frameBytes = frameSamples * 2

    /** Bộ hạ tần số hiện tại; dựng lại khi tần số nguồn đổi (máy khác, hoặc track đổi cấu hình). */
    private var resampler: CaptureResampler? = null
    private var inRate = 0

    /** Đệm mono dùng lại giữa các block — tránh cấp phát trong đường audio. */
    private var mono = ByteArray(0)

    /** Phần lẻ chưa đủ một frame. */
    private var carry = ByteArray(frameBytes)
    private var carryLen = 0

    /** Số frame đã trả ra (kể cả frame lẻ của [flush]) — chỉ để log/đo. */
    var framesOut: Long = 0
        private set

    /** Số lần cấu hình nguồn đổi giữa phiên — bình thường phải bằng 0. */
    var formatChanges: Int = 0
        private set

    /**
     * Nạp một block PCM thô của track remote.
     *
     * @param pcm buffer PCM16LE gốc (interleaved nếu nhiều kênh).
     * @param sampleRate tần số nguồn, đúng như `AudioTrackSink.onData` báo.
     * @param channels số kênh nguồn (1 = mono, 2 = stereo).
     * @param len số byte hợp lệ trong [pcm].
     * @param offset byte bắt đầu.
     * @return các frame đã đủ [frameSamples] mẫu; rỗng nếu block quá ngắn.
     */
    fun feed(
        pcm: ByteArray,
        sampleRate: Int,
        channels: Int,
        len: Int = pcm.size,
        offset: Int = 0,
    ): List<ByteArray> {
        require(sampleRate > 0) { "sampleRate phải > 0, nhận $sampleRate" }
        require(channels in 1..MAX_CHANNELS) { "channels ngoài phạm vi 1..$MAX_CHANNELS: $channels" }
        require(offset >= 0 && len >= 0 && offset + len <= pcm.size) {
            "khoảng byte không hợp lệ: offset=$offset len=$len size=${pcm.size}"
        }
        val samples = len / (2 * channels)
        if (samples <= 0) return emptyList()

        val rs = resamplerFor(sampleRate)
        val monoLen = downmix(pcm, offset, samples, channels)
        return split(rs.feed(mono, monoLen))
    }

    /**
     * Trả nốt phần lẻ còn giữ. Frame cuối có thể **ngắn hơn** [frameSamples] mẫu — bên gọi phải
     * dùng đúng `frame.size` chứ không giả định 640 byte.
     */
    fun flush(): List<ByteArray> {
        if (carryLen == 0) return emptyList()
        val rest = carry.copyOf(carryLen)
        carry = ByteArray(frameBytes)
        carryLen = 0
        framesOut++
        return listOf(rest)
    }

    /** Xoá toàn bộ trạng thái (bắt đầu cuộc gọi mới). */
    fun reset() {
        resampler = null
        inRate = 0
        mono = ByteArray(0)
        carry = ByteArray(frameBytes)
        carryLen = 0
        framesOut = 0
        formatChanges = 0
    }

    // ------------------------------------------------------------- nội bộ

    private fun resamplerFor(sampleRate: Int): CaptureResampler {
        val current = resampler
        if (current != null && inRate == sampleRate) return current
        // Đổi tần số giữa phiên là bất thường nhưng vẫn phải đúng: dựng lại bộ hạ tần số và bỏ
        // phần lẻ (< 20 ms) thay vì ghép hai tần số khác nhau vào cùng một frame.
        if (current != null) formatChanges++
        inRate = sampleRate
        return CaptureResampler(sampleRate, outRate).also {
            resampler = it
            carryLen = 0
        }
    }

    /** Downmix [channels] kênh về mono trong [mono]; trả về số byte mono hợp lệ. */
    private fun downmix(pcm: ByteArray, offset: Int, samples: Int, channels: Int): Int {
        val need = samples * 2
        if (mono.size < need) mono = ByteArray(need)

        if (channels == 1) {
            pcm.copyInto(mono, 0, offset, offset + need)
            return need
        }

        var i = 0
        while (i < samples) {
            var sum = 0
            var c = 0
            val base = offset + i * channels * 2
            while (c < channels) {
                val j = base + c * 2
                val lo = pcm[j].toInt() and 0xFF
                val hi = pcm[j + 1].toInt()
                sum += ((hi shl 8) or lo).toShort().toInt()
                c++
            }
            val v = (sum / channels).coerceIn(-32768, 32767)
            mono[i * 2] = (v and 0xFF).toByte()
            mono[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
            i++
        }
        return need
    }

    /** Gom byte đã hạ tần số thành frame đúng [frameBytes]; frame trả ra không bị sửa về sau. */
    private fun split(pcm: ByteArray): List<ByteArray> {
        if (pcm.isEmpty()) return emptyList()
        val out = ArrayList<ByteArray>(pcm.size / frameBytes + 1)
        var off = 0
        while (off < pcm.size) {
            val n = minOf(frameBytes - carryLen, pcm.size - off)
            pcm.copyInto(carry, carryLen, off, off + n)
            carryLen += n
            off += n
            if (carryLen == frameBytes) {
                out += carry
                framesOut++
                // Cấp buffer mới thay vì dùng lại: frame đã trả ra ngoài nên không được ghi đè.
                carry = ByteArray(frameBytes)
                carryLen = 0
            }
        }
        return out
    }

    companion object {
        /** Tần số model ASR nhận — bằng `SAMPLE_RATE` của Protocol.kt. */
        const val OUT_RATE = 16_000

        /** 20 ms ở 16 kHz = 320 mẫu, đúng `SAMPLES_PER_FRAME` của Protocol.kt. */
        const val FRAME_SAMPLES = 320

        /**
         * Trần kênh chấp nhận. libwebrtc chỉ trả 1 hoặc 2 cho track audio; nhiều hơn là bất
         * thường nên từ chối sớm thay vì downmix một thứ không hiểu.
         */
        const val MAX_CHANNELS = 2
    }
}
