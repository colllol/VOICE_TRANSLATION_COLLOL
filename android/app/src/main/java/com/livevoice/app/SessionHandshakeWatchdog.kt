package com.livevoice.app

import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Một hạn chờ cho cả đợt kết nối, kể cả khi socket bị đóng rồi mở lại. */
internal class SessionHandshakeWatchdog(
    private val scheduler: ScheduledExecutorService,
    private val timeoutMs: Long,
    private val onTimeout: () -> Unit,
) {
    private var task: ScheduledFuture<*>? = null
    private var finished = false

    @Synchronized fun start(): Boolean {
        if (timeoutMs <= 0) return false
        if (finished || task != null) return false
        task = scheduler.schedule({ if (finish()) onTimeout() }, timeoutMs, TimeUnit.MILLISECONDS)
        return true
    }

    @Synchronized fun ready(): Boolean = task != null && finish()
    @Synchronized fun cancel() { finish() }

    // Không gọi mã dừng phiên trong khóa: nó có thể cần khóa của WsClient.
    @Synchronized private fun finish(): Boolean {
        if (finished) return false
        finished = true
        task?.cancel(false)
        task = null
        return true
    }
}
