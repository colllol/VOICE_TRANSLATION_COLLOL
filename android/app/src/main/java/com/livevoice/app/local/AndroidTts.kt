package com.livevoice.app.local

import android.content.Context
import android.media.AudioManager
import android.os.Bundle
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import android.util.Log
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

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
     * Engine đã bind, giữ theo package để tái dùng ("" = engine mặc định).
     *
     * Vì sao phải giữ nhiều engine cùng lúc: máy này cần hai engine cho hai chiều dịch —
     * engine mặc định (sherpa) chỉ có voice 'vi', engine Xiaomi chỉ có 'en'. Nếu mỗi lần
     * đổi chiều lại shutdown rồi bind lại thì MIUI đóng băng tiến trình engine và lần bind
     * sau không nhận onInit trong 12 s (đo 13:37:56, 13:51:15, 13:53:54). Giữ binding ấm
     * cho cả hai engine, chỉ đổi ngôn ngữ bằng setLanguage().
     */
    private val warmEngines = HashMap<String, TextToSpeech>()

    private val enqueueAt = AtomicLong(0L)
    @Volatile
    private var currentUtterance: String = ""
    @Volatile
    private var closed = false

    /**
     * Khởi tạo engine và chọn voice cho [langTag] (`vi`, `en`, ...).
     * Chặn tối đa [timeoutMs] — service đang chạy trên thread nền nên chặn ở đây không
     * làm treo UI.
     */
    fun open(langTag: String, timeoutMs: Long = 8_000): Readiness {
        val locale = localeFor(langTag)
        // Engine còn ấm và đúng ngôn ngữ: dùng lại, KHÔNG bind lại. Vì sao: mỗi lần
        // shutdown() rồi bind lại, MIUI đóng băng tiến trình engine ở nền và lần bind sau
        // không nhận được onInit (đo được: 13:36:32 mở OK, 13:37:56 timeout 12 s).
        if (tts != null && openLangTag == locale.toLanguageTag() && readiness.ok) {
            closed = false
            return readiness
        }
        // Engine còn ấm mà khác ngôn ngữ: đổi ngay trên binding đang giữ. Bind thêm client
        // thứ hai vào cùng engine làm service không trả onInit trong 12 s (đo 13:51:15 và
        // 13:53:54, dù phiên trước mở chỉ mất 1,16 s).
        tts?.let { warm ->
            val res = runCatching { warm.setLanguage(locale) }.getOrNull()
            if (res != null && res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                val voices = runCatching { warm.voices }.getOrNull()?.toList()
                val r = applyVoice(warm, readiness.engine, locale, voices, warmLabel(readiness.engine))
                if (r.ok) {
                    closed = false
                    readiness = r
                    Log.i(TAG, "TTS đổi ngôn ngữ trên binding ấm: ${r.label}, engine=${r.engine ?: "mặc định"}")
                    return r
                }
            }
        }
        closed = false
        var lastFailure: Readiness? = null
        for (pkg in engineCandidates()) {
            val r = tryOpen(pkg, locale, timeoutMs)
            if (r.ok) {
                readiness = r
                Log.i(TAG, "TTS sẵn sàng: ${r.label}, offline=${r.offline}, engine=${r.engine ?: "mặc định"}")
                return r
            }
            lastFailure = r
            Log.w(TAG, "engine ${pkg ?: "mặc định"} không đọc được ${locale.toLanguageTag()}: ${r.message}")
        }
        readiness = lastFailure ?: Readiness(false, "", locale.toLanguageTag(), false, "máy không có engine TTS nào")
        return readiness
    }

    /**
     * Các engine cần thử, theo thứ tự: engine mặc định (`null`) trước, rồi các engine đã
     * cài. Vì sao phải thử nhiều engine: engine mặc định của máy có thể thiếu hẳn ngôn ngữ
     * đích (Xiaomi chỉ có en/zh) trong khi một engine khác đã cài lại có giọng đó offline.
     * Người dùng không phải vào Cài đặt đổi engine toàn hệ thống — app tự chọn.
     */
    private fun engineCandidates(): List<String?> {
        val installed = runCatching {
            context.packageManager.queryIntentServices(
                android.content.Intent(TextToSpeech.Engine.INTENT_ACTION_TTS_SERVICE),
                0,
            ).mapNotNull { it.serviceInfo?.packageName }
                .filter { it != context.packageName }
                .distinct()
        }.getOrNull().orEmpty()
        return listOf<String?>(null) + installed
    }

    /** Mở một engine cụ thể ([enginePkg] = null là engine mặc định) và chọn voice cho [locale]. */
    private fun tryOpen(enginePkg: String?, locale: Locale, timeoutMs: Long): Readiness {
        val key = enginePkg ?: ""
        // Đã có binding ấm cho engine này: dùng lại, không tạo client thứ hai.
        warmEngines[key]?.let { warm ->
            val res = runCatching { warm.setLanguage(locale) }.getOrNull()
            if (res != null && res != TextToSpeech.LANG_MISSING_DATA && res != TextToSpeech.LANG_NOT_SUPPORTED) {
                return applyVoice(warm, enginePkg, locale, runCatching { warm.voices }.getOrNull()?.toList(), warmLabel(enginePkg))
            }
        }
        val latch = CountDownLatch(1)
        var initStatus = TextToSpeech.ERROR
        val engine = if (enginePkg == null) {
            TextToSpeech(context) { status -> initStatus = status; latch.countDown() }
        } else {
            TextToSpeech(context, { status -> initStatus = status; latch.countDown() }, enginePkg)
        }

        if (!latch.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            runCatching { engine.shutdown() }
            return Readiness(false, "", locale.toLanguageTag(), false, "engine không trả lời sau ${timeoutMs} ms", enginePkg)
        }
        if (initStatus != TextToSpeech.SUCCESS) {
            runCatching { engine.shutdown() }
            return Readiness(false, "", locale.toLanguageTag(), false, "engine không khởi động được (status=$initStatus)", enginePkg)
        }

        engine.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String?) {
                if (utteranceId != currentUtterance) return
                val queuedAt = enqueueAt.get()
                if (queuedAt == 0L) return
                val latency = (SystemClock.elapsedRealtime() - queuedAt).toInt()
                onSpeakStarted?.invoke(latency)
            }

            override fun onDone(utteranceId: String?) = Unit
            @Deprecated("chỉ engine cũ gọi")
            override fun onError(utteranceId: String?) = onError(utteranceId, -1)

            override fun onError(utteranceId: String?, errorCode: Int) {
                if (utteranceId == currentUtterance) {
                    Log.w(TAG, "TTS lỗi khi đọc (code=$errorCode, voice=${readiness.label})")
                }
            }
        })

        val setRes = engine.setLanguage(locale)
        if (setRes == TextToSpeech.LANG_MISSING_DATA || setRes == TextToSpeech.LANG_NOT_SUPPORTED) {
            runCatching { engine.shutdown() }
            return Readiness(false, "", locale.toLanguageTag(), false, "chưa có gói ngôn ngữ '${locale.toLanguageTag()}'", enginePkg)
        }

        val allVoices = runCatching { engine.voices }.getOrNull()?.toList()
        val engineName = runCatching { engine.defaultEngine }.getOrNull()
            ?: runCatching { engine.engines.firstOrNull()?.name }.getOrNull()
            ?: enginePkg
            ?: "engine mặc định"
        return applyVoice(engine, enginePkg, locale, allVoices, engineName)
    }

    /**
     * Chọn voice cho [locale] trên [engine] đã mở và ghi lại trạng thái sẵn sàng.
     *
     * Tách riêng vì có hai đường vào: engine mới bind, và engine đã ấm đang đổi ngôn ngữ.
     * Cả hai phải chọn voice theo cùng một luật, nếu không engine ấm sẽ đọc bằng voice cũ
     * (ví dụ đang là 'vi' lại đọc câu tiếng Anh bằng giọng Việt).
     */
    private fun applyVoice(
        engine: TextToSpeech,
        enginePkg: String?,
        locale: Locale,
        allVoices: List<Voice>?,
        engineName: String,
    ): Readiness {
        val chosen = pickVoice(allVoices, locale)

        // Liệt kê được voice mà không có voice cho ngôn ngữ đích: khác hẳn "không liệt
        // kê được". Trên Redmi K70, engine Xiaomi chỉ có 4 voice (en, zh-Hans, zh,
        // zh-Hant) — không có 'vi', nên en→vi không đọc được và phải nói đúng lý do.
        if (chosen == null && allVoices != null && allVoices.isNotEmpty()) {
            return Readiness(
                false, "", locale.toLanguageTag(), false,
                "engine '$engineName' có ${allVoices.size} voice nhưng không có voice '${locale.language}'",
                enginePkg,
            )
        }

        if (chosen != null) {
            runCatching { engine.voice = chosen }
        }
        runCatching { engine.setSpeechRate(1.0f) }
        runCatching { engine.setPitch(1.0f) }

        // Voice không chọn được thì để engine tự quyết; vẫn có thể đọc, chỉ là không
        // biết chắc offline hay không → nói thẳng "không xác định".
        val offline = chosen?.let { !it.isNetworkConnectionRequired } ?: false
        val label = chosen?.let { "${it.name} (q${it.quality})" } ?: "engine mặc định"
        tts = engine
        // Ghi vào cache ấm để lần đổi ngôn ngữ sau không phải bind lại (xem [warmEngines]).
        warmEngines[enginePkg ?: ""] = engine
        openLangTag = locale.toLanguageTag()
        return Readiness(
            ok = true,
            label = "$label · ${locale.toLanguageTag()}",
            localeTag = locale.toLanguageTag(),
            offline = offline,
            message = if (chosen == null) {
                "Engine '$engineName' không liệt kê voice — không xác định được có cần mạng hay không."
            } else if (offline) {
                null
            } else {
                "Voice khả dụng cần mạng. Bản dịch vẫn chạy on-device, nhưng phần đọc cần Internet."
            },
            engine = enginePkg,
        )
    }

    /** Xếp hàng đọc [text]; trả về false nếu engine chưa sẵn sàng. */
    fun speak(text: String): Boolean = speak(text, separateFromCapture = false)

    /**
     * Đọc [text]. [separateFromCapture] = true khi app đang **thu chính luồng phát của
     * máy** (bắt âm thanh cuộc gọi): giọng đọc của app cũng là `USAGE_MEDIA` và sẽ bị
     * `AudioPlaybackCapture` thu lại, tạo vòng lặp tự dịch lời mình và làm bẩn câu tiếp
     * theo. Đẩy sang `STREAM_ACCESSIBILITY` để usage thành
     * `USAGE_ASSISTANCE_ACCESSIBILITY` — bộ lọc capture hiện tại không khớp usage này.
     * Engine có quyền bỏ qua tham số stream; khi đó log vẫn cho biết để còn xử lý khác.
     */
    fun speak(text: String, separateFromCapture: Boolean): Boolean {
        val engine = tts ?: return false
        if (!readiness.ok || closed) return false
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        val id = "lv-${SystemClock.elapsedRealtime()}"
        currentUtterance = id
        // QUEUE_FLUSH: bản dịch mới nhất thay bản cũ. Người dùng đang nói tiếp thì nghe
        // câu mới quan trọng hơn nghe nốt câu trước.
        val params = if (separateFromCapture) {
            // Không dùng STREAM_ACCESSIBILITY: engine `com.xiaomi.mibrain.speech` trên máy này
            // chết ngay (DeadObjectException ở lần speak kế tiếp). STREAM_VOICE_CALL thì usage
            // VOICE_COMMUNICATION phát ra loa tai — người dùng không nghe thấy khi đang cầm máy.
            // STREAM_NOTIFICATION: usage NOTIFICATION không khớp bộ lọc capture (media/unknown/game)
            // nên không bị thu lại, và vẫn phát ra loa ngoài như mong đợi.
            Bundle().apply { putInt(TextToSpeech.Engine.KEY_PARAM_STREAM, AudioManager.STREAM_NOTIFICATION) }
        } else {
            null
        }
        val res = engine.speak(trimmed, TextToSpeech.QUEUE_FLUSH, params, id)
        if (res != TextToSpeech.SUCCESS) {
            Log.w(TAG, "speak() trả về $res")
            return false
        }
        enqueueAt.set(SystemClock.elapsedRealtime())
        return true
    }

    fun stop() {
        runCatching { tts?.stop() }
    }

    fun close() {
        closed = true
        runCatching { tts?.stop() }
        // KHÔNG shutdown(): trên MIUI, đóng rồi bind lại làm tiến trình engine bị đóng băng
        // và lần mở sau timeout (mất giọng đọc cả phiên). Giữ binding ấm, chỉ ngừng đọc.
        // Giải phóng hẳn bằng release() khi tiến trình app kết thúc.
    }

    /** Giải phóng hẳn engine — chỉ gọi khi app/tiến trình kết thúc, không gọi giữa hai phiên. */
    fun release() {
        closed = true
        openLangTag = null
        // Giải phóng mọi engine đang giữ ấm, không chỉ engine đang dùng: bỏ sót một cái
        // là tiến trình engine đó còn bind vào app và sẽ bị MIUI đóng băng.
        warmEngines.values.forEach { engine ->
            runCatching { engine.stop() }
            runCatching { engine.shutdown() }
        }
        warmEngines.clear()
        runCatching { tts?.stop() }
        runCatching { tts?.shutdown() }
        tts = null
        readiness = Readiness(false, "", localeTagOrEmpty(), false, "TTS đã đóng")
    }

    private fun fail(message: String): Readiness {
        Log.w(TAG, "TTS không dùng được: $message")
        readiness = Readiness(false, "", localeTagOrEmpty(), false, message)
        // KHÔNG shutdown() ở đây: engine đang bind có thể chỉ thiếu voice cho ngôn ngữ
        // hiện tại, vẫn dùng được cho chiều dịch kia. Tắt nó đi thì lần bind lại sau bị
        // MIUI đóng băng và timeout 12 s.
        return readiness
    }

    private fun warmLabel(enginePkg: String?): String = enginePkg ?: "engine mặc định"

    private var lastLang = "vi"

    /** Ngôn ngữ của engine đang giữ binding — để biết có dùng lại được hay phải mở lại. */
    private var openLangTag: String? = null

    private fun localeTagOrEmpty(): String = localeFor(lastLang).toLanguageTag()

    private fun pickVoice(all: List<Voice>?, locale: Locale): Voice? {
        lastLang = locale.language
        if (all == null) return null
        val sameLang = all.filter { it.locale.language == locale.language }
        if (sameLang.isEmpty()) return null
        // Ưu tiên: offline trước (yêu cầu cốt lõi là không phụ thuộc mạng), rồi mới
        // đúng locale, rồi chất lượng. Đảo thứ tự này sẽ chọn voice en-US cần mạng
        // thay vì voice en-GB offline — sai với mục tiêu của dự án.
        return sameLang.sortedWith(
            compareByDescending<Voice> { !it.isNetworkConnectionRequired }
                .thenByDescending { it.locale == locale }
                .thenByDescending { it.quality }
        ).firstOrNull()
    }

    companion object {
        private const val TAG = "LiveVoice/Tts"

        private fun localeFor(langTag: String): Locale = when (langTag.lowercase().substringBefore('-')) {
            "vi" -> Locale("vi", "VN")
            "en" -> Locale.US
            "zh" -> Locale.SIMPLIFIED_CHINESE
            "ja" -> Locale.JAPAN
            "ko" -> Locale.KOREA
            "fr" -> Locale.FRANCE
            "es" -> Locale("es", "ES")
            else -> Locale(langTag)
        }
    }
}