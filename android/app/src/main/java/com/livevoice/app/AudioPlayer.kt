package com.livevoice.app

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import java.util.concurrent.LinkedBlockingQueue

/**
 * Hàng đợi phát PCM16 mono tuần tự qua AudioTrack.
 *
 * Mỗi chunk tạo một AudioTrack với sampleRate riêng (engine có thể trả 24 kHz cho
 * tone-tts hoặc frog voice), ghi blocking rồi giải phóng. Một luồng worker duy nhất
 * đảm bảo không chồng tiếng.
 */
class AudioPlayer {

    private data class Clip(val pcm: ByteArray, val sampleRate: Int)

    private val queue = LinkedBlockingQueue<Clip>()
    @Volatile private var running = false
    private var worker: Thread? = null

    fun start() {
        if (running) return
        running = true
        worker = Thread({ runLoop() }, "lv-audio-player").apply {
            priority = Thread.NORM_PRIORITY + 1
            start()
        }
    }

    fun enqueue(pcm: ByteArray, sampleRate: Int) {
        if (!running) return
        queue.offer(Clip(pcm, if (sampleRate in 8000..48000) sampleRate else SAMPLE_RATE))
    }

    fun stop() {
        running = false
        worker?.interrupt()
        worker = null
        queue.clear()
    }

    private fun runLoop() {
        while (running) {
            val clip = try {
                queue.take()
            } catch (_: InterruptedException) {
                break
            }
            try {
                playClip(clip)
            } catch (t: Throwable) {
                Log.w(TAG, "phát chunk lỗi: ${t.message}")
            }
        }
    }

    private fun playClip(clip: Clip) {
        if (clip.pcm.isEmpty()) return
        val minBuf = AudioTrack.getMinBufferSize(
            clip.sampleRate,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val bufferSize = if (minBuf > 0) maxOf(minBuf, clip.pcm.size) else clip.pcm.size
        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(clip.sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(bufferSize)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        try {
            track.play()
            var offset = 0
            while (running && offset < clip.pcm.size) {
                val written = track.write(clip.pcm, offset, clip.pcm.size - offset, AudioTrack.WRITE_BLOCKING)
                if (written <= 0) break
                offset += written
            }
            // Đợi phần còn lại trong buffer phát hết trước khi giải phóng
            track.stop()
        } finally {
            track.release()
        }
    }

    companion object {
        private const val TAG = "LiveVoice/Player"
    }
}
