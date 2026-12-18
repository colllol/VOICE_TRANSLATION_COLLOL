package com.livevoice.app.local

import android.content.Context
import androidx.core.content.edit

internal data class SpeechVoice(
    val engine: String,
    val name: String,
    val locale: String,
    val network: Boolean,
    val quality: Int,
) {
    val id get() = "$engine:$name"
    val language get() = locale.substringBefore('-')
}

/** One profile per output language. Only TTS parameters are persisted, never audio. */
internal data class SpeechProfile(
    val voiceId: String = "",
    val rate: Int = 95,
    val pitch: Int = 100,
    val volume: Int = 100,
    val pauses: Boolean = true,
    val offlineOnly: Boolean = true,
    val bundled: Boolean = true,
) {
    fun pick(locale: String, voices: List<SpeechVoice>): SpeechVoice? = voices
        .filter { it.language == locale.substringBefore('-') }
        // Losing a manual choice must not forward text to another online voice.
        .filter { !it.network || (!offlineOnly && (voiceId.isEmpty() || it.id == voiceId)) }
        .maxWithOrNull(compareBy<SpeechVoice> { it.id == voiceId }
            .thenBy { !it.network }.thenBy { it.locale == locale }.thenBy { it.quality })

    // Only insert a gap between consecutive queued phrases. Never split decimals or names.
    fun pauseAfter(text: String): Long {
        if (!pauses) return 0
        return when (text.trimEnd { it.isWhitespace() || it in "”’»）)\"" }.lastOrNull()) {
            '.', '?', '!', '。', '？', '！', '…' -> 190L
            ',', ';', ':', '，', '；', '：' -> 90L
            else -> 120L
        }
    }

    fun save(context: Context, lang: String) {
        prefs(context, lang).edit {
            putString("voice", voiceId)
            putInt("rate", rate)
            putInt("pitch", pitch)
            putInt("volume", volume)
            putBoolean("pauses", pauses)
            putBoolean("offline", offlineOnly)
            putBoolean("bundled", bundled)
        }
    }

    companion object {
        private fun prefs(context: Context, lang: String) =
            context.getSharedPreferences("lv_speech_${lang.substringBefore('-').lowercase()}", Context.MODE_PRIVATE)

        fun load(context: Context, lang: String): SpeechProfile = with(prefs(context, lang)) {
            SpeechProfile(
                voiceId = getString("voice", null).orEmpty(),
                rate = getInt("rate", 95).coerceIn(70, 150),
                pitch = getInt("pitch", 100).coerceIn(80, 120),
                volume = getInt("volume", 100).coerceIn(10, 100),
                pauses = getBoolean("pauses", true),
                offlineOnly = getBoolean("offline", true),
                bundled = getBoolean("bundled", getString("voice", null).isNullOrBlank()),
            )
        }
    }
}