package com.livevoice.app


import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * WS client tới engine (docs/CONTRACT.md):
 * - tự nối lại với backoff luỹ thừa (1s → 30s),
 * - gửi JSON `ping{t}` mỗi 10 s khi đã mở,
 * - đóng an toàn (session.stop rồi close 1000).
 */
class WsClient(
    private val host: String,
    private val port: Int,
    private val sessionId: String,
    private val sourceLang: String,
    private val targetLang: String,
    private val direction: Direction,
    private val handshakeTimeoutMs: Long = 15_000,
    private val onHandshakeTimeout: () -> Unit,
) {
    private val url = "ws://$host:$port/ws/session"

    private val client = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS) // WS giữ mở
        .retryOnConnectionFailure(false)
        .build()

    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "lv-ws-sched").apply { isDaemon = true }
    }

    private val stopped = AtomicBoolean(false)
    private val backoffMs = AtomicInteger(1000)
    private val pingSeq = AtomicInteger(0)

    @Volatile private var webSocket: WebSocket? = null
    @Volatile private var pingTask: java.util.concurrent.ScheduledFuture<*>? = null

    private var deadline: SessionHandshakeWatchdog? = null
    @Volatile private var connecting = false

    @Synchronized fun start() {
        if (stopped.get() || connecting || webSocket != null || deadline != null) return
        SessionBus.update { it.copy(conn = ConnState.CONNECTING, errorMsg = null) }
        connect()
    }

    // Chỉ khởi tạo lại hạn chờ sau khi đợt trước đã nhận đúng session.ready.
    private fun awaitReady() {
        if (deadline != null) return
        deadline = SessionHandshakeWatchdog(scheduler, handshakeTimeoutMs) {
            synchronized(this) {
                if (stopped.get()) return@SessionHandshakeWatchdog
                closeClient(abort = true)
            }
            onHandshakeTimeout()
        }.also { it.start() }
    }

    @Synchronized private fun connect() {
        if (stopped.get()) return
        awaitReady()
        try {
            val req = Request.Builder().url(url).build()
            connecting = true
            webSocket = client.newWebSocket(req, listener)
        } catch (_: IllegalArgumentException) {
            connecting = false
            scheduleReconnect("Địa chỉ PC không hợp lệ. Hãy huỷ kết nối và kiểm tra lại.")
        }
    }

    /**
     * Gửi 1 frame PCM (640 B) lên lane tương ứng.
     *
     * Trả `false` khi socket chưa mở hoặc OkHttp từ chối nhận (buffer gửi đầy). Người gọi
     * phải đếm số lần `false` này — bỏ qua thì frame rơi mà không ai biết.
     */
    fun sendFrame(pcm: ByteArray, lane: String, seq: Int, tMs: Long, vad: Boolean): Boolean {
        if (stopped.get() || SessionBus.state.value.conn != ConnState.READY) return false
        val ws = webSocket ?: return false
        val payload = jsonAudioFrame(sessionId, lane, seq, tMs, vad, pcm)
        return ws.send(payload)
    }

    @Synchronized fun stop() = closeClient(abort = false)

    private fun closeClient(abort: Boolean) {
        if (!stopped.compareAndSet(false, true)) return
        connecting = false
        deadline?.cancel()
        deadline = null
        pingTask?.cancel(false)
        val ws = webSocket
        webSocket = null
        if (abort) {
            ws?.cancel()
        } else if (ws != null) {
            runCatching { ws.send(jsonSessionStop(sessionId)) }
            runCatching { ws.close(1000, "client stop") }
        }
        scheduler.shutdownNow()
        client.dispatcher.executorService.shutdown()
        if (!abort) SessionBus.setConn(ConnState.STOPPED)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response): Unit = synchronized(this@WsClient) {
            if (webSocket === this@WsClient.webSocket) connecting = false
            if (stopped.get() || webSocket !== this@WsClient.webSocket) {
                webSocket.cancel()
                return
            }
            webSocket.send(jsonSessionStart(sessionId, sourceLang, targetLang, direction))
            pingTask?.cancel(false)
            pingTask = scheduler.scheduleWithFixedDelay({
                if (!stopped.get()) {
                    runCatching {
                        webSocket.send(jsonPing(android.os.SystemClock.elapsedRealtime() + pingSeq.incrementAndGet()))
                    }
                }
            }, 10, 10, TimeUnit.SECONDS)
        }

        override fun onMessage(webSocket: WebSocket, text: String): Unit = synchronized(this@WsClient) {
            if (stopped.get() || webSocket !== this@WsClient.webSocket) return
            handleServerMessage(text, SessionBus) { id ->
                if (id != sessionId || deadline?.ready() != true) return@handleServerMessage false
                deadline = null
                backoffMs.set(1000)
                true
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?): Unit = synchronized(this@WsClient) {
            if (stopped.get() || webSocket !== this@WsClient.webSocket) return
            connecting = false
            scheduleReconnect("Mất kết nối với PC. Đang thử lại…")
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            synchronized(this@WsClient) {
                if (!stopped.get() && webSocket === this@WsClient.webSocket) {
                    connecting = false
                    scheduleReconnect("PC đã đóng kết nối. Đang thử lại…")
                }
                webSocket.close(1000, null)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String): Unit = synchronized(this@WsClient) {
            if (stopped.get() || webSocket !== this@WsClient.webSocket) return
            connecting = false
            scheduleReconnect("PC đã đóng kết nối. Đang thử lại…")
        }
    }

    private fun scheduleReconnect(message: String) {
        if (stopped.get()) return
        pingTask?.cancel(false)
        webSocket = null
        connecting = false
        SessionBus.update { it.copy(conn = ConnState.CONNECTING, errorMsg = message) }
        awaitReady()
        val delay = backoffMs.get().toLong()
        backoffMs.set(minOf(backoffMs.get() * 2, 30_000))
        scheduler.schedule({ connect() }, delay, TimeUnit.MILLISECONDS)
    }
}
