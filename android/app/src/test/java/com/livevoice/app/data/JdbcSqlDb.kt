package com.livevoice.app.data

import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet

/**
 * [SqlDb] trên JDBC + sqlite-jdbc, dùng **chỉ trong unit test**.
 *
 * Vì sao cần: SQL thật nằm ở [SessionRepository]. Nếu test chỉ dùng một map giả thì nó kiểm được
 * Kotlin, không kiểm được `UNIQUE (session_id, seq)`, `AUTOINCREMENT`, hay `LIMIT -1 OFFSET ?`.
 * Chạy đúng engine SQLite trên JVM thì những ràng buộc đó được xác nhận thật.
 *
 * File db là `:memory:` khi [path] bằng null — mỗi test một database riêng, không để lại rác.
 */
class JdbcSqlDb(path: String? = null) : SqlDb, AutoCloseable {

    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite:${path ?: ":memory:"}")

    init {
        // Cùng pragma với TranscriptOpenHelper.onConfigure, nếu không test và máy thật chạy
        // hai cấu hình khác nhau và test mất giá trị.
        conn.createStatement().use { st ->
            st.execute("PRAGMA foreign_keys=ON")
        }
        // Bật DDL ngay khi tạo: test nào cũng cần schema, và gọi ở đây giữ test gọn.
        Schema.CREATE_ALL.forEach { exec(it) }
    }

    override fun exec(sql: String, args: List<Any?>) {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
            ps.execute()
        }
    }

    override fun <T> query(sql: String, args: List<Any?>, map: (RowView) -> T): List<T> {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
            ps.executeQuery().use { rs ->
                val out = ArrayList<T>()
                while (rs.next()) out.add(map(JdbcRow(rs)))
                return out
            }
        }
    }

    override fun queryLong(sql: String, args: List<Any?>): Long? {
        conn.prepareStatement(sql).use { ps ->
            args.forEachIndexed { i, v -> ps.setObject(i + 1, v) }
            ps.executeQuery().use { rs ->
                return if (rs.next()) rs.getLong(1).takeUnless { rs.wasNull() } else null
            }
        }
    }

    /** Số dòng một câu lệnh vừa đụng — test dùng để xác nhận UPDATE/DELETE không quét nhầm. */
    fun lastChanges(): Long =
        conn.createStatement().use { st ->
            st.executeQuery("SELECT changes()").use { rs -> if (rs.next()) rs.getLong(1) else 0L }
        }

    override fun close() {
        conn.close()
    }
}

private class JdbcRow(private val rs: ResultSet) : RowView {
    override fun isNull(index: Int): Boolean = rs.getObject(index + 1) == null
    override fun text(index: Int): String? = rs.getString(index + 1)
    override fun long(index: Int): Long? {
        val v = rs.getLong(index + 1)
        return if (rs.wasNull()) null else v
    }
}

/**
 * [SqlDb] bọc một [JdbcSqlDb] nhưng ép mọi tham số thành chuỗi — đúng như `AndroidSqlDb` làm,
 * vì `SQLiteDatabase.rawQuery` chỉ nhận `Array<String>`.
 *
 * Vì sao cần: trên Android mọi giá trị bind đều đi qua `String`, kể cả `LIMIT ?` và `OFFSET ?`.
 * Nếu SQLite không tự ép kiểu thì `LIMIT '20'` sẽ lỗi mà test JDBC thường (bind số nguyên) không
 * bao giờ phát hiện. Chạy cả lớp repository qua đây mới chứng minh đường chạy thật trên máy.
 */
class StringBoundSqlDb(private val inner: JdbcSqlDb) : SqlDb {
    private fun asStrings(sql: String, args: List<Any?>): List<Any?> {
        // AndroidSqlDb.bindArgs ném khi một tham số SELECT là null (rawQuery chỉ nhận Array<String>).
        // Mô phỏng đúng điều đó để test không "qua" nhờ JDBC dễ tính hơn Android.
        if (args.any { it == null }) throw IllegalArgumentException("bind NULL: ${sql.lineSequence().first()}")
        return args.map { it.toString() }
    }
    override fun exec(sql: String, args: List<Any?>) = inner.exec(sql, args.map { it })
    override fun <T> query(sql: String, args: List<Any?>, map: (RowView) -> T): List<T> =
        inner.query(sql, asStrings(sql, args), map)
    override fun queryLong(sql: String, args: List<Any?>): Long? =
        inner.queryLong(sql, asStrings(sql, args))
}
