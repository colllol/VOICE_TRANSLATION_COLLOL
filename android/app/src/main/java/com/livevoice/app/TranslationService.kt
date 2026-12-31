package com.livevoice.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.livevoice.app.asr.PcmFrames
import com.livevoice.app.asr.UtteranceSegmenter
import com.livevoice.app.call.CallAudioHub
import com.livevoice.app.call.CallTranslation
import com.livevoice.app.call.PcmResampler
import com.livevoice.app.call.RemoteAudioSink
import com.livevoice.app.data.TranscriptLog
import com.livevoice.app.local.AndroidTts
import com.livevoice.app.local.SpeechProfile
import com.livevoice.app.local.OfflineAssets
import com.livevoice.app.local.PersonalSpeechSession
import com.livevoice.app.local.PersonalVoice
import com.livevoice.app.local.CaptureResampler
import com.livevoice.app.local.PlaybackReadGuard
import com.livevoice.app.local.GlossaryStore
import com.livevoice.app.local.LocalSessionNotes
import com.livevoice.app.local.OnDevicePipeline
import com.livevoice.app.mt.MtTranslator
import com.livevoice.app.summary.Transcript
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * Foreground service (type=microphone). Hai chế độ, chọn bằng [EXTRA_MODE]:
 *
 * **`ws` (mặc định)** — đường cũ, giữ nguyên hành vi:
 * - AudioRecord 16 kHz mono PCM16 → frame 320 sample (640 byte) → gửi `audio.frame`.
 * - WsClient giữ phiên WS, nhận `tts.chunk` → AudioPlayer phát ra loa tuần tự.
 *
 * **`local`** — đường on-device, không có socket nào:
 * - cùng micro, cùng frame 20 ms, nhưng PCM đi vào [UtteranceSegmenter] → [OnDevicePipeline]
 *   (whisper.cpp + Marian ONNX) → chữ hiện lên HUD.
 * - **OD-4**: bản dịch được đọc lên bằng engine TTS của hệ thống ([AndroidTts]); lớp đó
 *   ưu tiên voice offline và báo rõ khi chỉ có voice cần mạng. Tắt bằng [EXTRA_TTS]=false.
 *
 * lane mapping (theo CONTRACT, lane=in: tiếng B → tai A):
 * - direction IN  : mic → lane "in"  (demo/loopback: mic nghe tiếng B)
 * - direction OUT : mic → lane "out" (tiếng A → B)
 * - direction BOTH: mic → lane "out" (tiếng A gửi đi; lane "in" cần playback-capture
 *   của app VoIP, chưa trong phạm vi P4 — đã ghi rõ).
 *
 * Chế độ `local` bỏ qua lane: không có gì để gửi đi.
 */
class TranslationService : Service() {

    private var ws: WsClient? = null
    private var player: AudioPlayer? = null
    private var captureThread: Thread? = null
    private var playbackThread: Thread? = null
    private var micSource = MediaRecorder.AudioSource.VOICE_RECOGNITION
    @Volatile private var capturing = false

    /**
     * Số hiệu phiên, tăng mỗi lần mở phiên.
     *
     * Vì sao cần: khởi tạo TTS chạy ở thread nền và có thể xong SAU khi người dùng đã dừng
     * phiên cũ rồi mở phiên mới. Không có số hiệu thì engine của phiên cũ sẽ gán đè lên
     * [tts] và đọc bản dịch bằng sai ngôn ngữ.
     */
    @Volatile private var sessionGen = 0

    /**
     * Phiên này đang thu chính đầu ra của máy? Ảnh hưởng cách phát TTS: giọng đọc trùng
     * `USAGE_MEDIA` sẽ bị chính bộ lọc capture thu lại (xem [com.livevoice.app.local.AndroidTts.speak]),
     * nên phải đẩy sang stream accessibility.
     */
    @Volatile private var capturingCall = false

    private var pipeline: OnDevicePipeline? = null

    /**
     * Handler của main looper: `pipeline.load()` chạy ở thread `lv-pipeline-load`, phần còn lại
     * của phiên (AudioRecord, [SessionBus], luồng thu) phải quay về main thread.
     */
    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * OD-4: engine TTS hệ thống, null khi người dùng tắt đọc hoặc khởi tạo hỏng.
     * Ghi từ thread `lv-tts-init`, đọc từ thread worker → phải @Volatile để không đọc
     * phải giá trị cũ đã cache.
     */
    @Volatile
    private var tts: AndroidTts? = null
    @Volatile private var personalTts: PersonalSpeechSession? = null

    /** Hàng đợi câu chờ nhận dạng. Có biên vì whisper chậm hơn thời gian thực trên máy yếu. */
    private var worker: ThreadPoolExecutor? = null

    /**
     * Bộ hẹn giờ dịch phần đang gom khi người nói ngừng. Daemon + tên riêng để log của nó
     * không lẫn với thread thu hay thread ASR.
     */
    private var idleTimer: Timer? = null

