package com.livevoice.app.data

/**
 * Định nghĩa schema SQLite của nhật ký hội thoại.
 *
 * Ba bảng ở đây khớp đúng Bảng 3.3 trong báo cáo đồ án (session, transcript_line, app_config) —
 * báo cáo mô tả thiết kế, file này là bản triển khai. Bảng `app_config` **chỉ** dành cho tùy chọn
 * không nhạy cảm (ví dụ số phiên lưu lại); khóa API của tính năng tóm tắt vẫn nằm trong
 * SharedPreferences, không được chép sang đây.
 *
 * Vì sao `transcript_line.seq` có UNIQUE cùng session: câu được đánh số tăng dần trong một phiên,
 * và service có thể ghi lại một câu sau khi hàng đợi bị đầy. Trùng số hiệu là dấu hiệu lỗi logic —
 * thà INSERT hỏng và bị log còn hơn lặng lẽ có hai câu cùng thứ tự.
 */
object Schema {

    /** Tăng mỗi khi DDL đổi. [TranscriptOpenHelper] so số này với `PRAGMA user_version`. */
    const val VERSION = 1

    const val DB_NAME = "livevoice.db"

    const val TABLE_SESSION = "session"
    const val TABLE_LINE = "transcript_line"
    const val TABLE_CONFIG = "app_config"

    val CREATE_SESSION = """
        CREATE TABLE IF NOT EXISTS $TABLE_SESSION (
            id TEXT PRIMARY KEY NOT NULL,
            started_at_ms INTEGER NOT NULL,
            ended_at_ms INTEGER,
            source_lang TEXT NOT NULL,
            target_lang TEXT NOT NULL,
            execution_mode TEXT NOT NULL,
            audio_source TEXT NOT NULL,
            status TEXT NOT NULL
        )
    """.trimIndent()

    val CREATE_LINE = """
        CREATE TABLE IF NOT EXISTS $TABLE_LINE (
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            session_id TEXT NOT NULL,
            seq INTEGER NOT NULL,
            elapsed_ms INTEGER NOT NULL,
            source_text TEXT NOT NULL DEFAULT '',
            translated_text TEXT,
            asr_ms INTEGER,
            mt_ms INTEGER,
            FOREIGN KEY (session_id) REFERENCES $TABLE_SESSION (id) ON DELETE CASCADE,
            UNIQUE (session_id, seq)
        )
    """.trimIndent()

    val CREATE_CONFIG = """
        CREATE TABLE IF NOT EXISTS $TABLE_CONFIG (
            key TEXT PRIMARY KEY NOT NULL,
            value TEXT NOT NULL
        )
    """.trimIndent()

    /** Đọc nhật ký một phiên là truy vấn nóng nhất: lọc theo phiên rồi sắp theo thứ tự câu. */
    val CREATE_LINE_INDEX = """
        CREATE INDEX IF NOT EXISTS idx_line_session_seq
        ON $TABLE_LINE (session_id, seq)
    """.trimIndent()

    /** Danh sách phiên gần nhất sắp giảm dần theo thời gian bắt đầu. */
    val CREATE_SESSION_INDEX = """
        CREATE INDEX IF NOT EXISTS idx_session_started
        ON $TABLE_SESSION (started_at_ms DESC)
    """.trimIndent()

    /** Toàn bộ câu lệnh cần cho một database mới, theo đúng thứ tự phụ thuộc khóa ngoại. */
    val CREATE_ALL: List<String> = listOf(
        CREATE_SESSION,
        CREATE_LINE,
        CREATE_CONFIG,
        CREATE_LINE_INDEX,
        CREATE_SESSION_INDEX,
    )
}
