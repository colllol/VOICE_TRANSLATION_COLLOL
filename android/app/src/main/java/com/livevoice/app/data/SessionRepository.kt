package com.livevoice.app.data

/** Một phiên dịch đã/đang chạy, tương ứng bảng `session`. */
data class SessionRow(
    val id: String,
    val startedAtMs: Long,
    val endedAtMs: Long?,
    val sourceLang: String,
    val targetLang: String,
    val executionMode: String,
    val audioSource: String,
    val status: String,
) {
    /** Phiên chưa đóng. Dùng để biết có cần dọn phiên mồ côi sau khi tiến trình bị giết. */
    val isOpen: Boolean get() = endedAtMs == null
}

/** Một câu trong phiên, tương ứng bảng `transcript_line`. */
data class LineRow(
    val id: Long,
    val sessionId: String,
    val seq: Int,
    val elapsedMs: Long,
    val sourceText: String,
    val translatedText: String?,
    val asrMs: Long?,
    val mtMs: Long?,
)

/**
 * Trạng thái kết thúc của phiên. Ghi bằng hằng chuỗi thay vì enum để đọc bảng bằng sqlite3 CLI
 * vẫn hiểu ngay, và để thêm giá trị mới không phải migrate.
 */
object SessionStatus {
    /** Phiên đang chạy. */
    const val RUNNING = "running"
    /** Người dùng bấm dừng. */
    const val STOPPED = "stopped"
    /**
     * Tiến trình chết giữa phiên (bị hệ thống giết, hết pin, gỡ app khỏi recent).
     * Được gán lúc mở app kế tiếp, nhờ đó thống kê không có phiên "chạy" từ tuần trước.
     */
    const val INTERRUPTED = "interrupted"
}

/**
 * Toàn bộ SQL của nhật ký hội thoại.
 *
 * Vì sao lớp này thuần Kotlin: nó chạy được cả trên JVM (test bằng JDBC) và trên Android (adapter
 * `SQLiteDatabase`). Logic sắp xếp, giới hạn số phiên và dọn phiên mồ côi là chỗ dễ sai nhất, nên
 * phải test được mà không cần máy thật.
 *
 * Không hàm nào ở đây tự mở transaction — người gọi bọc lại bằng [SqlDb] khi cần ghi nhiều dòng
 * liền nhau; với một INSERT đơn lẻ SQLite đã tự nguyên tử.
 */
class SessionRepository(private val db: SqlDb) {

    // ------------------------------------------------------------ GHI ----

