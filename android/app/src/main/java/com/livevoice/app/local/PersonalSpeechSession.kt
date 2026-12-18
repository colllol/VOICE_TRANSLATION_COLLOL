package com.livevoice.app.local

import android.content.Context
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

/** Bounded FIFO. Only audible playback (plus its tail), not model inference, gates the mic. */
internal class PersonalSpeechSession(
    context: Context,
    pcm: ShortArray?,
    lang: String = "en",
    separate: Boolean = false,
    private val onStart: (Int) -> Unit,
    private val onFailure: () -> Unit,
) {
    private data class Phrase(val text: String, val queuedAt: Long)
    private val scope = CoroutineScope(Dispatchers.Default)
    private val queue = Channel<Phrase>(2)
    @Volatile private var blockUntil = 0L

    init {
        scope.launch {
            try {
                val profile = SpeechProfile.load(context, lang)
                suspend fun consume(generate: suspend (String) -> ShortArray) {
                    for (phrase in queue) {
                        for ((index, part) in PocketSpeech.chunks(phrase.text).withIndex()) {
                            val audio = generate(part)
                            try {
                                VoiceAudio.play(audio, profile.volume / 100f,
                                    if (pcm == null) 44100 else PersonalVoice.RATE, separate,
                                    pitch = if (pcm == null) profile.pitch else 100) {
                                    blockUntil = Long.MAX_VALUE
                                    if (index == 0) onStart((SystemClock.elapsedRealtime() - phrase.queuedAt).toInt())
                                }
                            } finally {
                                blockUntil = SystemClock.elapsedRealtime() + 240
                                audio.fill(0)
                            }
                        }
                        if (pcm == null) kotlinx.coroutines.delay(profile.pauseAfter(phrase.text))
                    }
                }
                if (pcm != null) PocketSpeech.use(context, pcm) { consume(::generate) }
                else NeuralVoice.use(context, lang, profile, ::consume)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ensureActive()
                onFailure()
            } catch (_: LinkageError) {
                ensureActive()
                onFailure()
            } finally {
                queue.cancel()
                pcm?.fill(0)
            }
        }
    }

    fun speak(text: String) = queue.trySend(Phrase(text, SystemClock.elapsedRealtime())).isSuccess
    fun blocksMic() = SystemClock.elapsedRealtime() < blockUntil
    fun close() {
        scope.cancel()
        queue.cancel()
    }
}