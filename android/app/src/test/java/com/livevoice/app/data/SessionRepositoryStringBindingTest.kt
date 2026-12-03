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
 * Kiểm [SessionRepository] khi mọi tham số bind bị ép thành chuỗi — đúng như `AndroidSqlDb.rawQuery`.
 *
 * Vì sao có lớp test này tách khỏi [SessionRepositoryTest]: test kia bind số nguyên trực tiếp qua
 * JDBC, còn trên máy thật `SQLiteDatabase` chỉ nhận `Array<String>` nên `LIMIT ?` nhận `"20"`.
 * SQLite tự ép kiểu chuỗi số, nhưng đó là hành vi cần được chứng minh chứ không phải giả định —
 * nếu sai thì `recentSessions()` và `trimOldSessions()` hỏng đúng trên thiết bị, không phải trên CI.
 */
class SessionRepositoryStringBindingTest {

    private lateinit var jdbc: JdbcSqlDb
    private lateinit var repo: SessionRepository

    @Before
    fun setUp() {
        jdbc = JdbcSqlDb()
        repo = SessionRepository(StringBoundSqlDb(jdbc))
    }

    @After
    fun tearDown() {
        jdbc.close()
    }

    private fun session(id: String, startedAtMs: Long) = SessionRow(
        id = id,
        startedAtMs = startedAtMs,
        endedAtMs = null,
        sourceLang = "en",
        targetLang = "vi",
        executionMode = "local",
        audioSource = "microphone",
        status = SessionStatus.RUNNING,
    )

    @Test
    fun `LIMIT nhận tham số chuỗi vẫn cắt đúng số phiên`() {
        repo.openSession(session("a", 100L))
        repo.openSession(session("b", 200L))
        repo.openSession(session("c", 300L))

        // Đây là chỗ dễ vỡ nhất: `LIMIT ?` với tham số "2" thay vì 2.
        assertEquals(listOf("c", "b"), repo.recentSessions(2).map { it.id })
        assertEquals(3, repo.recentSessions(10).size)
    }

    @Test
    fun `OFFSET nhận tham số chuỗi cắt đúng phần cũ khi trim`() {
        repo.openSession(session("a", 100L))
        repo.openSession(session("b", 200L))
        repo.openSession(session("c", 300L))

        assertEquals(1, repo.trimOldSessions(keep = 2))
        assertEquals(listOf("c", "b"), repo.recentSessions(10).map { it.id })
    }

    @Test
    fun `ghi và đọc câu với tham số chuỗi vẫn đúng thứ tự`() {
        repo.openSession(session("s1", 1L))
        repo.appendLine(LineRow(0L, "s1", 2, 200L, "hai", "two", 10L, 20L))
        repo.appendLine(LineRow(0L, "s1", 1, 100L, "một", "one", 11L, 21L))

        val lines = repo.linesOf("s1")
        assertEquals(listOf(1, 2), lines.map { it.seq })
        assertEquals("một", lines[0].sourceText)
        assertEquals(11L, lines[0].asrMs)
        assertEquals(21L, lines[0].mtMs)
        assertEquals("two", lines[1].translatedText)
    }

    @Test
    fun `số đếm và config vẫn đọc được khi bind chuỗi`() {
        repo.openSession(session("s1", 1L))
        repo.appendLine(LineRow(0L, "s1", 1, 0L, "x", null, null, null))
        repo.putConfig("history.keep_sessions", "7")

        assertEquals(1L, repo.countSessions())
        assertEquals(1L, repo.countLines())
        assertEquals("7", repo.getConfig("history.keep_sessions"))
    }

    @Test
    fun `cột NULL vẫn đọc là null chứ không thành chuỗi rỗng`() {
        repo.openSession(session("s1", 1L))
        repo.appendLine(LineRow(0L, "s1", 1, 0L, "không dịch", null, null, null))

        val l = repo.linesOf("s1").single()
        assertNull(l.translatedText)
        assertNull(l.asrMs)
        assertNotNull(l.sourceText)
    }

    @Test
    fun `xóa phiên và xóa toàn bộ vẫn chạy khi bind chuỗi`() {
        repo.openSession(session("s1", 1L))
        repo.openSession(session("s2", 2L))
        repo.appendLine(LineRow(0L, "s1", 1, 0L, "a", "b", null, null))
        repo.appendLine(LineRow(0L, "s2", 1, 0L, "c", "d", null, null))

        repo.deleteSession("s1")
        assertEquals(listOf("s2"), repo.recentSessions(10).map { it.id })
        assertEquals(1L, repo.countLines())

        repo.deleteAllSessions()
        assertEquals(0L, repo.countSessions())
        assertEquals(0L, repo.countLines())
        assertFalse(repo.recentSessions(10).isNotEmpty())
    }

    @Test
    fun `đánh dấu phiên mồ côi vẫn hoạt động khi bind chuỗi`() {
        repo.openSession(session("treo", 1L))
        assertEquals(1, repo.markOrphanSessionsInterrupted(nowMs = 5_000L))
        assertEquals(SessionStatus.INTERRUPTED, repo.recentSessions(10).single().status)
    }

    @Test
    fun `khóa ngoại vẫn chặn câu mồ côi khi bind chuỗi`() {
        var threw = false
        try {
            repo.appendLine(LineRow(0L, "không-có", 1, 0L, "x", null, null, null))
        } catch (e: Exception) {
            threw = true
        }
        assertTrue("FK phải chặn cả khi tham số đi qua String", threw)
        assertEquals(0L, repo.countLines())
    }
}
