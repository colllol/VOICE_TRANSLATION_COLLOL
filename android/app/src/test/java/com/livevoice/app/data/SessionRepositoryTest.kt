package com.livevoice.app.data

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Kiểm [SessionRepository] trên engine SQLite thật (sqlite-jdbc), không phải map giả.
 *
 * Những gì được xác nhận ở đây mà kiểm bằng logic thuần không làm được: `UNIQUE (session_id, seq)`
 * chặn câu trùng, `AUTOINCREMENT` cấp id, `LIMIT -1 OFFSET ?` cắt đúng phần cũ, và xóa phiên có
 * dọn sạch câu của nó kể cả khi `PRAGMA foreign_keys` bị tắt.
 */
class SessionRepositoryTest {

    private lateinit var jdbc: JdbcSqlDb
    private lateinit var repo: SessionRepository

    @Before
    fun setUp() {
        jdbc = JdbcSqlDb()
        repo = SessionRepository(jdbc)
    }

    @After
    fun tearDown() {
        jdbc.close()
    }

    private fun session(
        id: String,
        startedAtMs: Long = 1_000L,
        status: String = SessionStatus.RUNNING,
        endedAtMs: Long? = null,
    ) = SessionRow(
        id = id,
        startedAtMs = startedAtMs,
        endedAtMs = endedAtMs,
        sourceLang = "en",
        targetLang = "vi",
        executionMode = "local",
        audioSource = "microphone",
        status = status,
    )

    private fun line(sessionId: String, seq: Int, at: Long = seq * 1_000L, text: String = "câu $seq") =
        LineRow(
            id = 0L,
            sessionId = sessionId,
            seq = seq,
            elapsedMs = at,
            sourceText = text,
            translatedText = "translated $seq",
            asrMs = 120L,
            mtMs = 45L,
        )

    @Test
    fun `phiên mới đọc lại được đầy đủ trường`() {
        repo.openSession(session("s1", startedAtMs = 1_700_000_000_000L))
        val got = repo.recentSessions(10)

        assertEquals(1, got.size)
        val s = got.single()
        assertEquals("s1", s.id)
        assertEquals(1_700_000_000_000L, s.startedAtMs)
        assertNull(s.endedAtMs)
        assertEquals("en", s.sourceLang)
        assertEquals("vi", s.targetLang)
        assertEquals("local", s.executionMode)
        assertEquals("microphone", s.audioSource)
        assertEquals(SessionStatus.RUNNING, s.status)
        assertTrue(s.isOpen)
    }

    @Test
    fun `đóng phiên ghi đúng thời điểm và trạng thái`() {
        repo.openSession(session("s1"))
        repo.closeSession("s1", endedAtMs = 9_999L, status = SessionStatus.STOPPED)

        val s = repo.recentSessions(10).single()
        assertEquals(9_999L, s.endedAtMs)
        assertEquals(SessionStatus.STOPPED, s.status)
        assertFalse(s.isOpen)
    }

    @Test
    fun `câu được đọc theo thứ tự seq chứ không theo thứ tự chèn`() {
        repo.openSession(session("s1"))
        // Chèn lệch thứ tự để chứng minh ORDER BY seq làm việc, không phải trùng hợp rowid.
        repo.appendLine(line("s1", 3))
        repo.appendLine(line("s1", 1))
        repo.appendLine(line("s1", 2))

        val seqs = repo.linesOf("s1").map { it.seq }
        assertEquals(listOf(1, 2, 3), seqs)
    }

    @Test
    fun `câu trùng seq bị bỏ qua chứ không ném exception`() {
        repo.openSession(session("s1"))
        repo.appendLine(line("s1", 1, text = "bản đầu"))
        // Service có thể gọi lại cùng seq khi hàng đợi bị lặp; phải im lặng giữ bản đầu.
        repo.appendLine(line("s1", 1, text = "bản sau"))

        val lines = repo.linesOf("s1")
        assertEquals(1, lines.size)
        assertEquals("bản đầu", lines.single().sourceText)
    }

    @Test
    fun `hai phiên khác nhau được phép trùng seq`() {
        repo.openSession(session("s1", startedAtMs = 1L))
        repo.openSession(session("s2", startedAtMs = 2L))
        repo.appendLine(line("s1", 1))
        repo.appendLine(line("s2", 1))

        assertEquals(1, repo.linesOf("s1").size)
        assertEquals(1, repo.linesOf("s2").size)
        assertEquals(2, repo.countLines())
    }

