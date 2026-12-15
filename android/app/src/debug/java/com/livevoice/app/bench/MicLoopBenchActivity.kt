package com.livevoice.app.bench

import android.app.Activity
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.livevoice.app.asr.PcmFrames
import com.livevoice.app.asr.UtteranceSegmenter
import com.livevoice.app.local.GlossaryStore
import com.livevoice.app.local.OnDevicePipeline
import com.livevoice.app.mt.MtTranslator
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/**
 * Chạy vòng **loa → không khí → micro** trên chính máy, để chứng minh đường thu tiếng thật.
 *
 * Vì sao cần: mọi số ở `LocalBenchActivity` đều đọc WAV từ bộ nhớ, tức chưa đi qua
 * `AudioRecord`. Đường thu mic mới là chỗ dễ hỏng nhất trên Android (nguồn thu bị chặn,
 * AEC của MIUI nuốt tiếng loa, sample rate không khớp) và **không** thể suy ra từ việc
 * đọc file chạy đúng.
 *
 * Cách làm: phát WAV ra loa bằng [AudioTrack] ở mức âm lượng tối đa, **đồng thời** thu bằng
 * [AudioRecord] đúng cấu hình service dùng (16 kHz mono PCM16, nguồn `MIC` để không bị AEC
 * khử mất tiếng loa), rồi chạy phần còn lại của đường local trên **bản ghi được**:
 *
 *   mic → PCM16 640 B → [PcmFrames.hasSpeech] → [UtteranceSegmenter] → [OnDevicePipeline]
 *
 * Đây là kiểm chứng âm học, không phải kiểm chứng chất lượng: phòng ồn, loa điện thoại và
 * khoảng cách đều làm số xấu hơn nói trực tiếp. Nếu ra chữ đúng thì đường thu **chạy**;
 * chất lượng vẫn phải lấy từ §9/§10.
 *
 *   adb shell am start -W -n com.livevoice.app/.bench.MicLoopBenchActivity \
 *     --es wavdir <thư mục wav trong files/> --es src vi --es tgt en --es out micloop.json
 */
class MicLoopBenchActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val wavDir = intent.getStringExtra("wavdir")
        val src = intent.getStringExtra("src") ?: "vi"
        val tgt = intent.getStringExtra("tgt") ?: "en"
        val outName = intent.getStringExtra("out") ?: "micloop.json"
        val tailMs = intent.getIntExtra("tail_ms", 1200)
        val asrModel = intent.getStringExtra("asr_model")
        val modelDir = OnDevicePipeline.asrDir(filesDir)
        val mtRoot = MtTranslator.rootDir(filesDir)

        if (wavDir == null) {
            Log.e(TAG, "thiếu --es wavdir")
            finish()
            return
        }

        val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val volumeBefore = am.getStreamVolume(AudioManager.STREAM_MUSIC)
        am.setStreamVolume(AudioManager.STREAM_MUSIC, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC), 0)

        val executor = Executors.newSingleThreadExecutor()
        executor.execute {
            val root = JSONObject()
            try {
                val wavs = File(wavDir).listFiles { f -> f.isFile && f.name.endsWith(".wav", true) }
                    ?.sortedBy { it.name } ?: emptyList()
                root.put("wavdir", wavDir)
                    .put("wav_count", wavs.size)
                    .put("src", src).put("tgt", tgt)
                    .put("tail_ms", tailMs)
                    .put("stream_volume", am.getStreamVolume(AudioManager.STREAM_MUSIC))

                // Nạp glossary giống hệt service: nếu harness không nạp thì số đo được là của
                // một pipeline khác với pipeline người dùng chạy.
                val glossary = GlossaryStore.load(filesDir)
                val pipeline = OnDevicePipeline(modelDir, mtRoot, src, tgt, glossary, asrModel)
                val report = pipeline.load()
                root.put("load", JSONObject().put("asr_ok", report.asrOk)
                    .put("asr_model", report.asrModelId)
                    .put("asr_fallback", report.asrFallback)
                    .put("asr_model", report.asrModelId).put("mt_ok", report.mtOk))

                val runs = JSONArray()
                if (report.asrOk) {
                    for (wav in wavs) {
                        val e = JSONObject().put("file", wav.name)
                        try {
                            val pcm = WavReader.read(wav)
                            e.put("played_ms", pcm.size * 1000L / SAMPLE_RATE)
                            val t0 = SystemClock.elapsedRealtime()
                            val recorded = playAndRecord(pcm, tailMs)
                            e.put("elapsed_ms", SystemClock.elapsedRealtime() - t0)
                            // recorded là ByteArray PCM16: ms = (byte / 2) / rate * 1000.
                            e.put("recorded_ms", recorded.size / 2 * 1000L / SAMPLE_RATE)
                            e.put("peak", PcmFrames.peak(recorded))
                            val seg = segment(recorded)
                            e.put("frames", seg.frames)
                                .put("speech_frames", seg.speechFrames)
                                .put("dropped_short", seg.dropped)
                            val texts = JSONArray()
                            for (u in seg.utterances) {
                                val o = pipeline.process(u) ?: continue
                                texts.put(JSONObject().put("audio_ms", u.size * 1000L / SAMPLE_RATE)
                                    .put("text", o.sourceText)
                                    .put("raw", o.rawText)
                                    .put("glossary_fixes", o.glossaryFixes)
                                    .put("translated", o.translated ?: JSONObject.NULL)
                                    .put("asr_ms", o.asrMs).put("mt_ms", o.mtMs))
                            }
                            e.put("utterances", texts).put("utterance_count", texts.length())
                        } catch (t: Throwable) {
                            e.put("error", t.message ?: t::class.java.simpleName)
                        }
                        runs.put(e)
                        Log.i(TAG, "${wav.name} -> ${e.optJSONArray("utterances")?.toString()}")
                    }
                }
                pipeline.close()
                root.put("runs", runs)

                val out = File(filesDir, outName)
                out.writeText(root.toString(2))
                Log.i(TAG, "RESULT ${out.absolutePath}")
                Log.i(TAG, root.toString())
            } catch (t: Throwable) {
                Log.e(TAG, "mic loop lỗi: ${t.message}", t)
            } finally {
                am.setStreamVolume(AudioManager.STREAM_MUSIC, volumeBefore, 0)
                runOnUiThread { finish() }
            }
        }
    }

    private class Segmented(
        val utterances: List<FloatArray>,
        val frames: Int,
        val speechFrames: Int,
        val dropped: Int,
    )

    /** Cắt câu bằng đúng [PcmFrames] + [UtteranceSegmenter] mà service dùng. */
    private fun segment(pcm: ByteArray): Segmented {
        val segmenter = UtteranceSegmenter()
        val out = ArrayList<FloatArray>()
        val floats = FloatArray(FRAME_BYTES / 2)
        var offset = 0
        var frames = 0
        var speech = 0
        while (offset < pcm.size) {
            val n = minOf(FRAME_BYTES, pcm.size - offset)
            val vad = PcmFrames.hasSpeech(pcm, n, offset)
            if (vad) speech++
            PcmFrames.pcm16ToFloat(pcm, n, floats, offset)
            val frame = floats.copyOf(n / 2)
            segmenter.accept(frame, vad)?.let { out.add(it) }
            frames++
            offset += n
        }
        segmenter.flush()?.let { out.add(it) }
        return Segmented(out, frames, speech, segmenter.droppedCount)
    }

    /**
     * Phát [pcm] ra loa và thu lại bằng micro trong cùng khoảng thời gian.
     *
     * Thu ở nguồn `MIC` (không phải `VOICE_COMMUNICATION`) để không bị khử vọng: bộ AEC sẽ
     * coi chính tiếng loa là "vọng cần khử" và xoá sạch, làm bài đo thành vô nghĩa.
     */
    private fun playAndRecord(pcm: FloatArray, tailMs: Int): ByteArray {
        val totalSamples = pcm.size + tailMs * SAMPLE_RATE / 1000
        val recorded = ByteArray(totalSamples * 2)
        val recorder = createRecorder()

        val playBytes = ByteArray(pcm.size * 2)
        for (i in pcm.indices) {
            val s = (pcm[i] * 32767f).toInt().coerceIn(-32768, 32767)
            playBytes[i * 2] = (s and 0xFF).toByte()
            playBytes[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(FRAME_BYTES * 8)
            .build()

        recorder.startRecording()
        track.play()

        // Phát ở thread riêng: nếu phát và thu chung một vòng lặp thì mỗi lần `write` chặn
        // vòng lặp, thời gian thu bị kéo dài gấp ~2,8 lần thời gian phát và mọi số đo
        // timing trở nên vô nghĩa. Chia thread thì thu đúng nhịp thời gian thật.
        val player = Thread {
            var playOffset = 0
            while (playOffset < playBytes.size) {
                val n = track.write(playBytes, playOffset, minOf(FRAME_BYTES, playBytes.size - playOffset))
                if (n <= 0) break
                playOffset += n
            }
            runCatching { track.stop() }
        }
        player.start()

        var recOffset = 0
        while (recOffset < recorded.size) {
            val want = minOf(FRAME_BYTES, recorded.size - recOffset)
            val got = recorder.read(recorded, recOffset, want)
            if (got > 0) recOffset += got
        }
        player.join(2000)

        runCatching { track.stop() }
        track.release()
        runCatching { recorder.stop() }
        recorder.release()
        return recorded
    }

    private fun createRecorder(): AudioRecord {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        val buf = maxOf(minBuf, FRAME_BYTES * 8)
        // MIC thay vì VOICE_COMMUNICATION: nguồn sau bật AEC và sẽ xoá tiếng loa.
        val sources = intArrayOf(MediaRecorder.AudioSource.MIC, MediaRecorder.AudioSource.DEFAULT)
        for (src in sources) {
            val rec = try {
                AudioRecord(src, SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, buf)
            } catch (e: SecurityException) {
                throw IllegalStateException("Cần quyền micro để chạy kiểm tra", e)
            } catch (e: Exception) {
                null
            }
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                Log.i(TAG, "AudioRecord source=$src buf=$buf min=$minBuf")
                return rec
            }
            rec?.release()
        }
        throw IllegalStateException("không tạo được AudioRecord (thiếu RECORD_AUDIO?)")
    }

    companion object {
        private const val TAG = "MIC_LOOP"
        private const val SAMPLE_RATE = 16_000
        private const val FRAME_BYTES = 640
    }
}