package com.livevoice.app.data

import android.content.Context
import android.util.Log
import com.livevoice.app.summary.TranscriptLine
import java.util.UUID

/**
 * Nơi duy nhất trong app mở database nhật ký hội thoại.
 *
 * Vì sao là một object chứ không phải lớp được inject: `TranslationService` được tạo bởi hệ thống
 * (không có DI container trong dự án), còn Compose đọc lịch sử từ một tab khác. Một điểm truy cập
 * cố định ở mức tiến trình là cách rẻ nhất để hai phía dùng chung một kết nối SQLite — mở hai
 * `SQLiteOpenHelper` cho cùng file sẽ sinh hai connection và dễ gặp `database is locked`.
 *
 * Mọi hàm ở đây đều **nuốt lỗi và trả trạng thái** thay vì ném: ghi lịch sử là tính năng phụ. Nếu
 * ổ đầy hay file db hỏng thì phiên dịch phải tiếp tục chạy, chỉ mất phần lịch sử — ngược lại là
 * biến một sự cố lưu trữ thành sự cố không dịch được.
 */
object TranscriptLog {

    private const val TAG = "LiveVoice/Log"

    @Volatile
    private var helper: TranscriptOpenHelper? = null

    @Volatile
    private var repo: SessionRepository? = null

    /** Phiên đang mở. Null khi chưa bắt đầu — mọi lệnh ghi lúc đó là no-op. */
    @Volatile
    private var currentSessionId: String? = null

    @Volatile
    private var lastErrorAtMs = 0L

    /** Gọi sớm (MainActivity.onCreate và TranslationService.onCreate); gọi lại nhiều lần vô hại. */
    fun init(context: Context) {
        if (repo != null) return
        synchronized(this) {
            if (repo != null) return
            runCatching {
                val h = TranscriptOpenHelper(context)
                // Chạm writableDatabase ngay để DDL chạy ở đây, không phải giữa lúc bấm dịch.
                h.writableDatabase
                helper = h
                repo = SessionRepository(h.db())
            }.onFailure { Log.e(TAG, "mở ${Schema.DB_NAME} hỏng: ${it.message}", it) }
        }
    }

    private fun db(): SessionRepository? = repo

    /**
     * Bắt đầu một phiên và trả về id của nó.
     *
     * Gọi sau `Transcript.start()`. Trước khi tạo phiên mới, đánh dấu các phiên còn mở là
     * `interrupted` — đó là các phiên mà lần chạy trước bị hệ thống giết giữa dòng.
     *
     * Trả null khi database không mở được; khi đó app vẫn dịch bình thường, chỉ không lưu.
     */
    fun beginSession(
        mode: String,
        audioSource: String,
        sourceLang: String,
        targetLang: String,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        val r = db() ?: return null
        val id = UUID.randomUUID().toString()
        return runCatching {
            // Bắt đầu chồng lên phiên cũ (người dùng bấm Bắt đầu khi service còn sống): đóng
            // phiên trước trước, nếu không nó sẽ nằm lại với ended_at_ms NULL và bị lần mở app
            // sau hiểu nhầm là "bị ngắt" dù nó kết thúc bình thường.
            currentSessionId?.let { stale ->
                r.closeSession(stale, nowMs, SessionStatus.STOPPED)
                Log.i(TAG, "đóng phiên chưa kết thúc $stale trước khi mở phiên mới")
            }
            val orphans = r.markOrphanSessionsInterrupted(nowMs)
            if (orphans > 0) Log.i(TAG, "đánh dấu $orphans phiên mồ côi là interrupted")
            val keep = r.getConfig(SessionRepository.KEY_KEEP_SESSIONS)?.toIntOrNull()
                ?: SessionRepository.DEFAULT_KEEP_SESSIONS
            r.openSession(
                SessionRow(
                    id = id,
                    startedAtMs = nowMs,
                    endedAtMs = null,
                    sourceLang = sourceLang,
                    targetLang = targetLang,
                    executionMode = mode,
                    audioSource = audioSource,
                    status = SessionStatus.RUNNING,
                )
            )
            // Dọn ngay lúc mở phiên (rẻ, một lần mỗi buổi) thay vì mỗi câu.
            val trimmed = r.trimOldSessions(keep)
            if (trimmed > 0) Log.i(TAG, "dọn $trimmed phiên cũ, giữ $keep")
            currentSessionId = id
            id
        }.getOrElse { e ->
            logThrottled("tạo phiên hỏng", e)
            null
        }
    }

