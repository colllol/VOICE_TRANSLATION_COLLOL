package com.livevoice.app

/**
 * Gộp/gỡ các dòng ghi chú trong `UiState.errorMsg`.
 *
 * Vì sao tách khỏi TranslationService: trạng thái lỗi là thứ người dùng nhìn thấy trên panel
 * nổi, nên nó cần test được bằng unit test thuần Kotlin. Trước đây hai hàm này nằm private
 * trong Service nên chỉ kiểm chứng được bằng cách chạy tay trên máy.
 *
 * Quy ước: mỗi ghi chú là MỘT DÒNG. Nhờ vậy gỡ cảnh báo chỉ là bỏ đúng dòng đó, không đụng
 * tới các cảnh báo khác đang còn đúng (ví dụ "máy chưa có gói ngôn ngữ vi-VN cho TTS").
 */
object SessionNotes {

    /** Thêm ghi chú vào cuối; không xoá ghi chú đang có. */
    fun append(current: String?, note: String): String =
        if (current.isNullOrBlank()) note else "$current\n$note"

    /**
     * Bỏ đúng một ghi chú (so khớp nguyên dòng sau khi trim), giữ nguyên các dòng khác.
     * Trả null khi không còn dòng nào để panel hiện lại dòng số đo thay vì khung cảnh báo rỗng.
     */
    fun remove(current: String?, note: String): String? {
        if (current.isNullOrBlank()) return current
        val kept = current.split('\n').filterNot { it.trim() == note.trim() }
        return kept.joinToString("\n").ifBlank { null }
    }
}