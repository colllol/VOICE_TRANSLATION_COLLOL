package com.livevoice.app.asr

/**
 * Cắt luồng audio liên tục thành từng câu để đưa vào ASR.
 *
 * Vì sao phải có lớp này: whisper.cpp chỉ nhận **một đoạn** audio và trả về một chuỗi.
 * Đưa cả phiên 30 phút vào là không thể (bộ nhớ, độ trễ), còn cắt theo từng frame 20 ms
 * thì mỗi câu chỉ có 20 ms ngữ cảnh — model sẽ đoán bừa. Nên cần biết "câu này bắt đầu và
 * kết thúc ở đâu" từ tín hiệu VAD.
 *
 * Quy tắc:
 * - Bắt đầu câu khi gặp frame có tiếng nói, và **giữ lại [preRollMs] trước đó** — người nói
 *   thường vào tiếng đột ngột, cắt đúng chỗ VAD bật sẽ mất phụ âm đầu ("hình ảnh" → "ình ảnh").
 * - Kết thúc câu khi im lặng liên tục [silenceHangoverMs] — ngắn hơn thì cắt giữa từ, dài hơn
 *   thì độ trễ chờ tăng mà không thêm thông tin.
 * - Câu ngắn hơn [minSpeechMs] bị **bỏ** (tiếng ho, va chạm bàn, tiếng gõ phím) và đếm vào
 *   [droppedCount] để chẩn đoán, không im lặng nuốt.
 * - Câu dài hơn [maxUtteranceMs] bị **cắt cưỡng bức** — thà mất một chỗ ngắt còn hơn để RTF
 *   trôi vô hạn và bộ nhớ phình.
 *
 * Thuần Kotlin, không phụ thuộc Android: test chạy trên JVM. Không thread-safe — dùng từ một
 * luồng thu duy nhất.
 *
 * @param sampleRate tần số lấy mẫu, phải khớp với audio thật (app dùng 16 kHz).
 */
class UtteranceSegmenter(
    private val sampleRate: Int = 16_000,
    private val minSpeechMs: Int = 200,
    private val silenceHangoverMs: Int = 480,
    private val maxUtteranceMs: Int = 12_000,
    private val preRollMs: Int = 200,
) {
    init {
        require(sampleRate > 0) { "sampleRate phải > 0" }
        require(preRollMs >= 0) { "preRollMs không âm" }
        require(maxUtteranceMs > minSpeechMs) { "maxUtteranceMs phải lớn hơn minSpeechMs" }
    }

    private val preRollCapacity = samples(preRollMs)
    private val maxSamples = samples(maxUtteranceMs)
    private val minSpeechSamples = samples(minSpeechMs)
    private val hangoverSamples = maxOf(samples(silenceHangoverMs), 1)

    /** Frame im lặng gần nhất, giữ tối đa [preRollCapacity] mẫu, cũ nhất ở đầu. */
    private val preRoll = ArrayDeque<FloatArray>()
    private var preRollSize = 0

    /** Frame của câu đang gom; null = chưa có câu nào. */
    private var current: MutableList<FloatArray>? = null
    private var currentSize = 0
    private var speechSamples = 0
    private var trailingSilence = 0

    /** Số câu bị bỏ vì quá ngắn — đọc được từ ngoài để log lúc dừng phiên. */
    var droppedCount: Int = 0
        private set

    /** Số mẫu đang gom trong câu hiện tại (0 nếu chưa có câu). */
    val pendingSamples: Int get() = currentSize

    /**
     * Nạp một frame.
     *
     * @param frame mẫu float32 mono, biên độ [-1, 1]
     * @param vad true nếu frame có tiếng nói
     * @return câu hoàn chỉnh, hoặc null nếu chưa chốt được câu nào
     */
    fun accept(frame: FloatArray, vad: Boolean): FloatArray? {
        if (frame.isEmpty()) return null

        // Sao chép frame trước khi giữ lại. Người gọi **tái dùng** một mảng float cho mọi
        // frame (50 lần/giây) để tránh cấp phát; nếu ở đây chỉ lưu tham chiếu thì mọi frame
        // trong câu sẽ trỏ về cùng một mảng và sau khi câu kết thúc, toàn bộ nội dung là bản
        // sao của frame im lặng cuối cùng — whisper nhận toàn số 0, trả "[BLANK_AUDIO]"/"you"
        // trong khi log vẫn ghi "câu 3840 ms" trông hoàn toàn hợp lý.
        val own = frame.copyOf()

        val active = current
        if (active == null) {
            if (!vad) {
                pushPreRoll(own)
                return null
            }
            // Bắt đầu câu mới: lấy cả phần đuôi im lặng trước đó làm pre-roll.
            val fresh = ArrayList<FloatArray>(preRoll.size + 1)
            for (f in preRoll) {
                fresh.add(f)
                currentSize += f.size
            }
            preRoll.clear()
            preRollSize = 0
            fresh.add(own)
            currentSize += own.size
            current = fresh
            speechSamples = own.size
            trailingSilence = 0
            return maybeCut()
        }

        active.add(own)
        currentSize += own.size
        if (vad) {
            speechSamples += own.size
            trailingSilence = 0
        } else {
            trailingSilence += own.size
        }
        return maybeCut()
    }

    /**
     * Chốt câu đang dở (gọi khi dừng thu). Trả null nếu câu quá ngắn hoặc không có gì.
     * Khác [accept]: ở đây **không** cắt thêm, vì phiên đã kết thúc nên không có frame sau.
     */
    fun flush(): FloatArray? {
        val active = current ?: return null
        val speech = speechSamples
        reset()
        if (speech < minSpeechSamples) {
            droppedCount++
            return null
        }
        return concat(active)
    }

    /** Xoá toàn bộ trạng thái, giữ nguyên [droppedCount]. */
    fun reset() {
        current = null
        currentSize = 0
        speechSamples = 0
        trailingSilence = 0
        preRoll.clear()
        preRollSize = 0
    }

    private fun maybeCut(): FloatArray? {
        val active = current ?: return null
        val forced = currentSize >= maxSamples
        val finished = trailingSilence >= hangoverSamples
        if (!forced && !finished) return null

        val speech = speechSamples
        val utterance = concat(active)
        reset()
        if (speech < minSpeechSamples) {
            droppedCount++
            return null
        }
        return utterance
    }

    private fun pushPreRoll(frame: FloatArray) {
        if (preRollCapacity == 0) return
        preRoll.addLast(frame)
        preRollSize += frame.size
        while (preRollSize > preRollCapacity && preRoll.isNotEmpty()) {
            val removed = preRoll.removeFirst()
            preRollSize -= removed.size
        }
    }

    private fun concat(frames: List<FloatArray>): FloatArray {
        var total = 0
        for (f in frames) total += f.size
        val out = FloatArray(total)
        var offset = 0
        for (f in frames) {
            System.arraycopy(f, 0, out, offset, f.size)
            offset += f.size
        }
        return out
    }

    private fun samples(ms: Int): Int = sampleRate / 1000 * ms
}
