package com.livevoice.app

import android.util.Log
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

    fun start() {
        stopped.set(false)
        connect()
    }

    private fun connect() {
        if (stopped.get()) return
        SessionBus.setConn(ConnState.CONNECTING)
        val req = Request.Builder().url(url).build()
        webSocket = client.newWebSocket(req, listener)
    }

    /**
     * Gửi 1 frame PCM (640 B) lên lane tương ứng.
     *
     * Trả `false` khi socket chưa mở hoặc OkHttp từ chối nhận (buffer gửi đầy). Người gọi
     * phải đếm số lần `false` này — bỏ qua thì frame rơi mà không ai biết.
     */
    fun sendFrame(pcm: ByteArray, lane: String, seq: Int, tMs: Long, vad: Boolean): Boolean {
        val ws = webSocket ?: return false
        val payload = jsonAudioFrame(sessionId, lane, seq, tMs, vad, pcm)
        return ws.send(payload)
    }

    fun stop() {
        if (!stopped.compareAndSet(false, true)) return
        pingTask?.cancel(false)
        val ws = webSocket
        if (ws != null) {
            runCatching { ws.send(jsonSessionStop(sessionId)) }
            runCatching { ws.close(1000, "client stop") }
        }
        webSocket = null
        scheduler.shutdownNow()
        client.dispatcher.executorService.shutdown()
        SessionBus.setConn(ConnState.STOPPED)
    }

    private val listener = object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            Log.i(TAG, "WS mở: $url")
            backoffMs.set(1000)
            webSocket.send(jsonSessionStart(sessionId, sourceLang, targetLang, direction))
            pingTask?.cancel(false)
            pingTask = scheduler.scheduleAtFixedRate({
                if (!stopped.get()) {
                    runCatching {
                        webSocket.send(jsonPing(android.os.SystemClock.elapsedRealtime() + pingSeq.incrementAndGet()))
                    }
                }
            }, 10, 10, TimeUnit.SECONDS)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            handleServerMessage(text, SessionBus)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (stopped.get()) return
            Log.w(TAG, "WS lỗi: ${t.message}")
            SessionBus.setError("Mất kết nối tới engine: ${t.message ?: "lỗi không rõ"}")
            scheduleReconnect()
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (stopped.get()) return
            Log.i(TAG, "WS đóng: $code $reason")
            SessionBus.setError("Engine đóng kết nối ($code)")
            scheduleReconnect()
        }
    }

    private fun scheduleReconnect() {
        if (stopped.get()) return
        val delay = backoffMs.get().toLong()
        backoffMs.set(minOf(backoffMs.get() * 2, 30_000))
        SessionBus.setConn(ConnState.CONNECTING)
        runCatching {
            scheduler.schedule({ connect() }, delay, TimeUnit.MILLISECONDS)
        }
    }

    companion object {
        private const val TAG = "LiveVoice/Ws"
    }
}
