package com.livevoice.app

import android.util.Base64
import org.json.JSONObject

/**
 * Mô hình + mã hoá/giải mã tin nhắn WS v1 theo docs/CONTRACT.md.
 * Dùng org.json (có sẵn trong Android SDK) — không thêm dependency.
 */

const val CLIENT_VERSION = "2.0.0"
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
)

data class HudState(
    val sourceText: String = "",
    val translatedText: String = "",
    val lastVoiceId: String = "",
    val syntheticVoice: Boolean = false,
)

data class UiState(
    val conn: ConnState = ConnState.DISCONNECTED,
    val engine: EngineInfo = EngineInfo(),
    val hud: HudState = HudState(),
    val metrics: MetricsView = MetricsView(),
    val errorMsg: String? = null,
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
fun handleServerMessage(raw: String, bus: SessionBus) {
    val msg = try {
        JSONObject(raw)
    } catch (_: Exception) {
        return // JSON hỏng → bỏ qua (client phải bỏ qua type lạ, không crash)
    }
    val type = msg.optString("type", "")
    when (type) {
        "session.ready" -> {
            val engine = msg.optJSONObject("engine")
            bus.update {
                it.copy(
                    conn = ConnState.READY,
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
        "asr.partial" -> {
            val text = msg.optString("text", "")
            if (text.isNotEmpty()) {
                bus.update { it.copy(hud = it.hud.copy(sourceText = text)) }
            }
        }
        "asr.final" -> {
            val text = msg.optString("text", "")
            if (text.isNotEmpty()) {
                bus.update { it.copy(hud = it.hud.copy(sourceText = text)) }
            }
        }
        "mt.final" -> {
            val text = msg.optString("text", "")
            if (text.isNotEmpty()) {
                bus.update { it.copy(hud = it.hud.copy(translatedText = text)) }
            }
        }
        "tts.chunk" -> {
            val voiceId = msg.optString("voiceId", "")
            bus.setLastVoice(voiceId)
            val pcmB64 = msg.optString("pcm", "")
            val sampleRate = msg.optInt("sampleRate", SAMPLE_RATE)
            if (pcmB64.isNotEmpty()) {
                val pcm = Base64.decode(pcmB64, Base64.DEFAULT)
                bus.enqueuePlayback(pcm, sampleRate)
            }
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
