package com.livevoice.app.local

import android.content.Context
import com.k2fsa.sherpa.onnx.GenerationConfig
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** One native engine at a time, shared policy for preview and live translation. */
internal object NeuralVoice {
    private val exclusive = Mutex()

    private fun config(context: Context, lang: String): OfflineTtsConfig {
        val chinese = lang == "zh"
        val dir = OfflineAssets.prepare(context, if (chinese) "zh" else "super")
        fun path(name: String) = dir.resolve(name).absolutePath
        val model = OfflineTtsModelConfig(numThreads = 3)
        if (chinese) {
            model.vits = OfflineTtsVitsModelConfig(model = path("model.int8.onnx"),
                tokens = path("tokens.txt"), lexicon = path("lexicon.txt"))
            return OfflineTtsConfig(model = model, ruleFsts = listOf("number", "date", "phone")
                .joinToString(",") { path("$it.fst") })
        }
        model.supertonic = OfflineTtsSupertonicModelConfig(
            durationPredictor = path("duration_predictor.int8.onnx"),
            textEncoder = path("text_encoder.int8.onnx"),
            vectorEstimator = path("vector_estimator.int8.onnx"),
            vocoder = path("vocoder.int8.onnx"), ttsJson = path("tts.json"),
            unicodeIndexer = path("unicode_indexer.bin"), voiceStyle = path("voice.bin"),
        )
        return OfflineTtsConfig(model = model)
    }

    suspend fun use(context: Context, lang: String, profile: SpeechProfile,
                    block: suspend (suspend (String) -> ShortArray) -> Unit) = withContext(Dispatchers.Default) {
        exclusive.withLock {
            val config = config(context, lang)
            ensureActive()
            val engine = OfflineTts(config = config)
            try {
                block { text ->
                    currentCoroutineContext().ensureActive()
                    val audio = engine.generateWithConfig(text, GenerationConfig(
                        speed = profile.rate / 100f, extra = mapOf("lang" to lang)))
                    currentCoroutineContext().ensureActive()
                    check(audio.sampleRate == 44100 && audio.samples.any { kotlin.math.abs(it) > .002f })
                    ShortArray(audio.samples.size) { (audio.samples[it].coerceIn(-1f, 1f) * 32767).toInt().toShort() }
                }
            } finally { engine.release() }
        }
    }
}
