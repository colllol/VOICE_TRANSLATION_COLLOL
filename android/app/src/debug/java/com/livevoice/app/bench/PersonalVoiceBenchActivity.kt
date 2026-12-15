package com.livevoice.app.bench

import android.app.Activity
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import com.livevoice.app.asr.AsrModels
import com.livevoice.app.asr.WhisperAsr
import com.livevoice.app.local.OnDevicePipeline
import com.livevoice.app.local.PersonalVoice
import com.livevoice.app.local.PocketSpeech
import com.livevoice.app.local.VoiceAudio
import kotlinx.coroutines.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/** Debug only: two synthetic fixtures staged by run-as, no mic, speaker or user profile. */
class PersonalVoiceBenchActivity : Activity() {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val inputs = listOf("a", "b").map { File(cacheDir, "lv-test-$it.pcm") }
        if (!VoiceAudio.idle() || inputs.any { it.length() != 2L * PersonalVoice.COUNT } ||
            !running.compareAndSet(false, true)) {
            finish()
            return
        }
        scope.launch {
            try {
                withContext(Dispatchers.Default) { runTest(inputs) }
                Log.i(TAG, "END ok")
            } catch (e: Exception) {
                Log.e(TAG, "END failed ${e.javaClass.simpleName} at ${e.stackTrace.firstOrNull()}")
            } catch (e: LinkageError) {
                Log.e(TAG, "END linkage ${e.javaClass.simpleName}")
            } finally {
                inputs.forEach { it.delete() }
                running.set(false)
                finish()
            }
        }
    }

    private suspend fun runTest(inputs: List<File>) {
        val output = mutableListOf<ShortArray>()
        for ((index, file) in inputs.withIndex()) {
            val pcm = ShortArray(PersonalVoice.COUNT)
            ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(pcm)
            check(PersonalVoice.usable(pcm))
            Log.i(TAG, "BEGIN sample=$index")
            val start = SystemClock.elapsedRealtime()
            PocketSpeech.use(applicationContext, pcm) {
                Log.i(TAG, "loadMs=${SystemClock.elapsedRealtime() - start}")
                val texts = if (index == 0) listOf(PHRASE, "Please open the window.") else listOf(PHRASE)
                for (text in texts) {
                    val t = SystemClock.elapsedRealtime()
                    val audio = generate(text)
                    val ms = SystemClock.elapsedRealtime() - t
                    val rms = sqrt(audio.sumOf { it.toDouble() * it } / audio.size)
                    check(rms > 20 && !pcm.contentEquals(audio) && output.none { it.contentEquals(audio) })
                    output.add(audio)
                    Log.i(TAG, "sample=$index synthMs=$ms durationMs=${audio.size * 1000L / PersonalVoice.RATE} rms=${rms.toInt()}")
                }
            }
        }
        // Independent content check: recognize only the newly generated fixed test sentences.
        val model = AsrModels.resolve(OnDevicePipeline.asrDir(filesDir), "en") ?: return
        WhisperAsr(model.path).use { asr ->
            if (asr.load()) for (audio in output) {
                currentCoroutineContext().ensureActive()
                val at16k = FloatArray(audio.size * 2 / 3) { audio[it * 3 / 2] / 32768f }
                val result = asr.transcribe(at16k, language = "en")
                Log.i(TAG, "asr=${result.take(100)}")
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private companion object {
        const val TAG = "LVPersonalTest"
        const val PHRASE = "The train leaves at nine tomorrow morning."
        val running = AtomicBoolean()
    }
}
