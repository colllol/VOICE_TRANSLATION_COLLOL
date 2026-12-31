package com.livevoice.app.local

/**
 * Theo dõi sức khoẻ luồng đọc `AudioPlaybackCapture` (nguồn "Âm ứng dụng").
 *
 * Vì sao cần: khi phiên chia sẻ chết hoặc máy không cấp dữ liệu, `AudioRecord.read()` trả mã
 * âm liên tiếp. Trước đây vòng thu playback (local) lặng lẽ `Thread.sleep(20)` rồi thử lại mãi
 * mãi, app vẫn hiện "đang dịch" nhưng không bao giờ ra câu — triệu chứng "Dịch từ app im lặng".
 * Đường WS thì `check(read >= 0)` làm dừng phiên ngay, nên hai nguồn hành xử lệch nhau.
 *
 * Lớp này thuần Kotlin (không phụ thuộc Android) để unit test JVM khóa được hành vi:
 * - Đọc lỗi liên tiếp tới [errorLimit] lần mà **chưa từng** nghe được audio → tín hiệu chết
 *   đúng MỘT lần (để bên gọi hiện cảnh báo, không spam mỗi frame).
 * - Chỉ cần một lần đọc ra dữ liệu là chuỗi lỗi về 0 (lỗi tạm có thể hồi phục).
 * - Đã từng nghe được tiếng thì không bao giờ kết luận "stream chết" theo bộ đếm lỗi này.
 */
class PlaybackReadGuard(private val errorLimit: Int = DEFAULT_ERROR_LIMIT) {

    var consecutiveErrors: Int = 0
        private set

    var heardAudio: Boolean = false
        private set

    var signalledStreamDeath: Boolean = false
        private set

    init {
        require(errorLimit > 0) { "errorLimit phải > 0" }
    }

    /** Ghi nhận một lần đọc lỗi. Trả `true` đúng một lần khi luồng bị coi là chết. */
    fun onReadError(): Boolean {
        consecutiveErrors++
        if (!heardAudio && !signalledStreamDeath && consecutiveErrors >= errorLimit) {
            signalledStreamDeath = true
            return true
        }
        return false
    }

    /** Ghi nhận một lần đọc thành công (trả về dữ liệu). */
    fun onReadOk() {
        consecutiveErrors = 0
    }

    /** Ghi nhận đã nghe được audio thật (không phải toàn số 0). */
    fun onAudioHeard() {
        heardAudio = true
    }

    companion object {
        /** 125 lần × ~20 ms ≈ 2,5 s lỗi liên tiếp không có dữ liệu. */
        const val DEFAULT_ERROR_LIMIT = 125
    }
}
