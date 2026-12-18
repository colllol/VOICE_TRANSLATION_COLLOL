package com.livevoice.app.local

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.SystemClock
import com.livevoice.app.ConnState
import com.livevoice.app.SessionBus
import com.livevoice.app.call.CallTranslation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal object VoiceAudio {
    private const val RATE = PersonalVoice.RATE
    private const val PCM = AudioFormat.ENCODING_PCM_16BIT

    fun idle() = !CallTranslation.inCall && when (SessionBus.state.value.conn) {
        ConnState.READY, ConnState.CONNECTING -> false
        else -> true
    }

    suspend fun record(context: Context, progress: (Int) -> Unit) = withContext(Dispatchers.IO) {
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            throw SecurityException("Microphone denied")
        }
        check(idle())
        val channel = AudioFormat.CHANNEL_IN_MONO
        val size = AudioRecord.getMinBufferSize(RATE, channel, PCM)
        check(size > 0)
        val input = AudioRecord(MediaRecorder.AudioSource.MIC, RATE, channel, PCM, maxOf(size * 2, RATE))
        val pcm = ShortArray(PersonalVoice.COUNT)
        try {
            check(input.state == AudioRecord.STATE_INITIALIZED)
            ensureActive()
            input.startRecording()
            check(input.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            val deadline = SystemClock.elapsedRealtime() + 8500
            var pos = 0
            while (pos < pcm.size) {
                ensureActive()
                check(idle() && SystemClock.elapsedRealtime() < deadline)
                val n = input.read(pcm, pos, minOf(960, pcm.size - pos), AudioRecord.READ_NON_BLOCKING)
                check(n >= 0)
                if (n == 0) delay(12) else {
                    pos += n
                    progress(pos)
                }
            }
            pcm
        } finally {
            try {
                if (input.recordingState == AudioRecord.RECORDSTATE_RECORDING) input.stop()
            } finally { input.release() }
        }
    }

    suspend fun play(pcm: ShortArray, volume: Float = 1f, sampleRate: Int = RATE,
                     separate: Boolean = false, pitch: Int = 100, onStart: () -> Unit = {}) = withContext(Dispatchers.IO) {
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(
                if (separate) AudioAttributes.USAGE_NOTIFICATION else AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(PCM).setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(pcm.size * 2).setTransferMode(AudioTrack.MODE_STATIC).build()
        try {
            check(track.write(pcm, 0, pcm.size) == pcm.size)
            check(track.setVolume(volume.coerceIn(0f, 1f)) == AudioTrack.SUCCESS)
            if (pitch != 100) {
                track.playbackParams = android.media.PlaybackParams().setPitch(pitch.coerceIn(80, 120) / 100f)
            }
            ensureActive()
            onStart()
            track.play()
            val deadline = SystemClock.elapsedRealtime() + pcm.size * 1000L / sampleRate + 2000
            while (track.playbackHeadPosition < pcm.size) {
                check(SystemClock.elapsedRealtime() < deadline)
                delay(20)
            }
        } finally { track.release() }
    }
}