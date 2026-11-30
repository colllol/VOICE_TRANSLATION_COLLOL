package com.livevoice.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import com.livevoice.app.asr.PcmFrames
import com.livevoice.app.asr.UtteranceSegmenter
import com.livevoice.app.local.AndroidTts
import com.livevoice.app.local.GlossaryStore
import com.livevoice.app.local.OnDevicePipeline
import com.livevoice.app.mt.MtTranslator
import com.livevoice.app.summary.Transcript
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
    @Volatile private var capturing = false

    /**
     * Số hiệu phiên, tăng mỗi lần mở phiên.
     *
     * Vì sao cần: khởi tạo TTS chạy ở thread nền và có thể xong SAU khi người dùng đã dừng
     * phiên cũ rồi mở phiên mới. Không có số hiệu thì engine của phiên cũ sẽ gán đè lên
     * [tts] và đọc bản dịch bằng sai ngôn ngữ.
     */
    @Volatile private var sessionGen = 0

    private var pipeline: OnDevicePipeline? = null

    /**
     * OD-4: engine TTS hệ thống, null khi người dùng tắt đọc hoặc khởi tạo hỏng.
     * Ghi từ thread `lv-tts-init`, đọc từ thread worker → phải @Volatile để không đọc
     * phải giá trị cũ đã cache.
     */
    @Volatile
    private var tts: AndroidTts? = null

    /** Hàng đợi câu chờ nhận dạng. Có biên vì whisper chậm hơn thời gian thực trên máy yếu. */
    private var worker: ThreadPoolExecutor? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startSession(intent)
            ACTION_STOP -> { stopSession(); stopSelf() }
        }
        return START_NOT_STICKY
    }

    private fun startSession(intent: Intent) {
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_WS
        val sourceLang = intent.getStringExtra(EXTRA_SRC) ?: "en"
        val targetLang = intent.getStringExtra(EXTRA_TGT) ?: "vi"
        val direction = Direction.fromWire(intent.getStringExtra(EXTRA_DIR) ?: "in")

        // Fail-closed: thiếu quyền micro → báo lỗi, không crash.
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            SessionBus.setError("Thiếu quyền RECORD_AUDIO — không thể thu âm.")
            stopSelf()
            return
        }

        startForegroundCompat()
        // Nhật ký hội thoại reset mỗi phiên: bản tóm tắt phải ứng với đúng phiên người dùng
        // đang chạy, không lẫn câu của lần trước.
        Transcript.start()
        // Nút nổi sống đúng bằng vòng đời phiên dịch: bật ngay sau khi service lên
        // foreground (lúc đó startService hợp lệ), tắt trong stopSession(). Overlay
        // tự bỏ qua nếu người dùng chưa cấp quyền vẽ đè.
        OverlayService.show(this)
        SessionBus.update {
            it.copy(conn = ConnState.CONNECTING, errorMsg = null, hud = HudState(), metrics = MetricsView())
        }

        if (mode == MODE_LOCAL) {
            startLocalSession(sourceLang, targetLang, intent.getBooleanExtra(EXTRA_TTS, true))
        } else {
            startWsSession(intent, sourceLang, targetLang, direction)
        }
    }

    // ---------------------------------------------------------------- WS ----

    private fun startWsSession(intent: Intent, sourceLang: String, targetLang: String, direction: Direction) {
        val host = intent.getStringExtra(EXTRA_HOST) ?: "10.0.2.2"
        val port = intent.getIntExtra(EXTRA_PORT, 8765)
        val lane = if (direction == Direction.IN) "in" else "out"
        val sessionId = intent.getStringExtra(EXTRA_SID) ?: java.util.UUID.randomUUID().toString()

        val player = AudioPlayer().also { it.start() }
        SessionBus.player = player
        this.player = player

        val ws = WsClient(host, port, sessionId, sourceLang, targetLang, direction).also { it.start() }
        this.ws = ws

        capturing = true
        captureThread = Thread({ captureLoopWs(lane, ws) }, "lv-audio-capture").apply { start() }
    }

    // ------------------------------------------------------------- LOCAL ----

    private fun startLocalSession(sourceLang: String, targetLang: String, ttsOn: Boolean) {
        val asrDir = OnDevicePipeline.asrDir(filesDir)
        val mtRoot = MtTranslator.rootDir(filesDir)
        // Tạo file mẫu trước khi đọc: người dùng mở app lần đầu đã thấy cú pháp trong
        // files/glossary.txt thay vì phải đọc tài liệu.
        GlossaryStore.ensureTemplate(filesDir)
        val glossary = GlossaryStore.load(filesDir)
        if (glossary.size > 0) {
            Log.i(TAG, "glossary: ${glossary.size} mục từ (bỏ ${glossary.rejected})")
        }
        val pipeline = OnDevicePipeline(asrDir, mtRoot, sourceLang, targetLang, glossary)
        val report = pipeline.load()

        if (!report.asrOk) {
            // Nói rõ thiếu gì, ở đâu — "không nạp được model" là câu vô dụng khi cần sửa.
            SessionBus.setError(
                "Thiếu model nhận dạng cho '$sourceLang' trong ${asrDir.absolutePath}. " +
                    "Chép ggml-*.bin vào thư mục đó rồi thử lại."
            )
            pipeline.close()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return
        }
        this.pipeline = pipeline

        // OD-4: engine TTS hệ thống, khởi tạo TRÊN THREAD RIÊNG.
        // Vì sao không gọi open() ngay tại đây: open() chờ callback onInit tối đa 8 s.
        // Log trên Redmi K70 (engine com.xiaomi.mibrain.speech) cho thấy engine nhận kết nối
        // nhưng không bao giờ gọi onInit, nên bấm "Bắt đầu" phải đợi đủ 8 s mới thấy app thu
        // tiếng. Tách thread: thu tiếng và dịch chạy ngay; TTS bật sau nếu engine trả lời.
        // Hỏng TTS không chặn phiên dịch — chữ vẫn là kết quả chính.
        if (ttsOn) {
            val gen = ++sessionGen
            Thread({ initTts(targetLang, gen) }, "lv-tts-init").apply { isDaemon = true; start() }
        } else {
            sessionGen++
        }
        val ttsNote: String? = null

        worker = ThreadPoolExecutor(
            1, 1, 0L, TimeUnit.MILLISECONDS,
            ArrayBlockingQueue(MAX_PENDING_UTTERANCES),
            { r -> Thread(r, "lv-local-asr").apply { isDaemon = true } },
        )

        SessionBus.update {
            it.copy(
                conn = ConnState.READY,
                engine = EngineInfo(
                    asr = report.asrModelId,
                    nmt = if (report.mtOk) "marian-$sourceLang-$targetLang" else "",
                    // Nhãn thật do initTts() điền sau khi engine trả lời; rỗng = chưa/không đọc.
                    tts = "",
                    vad = "energy-frame",
                    budgetMs = 0,
                ),
                errorMsg = listOfNotNull(
                    when {
                        !report.mtOk -> "Thiếu model dịch $sourceLang-$targetLang " +
                            "(${report.mtMissing.joinToString(", ")}). Chỉ hiện chữ nhận dạng, chưa dịch."
                        report.asrFallback -> "Không có model riêng cho '$sourceLang' — " +
                            "đang dùng ${report.asrModelId}, chất lượng thấp hơn."
                        else -> null
                    },
                    ttsNote,
                ).joinToString(" ").ifEmpty { null },
            )
        }
        if (report.asrFallback) Log.w(TAG, "ASR fallback: ${report.asrModelId} cho '$sourceLang'")

        capturing = true
        captureThread = Thread({ captureLoopLocal(sourceLang) }, "lv-audio-capture").apply { start() }
    }

    /**
     * Khởi tạo engine TTS ở nền rồi công bố kết quả.
     *
     * [TTS_OPEN_TIMEOUT_MS] dài hơn 8 s cũ vì giờ không còn chặn ai: engine chậm thì người
     * dùng vẫn dịch được bình thường, chỉ chưa nghe đọc.
     */
    private fun initTts(targetLang: String, gen: Int) {
        val engine = runCatching {
            AndroidTts(this) { latency ->
                SessionBus.update { s -> s.copy(metrics = s.metrics.copy(ttsMs = latency)) }
            }
        }.getOrElse { e ->
            Log.w(TAG, "khởi tạo TTS hỏng: ${e.message}")
            SessionBus.update { s ->
                s.copy(errorMsg = appendNote(s.errorMsg, "Không đọc được bản dịch: ${e.message}"))
            }
            return
        }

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
            runCatching { engine.close() }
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

    /** Ghép ghi chú vào errorMsg mà không xoá cảnh báo có sẵn; mỗi ghi chú một dòng cho dễ đọc. */
    private fun appendNote(current: String?, note: String): String =
        if (current.isNullOrBlank()) note else "$current\n$note"

    private fun captureLoopLocal(sourceLang: String) {
        val record = openRecord() ?: return
        val segmenter = UtteranceSegmenter()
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
            val vad = PcmFrames.hasSpeech(frame, n)
            frames++
            val utterance = segmenter.accept(
                if (samples == SAMPLES_PER_FRAME) floats else floats.copyOf(samples),
                vad,
            )
            if (utterance != null) submitUtterance(utterance)
        }

        // Dừng thu giữa câu: vẫn chấm câu đang dở thay vì nuốt mất.
        segmenter.flush()?.let { submitUtterance(it) }

        runCatching { record.stop() }
        record.release()
        Log.i(TAG, "kết thúc thu local (frames=$frames, bỏ ${segmenter.droppedCount} đoạn ngắn)")
    }

    /**
     * Đẩy câu vào hàng đợi xử lý.
     *
     * Hàng đợi có biên: nếu ASR chậm hơn thời gian thực, chờ vô hạn chỉ làm độ trễ tăng dần
     * đến mức bản dịch hiện ra sau khi người ta đã bỏ đi. Bỏ câu **cũ nhất** và ghi log —
     * mất một câu cũ dễ chịu hơn phát một tràng câu trễ 30 giây.
     */
    private fun submitUtterance(utterance: FloatArray) {
        val ex = worker ?: return
        if (ex.queue.size >= MAX_PENDING_UTTERANCES) {
            ex.queue.poll()?.let {
                droppedUtterances++
                Log.w(TAG, "hàng đợi đầy — bỏ câu cũ (tổng $droppedUtterances)")
            }
        }
        ex.execute { runUtterance(utterance) }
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
        if (out.sourceText.isEmpty()) return

        val audioMs = utterance.size * 1000 / SAMPLE_RATE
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
                    e2eMs = computeMs.toInt(),
                    // RTF < 1 nghĩa là nhanh hơn thời gian thực; đo trên chính câu vừa xử lý.
                    rtf = if (audioMs > 0) computeMs.toFloat() / audioMs else 0f,
                ),
            )
        }
        Log.i(TAG, "câu ${audioMs}ms → asr ${out.asrMs}ms, mt ${out.mtMs}ms: \"${out.sourceText}\"")

        // Ghi vào nhật ký hội thoại để tóm tắt về sau. Chỉ giữ trong RAM (xem Transcript),
        // và chỉ ghi câu đã qua ASR — câu rỗng đã bị lọc ở trên.
        Transcript.append(out.sourceText, out.translated ?: "")

        // OD-4: đọc bản dịch. speak() chỉ xếp hàng; độ trễ tới lúc engine thật sự phát
        // được báo lại qua callback và ghi vào metrics.ttsMs.
        val spoken = out.translated?.takeIf { it.isNotBlank() }?.let { tts?.speak(it) } ?: false
        Log.i(TAG, "tts: ${if (spoken) "đã xếp hàng" else "không đọc"}")
        // Ghi bản thô khi glossary có sửa: cần đối chiếu được "model nghe gì" với "đã sửa gì",
        // nếu không thì một mục từ sai sẽ sửa câu đúng mà không ai biết.
        if (out.glossaryFixes > 0) {
            Log.i(TAG, "glossary sửa ${out.glossaryFixes} chỗ — thô: \"${out.rawText}\"")
        }
    }

    // ----------------------------------------------------------- CAPTURE ----

    /**
     * Cả frame là số 0 tuyệt đối? Micro thật không bao giờ như vậy (luôn có nhiễu nền cỡ vài
     * đơn vị), nên đây là dấu hiệu OS đang trả buffer rỗng cho app.
     */
    private fun isDigitalZero(pcm: ByteArray, len: Int): Boolean {
        for (i in 0 until len) if (pcm[i] != 0.toByte()) return false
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
                    .setAudioSource(MediaRecorder.AudioSource.VOICE_RECOGNITION)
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
                    MediaRecorder.AudioSource.VOICE_RECOGNITION,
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

    private fun captureLoopWs(lane: String, ws: WsClient) {
        val record = openRecord() ?: return
        val frame = ByteArray(BYTES_PER_FRAME)
        record.startRecording()
        Log.i(TAG, "bắt đầu thu: lane=$lane, ${SAMPLE_RATE}Hz mono")

        var seq = 0
        while (capturing) {
            val read = record.read(frame, 0, BYTES_PER_FRAME)
            if (read <= 0) {
                if (read == AudioRecord.ERROR_INVALID_OPERATION) break
                continue
            }
            val n = if (read < BYTES_PER_FRAME) read else BYTES_PER_FRAME
            val pcm = if (n == BYTES_PER_FRAME) frame else frame.copyOf(n)
            val vad = PcmFrames.hasSpeech(pcm, n)
            val tMs = SystemClock.elapsedRealtime()
            ws.sendFrame(pcm, lane, seq, tMs, vad)
            seq++
        }

        runCatching { record.stop() }
        record.release()
        Log.i(TAG, "kết thúc thu (seq=$seq)")
    }

    // ---------------------------------------------------------- LIFECYCLE ----

    private fun stopSession() {
        capturing = false
        captureThread?.interrupt()
        captureThread = null
        ws?.stop(); ws = null
        player?.stop(); player = null
        SessionBus.player = null

        worker?.let { ex ->
            ex.shutdown()
            // Chờ tối đa 2 s để câu cuối cùng kịp hiện lên, rồi cắt.
            runCatching { ex.awaitTermination(2, TimeUnit.SECONDS) }
            ex.shutdownNow()
        }
        worker = null
        pipeline?.close()
        pipeline = null
        // TTS trước SessionBus.setConn: engine giải phóng voice/socket trên thread nền.
        tts?.close()
        tts = null

        SessionBus.setConn(ConnState.DISCONNECTED)
        // Gỡ nút nổi cùng lúc với phiên: tránh bubble mồ côi trỏ vào state đã chết.
        OverlayService.hide(this)
        stopForeground(STOP_FOREGROUND_REMOVE)
    }

    override fun onDestroy() {
        stopSession()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val notif = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LiveVoice đang dịch")
            .setContentText("Đang thu âm và dịch giọng nói")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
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

        /** Số câu tối đa chờ trong hàng đợi trước khi bỏ câu cũ nhất. */
        private const val MAX_PENDING_UTTERANCES = 3

        const val ACTION_START = "com.livevoice.START"
        const val ACTION_STOP = "com.livevoice.STOP"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_SRC = "src"
        const val EXTRA_TGT = "tgt"
        const val EXTRA_DIR = "dir"
        const val EXTRA_SID = "sid"
        const val EXTRA_MODE = "mode"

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

        /**
         * 150 frame × 20 ms = 3 s toàn số 0 thì kết luận micro bị chặn. Đủ dài để không báo
         * nhầm khi người dùng ngồi im trong phòng cách âm.
         */
        private const val FRAMES_BEFORE_MIC_WARNING = 150
    }
}
