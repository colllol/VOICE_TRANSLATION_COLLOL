package com.livevoice.app.call

import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import org.webrtc.AudioTrack
import org.webrtc.AudioTrackSink

/**
 * Lấy PCM của **đúng một** track remote (`org.webrtc.AudioTrack`) để đưa vào ASR on-device.
 *
 * Vì sao `addSink` chứ không phải `AudioRecord`: `onData` trả PCM **sau giải mã + sau jitter
 * buffer** của track đó, nên đây là tiếng của người kia và chỉ của người kia — không phụ thuộc
 * loa/tai nghe, và **không** bao giờ chứa tiếng do chính app phát ra (TTS, AudioPlayer). Nhờ vậy
 * app không tự dịch lại lời mình, không cần lọc theo UID như đường playback-capture
 * (`AudioPlaybackCaptureConfiguration.excludeUid`). Xem docs/WEBRTC-DECISION.md §2 và §5 R1.
 *
 * Quy ước luồng:
 * - [onData] chạy trên **audio thread của WebRTC**: chỉ copy ByteBuffer ngay trong callback
 *   (buffer chỉ hợp lệ trong lời gọi) rồi xếp hàng. Không downmix, không hạ tần số, không log
 *   — mọi thứ nặng nằm ở luồng của bên gọi [take].
 * - [take] / [recycle] dùng ở **một** luồng đọc (service dùng `lv-audio-capture`), nơi chạy
 *   [PcmResampler] + `UtteranceSegmenter`.
 * - Hàng đợi có biên: ASR chậm hơn thời gian thực thì bỏ **block cũ nhất** và đếm vào
 *   [droppedBlocks], không để độ trễ trôi vô hạn.
 *
 * **Không** dispose track: `AudioTrack` thuộc `CallSession`/`CallController`, lớp này chỉ
 * `addSink`/`removeSink` trên đó. Dispose ở đây sẽ làm track của bên gọi chết theo.
 */