    /**
     * Tạo phiên mới. `INSERT OR REPLACE` thay vì INSERT: id sinh từ UUID nên trùng là bất khả,
     * nhưng nếu có thì bản mới thắng — rẻ hơn là để phiên dịch chết vì một lỗi khóa chính.
     */
    fun openSession(row: SessionRow) {
        db.exec(
            """
            INSERT OR REPLACE INTO ${Schema.TABLE_SESSION}
                (id, started_at_ms, ended_at_ms, source_lang, target_lang, execution_mode, audio_source, status)
            VALUES (?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            listOf(
                row.id, row.startedAtMs, row.endedAtMs, row.sourceLang, row.targetLang,
                row.executionMode, row.audioSource, row.status,
            ),
        )
    }

    /** Đóng phiên: ghi thời điểm kết thúc và trạng thái. Chỉ đụng đúng một dòng. */
    fun closeSession(sessionId: String, endedAtMs: Long, status: String = SessionStatus.STOPPED) {
        db.exec(
            "UPDATE ${Schema.TABLE_SESSION} SET ended_at_ms = ?, status = ? WHERE id = ?",
            listOf(endedAtMs, status, sessionId),
        )
    }

    /**
     * Ghi một câu. `INSERT OR IGNORE` vì (session_id, seq) là UNIQUE: nếu service gọi lại cùng một
     * câu (ví dụ vòng lặp bị lặp do lỗi), bản đã có được giữ nguyên, không ném exception vào
     * thread ASR — một câu trùng không đáng làm sập phiên dịch.
     */
    fun appendLine(row: LineRow) {
        db.exec(
            """
            INSERT OR IGNORE INTO ${Schema.TABLE_LINE}
                (session_id, seq, elapsed_ms, source_text, translated_text, asr_ms, mt_ms)
            VALUES (?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
            listOf(
                row.sessionId, row.seq, row.elapsedMs, row.sourceText,
                row.translatedText, row.asrMs, row.mtMs,
            ),
        )
    }

    // ------------------------------------------------------------- ĐỌC ----

    /** Câu của một phiên, cũ → mới. */
    fun linesOf(sessionId: String): List<LineRow> = db.query(
        """
        SELECT id, session_id, seq, elapsed_ms, source_text, translated_text, asr_ms, mt_ms
        FROM ${Schema.TABLE_LINE}
        WHERE session_id = ?
        ORDER BY seq ASC
        """.trimIndent(),
        listOf(sessionId),
    ) { r ->
        LineRow(
            id = r.long(0) ?: 0L,
            sessionId = r.text(1) ?: sessionId,
            seq = (r.long(2) ?: 0L).toInt(),
            elapsedMs = r.long(3) ?: 0L,
            sourceText = r.text(4).orEmpty(),
            translatedText = r.text(5),
            asrMs = r.long(6),
            mtMs = r.long(7),
        )
    }

    /** Các phiên gần nhất, mới → cũ. */
    fun recentSessions(limit: Int = 20): List<SessionRow> = db.query(
        """
        SELECT id, started_at_ms, ended_at_ms, source_lang, target_lang, execution_mode, audio_source, status
        FROM ${Schema.TABLE_SESSION}
        ORDER BY started_at_ms DESC
        LIMIT ?
        """.trimIndent(),
        listOf(limit),
    ) { r ->
        SessionRow(
            id = r.text(0).orEmpty(),
            startedAtMs = r.long(1) ?: 0L,
            endedAtMs = r.long(2),
            sourceLang = r.text(3).orEmpty(),
            targetLang = r.text(4).orEmpty(),
            executionMode = r.text(5).orEmpty(),
            audioSource = r.text(6).orEmpty(),
            status = r.text(7).orEmpty(),
        )
    }

    fun countSessions(): Long =
        db.queryLong("SELECT COUNT(*) FROM ${Schema.TABLE_SESSION}") ?: 0L

    fun countLines(): Long =
        db.queryLong("SELECT COUNT(*) FROM ${Schema.TABLE_LINE}") ?: 0L

    /**
     * Đánh dấu phiên còn mở là `interrupted`.
     *
     * Vì sao cần: phiên chỉ được đóng ở `stopSession()`. Nếu tiến trình bị giết (MIUI dọn RAM),
     * dòng `session` ở lại với `ended_at_ms IS NULL` mãi mãi, và lần mở app sau sẽ thấy một phiên
     * "đang chạy" từ hôm qua. Gọi lúc khởi động app, **trước** khi mở phiên mới.
     *
     * Trả về số phiên đã sửa để log lại.
     */
    fun markOrphanSessionsInterrupted(nowMs: Long): Int {
        val orphans = db.query(
            "SELECT id FROM ${Schema.TABLE_SESSION} WHERE ended_at_ms IS NULL",
        ) { r -> r.text(0).orEmpty() }.filter { it.isNotEmpty() }
        if (orphans.isEmpty()) return 0
        for (id in orphans) {
            // ended_at_ms để NULL: không biết nó chết lúc nào, bịa một mốc là nói dối số liệu.
            db.exec(
                "UPDATE ${Schema.TABLE_SESSION} SET status = ? WHERE id = ?",
                listOf(SessionStatus.INTERRUPTED, id),
            )
        }
        return orphans.size
    }

    /**
     * Giữ tối đa [keep] phiên mới nhất, xóa phần còn lại.
     *
     * Vì sao phải giới hạn: mỗi buổi dịch 30 phút sinh vài trăm câu; để mãi thì file `.db` phình
     * tới hàng trăm MB và người dùng không có màn hình nào để dọn. Câu của phiên bị xóa đi theo
     * nhờ `ON DELETE CASCADE` — nhưng SQLite chỉ bật khóa ngoại khi `PRAGMA foreign_keys = ON`,
     * nên [TranscriptOpenHelper]/[JdbcSqlDb] bật ngay sau khi mở kết nối, và hàm này xóa dây
     * chuyền bằng tay để không phụ thuộc vào pragma đó.
     *
     * Trả về số phiên đã xóa.
     */
    fun trimOldSessions(keep: Int): Int {
        if (keep < 1) return 0
        val stale = db.query(
            """
            SELECT id FROM ${Schema.TABLE_SESSION}
            ORDER BY started_at_ms DESC
            LIMIT -1 OFFSET ?
            """.trimIndent(),
            listOf(keep),
        ) { r -> r.text(0).orEmpty() }.filter { it.isNotEmpty() }
        for (id in stale) {
            db.exec("DELETE FROM ${Schema.TABLE_LINE} WHERE session_id = ?", listOf(id))
            db.exec("DELETE FROM ${Schema.TABLE_SESSION} WHERE id = ?", listOf(id))
        }
        return stale.size
    }

    /**
     * Xóa một phiên cùng toàn bộ câu của nó.
     *
     * Xóa câu trước rồi mới xóa phiên: khóa ngoại có `ON DELETE CASCADE` nhưng chỉ chạy khi
     * `PRAGMA foreign_keys = ON`; làm tay thì đúng trong mọi trường hợp, kể cả khi ai đó mở file
     * bằng `sqlite3` CLI rồi tắt pragma.
     */
    fun deleteSession(sessionId: String) {
        db.exec("DELETE FROM ${Schema.TABLE_LINE} WHERE session_id = ?", listOf(sessionId))
        db.exec("DELETE FROM ${Schema.TABLE_SESSION} WHERE id = ?", listOf(sessionId))
    }

    /**
     * Xóa toàn bộ lịch sử đã chốt. Giữ lại `app_config` (tùy chọn của người dùng, không phải hội
     * thoại).
     *
     * [exceptSessionId] để dành cho phiên đang chạy: xóa nó giữa lúc dịch sẽ làm mọi câu sau đó
     * vi phạm khóa ngoại và mất im lặng phần còn lại của buổi. Tab Lịch sử luôn truyền vào id
     * phiên đang mở (xem `TranscriptLog.deleteAll`).
     */
    fun deleteAllSessions(exceptSessionId: String? = null) {
        if (exceptSessionId == null) {
            db.exec("DELETE FROM ${Schema.TABLE_LINE}")
            db.exec("DELETE FROM ${Schema.TABLE_SESSION}")
        } else {
            db.exec(
                "DELETE FROM ${Schema.TABLE_LINE} WHERE session_id <> ?",
                listOf(exceptSessionId),
            )
            db.exec("DELETE FROM ${Schema.TABLE_SESSION} WHERE id <> ?", listOf(exceptSessionId))
        }
    }

    // ---------------------------------------------------------- CONFIG ----
    fun putConfig(key: String, value: String) {
        db.exec(
            "INSERT OR REPLACE INTO ${Schema.TABLE_CONFIG} (key, value) VALUES (?, ?)",
            listOf(key, value),
        )
    }

    fun getConfig(key: String): String? =
        db.query("SELECT value FROM ${Schema.TABLE_CONFIG} WHERE key = ?", listOf(key)) { r ->
            r.text(0)
        }.firstOrNull()

    companion object {
        /** Số phiên giữ lại theo mặc định. ~50 buổi dịch, đủ để tra lại, không phình file. */
        const val DEFAULT_KEEP_SESSIONS = 50
        const val KEY_KEEP_SESSIONS = "history.keep_sessions"
    }
}