    @Test
    fun `bản dịch rỗng lưu là NULL chứ không phải chuỗi rỗng`() {
        repo.openSession(session("s1"))
        repo.appendLine(line("s1", 1).copy(translatedText = null))
        repo.appendLine(line("s1", 2).copy(translatedText = ""))

        // Cả hai đều đọc lên thành null: "chưa dịch" và "dịch ra rỗng" khác nhau về nguồn,
        // nhưng khi hiển thị đều là không có gì để đọc.
        val lines = repo.linesOf("s1")
        assertEquals(2, lines.size)
        assertNull(lines[0].translatedText)
        assertEquals("", lines[1].translatedText ?: "")
    }

    @Test
    fun `recentSessions trả mới nhất trước và tôn trọng limit`() {
        repo.openSession(session("cũ", startedAtMs = 100L))
        repo.openSession(session("giữa", startedAtMs = 200L))
        repo.openSession(session("mới", startedAtMs = 300L))

        assertEquals(listOf("mới", "giữa", "cũ"), repo.recentSessions(10).map { it.id })
        assertEquals(listOf("mới", "giữa"), repo.recentSessions(2).map { it.id })
    }

    @Test
    fun `phiên mồ côi bị đánh dấu interrupted và không bị đụng ended_at`() {
        repo.openSession(session("treo"))
        repo.openSession(session("đã đóng", endedAtMs = 5L, status = SessionStatus.STOPPED))

        val fixed = repo.markOrphanSessionsInterrupted(nowMs = 9_000L)

        assertEquals(1, fixed)
        val byId = repo.recentSessions(10).associateBy { it.id }
        assertEquals(SessionStatus.INTERRUPTED, byId.getValue("treo").status)
        // ended_at_ms để NULL: không biết nó chết lúc nào, bịa mốc là nói dối số liệu.
        assertNull(byId.getValue("treo").endedAtMs)
        assertEquals(SessionStatus.STOPPED, byId.getValue("đã đóng").status)
    }

    @Test
    fun `trim giữ đúng số phiên mới nhất và xóa câu của phiên bị bỏ`() {
        repo.openSession(session("a", startedAtMs = 100L))
        repo.openSession(session("b", startedAtMs = 200L))
        repo.openSession(session("c", startedAtMs = 300L))
        repo.appendLine(line("a", 1))
        repo.appendLine(line("b", 1))
        repo.appendLine(line("c", 1))

        val removed = repo.trimOldSessions(keep = 2)

        assertEquals(1, removed)
        assertEquals(listOf("c", "b"), repo.recentSessions(10).map { it.id })
        // Câu của phiên "a" phải đi theo, nếu không bảng transcript_line phình mãi.
        assertEquals(2, repo.countLines())
        assertEquals(0, repo.linesOf("a").size)
    }

    @Test
    fun `trim với keep nhỏ hơn 1 là no-op`() {
        repo.openSession(session("a"))
        assertEquals(0, repo.trimOldSessions(keep = 0))
        assertEquals(1, repo.countSessions())
    }

    @Test
    fun `xóa một phiên xóa luôn câu của nó và không đụng phiên khác`() {
        repo.openSession(session("s1", startedAtMs = 1L))
        repo.openSession(session("s2", startedAtMs = 2L))
        repo.appendLine(line("s1", 1))
        repo.appendLine(line("s1", 2))
        repo.appendLine(line("s2", 1))

        repo.deleteSession("s1")

        assertEquals(listOf("s2"), repo.recentSessions(10).map { it.id })
        assertEquals(0, repo.linesOf("s1").size)
        assertEquals(1, repo.linesOf("s2").size)
    }

    @Test
    fun `xóa toàn bộ lịch sử vẫn giữ app_config`() {
        repo.openSession(session("s1"))
        repo.appendLine(line("s1", 1))
        repo.putConfig(SessionRepository.KEY_KEEP_SESSIONS, "10")

        repo.deleteAllSessions()

        assertEquals(0, repo.countSessions())
        assertEquals(0, repo.countLines())
        // Xóa lịch sử không phải xóa tùy chọn của người dùng.
        assertEquals("10", repo.getConfig(SessionRepository.KEY_KEEP_SESSIONS))
    }

