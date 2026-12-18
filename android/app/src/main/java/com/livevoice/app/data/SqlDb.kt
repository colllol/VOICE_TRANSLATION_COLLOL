package com.livevoice.app.data

/**
 * Cầu nối tối thiểu tới một engine SQLite.
 *
 * Vì sao không dùng thẳng `android.database.sqlite`: toàn bộ câu SQL và logic ánh xạ dòng nằm ở
 * [SessionRepository] — lớp thuần Kotlin, không import gì của Android. Nhờ vậy unit test trên JVM
 * chạy được đúng những câu SQL sẽ chạy trên máy thật (xem `JdbcSqlDb` trong test), thay vì chỉ
 * kiểm một bản mô phỏng.
 */
interface SqlDb {

    /** Chạy câu lệnh không trả kết quả (DDL, INSERT, UPDATE, DELETE). */
    fun exec(sql: String, args: List<Any?> = emptyList())

    /**
     * Chạy truy vấn và ánh xạ từng dòng.
     * [map] nhận [RowView] giữ index cột, không phải tên — tên cột chỉ tra một lần khi viết code.
     */
    fun <T> query(sql: String, args: List<Any?> = emptyList(), map: (RowView) -> T): List<T>

    /** Truy vấn một giá trị số duy nhất; null khi không có dòng nào. */
    fun queryLong(sql: String, args: List<Any?> = emptyList()): Long?
}

/** Một dòng kết quả, truy cập theo index cột. */
interface RowView {
    fun isNull(index: Int): Boolean
    fun text(index: Int): String?
    fun long(index: Int): Long?
}