    /**
     * Ghi một câu vào phiên đang mở.
     *
     * `asr_ms`/`mt_ms` để trống vì [TranscriptLine] không mang số đo; nhật ký hiển thị và tóm tắt
     * chỉ cần chữ. Đo độ trễ vẫn nằm ở `SessionBus.metrics` cho panel đang chạy.
     */
    fun record(line: TranscriptLine): Boolean {
        val r = db() ?: return false
        val sid = currentSessionId ?: return false
        return runCatching {
            r.appendLine(
                LineRow(
                    id = 0L,
                    sessionId = sid,
                    seq = line.seq,
                    elapsedMs = line.atMs,
                    sourceText = line.source,
                    translatedText = line.translated.ifBlank { null },
                    asrMs = line.asrMs,
                    mtMs = line.mtMs,
                )
            )
            true
        }.getOrElse { e ->
            logThrottled("ghi câu hỏng", e)
            false
        }
    }

    /** Đóng phiên đang mở. Bỏ qua khi chưa có phiên nào. */
    fun endSession(nowMs: Long = System.currentTimeMillis(), status: String = SessionStatus.STOPPED) {
        val r = db() ?: return
        val sid = currentSessionId ?: return
        runCatching { r.closeSession(sid, nowMs, status) }
            .onFailure { logThrottled("đóng phiên hỏng", it) }
        currentSessionId = null
    }

    /** Phiên đang chạy, null khi không có. UI dùng để biết có phải dữ liệu tạm hay đã lưu. */
    fun activeSessionId(): String? = currentSessionId

    // --------------------------------------------------------------- ĐỌC ----

    fun recentSessions(limit: Int = 20): List<SessionRow> =
        runCatching { db()?.recentSessions(limit).orEmpty() }
            .onFailure { logThrottled("đọc danh sách phiên hỏng", it) }
            .getOrDefault(emptyList())

    fun linesOf(sessionId: String): List<LineRow> =
        runCatching { db()?.linesOf(sessionId).orEmpty() }
            .onFailure { logThrottled("đọc câu của phiên hỏng", it) }
            .getOrDefault(emptyList())

    fun stats(): Pair<Long, Long> = runCatching {
        val r = db() ?: return@runCatching 0L to 0L
        r.countSessions() to r.countLines()
    }.getOrDefault(0L to 0L)

    /**
     * Xóa một phiên và toàn bộ câu của nó. Từ chối xóa phiên đang chạy — cùng lý do như
     * [deleteAll]: khóa ngoại sẽ chặn mọi câu ghi sau đó.
     */
    fun deleteSession(sessionId: String): Boolean = runCatching {
        val r = db() ?: return@runCatching false
        if (sessionId == currentSessionId) {
            Log.w(TAG, "bỏ qua xoá phiên đang chạy $sessionId")
            return@runCatching false
        }
        r.deleteSession(sessionId)
        true
    }.getOrElse { e ->
        logThrottled("xóa phiên hỏng", e)
        false
    }

    /**
     * Xóa sạch lịch sử đã lưu. Phiên đang chạy không bị đụng: xóa nó giữa lúc dịch sẽ khiến mọi
     * câu tiếp theo vi phạm khóa ngoại và mất im lặng phần còn lại của buổi. UI vẫn hiện phiên đó
     * cho tới khi người dùng dừng, rồi phiên tự đóng và lần xóa sau mới quét nốt.
     */
    fun deleteAll(): Boolean = runCatching {
        val r = db() ?: return@runCatching false
        r.deleteAllSessions(exceptSessionId = currentSessionId)
        true
    }.getOrElse { e ->
        logThrottled("xóa toàn bộ lịch sử hỏng", e)
        false
    }

    /** Đóng kết nối; dùng trong test hoặc khi cần giải phóng file. */
    fun shutdown() {
        synchronized(this) {
            runCatching { helper?.close() }
            helper = null
            repo = null
            currentSessionId = null
        }
    }

    /**
     * Lỗi lưu trữ lặp lại mỗi câu một lần sẽ làm ngập logcat trong một buổi dịch dài. Giữ nguyên
     * thông tin nhưng tối đa một dòng mỗi 10 s là đủ để biết đang hỏng.
     */
    private fun logThrottled(what: String, e: Throwable) {
        val now = System.currentTimeMillis()
        if (now - lastErrorAtMs < 10_000L) return
        lastErrorAtMs = now
        Log.w(TAG, "$what: ${e.message}")
    }
}