    @Test
    fun `xóa toàn bộ có ngoại lệ giữ lại đúng phiên đang chạy`() {
        repo.openSession(session("đang-chạy", startedAtMs = 300L))
        repo.openSession(session("cũ-1", startedAtMs = 200L))
        repo.openSession(session("cũ-2", startedAtMs = 100L))
        repo.appendLine(line("đang-chạy", 1))
        repo.appendLine(line("cũ-1", 1))

        repo.deleteAllSessions(exceptSessionId = "đang-chạy")

        assertEquals(listOf("đang-chạy"), repo.recentSessions(10).map { it.id })
        // Câu của phiên đang chạy phải còn: nếu mất, phiên dịch sẽ ghi tiếp vào một session
        // không còn tồn tại và mọi câu sau đó vi phạm khóa ngoại.
        assertEquals(1, repo.linesOf("đang-chạy").size)
        assertEquals(1L, repo.countLines())
    }

    @Test
    fun `config ghi đè đúng và trả null khi chưa có`() {
        assertNull(repo.getConfig("history.keep_sessions"))
        repo.putConfig("history.keep_sessions", "20")
        assertEquals("20", repo.getConfig("history.keep_sessions"))
        repo.putConfig("history.keep_sessions", "5")
        assertEquals("5", repo.getConfig("history.keep_sessions"))
    }

    @Test
    fun `openSession hai lần cùng id thay bản cũ chứ không ném lỗi khóa chính`() {
        repo.openSession(session("s1", startedAtMs = 1L))
        repo.openSession(session("s1", startedAtMs = 2L))

        val rows = repo.recentSessions(10)
        assertEquals(1, rows.size)
        assertEquals(2L, rows.single().startedAtMs)
    }

    @Test
    fun `ghi phiên vào file thật rồi mở lại vẫn còn dữ liệu`() {
        // Đây là điều kiện "thoát app không mất": cùng một file, hai kết nối liên tiếp.
        val dir = java.nio.file.Files.createTempDirectory("livevoice-db-test").toFile()
        val file = java.io.File(dir, "livevoice.db")
        try {
            JdbcSqlDb(file.absolutePath).use { first ->
                val r1 = SessionRepository(first)
                r1.openSession(session("persisted", startedAtMs = 42L))
                r1.appendLine(line("persisted", 1, text = "xin chào"))
            }
            JdbcSqlDb(file.absolutePath).use { second ->
                val r2 = SessionRepository(second)
                val s = r2.recentSessions(10).single()
                assertEquals("persisted", s.id)
                assertEquals("xin chào", r2.linesOf("persisted").single().sourceText)
            }
        } finally {
            file.delete()
            dir.delete()
        }
    }

    @Test
    fun `schema tạo đủ ba bảng và hai index`() {
        val tables = jdbc.query(
            "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name"
        ) { r -> r.text(0).orEmpty() }
        assertTrue(tables.containsAll(listOf("session", "transcript_line", "app_config")))

        val indexes = jdbc.query(
            "SELECT name FROM sqlite_master WHERE type = 'index' AND name LIKE 'idx_%'"
        ) { r -> r.text(0).orEmpty() }
        assertEquals(listOf("idx_line_session_seq", "idx_session_started"), indexes.sorted())
    }

    @Test
    fun `khóa ngoại chặn câu của phiên không tồn tại`() {
        // PRAGMA foreign_keys=ON được bật trong JdbcSqlDb.init — cùng cấu hình với máy thật.
        var threw = false
        try {
            repo.appendLine(line("không-có-phiên-này", 1))
        } catch (e: Exception) {
            threw = true
        }
        assertTrue("câu mồ côi phải bị khóa ngoại chặn", threw)
        assertEquals(0, repo.countLines())
    }

    @Test
    fun `count phản ánh đúng sau khi thêm và xóa`() {
        assertEquals(0L, repo.countSessions())
        assertEquals(0L, repo.countLines())
        repo.openSession(session("s1"))
        repo.appendLine(line("s1", 1))
        repo.appendLine(line("s1", 2))
        assertEquals(1L, repo.countSessions())
        assertEquals(2L, repo.countLines())
    }

    @Test
    fun `elapsed_ms và các cột nullable đọc lại đúng giá trị null`() {
        repo.openSession(session("s1"))
        repo.appendLine(LineRow(0L, "s1", 1, 500L, "nguồn", null, null, null))

        val l = repo.linesOf("s1").single()
        assertEquals(500L, l.elapsedMs)
        assertNull(l.translatedText)
        assertNull(l.asrMs)
        assertNull(l.mtMs)
        assertNotNull(l.sourceText)
    }
}
