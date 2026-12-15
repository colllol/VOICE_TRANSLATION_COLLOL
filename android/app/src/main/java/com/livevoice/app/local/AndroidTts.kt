package com.livevoice.app.local

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * OD-4 — đọc bản dịch bằng TTS của hệ thống.
 *
 * Vì sao dùng TTS hệ thống thay vì model TTS riêng:
 *  - Mọi máy Android đều đã có engine TTS; thêm model (VITS/Piper) nghĩa là +60–200 MB
 *    và thêm một bộ inference nữa phải tự viết. Yêu cầu của dự án là **không phụ thuộc
 *    server** — TTS hệ thống thoả điều kiện đó khi engine có voice offline.
 *  - Rủi ro thật: nhiều engine (Google TTS) tải voice qua mạng. Vì vậy lớp này **ưu tiên
 *    voice offline** và trả về nhãn rõ ràng để UI nói đúng sự thật: đang đọc bằng voice
 *    offline, hay cần mạng mới đọc được.
 *
 * Không im lặng khi hỏng: [Readiness.message] luôn nói lý do (engine không khởi động,
 * thiếu gói ngôn ngữ, chỉ có voice cần mạng...).
 */
class AndroidTts(
    private val context: Context,
    /** Gọi trên thread của engine khi bắt đầu phát; tham số là độ trễ xếp hàng (ms). */
    private val onSpeakStarted: ((Int) -> Unit)? = null,
) {
    data class Readiness(
        val ok: Boolean,
        val label: String,
        val localeTag: String,
        val offline: Boolean,
        val message: String? = null,
        /** Package của engine đã nhận đọc; `null` = engine mặc định của hệ thống. */
        val engine: String? = null,
    )

    @Volatile
    var readiness: Readiness = Readiness(false, "", "", false, "chưa khởi tạo")
        private set

    @Volatile
    private var tts: TextToSpeech? = null

    /**
     * Engine đã bind, giữ theo package để tái dùng.
     *
     * Vì sao phải giữ nhiều engine cùng lúc: máy này cần hai engine cho hai chiều dịch —
     * engine mặc định (sherpa) chỉ có voice 'vi', engine Xiaomi chỉ có 'en'. Nếu mỗi lần
     * đổi chiều lại shutdown rồi bind lại thì MIUI đóng băng tiến trình engine và lần bind
     * sau không nhận onInit trong 12 s (đo 13:37:56, 13:51:15, 13:53:54). Giữ binding ấm
     * cho cả hai engine, chỉ đổi ngôn ngữ bằng setLanguage().
     */
    private val warmEngines = HashMap<String, TextToSpeech>()

    private val gate = PlaybackGate()
    fun blocksMic() = gate.blocked(SystemClock.elapsedRealtime())
    private var profile = SpeechProfile()
    private var nextPause = 0L
    @Volatile private var closed = false

    private fun enginePackages(): List<String> {
        val installed = context.packageManager.queryIntentServices(
            android.content.Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE), 0,
        ).mapNotNull { it.serviceInfo?.packageName }.distinct().filter { it != context.packageName }
        val default = android.provider.Settings.Secure.getString(
            context.contentResolver, android.provider.Settings.Secure.TTS_DEFAULT_SYNTH,
        )
        return installed.sortedByDescending { it == default }
    }

    /** Blocking: called from a worker. Keep bindings warm but reapply settings on every session. */
    fun open(langTag: String, timeoutMs: Long = 8_000): Readiness =
        configure(langTag, SpeechProfile.load(context, langTag), timeoutMs)

    internal fun configure(langTag: String, settings: SpeechProfile, timeoutMs: Long = 8_000): Readiness {
        val locale = localeFor(langTag)
        val tag = locale.toLanguageTag()
        val preferred = settings.voiceId.substringBefore(':')
        val packages = enginePackages().sortedByDescending { it == preferred }
        val options = mutableListOf<SpeechVoice>()
        for (pkg in packages) {
            val engine = bind(pkg, timeoutMs) ?: continue
            val voices = voicesOf(engine, pkg, locale)
            options.addAll(voices)
            // A default network voice must not hide an offline voice from another installed engine.
            val candidate = settings.pick(tag, voices) ?: continue
            if (candidate.id == settings.voiceId || (!candidate.network && settings.voiceId.isEmpty())) break
        }
        val chosen = settings.pick(tag, options)
            ?: return unavailable(tag, if (settings.offlineOnly) "Không tìm thấy giọng ngoại tuyến cho $tag."
                else "Không tìm thấy giọng đọc cho $tag.")
        val engine = warmEngines.getValue(chosen.engine)
        val voice = engine.voices?.firstOrNull { it.name == chosen.name && it.locale.toLanguageTag() == chosen.locale }
            ?: return unavailable(tag, "Giọng đã chọn không còn khả dụng.")
        if ((settings.offlineOnly && voice.isNetworkConnectionRequired) ||
            engine.setVoice(voice) != TextToSpeech.SUCCESS ||
            engine.setSpeechRate(settings.rate / 100f) != TextToSpeech.SUCCESS ||
            engine.setPitch(settings.pitch / 100f) != TextToSpeech.SUCCESS
        ) return unavailable(tag, "Không áp dụng được giọng đọc. Hãy chọn giọng khác.")
        val actual = engine.voice
        if (actual == null || actual.name != chosen.name || actual.locale.language != locale.language ||
            actual.isNetworkConnectionRequired != chosen.network
        ) return unavailable(tag, "Không xác nhận được giọng đã chọn. Hãy chọn giọng khác.")
        profile = settings
        tts = engine
        closed = false
        val fallback = settings.voiceId.isNotEmpty() && settings.voiceId != chosen.id
        val label = (if (fallback) "Thay thế: " else "") + "${chosen.name} · ${chosen.locale}" +
            (if (chosen.network) " · Cần mạng" else "")
        readiness = Readiness(true, label, tag, !chosen.network,
            if (chosen.network) "Giọng đọc cần Internet." else null, chosen.engine)
        return readiness
    }

    private fun unavailable(tag: String, reason: String): Readiness {
        readiness = Readiness(false, "", tag, false, reason)
        return readiness
    }

    /** Only the settings preview instance queries the full catalog. */
    internal fun catalog(lang: String): List<SpeechVoice> = enginePackages().flatMap { pkg ->
        val engine = bind(pkg, 4_000) ?: return@flatMap emptyList()
        voicesOf(engine, pkg, localeFor(lang))
    }.distinctBy { it.id }.sortedWith(compareBy<SpeechVoice> { it.network }.thenByDescending { it.quality })

    private fun voicesOf(engine: TextToSpeech, pkg: String, locale: Locale): List<SpeechVoice> = runCatching {
        engine.setLanguage(locale)
        engine.voices.orEmpty().filter {
            it.locale.language == locale.language &&
                TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED !in it.features.orEmpty()
        }.map { SpeechVoice(pkg, it.name, it.locale.toLanguageTag(), it.isNetworkConnectionRequired, it.quality) }
    }.getOrDefault(emptyList())

    private fun bind(pkg: String, timeoutMs: Long): TextToSpeech? {
        warmEngines[pkg]?.let { return it }
        val latch = CountDownLatch(1)
        var status = TextToSpeech.ERROR
        val engine = runCatching {
            TextToSpeech(context, { result -> status = result; latch.countDown() }, pkg)
        }.getOrNull() ?: return null
        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS) || status != TextToSpeech.SUCCESS) {
            runCatching { engine.shutdown() }
            return null
        }
        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                val latency = gate.started(utteranceId, SystemClock.elapsedRealtime()) ?: return
                onSpeakStarted?.invoke(latency.toInt())
            }

            override fun onDone(utteranceId: String?) = gate.finish(utteranceId, SystemClock.elapsedRealtime())
            override fun onStop(utteranceId: String?, interrupted: Boolean) = onDone(utteranceId)
            @Deprecated("chỉ engine cũ gọi")
            override fun onError(utteranceId: String?) = onError(utteranceId, -1)
            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId?.startsWith("lv-") == true) {
                    lastError = errorCode
                    Log.w(TAG, "TTS lỗi khi đọc (code=$errorCode)")
                }
                onDone(utteranceId)
            }
        })
        warmEngines[pkg] = engine
        return engine
    }

    @Volatile internal var lastError: Int? = null
        private set

    fun speak(text: String): Boolean = speak(text, separateFromCapture = false)

    /** STREAM_NOTIFICATION avoids replaying media into playback capture on the K70. */
    @Synchronized fun speak(text: String, separateFromCapture: Boolean): Boolean {
        val engine = tts ?: return false
        val trimmed = text.trim()
        if (!readiness.ok || closed || trimmed.isEmpty()) return false
        val id = "lv-${System.nanoTime()}"
        val params = Bundle().apply {
            putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, profile.volume / 100f)
            if (separateFromCapture) putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_NOTIFICATION)
        }
        val now = SystemClock.elapsedRealtime()
        val gap = if (gate.queued(now)) nextPause else 0L
        if (!gate.begin(id, now)) return false
        lastError = null
        val result = runCatching {
            if (gap > 0) engine.playSilentUtterance(gap, TextToSpeech.QUEUE_ADD, "gap-$id")
            engine.speak(trimmed, TextToSpeech.QUEUE_ADD, params, id)
        }.getOrDefault(TextToSpeech.ERROR)
        if (result != TextToSpeech.SUCCESS) {
            gate.finish(id, SystemClock.elapsedRealtime())
            return false
        }
        nextPause = profile.pauseAfter(trimmed)
        return true
    }

    @Synchronized fun stop() {
        gate.reset()
        nextPause = 0L
        runCatching { tts?.stop() }
    }

    fun close() {
        closed = true
        stop()
    }

    fun release() {
        close()
        warmEngines.values.forEach { engine -> runCatching { engine.shutdown() } }
        warmEngines.clear()
        tts = null
        unavailable(readiness.localeTag, "TTS đã đóng")
    }

    companion object {
        private const val TAG = "LiveVoice/Tts"

        private fun localeFor(langTag: String): Locale = when (langTag.lowercase().substringBefore('-')) {
            "vi" -> Locale.forLanguageTag("vi-VN")
            "en" -> Locale.US
            "zh" -> Locale.SIMPLIFIED_CHINESE
            "ja" -> Locale.JAPAN
            "ko" -> Locale.KOREA
            "fr" -> Locale.FRANCE
            "es" -> Locale.forLanguageTag("es-ES")
            else -> Locale.forLanguageTag(langTag)
        }
    }
}
