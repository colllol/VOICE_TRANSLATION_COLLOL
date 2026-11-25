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

/**
 * Foreground service (type=microphone):
 * - AudioRecord 16 kHz mono PCM16 → frame 320 sample (640 byte) → gửi `audio.frame`.
 * - WsClient giữ phiên WS, nhận `tts.chunk` → AudioPlayer phát ra loa tuần tự.
 *
 * lane mapping (theo CONTRACT, lane=in: tiếng B → tai A):
 * - direction IN  : mic → lane "in"  (demo/loopback: mic nghe tiếng B)
 * - direction OUT : mic → lane "out" (tiếng A → B)
 * - direction BOTH: mic → lane "out" (tiếng A gửi đi; lane "in" cần playback-capture
 *   của app VoIP, chưa trong phạm vi P4 — đã ghi rõ).
 */
class TranslationService : Service() {

    private var ws: WsClient? = null
    private var player: AudioPlayer? = null
    private var captureThread: Thread? = null
    @Volatile private var capturing = false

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
        val host = intent.getStringExtra(EXTRA_HOST) ?: "10.0.2.2"
        val port = intent.getIntExtra(EXTRA_PORT, 8765)
        val sourceLang = intent.getStringExtra(EXTRA_SRC) ?: "en"
        val targetLang = intent.getStringExtra(EXTRA_TGT) ?: "vi"
        val direction = Direction.fromWire(intent.getStringExtra(EXTRA_DIR) ?: "in")
        val lane = if (direction == Direction.IN) "in" else "out"
        val sessionId = intent.getStringExtra(EXTRA_SID) ?: java.util.UUID.randomUUID().toString()

        // Fail-closed: thiếu quyền micro → báo lỗi, không crash.
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            SessionBus.setError("Thiếu quyền RECORD_AUDIO — không thể thu âm.")
            stopSelf()
            return
        }

        startForegroundCompat()

        val player = AudioPlayer().also { it.start() }
        SessionBus.player = player
        this.player = player

        val ws = WsClient(host, port, sessionId, sourceLang, targetLang, direction).also { it.start() }
        this.ws = ws

        SessionBus.update {
            it.copy(conn = ConnState.CONNECTING, errorMsg = null, hud = HudState(), metrics = MetricsView())
        }

        capturing = true
        captureThread = Thread({ captureLoop(lane, ws) }, "lv-audio-capture").apply { start() }
    }

    private fun captureLoop(lane: String, ws: WsClient) {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuf <= 0) {
            SessionBus.setError("AudioRecord không hỗ trợ cấu hình 16 kHz mono.")
            return
        }
        val bufferLen = maxOf(minBuf, BYTES_PER_FRAME * 4)
        @Suppress("MissingPermission") // đã check ở trên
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
            return
        }

        if (record.state != AudioRecord.STATE_INITIALIZED) {
            SessionBus.setError("AudioRecord không khởi tạo được (state=${record.state}).")
            record.release()
            return
        }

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
            val vad = computeVad(pcm)
            val tMs = SystemClock.elapsedRealtime()
            ws.sendFrame(pcm, lane, seq, tMs, vad)
            seq++
        }

        runCatching { record.stop() }
        record.release()
        Log.i(TAG, "kết thúc thu (seq=$seq)")
    }

    /** VAD đơn giản: biên độ đỉnh vượt ngưỡng → có tiếng nói. */
    private fun computeVad(pcm: ByteArray): Boolean {
        var peak: Short = 0
        var i = 0
        while (i + 1 < pcm.size) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val s = ((hi shl 8) or lo).toShort()
            if (s > peak) peak = s
            i += 2
        }
        return peak > VAD_THRESHOLD
    }

    private fun stopSession() {
        capturing = false
        captureThread?.interrupt()
        captureThread = null
        ws?.stop(); ws = null
        player?.stop(); player = null
        SessionBus.player = null
        SessionBus.setConn(ConnState.DISCONNECTED)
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
        private const val VAD_THRESHOLD: Short = 1500

        const val ACTION_START = "com.livevoice.START"
        const val ACTION_STOP = "com.livevoice.STOP"
        const val EXTRA_HOST = "host"
        const val EXTRA_PORT = "port"
        const val EXTRA_SRC = "src"
        const val EXTRA_TGT = "tgt"
        const val EXTRA_DIR = "dir"
        const val EXTRA_SID = "sid"
    }
}
