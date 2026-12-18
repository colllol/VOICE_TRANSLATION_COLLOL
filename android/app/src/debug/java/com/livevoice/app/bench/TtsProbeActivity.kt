package com.livevoice.app.bench

import android.app.Activity
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.Voice
import android.util.Log
import com.livevoice.app.local.AndroidTts
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Liệt kê voice TTS mà máy thật sự có, cho cả `vi` và `en`.
 *
 * Mục đích: câu hỏi "máy này có voice offline không" chỉ trả lời được bằng dữ liệu
 * của chính máy đó. `isNetworkConnectionRequired` là cờ của engine; `TextToSpeech`
 * không có API hỏi "voice này đã cài chưa", nên ta ghi cả `features`, `quality` và
 * locale để người đọc tự đánh giá, kèm nhãn "offline" chỉ khi cờ đó bằng false.
 *
 * Chạy:
 *   adb shell am start -W -n com.livevoice.app/.bench.TtsProbeActivity
 *   adb shell run-as com.livevoice.app cat files/tts_voices.json
 */
class TtsProbeActivity : Activity() {

    private val tag = "TtsProbe"

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        finish() // không có UI; kết quả nằm ở log + files/tts_voices.json
        // OnInitListener được gọi trên main looper: chờ latch ngay trong onCreate sẽ
        // tự khoá chính nó (đã gặp: `am start -W` timeout 10s, logcat rỗng).
        Thread({ probe() }, "tts-probe").start()
    }

    private fun probe() {
        val latch = CountDownLatch(1)
        var engineName = ""
        var ok = false
        var err: String? = null
        var voices: Set<Voice> = emptySet()

        val tts = TextToSpeech(applicationContext) { status ->
            ok = status == TextToSpeech.SUCCESS
            if (!ok) err = "init status=$status"
            latch.countDown()
        }

        if (!latch.await(15, TimeUnit.SECONDS)) {
            err = "init timeout 15s"
        } else if (ok) {
            runCatching {
                engineName = tts.defaultEngine ?: tts.engines.firstOrNull()?.name ?: ""
                voices = tts.voices ?: emptySet()
            }.onFailure { err = "voices: ${it.message}" }
        }

        val rows = JSONArray()
        val sorted = voices.sortedWith(
            compareBy({ it.locale.language }, { it.locale.country }, { it.name })
        )
        for (v in sorted) {
            rows.put(
                JSONObject()
                    .put("name", v.name)
                    .put("locale", v.locale.toLanguageTag())
                    .put("quality", v.quality)
                    .put("latency", v.latency)
                    .put("networkRequired", v.isNetworkConnectionRequired)
                    .put("features", v.features?.joinToString(",") ?: "")
            )
        }

        fun countFor(lang: String, offlineOnly: Boolean): Int = sorted.count {
            it.locale.language == lang && (!offlineOnly || !it.isNetworkConnectionRequired)
        }

        val root = JSONObject()
            .put("engine", engineName)
            .put("initOk", ok)
            .put("error", err ?: JSONObject.NULL)
            .put("voiceCount", sorted.size)
            .put("vi", countFor("vi", false))
            .put("viOffline", countFor("vi", true))
            .put("en", countFor("en", false))
            .put("enOffline", countFor("en", true))
            .put("voices", rows)

        val pretty = root.toString(2)
        File(filesDir, "tts_voices.json").writeText(pretty)
        Log.i(tag, pretty)
        Log.i(
            tag,
            "TÓM TẮT engine=$engineName vi=${root.getInt("vi")} " +
                "(offline ${root.getInt("viOffline")}) en=${root.getInt("en")} " +
                "(offline ${root.getInt("enOffline")})",
        )

        // Đo thật một câu: chỉ khi engine gọi onStart/onDone thì mới chứng minh được
        // "đọc ra tiếng", khác với "khởi tạo thành công".
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        var startMs = -1L
        var doneMs = -1L
        var speakErr: String? = null
        val utterance = "lv-probe-${System.currentTimeMillis()}"
        val en = java.util.Locale.US
        val speakAt = System.currentTimeMillis()
        val langRes = if (ok) tts.setLanguage(en) else TextToSpeech.ERROR
        val speakRes = if (ok) {
            tts.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    if (utteranceId == utterance) {
                        startMs = System.currentTimeMillis() - speakAt
                        startLatch.countDown()
                    }
                }

                override fun onDone(utteranceId: String?) {
                    if (utteranceId == utterance) {
                        doneMs = System.currentTimeMillis() - speakAt
                        doneLatch.countDown()
                    }
                }

                @Deprecated("chỉ engine cũ gọi")
                override fun onError(utteranceId: String?) = onError(utteranceId, -1)

                override fun onError(utteranceId: String?, errorCode: Int) {
                    if (utteranceId == utterance) {
                        speakErr = "error code=$errorCode"
                        startLatch.countDown()
                        doneLatch.countDown()
                    }
                }
            })
            tts.speak("Hello. This is a translation test.", TextToSpeech.QUEUE_FLUSH, null, utterance)
        } else {
            TextToSpeech.ERROR
        }
        val started = startLatch.await(8, TimeUnit.SECONDS)
        val finished = doneLatch.await(15, TimeUnit.SECONDS)

        val speakInfo = JSONObject()
            .put("setLanguageEn", langRes)
            .put("speakResult", speakRes)
            .put("started", started)
            .put("startLatencyMs", startMs)
            .put("done", finished)
            .put("doneMs", doneMs)
            .put("error", speakErr ?: JSONObject.NULL)
        root.put("speakTest", speakInfo)
        Log.i(tag, "ĐỌC THỬ: $speakInfo")

        // Kiểm tra đúng lớp mà app dùng (AndroidTts), không chỉ API thô: đây mới là
        // thứ quyết định UI hiện "đọc được / không đọc được" và lý do.
        val wrapper = JSONObject()
        for (lang in listOf("en", "vi")) {
            val latencies = java.util.Collections.synchronizedList(mutableListOf<Int>())
            val doneLatch2 = CountDownLatch(1)
            val t = AndroidTts(applicationContext) { ms -> latencies.add(ms); doneLatch2.countDown() }
            val r = t.open(lang, 8_000)
            val spoke = if (r.ok) t.speak("Hello. This is a translation test.") else false
            val gotStart = if (spoke) doneLatch2.await(8, TimeUnit.SECONDS) else false
            wrapper.put(
                lang,
                JSONObject()
                    .put("ok", r.ok)
                    .put("offline", r.offline)
                    .put("label", r.label)
                    .put("message", r.message ?: JSONObject.NULL)
                    .put("spoke", spoke)
                    .put("started", gotStart)
                    .put("startLatencyMs", latencies.firstOrNull() ?: -1),
            )
            Thread.sleep(1200) // để câu trước đọc xong trước khi đo câu sau
            t.close()
        }
        root.put("androidTts", wrapper)
        Log.i(tag, "ANDROIDTTS: $wrapper")

        tts.stop()
        tts.shutdown()
    }
}
