package com.livevoice.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.ArrayBlockingQueue

/**
 * Hàng đợi phát PCM16 mono tuần tự qua AudioTrack.
 *
 * Giữ một AudioTrack xuyên suốt các gói cùng tần số. Mỗi lane có hàng đợi riêng
 * để hai câu đến cùng lúc không bị trộn từng đoạn ngắn vào nhau.
 */
class AudioPlayer {

    private data class Clip(val pcm: ByteArray, val sampleRate: Int)

    private val order = PcmOrder()
    private val queues = Array(2) { ArrayBlockingQueue<Clip>(128) }
    @Volatile private var running = false
    private var workers = emptyList<Thread>()

    @Synchronized
    fun resetStream() {
        order.clear()
        queues.forEach { it.clear() }
    }

    @Synchronized
    fun start() {
        if (running) return
        running = true
        workers = queues.mapIndexed { i, queue ->
            Thread({ runLoop(queue) }, "lv-player-$i").apply {
                priority = Thread.NORM_PRIORITY + 1
                start()
            }
        }
    }

    @Synchronized
    fun enqueue(pcm: ByteArray, sampleRate: Int, id: String = "", seq: Int = 0, last: Boolean = true) {
        if (!running || sampleRate !in 8000..48000 || pcm.size % 2 != 0) return
        if (!order.accept(id, seq, last) || pcm.isEmpty()) return
        val queue = queues[if (id.startsWith("out-")) 1 else 0]
        if (!queue.offer(Clip(pcm, sampleRate))) {
            order.drop(id)
            Log.w(TAG, "Hàng đợi đầy, bỏ phần còn lại thay vì trộn các câu")
        }
    }

    @Synchronized
    fun stop() {
        running = false
        workers.forEach { it.interrupt() }
        workers = emptyList()
        queues.forEach { it.clear() }
        order.clear()
    }

    private fun runLoop(queue: ArrayBlockingQueue<Clip>) {
        var track: AudioTrack? = null
        val thread = Thread.currentThread()
        try {
            while (running && !thread.isInterrupted) {
                val clip = queue.take()
                try {
                    if (track?.sampleRate != clip.sampleRate) {
                        track?.stop()
                        track?.release()
                        track = openTrack(clip.sampleRate)
                        track.play()
                    }
                    val output = checkNotNull(track)
                    var offset = 0
                    while (running && !thread.isInterrupted && offset < clip.pcm.size) {
                        // Giới hạn mỗi lần ghi để thao tác dừng không phải chờ hết câu dài.
                        val count = minOf(clip.sampleRate / 25 * 2, clip.pcm.size - offset)
                        val n = output.write(clip.pcm, offset, count, AudioTrack.WRITE_BLOCKING)
                        check(n > 0) { "AudioTrack.write=$n" }
                        offset += n
                    }
                } catch (e: RuntimeException) {
                    Log.w(TAG, "Phát giọng lỗi: ${e.message}")
                    track?.release()
                    track = null
                }
            }
        } catch (_: InterruptedException) {
            thread.interrupt()
        } finally {
            track?.let { t ->
                try { t.pause(); t.flush() } finally { t.release() }
            }
        }
    }

    private fun openTrack(rate: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(
            rate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        require(minBuf > 0) { "Tần số phát không hỗ trợ: $rate" }
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(maxOf(minBuf, rate / 25 * 2))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    companion object {
        private const val TAG = "LiveVoice/Player"
    }
}
