package com.livevoice.app

import android.util.Base64
import org.json.JSONObject

/**
 * Mô hình + mã hoá/giải mã tin nhắn WS v1 theo docs/CONTRACT.md.
 * Dùng org.json (có sẵn trong Android SDK) — không thêm dependency.
 */

const val CLIENT_VERSION = "3.0.0-dev3"
const val SAMPLE_RATE = 16_000
const val FRAME_MS = 20
const val SAMPLES_PER_FRAME = SAMPLE_RATE * FRAME_MS / 1000 // 320
const val BYTES_PER_FRAME = SAMPLES_PER_FRAME * 2           // 640

enum class Direction(val wire: String) {
    IN("in"), OUT("out"), BOTH("both");
    companion object {
        @JvmStatic fun fromWire(w: String): Direction =
            entries.firstOrNull { it.wire == w } ?: IN
    }
}

enum class ConnState {
    DISCONNECTED, CONNECTING, READY, ERROR, STOPPED
}

/** Cảnh báo trung thực: voiceId thuộc nhóm này → không phải giọng người. */
fun isSyntheticVoice(voiceId: String): Boolean {
    val v = voiceId.lowercase()
    return v.startsWith("tone-") || v.startsWith("fake-") ||
        v.startsWith("tone_") || v.startsWith("fake_")
}

/** Trạng thái hiển thị ra UI, được dịch vụ đẩy lên qua SessionBus. */
data class EngineInfo(
    val asr: String = "", val nmt: String = "",
    val tts: String = "", val vad: String = "", val budgetMs: Int = 0,
)

data class MetricsView(
    val e2eMs: Int = 0, val rtf: Float = 0f, val tier: String = "",
    val asrMs: Int = 0, val mtMs: Int = 0, val ttsMs: Int = 0,
) {
    val isLocal: Boolean get() = tier == "on-device"
    /**
     * MT chỉ được tính khi thực sự chạy. Mảnh đang gom câu, câu chưa nạp được MT và câu mà
     * MT trả lỗi ngay đều có `mtMs = 0`; lúc đó `e2eMs` chỉ là thời gian ASR.
     */
    private val mtMeasured: Boolean get() = mtMs > 0
    val processingLabel: String
        get() = when {
            !isLocal -> "Xử lý (máy chủ)"
            mtMeasured -> "ASR+MT"
            else -> "ASR"
        }
    val processingNote: String
        get() = when {
            !isLocal -> "Thời gian xử lý không bao gồm thời điểm người nghe thực sự nghe thấy âm thanh."
            mtMeasured -> "Chỉ tính ASR+MT; không gồm VAD, hàng đợi, TTS hoặc phát lại."
            else -> "Chỉ tính ASR; câu này chưa chạy MT nên chưa gồm thời gian dịch."
        }
}

data class Caption(
    val id: String,
    val source: String,
    val translation: String = "",
    val translationFinal: Boolean = false,
    val sourceFinal: Boolean = false,
)

data class HudState(
    val sourceText: String = "",
    val translatedText: String = "",
    val lastVoiceId: String = "",
    val syntheticVoice: Boolean = false,
    val captions: Map<String, Caption> = emptyMap(),
) {
    // Cập nhật nguyên cặp để phụ đề chính và từng nguồn luôn khớp nhau.
    fun caption(lane: String, id: String, source: String? = null, translation: String? = null,
                finalSource: Boolean = false, finalTranslation: Boolean = false): HudState {
        val key = when (lane) { "in", "out" -> lane; else -> "" }
        val previous = captions[key]
        if (previous != null && previous.id != id && source == null) return this
        val current = previous?.takeIf { it.id == id } ?: Caption(id, "")
        if (source != null && current.sourceFinal && !finalSource) return this
        if (translation != null && current.translationFinal && !finalTranslation) return this
        val updated = current.copy(
            source = source ?: current.source,
            sourceFinal = finalSource || current.sourceFinal,
            translation = when {
                translation != null -> translation
                source != current.source && !current.translationFinal -> ""
                else -> current.translation
            },
            translationFinal = finalTranslation || current.translationFinal,
        )
        return copy(sourceText = updated.source, translatedText = updated.translation,
            captions = captions + (key to updated))
    }
}

data class UiState(
    val conn: ConnState = ConnState.DISCONNECTED,
    val engine: EngineInfo = EngineInfo(),
    val hud: HudState = HudState(),
    val metrics: MetricsView = MetricsView(),
    val errorMsg: String? = null,
    val duplex: Boolean = false,
)

// ---- C→S ------------------------------------------------------------------

fun jsonSessionStart(
    sessionId: String, sourceLang: String, targetLang: String,
    direction: Direction,
): String = JSONObject().apply {
    put("type", "session.start")
    put("sessionId", sessionId)
    put("sourceLang", sourceLang)
    put("targetLang", targetLang)
    put("direction", direction.wire)
    put("mode", "loopback")
    put("noiseSuppression", false)
    put("sampleRate", SAMPLE_RATE)
    put("clientVersion", CLIENT_VERSION)
}.toString()

