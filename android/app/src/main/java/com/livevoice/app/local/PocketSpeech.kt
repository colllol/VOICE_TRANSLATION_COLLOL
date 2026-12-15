package com.livevoice.app.local

import android.content.Context
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The native voice embedding lives only as long as this preview or translation session. */
internal class PocketSpeech private constructor(context: Context, pcm: ShortArray) {
    private val reference = FloatArray(pcm.size) { pcm[it] / 32768f }
    private val engine = OfflineTts(context.assets, OfflineTtsConfig(model = OfflineTtsModelConfig(
        numThreads = 3,
        pocket = OfflineTtsPocketModelConfig(
            lmFlow = "pocket/lm_flow.int8.onnx", lmMain = "pocket/lm_main.int8.onnx",
            encoder = "pocket/encoder.onnx", decoder = "pocket/decoder.int8.onnx",
            textConditioner = "pocket/text_conditioner.onnx", vocabJson = "pocket/vocab.json",
            tokenScoresJson = "pocket/token_scores.json", voiceEmbeddingCacheCapacity = 1,
        ),
    )))

    suspend fun generate(text: String): ShortArray {
        require(text.isNotBlank() && text.length <= MAX_CHARS)
        val job = currentCoroutineContext()
        job.ensureActive()
        // Do not pass a Kotlin lambda to sherpa-onnx 1.13.0's JNI callback on Android:
        // its native bridge looks up `invoke(float[])` on the generated lambda class,
        // while Kotlin emits the erased Function1 bridge differently. Android aborts with
        // `JNI DETECTED ERROR ... no non-static method ... invoke([F)`. A synchronous
        // generation still has cancellation gates before and after the native call; the
        // JNI callback is not safe enough to use for mid-call cancellation.
        val audio = engine.generateWithConfig(text, GenerationConfig(
            referenceAudio = reference, referenceSampleRate = PersonalVoice.RATE, numSteps = 5,
            // Experimental, opt-in voice only. Keep preview and translation generation identical.
            extra = mapOf("seed" to "42", "temperature" to "0.3"),
        ))
        job.ensureActive()
        check(audio.sampleRate == PersonalVoice.RATE && audio.samples.isNotEmpty())
        check(audio.samples.any { kotlin.math.abs(it) > 0.002f })
        return ShortArray(audio.samples.size) { (audio.samples[it].coerceIn(-1f, 1f) * 32767).toInt().toShort() }
    }

    companion object {
        private val exclusive = Mutex()

        private const val MAX_CHARS = 300

        // Keep one queue entry per translation, even when it needs several native calls.
        fun chunks(text: String): Sequence<String> = sequence {
            var start = 0
            while (start < text.length) {
                while (start < text.length && text[start].isWhitespace()) start++
                if (start == text.length) break
                var end = start + minOf(MAX_CHARS, text.length - start)
                if (end < text.length && !text[end].isWhitespace()) {
                    val space = (end - 1 downTo start).firstOrNull { text[it].isWhitespace() }
                    if (space != null) end = space
                    else if (text[end - 1].isHighSurrogate() && text[end].isLowSurrogate()) end--
                }
                yield(text.substring(start, end).trimEnd())
                start = end
            }
        }

        // Cancellation must never release a JNI pointer while generation is still running.
        suspend fun <T> use(context: Context, pcm: ShortArray, block: suspend PocketSpeech.() -> T): T =
            withContext(Dispatchers.Default) {
                exclusive.withLock {
                    require(PersonalVoice.usable(pcm))
                    val speech = PocketSpeech(context, pcm)
                    try {
                        ensureActive()
                        speech.block()
                    } finally {
                        speech.reference.fill(0f)
                        speech.engine.release()
                    }
                }
            }
    }
}
