package com.livevoice.app.data

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/**
 * `SQLiteDatabase` hiện thực [SqlDb] trên Android.
 *
 * Vì sao dùng `SQLiteOpenHelper` chứ không Room: app không có annotation processor nào (không KSP,
 * không kapt) và build đang giữ ở mức Gradle plugin tối thiểu. Thêm Room nghĩa là thêm KSP vào
 * vòng build, đổi thời gian build và một tầng sinh mã để đổi lấy vài hàm DAO — không đáng cho ba
 * bảng. `SQLiteOpenHelper` là API có sẵn trong `android.jar`, không thêm dependency nào.
 *
 * Mọi câu SQL thật nằm ở [SessionRepository]; lớp này chỉ lo mở/đóng kết nối, transaction và ánh
 * xạ [Cursor] → [RowView].
 */
class TranscriptOpenHelper(context: Context) : SQLiteOpenHelper(
    context.applicationContext,
    Schema.DB_NAME,
    null,
    Schema.VERSION,
) {

    init {
        // WAL để tab Lịch sử đọc được trong lúc service đang ghi câu mới, thay vì chờ nhau trên
        // một ổ khóa. Dùng API có tài liệu thay vì tự chạy `PRAGMA journal_mode=WAL` qua
        // `rawQuery`: cách sau phụ thuộc việc Android có chịu thực thi PRAGMA trong câu query
        // trả về dòng hay không — một chi tiết không kiểm được nếu không có máy thật.
        //
        // Phải gọi trong `init` (trước khi database được mở lần đầu), nên không đặt ở `onConfigure`.
        setWriteAheadLoggingEnabled(true)
    }

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        // Bắt buộc cho ON DELETE CASCADE. Không bật thì khóa ngoại chỉ là chú thích.
        db.setForeignKeyConstraintsEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        Schema.CREATE_ALL.forEach { db.execSQL(it) }
    }

    /**
     * Migration. Hiện chỉ có phiên bản 1; khung này để lần đổi DDL sau không phải xóa dữ liệu
     * người dùng — điều tệ nhất có thể làm với nhật ký hội thoại.
     */
    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Không có bước nào để chạy khi vẫn ở version 1. Ghi rõ ý định thay vì để trống im lặng.
        if (oldVersion < 1) onCreate(db)
    }

    /** Bao một khối ghi nhiều dòng trong một transaction. */
    fun <T> transaction(block: (SqlDb) -> T): T {
        val db = writableDatabase
        db.beginTransaction()
        try {
            val result = block(AndroidSqlDb(db))
            db.setTransactionSuccessful()
            return result
        } finally {
            db.endTransaction()
        }
    }

    fun db(): SqlDb = AndroidSqlDb(writableDatabase)
}

/** Bọc [SQLiteDatabase] thành [SqlDb] để [SessionRepository] không phụ thuộc Android. */
class AndroidSqlDb(private val db: SQLiteDatabase) : SqlDb {

    override fun exec(sql: String, args: List<Any?>) {
        // execSQL nhận Object[]; null trong mảng là NULL của SQLite.
        db.execSQL(sql, args.toTypedArray())
    }

    override fun <T> query(sql: String, args: List<Any?>, map: (RowView) -> T): List<T> {
        val selectionArgs = bindArgs(sql, args)
        val out = ArrayList<T>()
        db.rawQuery(sql, selectionArgs).use { c ->
            while (c.moveToNext()) out.add(map(CursorRow(c)))
        }
        return out
    }

    override fun queryLong(sql: String, args: List<Any?>): Long? {
        val selectionArgs = bindArgs(sql, args)
        db.rawQuery(sql, selectionArgs).use { c ->
            return if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else null
        }
    }

    /**
     * `rawQuery` chỉ nhận `Array<String>`, và `SQLiteProgram.bindString` **ném** khi gặp null —
     * khác với `execSQL` (nhận `Object[]` và dịch null thành NULL). Nên nếu một câu SELECT cần so
     * với NULL thì phải viết `IS NULL` trong SQL, không được truyền tham số null.
     *
     * Bắt lỗi ngay tại đây để thông báo nói đúng nguyên nhân, thay vì để
     * `IllegalArgumentException: the bind value at index N is null` nổi lên từ tầng SQLite với
     * thông tin vô nghĩa ở nơi gọi.
     */
    private fun bindArgs(sql: String, args: List<Any?>): Array<String> {
        if (args.any { it == null }) {
            throw IllegalArgumentException(
                "SELECT không bind được NULL (dùng IS NULL trong SQL): ${sql.lineSequence().first().trim()}"
            )
        }
        return args.map { it.toString() }.toTypedArray()
    }
}

/**
 * [RowView] trên [Cursor].
 *
 * Vì sao `text()` trả null khi `isNull`: nếu trả `""` thì một câu chưa dịch (`translated_text
 * IS NULL`) và một câu dịch ra chuỗi rỗng trông giống nhau, mà hai thứ đó khác nhau về nghĩa.
 */
private class CursorRow(private val c: Cursor) : RowView {
    override fun isNull(index: Int): Boolean = c.isNull(index)
    override fun text(index: Int): String? = if (c.isNull(index)) null else c.getString(index)
    override fun long(index: Int): Long? = if (c.isNull(index)) null else c.getLong(index)
}