fun jsonAudioFrame(
    sessionId: String, lane: String, seq: Int, tMs: Long, vad: Boolean, pcm: ByteArray,
): String {
    // `java.util.Base64` thay cho `android.util.Base64.NO_WRAP`: cùng bảng chữ, cùng cách
    // đệm '=', nhưng bản của Android là stub khi chạy unit test JVM nên `ProtocolTest`
    // không dựng nổi một `audio.frame` để kiểm. API 26 = đúng `minSdk` của app.
    val b64 = java.util.Base64.getEncoder().encodeToString(pcm)
    return JSONObject().apply {
        put("type", "audio.frame")
        put("sessionId", sessionId)
        put("lane", lane)
        put("seq", seq)
        // `tMs` là `SystemClock.elapsedRealtime()` — một Long, tràn Int sau ~24,8 ngày uptime.
        // Giữ Long: cắt về Int thì mọi số latency trong log thành vô nghĩa mà không báo lỗi.
        put("tMs", tMs)
        put("vad", vad)
        put("pcm", b64)
    }.toString()
}

fun jsonSessionStop(sessionId: String): String = JSONObject().apply {
    put("type", "session.stop"); put("sessionId", sessionId)
}.toString()

fun jsonPing(tMs: Long): String = JSONObject().apply {
    put("type", "ping")
    // Cùng lý do như `tMs` trong `jsonAudioFrame`: elapsedRealtime() là Long, đừng cắt Int.
    put("t", tMs)
}.toString()

// ---- S→C parse ------------------------------------------------------------

/** Phân tích một tin nhắn server → cập nhật UiState (partial). */
fun handleServerMessage(raw: String, bus: SessionBus, acceptReady: (String) -> Boolean = { true }) {
    val msg = try {
        JSONObject(raw)
    } catch (_: Exception) {
        return // JSON hỏng → bỏ qua (client phải bỏ qua type lạ, không crash)
    }
    val type = msg.optString("type", "")
    when (type) {
        "session.ready" -> {
            if (!acceptReady(msg.optString("sessionId", ""))) return
            bus.player?.resetStream()
            val engine = msg.optJSONObject("engine")
            bus.update {
                it.copy(
                    conn = ConnState.READY,
                    hud = HudState(),
                    engine = EngineInfo(
                        asr = engine?.optString("asr").orEmpty(),
                        nmt = engine?.optString("nmt").orEmpty(),
                        tts = engine?.optString("tts").orEmpty(),
                        vad = engine?.optString("vad").orEmpty(),
                        budgetMs = msg.optInt("budgetMs", 0),
                    ),
                    errorMsg = null,
                )
            }
        }
        "asr.partial", "asr.final" -> {
            val text = msg.optString("text", "")
            if (text.isNotEmpty()) {
                bus.update { state ->
                    state.copy(hud = state.hud.caption(msg.optString("lane"), msg.optString("utteranceId"),
                        source = text, finalSource = type == "asr.final"))
                }
            }
        }
        "mt.partial", "mt.final" -> {
            val text = msg.optString("text", "")
            if (text.isNotEmpty()) {
                val reason = msg.optString("speechSuppressed")
                val label = when {
                    type == "mt.partial" -> "Tạm dịch: $text"
                    reason.isNotBlank() -> "Cần kiểm tra ($reason): $text"
                    else -> text
                }
                bus.update { state ->
                    state.copy(hud = state.hud.caption(msg.optString("lane"), msg.optString("utteranceId"),
                        translation = label, finalTranslation = type == "mt.final"))
                }
            }
        }
        "tts.chunk" -> {
            val voiceId = msg.optString("voiceId", "")
            bus.setLastVoice(voiceId)
            val pcmB64 = msg.optString("pcm", "")
            val sampleRate = msg.optInt("sampleRate", SAMPLE_RATE)
            val pcm = if (pcmB64.isEmpty()) ByteArray(0) else
                runCatching { Base64.decode(pcmB64, Base64.DEFAULT) }.getOrNull() ?: return
            bus.player?.enqueue(pcm, sampleRate, msg.optString("utteranceId"),
                msg.optInt("seq", 0), msg.optBoolean("isLast", true))
        }
        "metrics" -> {
            bus.update {
                it.copy(
                    metrics = MetricsView(
                        e2eMs = msg.optInt("e2eMs", 0),
                        rtf = msg.optDouble("rtf", 0.0).toFloat(),
                        tier = msg.optString("tier", ""),
                        asrMs = msg.optInt("asrMs", 0),
                        mtMs = msg.optInt("mtMs", 0),
                        ttsMs = msg.optInt("ttsMs", 0),
                    )
                )
            }
        }
        "error" -> {
            val code = msg.optString("code", "")
            val message = msg.optString("message", "")
            bus.update { it.copy(errorMsg = "[$code] $message") }
        }
        "pong" -> { /* giữ kết nối, không cần cập nhật UI */ }
        else -> { /* type lạ → bỏ qua, không crash (CONTRACT §5) */ }
    }
}
