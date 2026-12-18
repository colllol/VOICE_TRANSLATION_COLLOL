package com.livevoice.app

import java.util.concurrent.atomic.AtomicLong

/**
 * Đếm frame đã gửi và frame rơi trên đường WS.
 *
 * Vì sao cần: `WebSocket.send()` của OkHttp trả `false` khi buffer gửi đầy, và client cũ
 * bỏ qua giá trị đó — frame rơi hoàn toàn im lặng, người dùng chỉ thấy "dịch thiếu chữ"
 * mà không có con số nào để truy. Hai bộ đếm là `AtomicLong` vì [onSend] chạy trên thread thu
 * (`lv-audio-capture`) còn [summary] được đọc từ thread log/UI.
 */
class FrameStats {

    private val sentCount = AtomicLong(0)
    private val droppedCount = AtomicLong(0)

    val sent: Long get() = sentCount.get()
    val dropped: Long get() = droppedCount.get()

    /** Ghi nhận một lần gửi: [ok] = false nghĩa là socket chưa mở hoặc gửi hỏng. */
    fun onSend(ok: Boolean) {
        if (ok) sentCount.incrementAndGet() else droppedCount.incrementAndGet()
    }

    /** Chuỗi duy nhất đi vào log, ví dụ `sent=500 dropped=3`. */
    fun summary(): String = "sent=$sent dropped=$dropped"
}
