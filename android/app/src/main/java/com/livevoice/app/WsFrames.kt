package com.livevoice.app

import com.livevoice.app.local.CaptureResampler

internal data class CaptureRoute(val lane: String, val playback: Boolean = false)

// Giao thức: in dùng cặp ngôn ngữ đã chọn; out chỉ đảo cặp khi chạy cả hai.
internal fun captureRoutes(direction: Direction) = when (direction) {
    Direction.BOTH -> listOf(CaptureRoute("in", playback = true), CaptureRoute("out"))
    else -> listOf(CaptureRoute(direction.wire))
}

/** Mỗi nguồn có bộ đệm riêng. Không gửi khung ngắn, không bỏ đuôi lần đọc trước. */
internal class WsFrames(rate: Int) {
    private val resampler = if (rate == SAMPLE_RATE) null else CaptureResampler(rate, SAMPLE_RATE)
    private var tail = ByteArray(0)

    fun feed(block: ByteArray, size: Int, send: (ByteArray) -> Unit) {
        require(size in 0..block.size && size % 2 == 0)
        val data = resampler?.feed(block, size) ?: if (size == block.size) block else block.copyOf(size)
        val pcm = if (tail.isEmpty()) data else tail + data
        var offset = 0
        while (pcm.size - offset >= BYTES_PER_FRAME) {
            send(pcm.copyOfRange(offset, offset + BYTES_PER_FRAME))
            offset += BYTES_PER_FRAME
        }
        tail = if (offset == pcm.size) ByteArray(0) else pcm.copyOfRange(offset, pcm.size)
    }
}