    /** Lần hẹn flush gần nhất; huỷ khi có câu trọn hoặc phiên dừng. */
    private var idleFlush: TimerTask? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        // Mở database lịch sử ở đây (không phải lúc ghi câu đầu tiên): DDL và migration chạy
        // khi service vừa được tạo, không chen vào giữa phiên dịch đang chạy.
        TranscriptLog.init(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startSession(intent)
            ACTION_STOP -> {
                stopSession()
                // R2-2: giữa cuộc gọi WebRTC, `stopSelf()` là rút foreground service type
                // `microphone` — Android 14 cắt micro của **cả tiến trình**, nên "dừng dịch"
                // giữa cuộc gọi làm cuộc gọi mất tiếng phía mình trong khi vẫn "connected".
                // Chỉ dừng lớp dịch ở đây; service tự tắt khi cuộc gọi kết thúc — lúc đó
                // `CallTranslation` hạ `inCall` rồi gọi `stop(force = true)`, tức là gửi lại
                // `ACTION_STOP` **vô điều kiện** (bỏ qua phép thử `running`) và lần này đi vào
                // nhánh `stopSelf()`.
                stopSelfUnlessInCall("dừng dịch")
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Rút service — nhưng **không** phải giữa cuộc gọi WebRTC.
     *
     * V3-2: các nhánh thoát sớm trong [startSession] (không mở được MediaProjection, thiếu
     * RECORD_AUDIO, thiếu model ASR) đều chạy được GIỮA cuộc gọi, vì service được bật đúng lúc
     * CONNECTED ([CallTranslation]). Rút foreground service type `microphone` ở Android 14 là
     * cắt micro của **cả tiến trình**: cuộc gọi vẫn báo "connected" nhưng bên kia không còn nghe
     * thấy mình. Lỗi của lớp dịch không được phép làm hỏng cuộc gọi, nên mọi đường thoát đi qua
     * đây thay vì gọi `stopSelf()` trực tiếp.
     */
    private fun stopSelfUnlessInCall(reason: String) {
        if (CallTranslation.inCall) {
            Log.w(TAG, "$reason — đang trong cuộc gọi, giữ service/foreground")
        } else {
            stopSelf()
        }
    }

    private fun startSession(intent: Intent) {
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_WS
        val sourceLang = intent.getStringExtra(EXTRA_SRC) ?: "en"
        val targetLang = intent.getStringExtra(EXTRA_TGT) ?: "vi"
        val direction = Direction.fromWire(intent.getStringExtra(EXTRA_DIR) ?: "in")
        if (capturing || ws != null || projectionRef != null) return
        val source = if (mode == MODE_LOCAL) intent.getStringExtra(EXTRA_SOURCE) ?: SOURCE_MIC else SOURCE_MIC
        val duplex = mode == MODE_WS && direction == Direction.BOTH
        val needsPlayback = source == SOURCE_CALL || duplex
        micSource = if (intent.getBooleanExtra(EXTRA_DEVICE_MIC, false)) MediaRecorder.AudioSource.MIC
            else MediaRecorder.AudioSource.VOICE_RECOGNITION
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            SessionBus.setError("Thiếu quyền RECORD_AUDIO — không thể thu âm.")
            stopSelfUnlessInCall("thiếu RECORD_AUDIO")
            return
        }

        // Thứ tự bắt buộc: Android 14+ chỉ cho tạo phiên chia sẻ sau khi service đã vào
        // foreground với type `mediaProjection`. Làm ngược lại sẽ ném SecurityException.
        try {
            startForegroundCompat(withProjection = needsPlayback, withMic = source != SOURCE_CALL)
        } catch (e: SecurityException) {
            SessionBus.setError("Android không cho thu âm. Hãy kiểm tra quyền và mở lại LiveVoice.")
            stopSelfUnlessInCall("không thể khởi động thu âm")
            return
        }
        // Không hạ cấp thành một micro nếu người dùng chưa cho phép chia sẻ.
        val projection = if (needsPlayback) {
            openProjection(intent) ?: run {
                stopSelfUnlessInCall("không có MediaProjection")
                return
            }
        } else null

        // Nhật ký hội thoại reset mỗi phiên: bản tóm tắt phải ứng với đúng phiên người dùng
        // đang chạy, không lẫn câu của lần trước.
        Transcript.start(sourceLang, targetLang)
        // Lịch sử bền vững: mỗi phiên là một dòng trong `session`. Ghi ngay tại đây để id phiên
        // tồn tại trước câu đầu tiên (khóa ngoại của `transcript_line` cần nó). Hỏng database thì
        // trả null và phiên vẫn dịch bình thường, chỉ không lưu lại được.
        val logSessionId = TranscriptLog.beginSession(
            mode = mode,
            audioSource = when {
                duplex -> "microphone+playback"
                source == SOURCE_CALL -> "playback"
                // Cuộc gọi WebRTC 1-1: PCM lấy từ track remote, không phải loa/mic của máy —
                // ghi đúng nguồn để người đọc lịch sử không tưởng là bản ghi vi phạm.
                source == SOURCE_CALL_REMOTE -> "webrtc-remote-track"
                else -> "microphone"
            },
            sourceLang = sourceLang,
            targetLang = targetLang,
        )
        if (logSessionId != null) Log.i(TAG, "lịch sử: mở phiên $logSessionId")

        // Nút nổi sống đúng bằng vòng đời phiên dịch: bật ngay sau khi service lên
        // foreground (lúc đó startService hợp lệ), tắt trong stopSession(). Overlay
        // tự bỏ qua nếu người dùng chưa cấp quyền vẽ đè.
        OverlayService.show(this)
        SessionBus.update {
            it.copy(conn = ConnState.CONNECTING, errorMsg = null, hud = HudState(), metrics = MetricsView(), duplex = duplex)
        }

        if (mode == MODE_LOCAL) {
            startLocalSession(sourceLang, targetLang, intent.getBooleanExtra(EXTRA_TTS, true), source, projection)
        } else {
            startWsSession(intent, sourceLang, targetLang, direction, projection)
        }
    }

    // ---------------------------------------------------------------- WS ----

    private fun startWsSession(intent: Intent, sourceLang: String, targetLang: String, direction: Direction, projection: MediaProjection?) {
        val host = intent.getStringExtra(EXTRA_HOST) ?: "10.0.2.2"
        val port = intent.getIntExtra(EXTRA_PORT, 8767)
        val gen = ++sessionGen
        val sessionId = intent.getStringExtra(EXTRA_SID) ?: java.util.UUID.randomUUID().toString()

        val player = AudioPlayer().also { it.start() }
        SessionBus.player = player
        this.player = player

        val ws = WsClient(host, port, sessionId, sourceLang, targetLang, direction) {
            mainHandler.post {
                // Dừng và bắt đầu lại có thể xảy ra trước khi luồng chính nhận sự kiện.
                if (gen != sessionGen) return@post
                stopSession()
                SessionBus.setError("PC chưa sẵn sàng sau 15 giây. Kiểm tra engine và kết nối rồi thử lại.")
                stopSelfUnlessInCall("hết thời gian chờ PC")
            }
        }
        this.ws = ws
        ws.start()

        capturing = true
        for (route in captureRoutes(direction)) {
            val thread = Thread({ captureLoopWs(route, ws, projection, gen) }, "lv-audio-${route.lane}")
            if (route.playback) playbackThread = thread else captureThread = thread
            thread.start()
        }
    }

    // ------------------------------------------------------------- LOCAL ----

    private fun startLocalSession(
        sourceLang: String,
        targetLang: String,
        ttsOn: Boolean,
        source: String = SOURCE_MIC,
        projection: MediaProjection? = null,
    ) {
        val asrDir = OnDevicePipeline.asrDir(filesDir)
        val mtRoot = MtTranslator.rootDir(filesDir)
        // Tạo file mẫu trước khi đọc: người dùng mở app lần đầu đã thấy cú pháp trong
        // files/glossary.txt thay vì phải đọc tài liệu.
        GlossaryStore.ensureTemplate(filesDir)
        val glossary = GlossaryStore.load(filesDir)
        if (glossary.size > 0) {
            Log.i(TAG, "glossary: ${glossary.size} mục từ (bỏ ${glossary.rejected})")
        }
        val pipeline = OnDevicePipeline(asrDir, mtRoot, sourceLang, targetLang, glossary,
            bundledAsr = OfflineAssets.root(filesDir).resolve("asr"))
        // Số hiệu phiên lấy TRƯỚC khi nạp model, và chỉ tăng đúng một lần cho mỗi phiên.
        // `load()` chặn 500–900 ms (lâu hơn khi cache nguội) nên người dùng có thể bấm Dừng
        // trong lúc chờ; callback nạp xong so số hiệu này để biết phiên đã bị huỷ.
        val gen = ++sessionGen
        // Nạp model ở thread riêng: trước đây `load()` chạy thẳng trên main thread ngay từ
        // `onStartCommand` — mở whisper.cpp rồi Marian ONNX ở đó đủ để ANR khi bấm Bắt đầu.
        Thread({
            val t0 = SystemClock.elapsedRealtime()
            val report = runCatching {
                OfflineAssets.prepare(applicationContext, "asr")
                OfflineAssets.prepare(applicationContext, "mt")
                if (gen != sessionGen) return@Thread
                pipeline.load()
            }.getOrElse { e ->
                Log.e(TAG, "pipeline.load hỏng", e)
                null
            }
            Log.i(
                TAG,
                "pipeline.load ${SystemClock.elapsedRealtime() - t0} ms trên ${Thread.currentThread().name}",
            )
            mainHandler.post {
                if (gen != sessionGen) {
                    // Người dùng đã bấm Dừng trong lúc nạp ([stopSession] đã tăng sessionGen).
                    // Đóng pipeline vừa nạp rồi thoát: KHÔNG mở AudioRecord, KHÔNG chạm
                    // SessionBus — phiên này đã bị huỷ, mở micro lúc này là thu tiếng vô chủ.
                    runCatching { pipeline.close() }
                    Log.i(TAG, "nạp xong nhưng phiên đã dừng — đóng pipeline, không mở micro")
                    return@post
                }
                if (report == null) {
                    // Nạp ném ngoại lệ (thiếu file, ONNX hỏng…): báo lỗi rồi dọn đúng như nhánh
                    // thiếu model ASR bên dưới, kể cả trường hợp đang trong cuộc gọi.
                    SessionBus.setError("Không nạp được mô hình. Kiểm tra dung lượng trống rồi thử lại.")
                    runCatching { pipeline.close() }
                    if (CallTranslation.inCall) {
                        Log.w(TAG, "nạp model hỏng — giữ cuộc gọi, chỉ không dịch")
                    } else {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    }
                    return@post
                }
                continueLocalSession(
                    pipeline, report, sourceLang, targetLang, source, projection, ttsOn, gen,
                )
            }
        }, "lv-pipeline-load").apply { isDaemon = true; start() }
    }

    /**
     * Phần còn lại của phiên `local`, chạy trên main thread SAU khi [OnDevicePipeline.load] xong.
     *
     * Vì sao tách hàm: `load()` phải chạy ở thread `lv-pipeline-load` (xem [startLocalSession]),
     * còn từ đây trở đi mới được mở AudioRecord và cập nhật [SessionBus].
     *
     * [gen] là số hiệu phiên đã lấy trước khi nạp; [initTts] dùng nó để bỏ cuộc khi người dùng
     * đã dừng hoặc mở phiên khác trong lúc chờ engine TTS.
     */
    private fun continueLocalSession(
        pipeline: OnDevicePipeline,
        report: OnDevicePipeline.LoadReport,
        sourceLang: String,
        targetLang: String,
        source: String,
        projection: MediaProjection?,
        ttsOn: Boolean,
        gen: Int,
    ) {
        // Đặt trước khi mở luồng thu: runUtterance đọc cờ này cho mỗi câu.
        // Cuộc gọi WebRTC cũng là "trong cuộc gọi": TTS phải phát trên luồng riêng để không
        // bao giờ quay lại thành input ASR (xem RemoteAudioSink — nguồn là track remote).
        capturingCall = source == SOURCE_CALL || source == SOURCE_CALL_REMOTE

        if (!report.asrOk) {
            // Nói rõ thiếu gì, ở đâu — "không nạp được model" là câu vô dụng khi cần sửa.
            SessionBus.setError(
                "Thiếu model nhận dạng cho '$sourceLang' trong " +
                    "${OnDevicePipeline.asrDir(filesDir).absolutePath}. " +
                    "Chép ggml-*.bin vào thư mục đó rồi thử lại."
            )
            pipeline.close()
            // R2-1: nhánh này cũng chạy được GIỮA cuộc gọi, vì service được bật đúng lúc
            // CONNECTED (CallTranslation). Rút foreground type `microphone` giữa cuộc gọi là
            // Android 14 cắt micro của cả tiến trình → mất tiếng phía mình dù cuộc gọi vẫn
            // "connected". Thiếu model ASR chỉ là thiếu bản dịch, không phải lý do làm hỏng
            // cuộc gọi: báo lỗi cho UI rồi giữ nguyên service.
            if (CallTranslation.inCall) {
                Log.w(TAG, "thiếu model ASR cho '$sourceLang' — giữ cuộc gọi, chỉ không dịch")
            } else {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            return
        }
        this.pipeline = pipeline

        // OD-4: engine TTS hệ thống, khởi tạo TRÊN THREAD RIÊNG.
        // Vì sao không gọi open() ngay tại đây: open() chờ callback onInit tối đa 8 s.
        // Log trên Redmi K70 (engine com.xiaomi.mibrain.speech) cho thấy engine nhận kết nối
        // nhưng không bao giờ gọi onInit, nên bấm "Bắt đầu" phải đợi đủ 8 s mới thấy app thu
        // tiếng. Tách thread: thu tiếng và dịch chạy ngay; TTS bật sau nếu engine trả lời.
        // Hỏng TTS không chặn phiên dịch — chữ vẫn là kết quả chính.
        capturing = true
        val ttsNote: String? = null

        worker = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(MAX_PENDING_UTTERANCES),
            { r -> Thread(r, "lv-local-asr").apply { isDaemon = true } },
        )
        // Chỉ dùng để đánh thức worker khi câu đang gom không có dấu kết. Timer là daemon;
        // dừng phiên sẽ huỷ task và timer trước khi đóng worker.
        idleTimer = Timer("lv-idle-flush", true)

        SessionBus.update {
            it.copy(
                conn = ConnState.READY,
                engine = EngineInfo(
                    asr = report.asrModelId,
                    nmt = if (report.mtOk) "local-$sourceLang-$targetLang" else "",
                    // Nhãn thật do initTts() điền sau khi engine trả lời; rỗng = chưa/không đọc.
                    tts = "",
                    vad = "energy-frame",
                    budgetMs = 0,
                ),
                errorMsg = LocalSessionNotes.build(
                    sourceLang, targetLang, report.mtOk, report.mtMissing,
                    report.asrFallback, report.asrModelId, ttsNote,
                ),
            )
        }
        if (report.asrFallback) Log.w(TAG, "ASR fallback: ${report.asrModelId} cho '$sourceLang'")

        if (ttsOn) {
            Thread({ initTts(targetLang, source == SOURCE_MIC, gen) }, "lv-tts-init")
                .apply { isDaemon = true; start() }
        }
        captureThread = when {
            // Cuộc gọi WebRTC 1-1: KHÔNG mở AudioRecord, KHÔNG bật playback capture.
            // WebRTC đã sở hữu micro qua JavaAudioDeviceModule (VOICE_COMMUNICATION) và PCM
            // của người kia chỉ có một nguồn đúng: AudioTrackSink.onData của track remote.
            source == SOURCE_CALL_REMOTE ->
                Thread({ captureLoopRemote(sourceLang) }, "lv-audio-capture").apply { start() }
            source == SOURCE_CALL && projection != null ->
                Thread({ captureLoopPlayback(projection, sourceLang) }, "lv-audio-capture").apply { start() }
            else ->
                Thread({ captureLoopLocal(sourceLang) }, "lv-audio-capture").apply { start() }
        }
    }

    /**
     * Khởi tạo engine TTS ở nền rồi công bố kết quả.
     *
     * [TTS_OPEN_TIMEOUT_MS] dài hơn 8 s cũ vì giờ không còn chặn ai: engine chậm thì người
     * dùng vẫn dịch được bình thường, chỉ chưa nghe đọc.
     */
    private fun initTts(targetLang: String, mic: Boolean, gen: Int) = synchronized(ttsInitLock) {
        // Hai phiên có thể khởi tạo chồng nhau trên cùng engine ấm. Chỉ chờ ở luồng
        // lv-tts-init, không chặn Dừng hoặc luồng giao diện trong khi bind.
        if (!capturing || gen != sessionGen) return@synchronized
        if (mic && targetLang == "en") {
            val sample = try {
                PersonalVoice.local(applicationContext).read()
            } catch (_: Exception) {
                // Never silently fall through to a network-capable system voice.
                personalError(gen)
                return@synchronized
            }
            if (sample != null && PersonalVoice.route(targetLang, mic, sample.enabled)) {
                // Serialize assignment with stopSession, not with JNI startup.
                mainHandler.post {
                    if (!capturing || gen != sessionGen) {
                        sample.pcm.fill(0)
                        return@post
                    }
                    personalTts = PersonalSpeechSession(applicationContext, sample.pcm,
                        onStart = { latency ->
                            SessionBus.update { s ->
                                if (capturing && gen == sessionGen) s.copy(metrics = s.metrics.copy(ttsMs = latency)) else s
                            }
                        },
                        onFailure = { personalError(gen) },
                    )
                    SessionBus.update { it.copy(engine = it.engine.copy(tts = "Giọng cá nhân · Anh · AI ngoại tuyến")) }
                }
                return@synchronized
            }
            sample?.pcm?.fill(0)
        }
        if (!SpeechProfile.load(applicationContext, targetLang).bundled) {
            if (capturing && gen == sessionGen) openSessionTts(targetLang, gen)
            return@synchronized
        }
        mainHandler.post {
            if (!capturing || gen != sessionGen) return@post
            personalTts = PersonalSpeechSession(applicationContext, null, targetLang, !mic,
                onStart = { latency -> SessionBus.update { s ->
                    if (capturing && gen == sessionGen) s.copy(metrics = s.metrics.copy(ttsMs = latency)) else s
                } },
                onFailure = { mainHandler.post {
                    if (capturing && gen == sessionGen) SessionBus.update { s ->
                        s.copy(engine = s.engine.copy(tts = ""), errorMsg = appendNote(s.errorMsg,
                            "Không đọc được bằng giọng AI. Vẫn dịch chữ. Thử chọn giọng hệ thống trong Cài đặt."))
                    }
                } },
            )
            SessionBus.update { it.copy(engine = it.engine.copy(tts = "AI ngoại tuyến · $targetLang")) }
        }
    }

    private fun personalError(gen: Int) {
        mainHandler.post {
            if (!capturing || gen != sessionGen) return@post
            SessionBus.update { it.copy(engine = it.engine.copy(tts = ""), errorMsg = appendNote(it.errorMsg,
                "Không dùng được Giọng cá nhân. Vẫn dịch chữ. Hãy tắt giọng này hoặc thu lại mẫu trong Cài đặt.")) }
        }
    }

    private fun openSessionTts(targetLang: String, gen: Int) {
        // Dùng lại instance của phiên trước nếu còn — kể cả phiên trước chạy trong một
        // instance Service khác: mỗi lần tạo mới là mỗi lần bind lại engine, mà trên MIUI
        // bind lại sau khi engine bị unbind làm tiến trình engine đóng băng và onInit
        // không về trong 12 s (đo 14:13:40 và 14:13:52: hai lần timeout liên tiếp, mất
        // giọng đọc cả phiên).
        val engine = tts ?: sharedTts ?: runCatching {
            AndroidTts(applicationContext) { latency ->
                SessionBus.update { s -> s.copy(metrics = s.metrics.copy(ttsMs = latency)) }
            }
        }.getOrElse { e ->
            Log.w(TAG, "khởi tạo TTS hỏng: ${e.message}")
            SessionBus.update { s ->
                s.copy(errorMsg = appendNote(s.errorMsg, "Không đọc được bản dịch: ${e.message}"))
            }
            return
        }
        sharedTts = engine

        val ready = runCatching { engine.open(targetLang, TTS_OPEN_TIMEOUT_MS) }
            .getOrElse { e -> AndroidTts.Readiness(false, "", "", false, e.message ?: "lỗi không rõ") }

        // Phiên có thể đã dừng — hoặc đã có phiên khác mở — trong lúc chờ engine.
        // Đóng ngay để không giữ voice/socket và không đọc bằng sai ngôn ngữ.
        if (!capturing || gen != sessionGen) {
            runCatching { engine.close() }
            return
        }

        if (ready.ok) {
            tts = engine
            Log.i(TAG, "TTS sẵn sàng: ${ready.label} (offline=${ready.offline})")
            SessionBus.update { s -> s.copy(engine = s.engine.copy(tts = ready.label)) }
            if (!ready.offline) Log.w(TAG, ready.message ?: "voice cần mạng")
        } else {
            // Mở hỏng thì giải phóng hẳn: giữ lại một engine nửa sống chỉ tốn bộ nhớ và
            // lần mở sau vẫn hỏng.
            runCatching { engine.release() }
            if (sharedTts === engine) sharedTts = null
            Log.w(TAG, "TTS không dùng được: ${ready.message}")
            // Nói rõ hệ quả để lúc demo không ai tưởng app hỏng: chữ vẫn dịch, chỉ thiếu giọng đọc.
            SessionBus.update { s ->
                s.copy(
                    errorMsg = appendNote(
                        s.errorMsg,
                        "Chưa đọc thành tiếng được: ${ready.message}. " +
                            "Bản dịch vẫn hiện đầy đủ trên màn hình.",
                    )
                )
            }
        }
    }

    /** Ghép/gỡ ghi chú trạng thái — chi tiết quy ước ở [SessionNotes]. */
    private fun appendNote(current: String?, note: String): String = SessionNotes.append(current, note)

    private fun removeNote(current: String?, note: String): String? = SessionNotes.remove(current, note)

    private fun captureLoopLocal(sourceLang: String) {
        val record = openRecord() ?: return
        val prefs = getSharedPreferences("lv_prefs", MODE_PRIVATE)
        val protect = prefs.getBoolean("protectMic", true)
        // Dùng mặc định của UtteranceSegmenter (hangover 700 ms, max 24 s) như hai đường
        // playback/remote. Bản lệch 480 ms/6500 ms tách câu tại khoảng ngập ngừng tự nhiên
        // (500–650 ms) thành nhiều mảnh và cắt cưỡng bức câu dài giữa từ.
        val segmenter = UtteranceSegmenter()
        var blocked = false
        val frame = ByteArray(BYTES_PER_FRAME)
        val floats = FloatArray(SAMPLES_PER_FRAME)

        record.startRecording()
        Log.i(TAG, "bắt đầu thu local: ${SAMPLE_RATE}Hz mono, model cho '$sourceLang'")

        var frames = 0
        // Đếm frame "im lặng tuyệt đối". Micro thật luôn có nhiễu nền, nên một chuỗi dài toàn
        // số 0 không phải phòng yên tĩnh mà là OS đang chặn: khi có cuộc gọi, Android cấp micro
        // riêng cho app gọi và app khác chỉ nhận buffer rỗng. Không báo thì người dùng thấy app
        // "không hoạt động" mà không biết vì sao — log `AudioRecordImpl [mute] f:0` là bằng chứng.
        var digitalZeroFrames = 0
        var warnedMicBlocked = false
        while (capturing) {
            val read = record.read(frame, 0, BYTES_PER_FRAME)
            if (read <= 0) {
                if (read == AudioRecord.ERROR_INVALID_OPERATION) break
                continue
            }
            if (protect && (personalTts?.blocksMic() == true || tts?.blocksMic() == true)) {
                if (!blocked) flushSegmenter(segmenter, "trước khi đọc")
                blocked = true
                segmenter.reset()
                continue
            }
            blocked = false
            val n = if (read < BYTES_PER_FRAME) read else BYTES_PER_FRAME
            val samples = n / 2
            if (isDigitalZero(frame, n)) digitalZeroFrames++ else digitalZeroFrames = 0
            if (!warnedMicBlocked && digitalZeroFrames >= FRAMES_BEFORE_MIC_WARNING) {
                warnedMicBlocked = true
                Log.w(TAG, "micro trả toàn số 0 trong ${digitalZeroFrames * MS_PER_FRAME} ms — nghi app khác giữ micro")
                SessionBus.update { s ->
                    s.copy(
                        errorMsg = appendNote(
                            s.errorMsg,
                            "Micro đang bị ứng dụng khác giữ (thường là cuộc gọi Meet/Zalo): " +
                                "hệ thống chỉ cho app gọi thu tiếng nên app không nghe được gì. " +
                                "Kết thúc cuộc gọi rồi bấm Bắt đầu lại.",
                        )
                    )
                }
            }
            PcmFrames.pcm16ToFloat(frame, n, floats)
            // Hysteresis: ngưỡng cao để mở câu, ngưỡng thấp để giữ câu đang mở.
            // Nhờ vậy phụ âm cuối/âm gió không bị tính thành khoảng lặng giữa từ.
            val startsSpeech = PcmFrames.hasSpeech(frame, n)
            val keepsSpeech = PcmFrames.hasSpeech(frame, n, threshold = PcmFrames.SOFT_THRESHOLD)
            frames++
            val utterance = segmenter.accept(
                if (samples == SAMPLES_PER_FRAME) floats else floats.copyOf(samples),
                startsSpeech,
                keepsSpeech,
            )
            if (utterance != null) submitUtterance(utterance)
        }

        // Dừng thu giữa câu: vẫn chấm câu đang dở thay vì nuốt mất.
        flushSegmenter(segmenter, "thu local")

        runCatching { record.stop() }
        record.release()
        Log.i(TAG, "kết thúc thu local (frames=$frames, bỏ ${segmenter.droppedCount} đoạn ngắn)")
    }

    /**
     * Đẩy câu vào hàng đợi xử lý.
     *
     * Hàng đợi có biên: nếu ASR chậm hơn thời gian thực, chờ vô hạn chỉ làm độ trễ tăng dần
     * đến mức bản dịch hiện ra sau khi người ta đã bỏ đi. Giữ 8 câu thay vì 3 làm giảm mạnh
     * mất mảnh khi người nói liên tục; nếu thiết bị vẫn quá chậm thì vẫn bỏ câu **cũ nhất**
     * và ghi log để số đo không bị giấu.
     */
    private fun submitUtterance(utterance: FloatArray) {
        val ex = worker ?: return
        // Không ghi PCM ra đĩa trong phiên dịch, kể cả trên APK debug.
        if (ex.queue.size >= MAX_PENDING_UTTERANCES) {
            ex.queue.poll()?.let {
                droppedUtterances++
                Log.w(TAG, "hàng đợi đầy — bỏ câu cũ (tổng $droppedUtterances)")
            }
        }
        // V3-1: bản cũ gọi thẳng `ex.execute`, và đó là chỗ chết người. `stopSession()` shutdown
        // worker TRƯỚC khi luồng thu kịp thoát (bản cũ còn không join), nên khi người dùng gác
        // máy đúng lúc đang có câu dở, `execute` ném RejectedExecutionException **trên luồng thu**
        // — không phải main thread, nên không có ai bắt và Android coi là crash rồi giết cả tiến
        // trình. Mất câu cuối là chuyện nhỏ; mất tiến trình giữa cuộc gọi là chuyện lớn.
        runCatching { ex.execute { runUtterance(utterance) } }
            .onFailure { t ->
                Log.w(TAG, "worker đã dừng — bỏ câu cuối (${utterance.size} mẫu): ${t.javaClass.simpleName}")
            }
    }

    /**
     * Chấm câu đang dở của [segmenter] rồi đẩy vào hàng đợi — dùng chung cho **cả ba** vòng thu:
     * [captureLoopLocal], [captureLoopPlayback] và [captureLoopRemote].
     *
     * Vì sao phải đi qua đây thay vì gọi `segmenter.flush()` tại chỗ: đây là đoạn cuối cùng còn
     * chạy được SAU khi `stopSession()` đã `shutdown()` worker, nên nó là nguồn
     * `RejectedExecutionException` thứ hai (V3-1). Trước bản này chỉ nhánh remote được bọc, hai
     * nhánh micro và playback vẫn để exception thoát ra khỏi luồng thu thường → Android giết
     * tiến trình. Một helper cho cả ba để không nhánh nào bị bỏ sót lần sau.
     */
    private fun flushSegmenter(segmenter: UtteranceSegmenter, where: String) {
        runCatching { segmenter.flush()?.let { submitUtterance(it) } }
            .onFailure { t -> Log.w(TAG, "$where: không chấm được câu cuối: ${t.javaClass.simpleName}", t) }
    }

    private var droppedUtterances = 0

    private fun runUtterance(utterance: FloatArray) {
        val p = pipeline ?: return
        val out = try {
            p.process(utterance)
        } catch (t: Throwable) {
            Log.e(TAG, "xử lý câu lỗi: ${t.message}", t)
            null
        } ?: return
        publish(out, utterance.size * 1000 / SAMPLE_RATE)
    }

    /**
     * Xuất một kết quả ra HUD/nhật ký/TTS.
     *
     * @param audioMs độ dài audio nguồn, 0 khi kết quả đến từ [flushPending] (câu gom từ nhiều
     *   mảnh nên không có một độ dài duy nhất).
     */
    private fun publish(out: OnDevicePipeline.Outcome, audioMs: Int) {
        if (out.sourceText.isEmpty()) return

        if (out.pending) {
            // Mảnh chưa đủ thành câu: hiện chữ đang nghe được, **không** đọc lên và **không**
            // ghi nhật ký hội thoại. Ghi bây giờ thì bản tóm tắt cuối phiên sẽ đầy mảnh vụn.
            SessionBus.update { s ->
                s.copy(
                    hud = s.hud.copy(sourceText = out.sourceText, translatedText = ""),
                    metrics = s.metrics.copy(
                        asrMs = out.asrMs.toInt(),
                        mtMs = 0,
                        ttsMs = 0,
                        tier = "on-device",
                        e2eMs = out.asrMs.toInt(),
                        rtf = if (audioMs > 0) out.asrMs.toFloat() / audioMs else 0f,
                    ),
                )
            }
            Log.i(TAG, "gom câu: asr ${out.asrMs}ms, chờ dịch: \"${out.sourceText}\"")
            armIdleFlush()
            return
        }

        // Câu đã trọn: huỷ hẹn giờ flush, nếu không một câu vừa dịch xong sẽ bị dịch lại lần
        // nữa khi bộ đếm chạy hết.
        cancelIdleFlush()

        val computeMs = out.asrMs + out.mtMs
        SessionBus.update { s ->
            s.copy(
                hud = s.hud.copy(
                    sourceText = out.sourceText,
                    translatedText = out.translated ?: "",
                ),
                metrics = s.metrics.copy(
                    asrMs = out.asrMs.toInt(),
                    mtMs = out.mtMs.toInt(),
                    ttsMs = 0,
                    tier = "on-device",
                    e2eMs = computeMs.toInt(),
                    // RTF < 1 nghĩa là nhanh hơn thời gian thực; đo trên chính câu vừa xử lý.
                    rtf = if (audioMs > 0) computeMs.toFloat() / audioMs else 0f,
                ),
            )
        }
        Log.i(TAG, "câu ${audioMs}ms → asr ${out.asrMs}ms, mt ${out.mtMs}ms: \"${out.sourceText}\"")

        // Ghi vào nhật ký hội thoại để tóm tắt về sau. Transcript giữ bản trong RAM cho UI và
        // cho prompt tóm tắt; TranscriptLog ghi thêm một bản xuống SQLite để xem lại được sau
        // khi thoát app. Chỉ ghi câu đã qua ASR — câu rỗng đã bị lọc ở trên.
        Transcript.append(out.sourceText, out.translated.orEmpty(), out.asrMs, out.mtMs.takeIf { out.mtAvailable })
            ?.let { TranscriptLog.record(it) }

        // OD-4: đọc bản dịch. speak() chỉ xếp hàng; độ trễ tới lúc engine thật sự phát
        // được báo lại qua callback và ghi vào metrics.ttsMs.
        val spoken = out.translated?.takeIf { it.isNotBlank() }
            ?.let { personalTts?.speak(it) ?: tts?.speak(it, separateFromCapture = capturingCall) } ?: false
        Log.i(TAG, "tts: ${if (spoken) "đã xếp hàng" else "không đọc"}")
        // Ghi bản thô khi glossary có sửa: cần đối chiếu được "model nghe gì" với "đã sửa gì",
        // nếu không thì một mục từ sai sẽ sửa câu đúng mà không ai biết.
        if (out.glossaryFixes > 0) {
            Log.i(TAG, "glossary sửa ${out.glossaryFixes} chỗ — thô: \"${out.rawText}\"")
        }
    }

    /**
     * Hẹn dịch phần đang chờ sau [IDLE_FLUSH_MS] im lặng.
     *
     * Vì sao phải có: bộ gom câu chờ dấu kết câu hoặc trần ký tự. Người nói một câu ngắn mà
     * ASR không chèn dấu chấm (rất thường gặp với câu cụt) thì không mảnh nào chốt được câu,
     * và nếu không có hẹn giờ này bản dịch **không bao giờ** hiện ra.
     *
     * Vì sao đẩy sang [worker] thay vì dịch ngay tại thread hẹn giờ: `OnDevicePipeline` không
     * thread-safe (session ORT dùng chung) — mọi lời gọi `process`/`flushPending` phải nằm trên
     * cùng một luồng.
     */
    private fun armIdleFlush() {
        val timer = idleTimer ?: return
        cancelIdleFlush()
        val task = object : TimerTask() {
            override fun run() {
                // TimerTask là lớp trừu tượng nên phải khai báo object, không dùng lambda được.
                // Chuyển sang worker vì pipeline không thread-safe.
                worker?.execute { flushPendingNow() }
            }
        }
        idleFlush = try {
            timer.schedule(task, if (capturingCall) IDLE_FLUSH_MS else 400L)
            task
        } catch (t: Throwable) {
            // Timer đã bị đóng do dừng phiên — không có gì phải cứu.
            Log.w(TAG, "không hẹn được giờ flush: ${t.message}")
            null
        }
    }

    private fun cancelIdleFlush() {
        idleFlush?.cancel()
        idleFlush = null
    }

    private fun flushPendingNow() {
        if (!capturing) return
        val p = pipeline ?: return
        val out = try {
            p.flushPending()
        } catch (t: Throwable) {
            Log.e(TAG, "flush câu đang chờ lỗi: ${t.message}", t)
            null
        } ?: return
        publish(out, audioMs = 0)
    }

    // ----------------------------------------------------------- CAPTURE ----

    /**
     * Cả frame là số 0 tuyệt đối? Micro thật không bao giờ như vậy (luôn có nhiễu nền cỡ vài
     * đơn vị), nên đây là dấu hiệu OS đang trả buffer rỗng cho app.
     */
    private fun isDigitalZero(pcm: ByteArray, len: Int, offset: Int = 0): Boolean {
        val end = offset + len
        for (i in offset until end) if (pcm[i] != 0.toByte()) return false
        return true
    }

    /** Mở AudioRecord 16 kHz mono, hoặc báo lỗi và trả null. */
    private fun openRecord(): AudioRecord? {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            SessionBus.setError("AudioRecord không hỗ trợ cấu hình 16 kHz mono.")
            return null
        }
        val bufferLen = maxOf(minBuf, BYTES_PER_FRAME * 4)
        @Suppress("MissingPermission") // đã check ở startSession
        val record = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                AudioRecord.Builder()
                    .setAudioSource(micSource)
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(bufferLen)
                    .build()
            } else {
                AudioRecord(
                    micSource,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufferLen,
                )
            }
        } catch (t: Throwable) {
            SessionBus.setError("Không mở được micro: ${t.message}")
            return null
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            SessionBus.setError("AudioRecord không khởi tạo được (state=${record.state}).")
            record.release()
            return null
        }
        return record
    }

    private fun captureLoopWs(route: CaptureRoute, ws: WsClient, projection: MediaProjection?, gen: Int) {
        val lane = route.lane
        val frameStats = FrameStats()
        var seq = 0
        var recorder: AudioRecord? = null
        fun active() = capturing && gen == sessionGen
        try {
            // Chỉ mở nguồn khi máy chủ đã nhận phiên; không thu trước rồi bỏ khung đầu.
            while (active() && SessionBus.state.value.conn != ConnState.READY) Thread.sleep(10)
            if (!active()) return
            val record = if (route.playback) openPlaybackRecord(requireNotNull(projection)) else openRecord()
            if (record == null) return
            recorder = record
            val frames = WsFrames(record.sampleRate)
            val block = ByteArray(record.sampleRate / 50 * 2)
            var silent = 0
            var warned = false
            val limit = if (route.playback) FRAMES_BEFORE_NO_CALL_AUDIO_WARNING else FRAMES_BEFORE_MIC_WARNING
            val note = if (route.playback) NO_CALL_AUDIO_NOTE else "Micro chưa có tín hiệu. Kiểm tra ứng dụng đang giữ micro."
            if (!active()) return
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            Log.i(TAG, "bắt đầu thu: lane=$lane, source=${record.audioSource}, ${record.sampleRate}Hz mono")
            while (active()) {
                val read = record.read(block, 0, block.size)
                check(read >= 0) { "AudioRecord.read=$read" }
                if (read == 0) continue
                frames.feed(block, read) { pcm ->
                    if (!active()) return@feed
                    silent = if (isDigitalZero(pcm, pcm.size)) silent + 1 else 0
                    if (warned != (silent >= limit) && SessionBus.state.value.conn == ConnState.READY) {
                        warned = silent >= limit
                        SessionBus.update { s -> s.copy(errorMsg = if (warned) appendNote(s.errorMsg, note)
                            else removeNote(s.errorMsg, note)) }
                    }
                    val ok = ws.sendFrame(pcm, lane, seq++, SystemClock.elapsedRealtime(), PcmFrames.hasSpeech(pcm, pcm.size))
                    frameStats.onSend(ok)
                    if (seq % 500 == 0) Log.i(TAG, "ws $lane ${frameStats.summary()}")
                }
            }
        } catch (e: Exception) {
            if (active()) Log.w(TAG, "Không thu được $lane: ${e.javaClass.simpleName}")
        } finally {
            runCatching { recorder?.stop() }
            recorder?.release()
            Log.i(TAG, "kết thúc thu (seq=$seq, ws ${frameStats.summary()}, lane=$lane)")
            if (active()) mainHandler.post {
                if (active()) {
                    stopSession()
                    SessionBus.setError(if (route.playback) "Không thể thu âm ứng dụng. Hãy kiểm tra quyền chia sẻ."
                        else "Không thể thu micro. Hãy kiểm tra quyền hoặc chọn chế độ micro khác.")
                    stopSelfUnlessInCall("lỗi nguồn âm thanh")
                }
            }
        }
    }

    // -------------------------------------------------- CALL AUDIO (Meet) ----

    /**
     * Dựng phiên [MediaProjection] từ kết quả người dùng đã đồng ý ở MainActivity.
     *
     * Vì sao phải có bước này: Android không cho app đọc tiếng của app khác qua micro —
     * trong cuộc gọi, app gọi giữ micro độc quyền và app khác chỉ nhận buffer rỗng.
     * `AudioPlaybackCapture` là API hợp pháp duy nhất để lấy phần âm thanh đang phát ra,
     * và nó bắt buộc đi kèm một phiên MediaProjection do người dùng bấm đồng ý.
     */
    private fun openProjection(intent: Intent): MediaProjection? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            SessionBus.setError(
                "Máy chạy Android cũ hơn 10 nên không có API chia sẻ âm thanh cuộc gọi. " +
                    "Dùng nguồn micro, hoặc dùng bản dịch của chính app gọi."
            )
            return null
        }
        val code = intent.getIntExtra(EXTRA_PROJ_CODE, Int.MIN_VALUE)
        @Suppress("DEPRECATION")
        val data: Intent? = intent.getParcelableExtra(EXTRA_PROJ_DATA)
        if (code == Int.MIN_VALUE || data == null) {
            SessionBus.setError(
                "Chưa có quyền chia sẻ âm thanh. Bấm Bắt đầu rồi đồng ý hộp thoại " +
                    "\"Bắt đầu ghi hoặc chia sẻ màn hình\" của hệ thống."
            )
            return null
        }
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        val proj = runCatching { mgr?.getMediaProjection(code, data) }.getOrNull()
        if (proj == null) {
            SessionBus.setError("Không mở được phiên chia sẻ âm thanh. Thử bấm Bắt đầu lại.")
            return null
        }
        // Người dùng tắt chia sẻ từ thanh thông báo → dừng phiên cho khớp trạng thái thật.
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.i(TAG, "phiên chia sẻ âm thanh bị đóng — dừng thu")
                if (projectionRef === proj) {
                    stopSession()
                    stopSelfUnlessInCall("đã dừng chia sẻ")
                }
            }
        }, Handler(Looper.getMainLooper()))
        projectionRef = proj
        return proj
    }

    /** Giữ tham chiếu để đóng đúng lúc dừng phiên (rò phiên sẽ hiện biểu tượng chia sẻ mãi). */
    private var projectionRef: MediaProjection? = null

    /**
     * Thu **âm thanh phát ra** từ app khác (Meet/Zalo) rồi đưa qua cùng đường xử lý với micro.
     *
     * Khác captureLoopLocal ở hai điểm, cả hai đều do nguồn âm thanh khác:
     * - tần số lấy mẫu do thiết bị quyết định (48 kHz trên máy này) nên phải hạ xuống 16 kHz;
     * - "toàn số 0" ở đây **không** phải micro bị chặn mà là chưa ai nói, nên chỉ nhắc nhẹ
     *   chứ không kết luận hỏng.
     */
    private fun captureLoopPlayback(projection: MediaProjection, sourceLang: String) {
        val record = openPlaybackRecord(projection) ?: return
        val segmenter = UtteranceSegmenter()
        val rate = record.sampleRate
        val resampler = CaptureResampler(rate, SAMPLE_RATE)
        val inBytes = maxOf(rate / 50 * 2, 1024)
        val inBuf = ByteArray(inBytes)
        val floats = FloatArray(SAMPLES_PER_FRAME)
        // Gom phần dư giữa hai lần resample: nếu bỏ đi, mỗi block sẽ hụt vài mẫu và câu
        // nói bị lệch dần cho tới khi ASR không nhận ra.
        var carry = ByteArray(0)

        record.startRecording()
        Log.i(TAG, "bắt đầu thu âm thanh cuộc gọi: ${rate}Hz → ${SAMPLE_RATE}Hz, model cho '$sourceLang'")

        var frames = 0
        var silentFrames = 0
        var totalBytes = 0L
        var warnedNoAudio = false
        // Đã từng nghe được tiếng chưa. Cảnh báo "chưa nghe thấy âm thanh" chỉ đúng khi CHƯA
        // từng có tiếng; nếu bật lại mỗi lần im lâu (khoảng lặng giữa hai câu) thì cảnh báo
        // hiện mãi cạnh bản dịch đúng và người dùng tưởng app hỏng.
        var heardAudio = false
        // Đọc lỗi liên tiếp: chờ như đường WS (check fail), nhưng không chết vòng thu im lặng.
        // Lỗi tạm (-2 quay lại) có thể hồi phục, nhưng lỗi lặp + chưa từng có dữ liệu là tín hiệu
        // phiên chia sẻ đã chết → báo lỗi một lần và dừng. Trước đây vòng lặp chờ 20 ms vô hạn.
        val readGuard = PlaybackReadGuard()
        while (capturing) {
            val read = record.read(inBuf, 0, inBuf.size)
            if (read <= 0) {
                // Ghi lại mã lỗi: nếu luồng loopback không được cấp dữ liệu thì read trả
                // ERROR_* mãi mãi, và nếu không log thì app "chạy" mà im lặng tuyệt đối.
                if (read != 0) Log.w(TAG, "playback read trả mã lỗi $read")
                if (read == AudioRecord.ERROR_INVALID_OPERATION) break
                if (read != 0 && readGuard.onReadError()) {
                    Log.w(TAG, "playback: ${readGuard.consecutiveErrors} lần read lỗi liên tiếp, chưa có dữ liệu — dừng phiên")
                    mainHandler.post {
                        stopSession()
                        SessionBus.setError(NO_CALL_AUDIO_NOTE)
                        stopSelfUnlessInCall("lỗi nguồn âm thanh")
                    }
                    break
                }
                Thread.sleep(20)
                continue
            }
            readGuard.onReadOk()
            totalBytes += read
            val out = resampler.feed(inBuf, read)
            if (out.isEmpty()) continue
            val pcm = if (carry.isEmpty()) out else carry + out
            var offset = 0
            while (pcm.size - offset >= BYTES_PER_FRAME) {
                if (!capturing) break
                if (isDigitalZero(pcm, BYTES_PER_FRAME, offset)) {
                    silentFrames++
                } else {
                    silentFrames = 0
                    heardAudio = true
                    readGuard.onAudioHeard()
                }
                // Chỉ cảnh báo khi phiên này CHƯA từng có tiếng. Sau khi đã nghe được ít nhất
                // một frame, im lặng chỉ là khoảng lặng giữa hai câu — không phải lỗi.
                if (!warnedNoAudio && !heardAudio && silentFrames >= FRAMES_BEFORE_NO_CALL_AUDIO_WARNING) {
                    warnedNoAudio = true
                    Log.w(TAG, "chưa nhận được âm thanh cuộc gọi sau ${silentFrames * MS_PER_FRAME} ms")
                    SessionBus.update { s ->
                        s.copy(errorMsg = appendNote(s.errorMsg, NO_CALL_AUDIO_NOTE))
                    }
                }
                // Đã có tiếng thì gỡ cảnh báo cũ. Không gỡ thì cảnh báo "chưa nghe thấy âm thanh"
                // nằm mãi cạnh một bản dịch đúng, người dùng tưởng app lỗi.
                if (warnedNoAudio && heardAudio) {
                    warnedNoAudio = false
                    SessionBus.update { s -> s.copy(errorMsg = removeNote(s.errorMsg, NO_CALL_AUDIO_NOTE)) }
                }
                PcmFrames.pcm16ToFloat(pcm, BYTES_PER_FRAME, floats, offset)
                val startsSpeech = PcmFrames.hasSpeech(pcm, BYTES_PER_FRAME, offset)
                val keepsSpeech = PcmFrames.hasSpeech(
                    pcm, BYTES_PER_FRAME, offset, PcmFrames.SOFT_THRESHOLD,
                )
                frames++
                // Nhịp 4 giây: phân biệt "không có dữ liệu" với "có dữ liệu nhưng toàn số 0".
                if (frames % 200 == 0) Log.i(TAG, "playback: frames=$frames bytes=$totalBytes silent=$silentFrames")
                val utterance = segmenter.accept(floats, startsSpeech, keepsSpeech)
                if (utterance != null) submitUtterance(utterance)
                offset += BYTES_PER_FRAME
            }
            carry = if (offset < pcm.size) pcm.copyOfRange(offset, pcm.size) else ByteArray(0)
        }

        flushSegmenter(segmenter, "thu âm thanh cuộc gọi")

        runCatching { record.stop() }
        record.release()
        Log.i(TAG, "kết thúc thu âm thanh cuộc gọi (frames=$frames)")
    }

    /**
     * Thu tiếng của **người kia** trong cuộc gọi WebRTC 1-1 để dịch tại chỗ.
     *
     * Khác cả [captureLoopLocal] và [captureLoopPlayback] ở chỗ **không mở AudioRecord nào**:
     * - Micro đã thuộc `JavaAudioDeviceModule` của WebRTC (`VOICE_COMMUNICATION` + AEC/NS phần
     *   cứng). Mở thêm recorder thứ hai là tranh thiết bị: một trong hai bên nhận toàn số 0.
     * - Playback capture cũng không dùng: nó thu *mọi* thứ phát ra loa, tức là thu cả bản dịch
     *   TTS của chính app → app tự dịch lời mình, đúng thứ yêu cầu #4 cấm.
     *
     * PCM lấy từ [RemoteAudioSink] — sink gắn vào đúng `org.webrtc.AudioTrack` của track remote,
     * nên chỉ chứa tiếng người kia, đã qua jitter buffer, không phụ thuộc loa/tai nghe/âm lượng.
     *
     * Phần nặng (downmix, hạ 48k→16k, cắt frame 20 ms) nằm ở **luồng này**, không phải audio
     * thread của WebRTC: `onData` chỉ copy byte rồi xếp hàng.
     */
    private fun captureLoopRemote(sourceLang: String) {
        val sink = RemoteAudioSink()
        val segmenter = UtteranceSegmenter()
        val resampler = PcmResampler()
        val floats = FloatArray(SAMPLES_PER_FRAME)

        // Nối vào track remote đã công bố (nếu UI công bố sau thì CallAudioHub.attach đẩy vào
        // sink này; nếu công bố trước thì bind() gắn ngay).
        CallAudioHub.bind(sink)
        val pendingTrack = CallAudioHub.currentTrack()
        Log.i(
            TAG,
            "bắt đầu nghe track remote (model '$sourceLang', track=" +
                (pendingTrack?.let { "đã có (id=${it.id()})" } ?: "chưa có — chờ") + ")",
        )

        var frames = 0
        var silentFrames = 0
        var heardAudio = false
        var waitedMs = 0L
        var warnedNoAudio = false
        val waitWarnMs = TRACK_WAIT_WARN_MS

        // Đẩy các frame 20 ms vào bộ chia câu. Tách thành hàm cục bộ vì còn dùng lại ở lần
        // `flush()` cuối phiên: phần đuôi ngắn hơn 320 sample không được phép bỏ (F5).
        //
        // [force] dành riêng cho lần flush cuối (R2-3): `stopSession()` đặt `capturing = false`
        // TRƯỚC khi luồng này thoát, nên nếu vẫn kiểm tra `capturing` thì đuôi ≤20 ms — đúng là
        // âm tiết cuối người kia vừa nói — bị bỏ đúng lúc cần nhất.
        fun push(out: List<ByteArray>, force: Boolean = false) {
            for (frame in out) {
                if (!capturing && !force) return
                if (isDigitalZero(frame, frame.size)) {
                    silentFrames++
                } else {
                    silentFrames = 0
                    heardAudio = true
                }
                // Đã có tiếng thì gỡ ghi chú "chưa nghe thấy âm thanh" cũ, nếu không nó
                // nằm mãi cạnh một bản dịch đúng và người dùng tưởng app hỏng.
                if (warnedNoAudio && heardAudio) {
                    warnedNoAudio = false
                    SessionBus.update { s ->
                        s.copy(errorMsg = removeNote(s.errorMsg, NO_REMOTE_AUDIO_NOTE))
                    }
                }
                // Frame cuối của flush có thể ngắn hơn 640 byte; đọc theo đúng độ dài
                // thật thay vì đệm 0 cho đủ (đệm 0 = thêm im lặng giả vào câu).
                val samples = frame.size / 2
                PcmFrames.pcm16ToFloat(frame, frame.size, floats)
                val startsSpeech = PcmFrames.hasSpeech(frame, frame.size)
                val keepsSpeech = PcmFrames.hasSpeech(
                    frame, frame.size, 0, PcmFrames.SOFT_THRESHOLD,
                )
                frames++
                if (frames % 200 == 0) {
                    Log.i(
                        TAG,
                        "remote: frames=$frames bytes=${sink.receivedBytes} " +
                            "silent=$silentFrames dropped=${sink.droppedBlocks}",
                    )
                }
                val utterance = segmenter.accept(
                    if (samples == SAMPLES_PER_FRAME) floats else floats.copyOf(samples),
                    startsSpeech,
                    keepsSpeech,
                )
                if (utterance != null) submitUtterance(utterance)
            }
        }

        try {
            while (capturing) {
                val block = sink.take(TAKE_TIMEOUT_MS)
                if (block == null) {
                    // Không có block: chưa có track, hoặc track im lặng. Chỉ nhắc MỘT lần và chỉ
                    // khi chưa từng nghe được tiếng — im lặng giữa hai câu không phải lỗi.
                    waitedMs += TAKE_TIMEOUT_MS
                    if (!warnedNoAudio && !heardAudio && waitedMs >= waitWarnMs) {
                        warnedNoAudio = true
                        Log.w(TAG, "chưa có PCM từ track remote sau ${waitedMs} ms (track=${sink.isAttached})")
                        SessionBus.update { s ->
                            s.copy(errorMsg = appendNote(s.errorMsg, NO_REMOTE_AUDIO_NOTE))
                        }
                    }
                    continue
                }
                waitedMs = 0L
                try {
                    // `bytes` chứ không phải pcm.size: buffer lấy từ pool có thể dài hơn block.
                    push(resampler.feed(block.pcm, block.sampleRate, block.channels, block.bytes))
                } catch (t: Throwable) {
                    // F2: trước đây ngoại lệ ở đây thoát khỏi vòng lặp và giết luồng thu trong
                    // im lặng, để lại `capturing = true` — phiên trông như đang chạy nhưng không
                    // còn frame nào đi tiếp. Giờ: ghi log, báo lỗi lên UI và dừng phiên cho khớp
                    // trạng thái thật, thay vì để người dùng chờ một bản dịch không bao giờ tới.
                    Log.e(TAG, "lỗi khi xử lý PCM track remote — dừng phiên", t)
                    SessionBus.setError("Lỗi xử lý âm thanh cuộc gọi: ${t.javaClass.simpleName}")
                    Handler(Looper.getMainLooper()).post {
                        if (capturing) {
                            stopSession()
                            // Trong cuộc gọi thì KHÔNG stopSelf: service đang giữ foreground
                            // type `microphone` cho micro của WebRTC (F6). Huỷ service giữa cuộc
                            // gọi là tắt micro của cả tiến trình trên Android 14.
                            if (!CallTranslation.inCall) stopSelf()
                        }
                    }
                    break
                } finally {
                    // Trả buffer về pool ngay cả khi resample ném: mất buffer ở đây là audio
                    // thread phải cấp phát mới giữa lúc đang chạy.
                    sink.recycle(block.pcm)
                }
            }
        } finally {
            // Gỡ sink khỏi track và bỏ block còn lại. KHÔNG dispose track: nó thuộc CallSession.
            CallAudioHub.unbind(sink)
            sink.close()
            // F5: frame cuối ngắn hơn 320 sample vẫn nằm trong resampler. Không đẩy nốt thì đuôi
            // câu (tới 20 ms) bị mất — với câu ngắn, đó đúng là âm tiết cuối người kia vừa nói.
            // `force = true` vì `stopSession()` đã đặt `capturing = false` trước khi luồng này
            // thoát, nên lần đẩy cuối sẽ bị chặn nếu không bỏ qua cờ đó (R2-3).
            runCatching { push(resampler.flush(), force = true) }
                .onFailure { t -> Log.w(TAG, "flush nốt frame cuối lỗi", t) }
            // V3-1: đây chính là chỗ review vòng 3 chỉ ra — câu dở của người kia phải được chấm
            // qua helper có bọc, không gọi thẳng `submitUtterance`.
            flushSegmenter(segmenter, "nghe track remote")
            Log.i(
                TAG,
                "kết thúc nghe track remote (frames=$frames, bytes=${sink.receivedBytes}, " +
                    "bỏ ${sink.droppedBlocks} block, format lạ ${sink.wrongFormatBlocks})",
            )
        }
    }

    /**
     * Mở AudioRecord đọc âm thanh phát ra.
     *
     * Vì sao phải thử nhiều tần số thay vì một: 16 kHz có thể bị từ chối khi nguồn là âm
     * thanh hệ thống, nên thử từ tần số thấp tới tần số thiết bị rồi mới bỏ cuộc.
     *
     * Cấu hình usage chỉ còn một: `AudioPlaybackCaptureConfiguration` của AOSP chỉ chấp nhận
     * MEDIA/GAME/UNKNOWN, mọi usage khác ném `IllegalArgumentException` ngay trong `build()`,
     * nên nhánh VOICE_COMMUNICATION cũ không bao giờ dựng được — xem comment trong hàm.
     *
     * Còn lý do phải tránh rule voice-communication: `AudioService.isPolicyRegisterAllowed`
     * (AOSP, android14+) chỉ cấp phép đăng ký AudioMix khi mix không đòi quyền hệ thống.
     * Mix có rule khớp voice-communication mà route flag không phải
     * `LOOP_BACK_RENDER` thì nó bật cờ requireModifyRouting → đòi `MODIFY_AUDIO_ROUTING`,
     * quyền chỉ app hệ thống có, nên `AudioRecord.Builder` ném
     * "could not register audio policy" và ta mất luôn cả tiếng media.
     */
    private fun openPlaybackRecord(projection: MediaProjection): AudioRecord? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        // Loại chính app này khỏi mix thu: loa đọc bản dịch (AudioPlayer dùng USAGE_MEDIA ở
        // đường WS) nằm trong đúng tập usage được phép thu, nên không loại thì app nghe lại
        // chính bản dịch của mình và dịch vòng tròn. Đường TTS on-device đã tách sang
        // STREAM_NOTIFICATION, nhưng excludeUid là chốt chặn cho mọi nguồn phát nội bộ khác.
        val selfUid = Process.myUid()
        // Đã bỏ nhánh voice-communication (2026-12-12): AOSP chỉ chấp nhận
        // MEDIA/GAME/UNKNOWN trong AudioPlaybackCaptureConfiguration, mọi usage khác ném
        // IllegalArgumentException ngay khi build. Đo thật lúc Telegram đang gọi:
        // frames=1000 silent=1000 — xem .agent-teams/reports/telegram-live-call.md.
        val makers = listOf<() -> AudioPlaybackCaptureConfiguration>(
            {
                AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .excludeUid(selfUid)
                    .build()
            },
        )
        val labels = arrayOf("media+unknown+game")

        // 16 kHz có thể bị từ chối khi nguồn là âm thanh hệ thống, nên thử từ tần số thấp
        // tới tần số thiết bị rồi mới bỏ cuộc — hạ tần số sau đó vẫn rẻ hơn là không thu được.
        for ((idx, make) in makers.withIndex()) {
            val config = try {
                make()
            } catch (e: Exception) {
                Log.w(TAG, "playback capture: cấu hình ${labels[idx]} hỏng — ${e.message}")
                continue
            }
            for (rate in intArrayOf(SAMPLE_RATE, 48_000, 44_100)) {
                val minBuf = AudioRecord.getMinBufferSize(
                    rate,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                if (minBuf <= 0) {
                    Log.w(TAG, "playback capture: ${labels[idx]} $rate Hz bị từ chối ở getMinBufferSize=$minBuf")
                    continue
                }
                // Ghi lại lý do hỏng của từng tổ hợp: im lặng bỏ qua thì không bao giờ biết
                // máy từ chối vì đâu (thiếu quyền, sai buffer, hay projection đã đóng).
                var why = ""
                @Suppress("MissingPermission")
                val record = runCatching {
                    AudioRecord.Builder()
                        .setAudioFormat(
                            AudioFormat.Builder()
                                .setSampleRate(rate)
                                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                .build()
                        )
                        .setBufferSizeInBytes(maxOf(minBuf, rate / 50 * 2 * 4))
                        .setAudioPlaybackCaptureConfig(config)
                        .build()
                }.getOrElse { e ->
                    why = "${e.javaClass.simpleName}: ${e.message}"
                    null
                }
                if (record == null) {
                    Log.w(TAG, "playback capture: ${labels[idx]} $rate Hz hỏng — $why")
                    continue
                }
                if (record.state == AudioRecord.STATE_INITIALIZED) {
                    Log.i(TAG, "playback capture: mở được ${labels[idx]} ở $rate Hz (minBuf=$minBuf)")
                    return record
                }
                Log.w(TAG, "playback capture: ${labels[idx]} $rate Hz state=${record.state}")
                record.release()
            }
        }
        SessionBus.setError(
            "Máy không mở được luồng thu âm thanh hệ thống. Dùng nguồn micro thay thế."
        )
        return null
    }

    // ---------------------------------------------------------- LIFECYCLE ----

    private fun stopSession() {
        // Tăng số hiệu phiên TRƯỚC khi đóng bất cứ thứ gì: nếu `pipeline.load()` đang chạy ở
        // thread `lv-pipeline-load`, callback nạp xong phải thấy số hiệu đã đổi để đóng pipeline
        // và KHÔNG mở AudioRecord sau khi người dùng đã bấm Dừng (xem [startLocalSession]).
        sessionGen++
        capturing = false
        personalTts?.close()
        personalTts = null
        // Đóng phiên lịch sử TRƯỚC khi dừng worker: câu cuối cùng trong hàng đợi còn có thể
        // được xử lý trong 2 s awaitTermination bên dưới, và nó cần phiên còn mở để ghi vào.
        // Vì vậy đóng sau khi worker đã cạn — xem cuối hàm.
        val capture = captureThread
        val playback = playbackThread
        playbackThread = null
        captureThread = null
        capture?.interrupt()
        playback?.interrupt()
        // V3-1: phải ĐỢI luồng thu thoát hẳn TRƯỚC khi shutdown worker. Bản cũ chỉ interrupt
        // rồi bỏ tham chiếu ngay, nên luồng thu vẫn còn chạy tới `flushSegmenter` → `submitUtterance`
        // → `ex.execute` sau khi worker đã đóng. Kể cả đã bọc runCatching thì câu dở vẫn bị bỏ,
        // tức là mất đúng phần mà R2-3 muốn cứu. Join có hạn 500 ms: luồng thu chỉ cần thoát
        // vòng đọc và chấm câu cuối, không có việc gì giữ nó lâu hơn.
        runCatching { capture?.join(CAPTURE_JOIN_MS) }
            .onFailure { t -> Log.w(TAG, "không join được luồng thu: ${t.javaClass.simpleName}") }
        // Đóng phiên chia sẻ: giữ lại sẽ để biểu tượng "đang chia sẻ" trên thanh trạng thái
        // và hệ thống có thể chặn lần bắt đầu sau.
        runCatching { playback?.join(CAPTURE_JOIN_MS) }
        runCatching { projectionRef?.stop() }
        projectionRef = null
        ws?.stop(); ws = null
        player?.stop(); player = null
        SessionBus.player = null

        cancelIdleFlush()
        idleTimer?.cancel()
        idleTimer = null
        worker?.let { ex ->
            // Đặt flush sau các utterance đã xếp hàng: câu cuối đang gom không được mất chỉ vì
            // người dùng bấm Dừng trước khi hẹn giờ 1.2 s hết hạn.
            runCatching {
                ex.execute {
                    pipeline?.flushPending()?.let { publish(it, audioMs = 0) }
                }
            }
            ex.shutdown()
            // Chờ tối đa 2 s để câu cuối cùng kịp hiện lên, rồi cắt.
            runCatching { ex.awaitTermination(2, TimeUnit.SECONDS) }
            ex.shutdownNow()
        }
        worker = null
        pipeline?.close()
        pipeline = null
        // Đóng phiên lịch sử sau khi worker cạn (xem chú thích đầu hàm). Câu cuối cùng đã kịp ghi
        // thì đóng; nếu không có phiên nào mở, hàm này no-op.
        TranscriptLog.endSession()
        // TTS trước SessionBus.setConn: ngừng đọc ngay. KHÔNG release() và KHÔNG bỏ tham
        // chiếu — giữ binding ấm để phiên sau không phải bind lại engine (xem AndroidTts.close).
        tts?.close()

        SessionBus.setConn(ConnState.DISCONNECTED)
        // Gỡ nút nổi cùng lúc với phiên: tránh bubble mồ côi trỏ vào state đã chết.
        OverlayService.hide(this)
        // F6: giữa cuộc gọi WebRTC, micro thuộc `JavaAudioDeviceModule` của CallSession chứ không
        // thuộc service này. Từ Android 14, rút foreground service type `microphone` là hệ thống
        // **cắt micro của cả tiến trình** — dừng lớp dịch giữa cuộc gọi sẽ làm cuộc gọi mất tiếng
        // phía mình. Vì thế chỉ rút foreground khi không còn cuộc gọi; lúc đó `CallTranslation`
        // cũng đã hạ cờ `inCall` trước khi gọi tới đây.
        if (CallTranslation.inCall) {
            Log.i(TAG, "giữ foreground vì đang trong cuộc gọi (micro thuộc WebRTC)")
        } else {
            stopForeground(STOP_FOREGROUND_REMOVE)
        }
    }

    override fun onDestroy() {
        stopSession()
        // KHÔNG release() ở đây: Service bị huỷ sau mỗi phiên, nếu release() thì engine bị
        // unbind, và lần bind lại sau đó bị MIUI đóng băng tiến trình engine → onInit không
        // về trong 12 s (đo 14:13:40, 14:13:52). Instance TTS sống ở mức tiến trình
        // (sharedTts) nên binding vẫn ấm khi Service mới được tạo cho phiên kế tiếp.
        tts = null
        super.onDestroy()
    }

    /**
     * Vào foreground với đúng loại dịch vụ.
     *
     * Android 14 trở lên bắt buộc phải `startForeground` kèm type `mediaProjection` **trước**
     * khi gọi `getMediaProjection`, nếu không sẽ ném SecurityException. Vì vậy hàm nhận cờ
     * [withProjection] thay vì luôn khai type microphone.
     */
    private fun startForegroundCompat(withProjection: Boolean, withMic: Boolean) {
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LiveVoice đang dịch")
            .setContentText(
                if (withProjection && withMic) "Đang dịch micro và âm ứng dụng qua PC"
                else if (withProjection) "Đang dịch âm ứng dụng được chia sẻ"
                else "Đang thu âm và dịch giọng nói"
            )
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val types = (if (withMic) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0) or
                (if (withProjection) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION else 0)
            startForeground(NOTIF_ID, notif, types)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID, "LiveVoice dịch", NotificationManager.IMPORTANCE_LOW
        ).apply { description = "Thông báo dịch đang chạy nền" }
        nm.createNotificationChannel(ch)
    }

    companion object {
        private const val TAG = "LiveVoice/Svc"
        private const val CHANNEL_ID = "lv_translation"
        private const val NOTIF_ID = 4242

        /**
         * Instance TTS dùng chung ở mức **tiến trình**, không phải mức Service.
         *
         * Vì sao: Service bị tạo/huỷ theo từng phiên, còn binding TTS thì đắt — mỗi lần
         * bind lại engine trên MIUI dễ bị đóng băng tiến trình engine và onInit không về
         * trong 12 s (đo 14:13:40 và 14:13:52). Giữ một instance cho cả tiến trình thì
         * sang phiên mới chỉ cần setLanguage(), không bind lại. Tiến trình chết thì hệ
         * thống tự unbind, không rò rỉ.
         */
        @Volatile
        private var sharedTts: AndroidTts? = null
        private val ttsInitLock = Any()

        /** Số câu tối đa chờ trong hàng đợi trước khi bỏ câu cũ nhất. */
        private const val MAX_PENDING_UTTERANCES = 8

        /**
         * Im lặng bao lâu thì dịch phần đang gom, dù câu chưa có dấu kết.
         *
         * Đếm từ lúc **mảnh văn bản hiện ra**, không phải lúc ngừng nói, nên tổng độ trễ thật
         * còn cộng thêm thời gian ASR của mảnh đó. 1200 ms đủ để không cắt vụn giữa hai mệnh
         * đề (người nói thường ngừng dưới 1 s) mà vẫn không bắt người dùng chờ vô ích khi họ
         * đã nói xong một câu ngắn.
         */
        private const val IDLE_FLUSH_MS = 1200L

        /**
         * Chờ tối đa bao lâu để luồng thu thoát hẳn khi dừng phiên (V3-1).
         *
         * Luồng thu chỉ có hai việc khi thoát: ra khỏi vòng `read()` và chấm câu đang dở. Cả hai
         * đều xong trong vài chục ms; 500 ms là mức chờ rộng rãi để không bao giờ chặn main
         * thread lâu, mà vẫn đủ để `flushSegmenter` chạy TRƯỚC khi worker bị `shutdown()`.
         */
        private const val CAPTURE_JOIN_MS = 500L

        const val ACTION_START = "com.livevoice.START"
        const val ACTION_STOP = "com.livevoice.STOP"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_SRC = "src"
        const val EXTRA_TGT = "tgt"
        const val EXTRA_DIR = "dir"
        const val EXTRA_SID = "sid"
        const val EXTRA_MODE = "mode"
        const val EXTRA_DEVICE_MIC = "deviceMic"

        /**
         * OD-4: chờ engine TTS trả lời onInit. Dài hơn 8 s cũ vì khởi tạo đã chạy nền,
         * không còn làm chậm lúc bắt đầu phiên.
         */
        private const val TTS_OPEN_TIMEOUT_MS = 12_000L

        /** OD-4: `false` = không đọc bản dịch bằng TTS (mặc định đọc). */
        const val EXTRA_TTS = "tts"

        /** `ws` = qua server LAN (mặc định, giữ tương thích); `local` = hoàn toàn trên máy. */
        const val MODE_WS = "ws"
        const val MODE_LOCAL = "local"

        /** 20 ms/frame ở 16 kHz mono 16-bit = 640 byte. */
        private const val MS_PER_FRAME = 20

        /** Nguồn âm thanh của phiên: micro (mặc định) hay âm thanh cuộc gọi phát ra. */
        const val EXTRA_SOURCE = "source"
        const val SOURCE_MIC = "mic"
        const val SOURCE_CALL = "call"

        /** Kết quả hộp thoại đồng ý chia sẻ màn hình (MediaProjection) do MainActivity chuyển sang. */
        const val EXTRA_PROJ_CODE = "projCode"
        const val EXTRA_PROJ_DATA = "projData"

        /**
         * 15 s không có mẫu nào khác 0 ở nguồn âm thanh cuộc gọi: chỉ *nhắc* chứ không kết luận
         * hỏng, vì im lặng là trạng thái bình thường khi người kia chưa nói.
         */
        private const val FRAMES_BEFORE_NO_CALL_AUDIO_WARNING = 750

        /**
         * 150 frame × 20 ms = 3 s toàn số 0 thì kết luận micro bị chặn. Đủ dài để không báo
         * nhầm khi người dùng ngồi im trong phòng cách âm.
         */
        private const val FRAMES_BEFORE_MIC_WARNING = 150

        /**
         * Nội dung cảnh báo "chưa có tiếng cuộc gọi" để một chỗ duy nhất: nó vừa được thêm,
         * vừa được gỡ khi có tiếng trở lại — hai nơi dùng hai chuỗi khác nhau thì removeNote()
         * so khớp sẽ trượt và cảnh báo lại dính lại.
         */
        private const val NO_CALL_AUDIO_NOTE =
            "Chưa có âm ứng dụng. Chỉ nhận nội dung cho phép chia sẻ, không nhận tiếng cuộc gọi Telegram, Zalo hay Messenger."

        /**
         * Cuộc gọi WebRTC 1-1 (P2P): PCM lấy từ `org.webrtc.AudioTrack` của track remote.
         *
         * Vì sao là nguồn **riêng** chứ không dùng lại [SOURCE_CALL]: `SOURCE_CALL` là đường
         * playback-capture cho app gọi khác (Meet/Zalo) — nó mở AudioRecord và cần
         * MediaProjection. Cuộc gọi WebRTC thì ngược lại: micro đã thuộc WebRTC, không được mở
         * recorder thứ hai, và tiếng người kia lấy thẳng từ track đã giải mã.
         */
        const val SOURCE_CALL_REMOTE = "call-remote"

        /** Nhịp chờ block PCM ở luồng ASR — cũng là bước cộng dồn khi track im lặng. */
        private const val TAKE_TIMEOUT_MS = 200L

        /** 15 s chưa nhận được PCM nào từ track remote thì nhắc (không kết luận hỏng). */
        private const val TRACK_WAIT_WARN_MS = 15_000L

        /**
         * Cảnh báo riêng cho track remote. Không dùng [NO_CALL_AUDIO_NOTE] vì câu đó nói về
         * chia sẻ âm thanh hệ thống — với cuộc gọi WebRTC thì sai hướng dẫn: người dùng không
         * phải mở loa hay cấp MediaProjection, mà là chưa có kết nối/đối phương chưa nói.
         */
        private const val NO_REMOTE_AUDIO_NOTE =
            "Chưa nhận được tiếng của người kia. Kiểm tra kết nối cuộc gọi (đã CONNECTED chưa) " +
                "và thử nói vài câu."
    }
}