class RemoteAudioSink(
    queueBlocks: Int = QUEUE_BLOCKS,
) : AudioTrackSink {

    /** Một block PCM thô của track remote, kèm đúng cấu hình mà WebRTC báo cho block đó. */
    class Block(
        val pcm: ByteArray,
        val bytes: Int,
        val sampleRate: Int,
        val channels: Int,
    )

    private val queue = ArrayBlockingQueue<Block>(queueBlocks)

    /** Buffer dùng lại: cấp phát trong audio callback sẽ tạo rác và gây rớt tiếng. */
    private val pool = ConcurrentLinkedQueue<ByteArray>()

    private val trackLock = Any()
    private var track: AudioTrack? = null

    @Volatile
    var isAttached: Boolean = false
        private set

    /** Số block bị bỏ vì hàng đợi đầy — chỉ tăng khi ASR chậm hơn thời gian thực. */
    @Volatile
    var droppedBlocks: Long = 0
        private set

    /** Tổng byte PCM đã nhận — 0 nghĩa là chưa có tiếng nào từ track remote. */
    @Volatile
    var receivedBytes: Long = 0
        private set

    /** Số block bị bỏ vì không phải 16-bit (libwebrtc luôn trả 16-bit; khác là bất thường). */
    @Volatile
    var wrongFormatBlocks: Long = 0
        private set

    // ----------------------------------------------------------- gắn / gỡ

    /**
     * Gắn sink vào [audioTrack] (gỡ sink cũ nếu có). Gọi được từ bất kỳ luồng nào.
     *
     * Gọi lại với **cùng** track là no-op, nên bên gọi cứ gọi ở mỗi lần nhận
     * `onRemoteAudioTrack` mà không sợ gắn trùng.
     */
    fun attach(audioTrack: AudioTrack) {
        synchronized(trackLock) {
            if (track === audioTrack) return
            detachLocked()
            track = audioTrack
            audioTrack.addSink(this)
            isAttached = true
        }
        Log.i(TAG, "gắn sink vào track remote ${audioTrack.id()}")
    }

    /** Gỡ sink khỏi track hiện tại. **Không** dispose track. */
    fun detach() {
        synchronized(trackLock) { detachLocked() }
    }

    private fun detachLocked() {
        val current = track ?: return
        track = null
        isAttached = false
        // removeSink có thể chạy trong khi một callback đang bay; onData sau đó chỉ xếp hàng
        // vào queue đã/đang bị dọn nên vô hại.
        runCatching { current.removeSink(this) }
            .onFailure { Log.w(TAG, "removeSink lỗi: ${it.message}") }
        Log.i(TAG, "gỡ sink khỏi track remote ${current.id()}")
    }

    /** Gỡ sink và bỏ mọi block còn trong hàng đợi. Không dispose track. */
    fun close() {
        detach()
        queue.clear()
        pool.clear()
    }

    // ------------------------------------------------------------- audio ----

    /**
     * Callback của WebRTC — **audio thread**, phải trả về thật nhanh.
     *
     * `audioData` chỉ hợp lệ trong lời gọi này nên copy ngay; không giữ `ByteBuffer` ra ngoài.
     */
    override fun onData(
        audioData: ByteBuffer,
        bitsPerSample: Int,
        sampleRate: Int,
        numberOfChannels: Int,
        numberOfFrames: Int,
        captureTimeNs: Long,
    ) {
        if (bitsPerSample != BITS_PER_SAMPLE) {
            wrongFormatBlocks++
            return
        }
        if (sampleRate <= 0 || numberOfChannels <= 0 || numberOfFrames <= 0) return

        val expected = numberOfFrames * numberOfChannels * (bitsPerSample / 8)
        val src = audioData.duplicate()
        if (src.remaining() < expected) {
            // Một số bản dựng đẩy buffer đã ở cuối (position == limit). Đưa về đầu rồi đọc;
            // vẫn chỉ đọc tối đa `expected` byte nên không bao giờ vượt dữ liệu thật.
            src.clear()
        }
        val n = minOf(src.remaining(), expected)
        if (n <= 0) return

        val buffer = borrow(n)
        src.get(buffer, 0, n)

        val block = Block(buffer, n, sampleRate, numberOfChannels)
        if (!queue.offer(block)) {
            // Đầy: bỏ block CŨ nhất để ASR luôn làm việc với tiếng mới nhất.
            queue.poll()?.let { recycle(it.pcm) }
            droppedBlocks++
            if (!queue.offer(block)) {
                recycle(buffer)
                return
            }
        }
        receivedBytes += n
    }

    /** Lấy block kế tiếp, chờ tối đa [timeoutMs]. `null` khi hết giờ hoặc bị ngắt. */
    fun take(timeoutMs: Long): Block? = try {
        queue.poll(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: InterruptedException) {
        // Giữ cờ ngắt để vòng lặp của service thấy `capturing == false` và thoát.
        Thread.currentThread().interrupt()
        null
    }

    /** Trả buffer về pool sau khi đã dùng xong. */
    fun recycle(pcm: ByteArray) {
        if (pool.size < MAX_POOLED) pool.offer(pcm)
    }

    private fun borrow(minBytes: Int): ByteArray {
        while (true) {
            val cached = pool.poll() ?: return ByteArray(minBytes)
            if (cached.size >= minBytes) return cached
        }
    }

    companion object {
        private const val TAG = "LiveVoice/RemoteAudio"

        /** libwebrtc trả PCM 16-bit; giá trị khác là bất thường và không được đoán. */
        const val BITS_PER_SAMPLE = 16

        /** 200 block ≈ 2 s đệm ở 10 ms/block — đủ để không rớt khi ASR bận một câu dài. */
        const val QUEUE_BLOCKS = 200

        private const val MAX_POOLED = 64
    }
}

/**
 * Cầu nối **một chỗ** giữa bên tạo cuộc gọi và bên dịch.
 *
 * `CallController` sống trong UI còn [RemoteAudioSink] sống trong `TranslationService`; hai bên
 * không biết nhau và cũng không nên biết (task t4 không sửa `CallController`). Vì vậy track
 * remote được công bố ở đây, ở mức **tiến trình**:
 *
 * ```
 * // UI: trong CallController.Listener
 * override fun onRemoteAudioTrack(track: AudioTrack) = CallAudioHub.attach(track)
 * override fun onStateChanged(state: CallState) { if (state == CallState.IDLE) CallAudioHub.detach() }
 * ```
 *
 * Hai thứ tự đều đúng: service bật trước rồi track mới về ([attach] đẩy thẳng vào sink đang
 * chờ), hoặc track về trước rồi service bật ([bind] gắn ngay track đã giữ).
 */
object CallAudioHub {

    private val lock = Any()
    private var pending: AudioTrack? = null
    private var sink: RemoteAudioSink? = null

    /** UI gọi khi nhận được track remote (hoặc khi track đổi sau renegotiation). */
    fun attach(audioTrack: AudioTrack) {
        val target = synchronized(lock) {
            pending = audioTrack
            sink
        }
        target?.attach(audioTrack)
    }

    /** UI gọi khi cuộc gọi kết thúc: gỡ sink và quên track. */
    fun detach() {
        val target = synchronized(lock) {
            pending = null
            sink
        }
        target?.detach()
    }

    /** Service gọi khi bắt đầu nghe; nhận luôn track nếu UI đã công bố trước. */
    internal fun bind(target: RemoteAudioSink) {
        val existing = synchronized(lock) {
            sink = target
            pending
        }
        if (existing != null) target.attach(existing)
    }

    /** Service gọi khi dừng nghe. Track vẫn được giữ để phiên sau gắn lại mà không cần UI. */
    internal fun unbind(target: RemoteAudioSink) {
        synchronized(lock) {
            if (sink === target) sink = null
        }
    }

    /** Track đang chờ (null nếu UI chưa công bố) — chỉ để log. */
    internal fun currentTrack(): AudioTrack? = synchronized(lock) { pending }
}
