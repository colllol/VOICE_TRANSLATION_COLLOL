package com.livevoice.app.local

import android.util.Log
import java.io.File

/**
 * Nơi lưu danh sách từ của người dùng: `<filesDir>/glossary.txt`.
 *
 * Cố ý là **file văn bản thường** chứ không phải màn hình cài đặt: người dùng cần dán được
 * danh sách tên riêng/thuật ngữ của mình vào, và mang đi được sang máy khác. Một bảng nhập
 * liệu trong app sẽ chậm hơn dán 50 dòng.
 *
 * File không tồn tại hoặc đọc lỗi thì trả [Glossary.EMPTY] — pipeline chạy như không có gì.
 */
object GlossaryStore {

    private const val TAG = "GlossaryStore"
    const val FILE_NAME = "glossary.txt"

    fun file(filesDir: File): File = File(filesDir, FILE_NAME)

    fun load(filesDir: File): Glossary {
        val f = file(filesDir)
        if (!f.isFile) return Glossary.EMPTY
        return runCatching { Glossary.parse(f.readText()) }
            .onFailure { Log.w(TAG, "đọc ${f.absolutePath} lỗi: ${it.message}") }
            .getOrElse { Glossary.EMPTY }
    }

    /**
     * Tạo file mẫu nếu chưa có, để người dùng mở ra là biết cú pháp.
     *
     * Trả true nếu vừa tạo. Không bao giờ ghi đè file đã có — mất danh sách từ của người dùng
     * là lỗi không tha.
     */
    fun ensureTemplate(filesDir: File): Boolean {
        val f = file(filesDir)
        if (f.exists()) return false
        return runCatching {
            f.parentFile?.mkdirs()
            f.writeText(TEMPLATE)
            true
        }.getOrElse { false }
    }

    private val TEMPLATE = """
        # Danh sách từ dán trước — sửa hậu kỳ bản nhận diện tiếng Việt.
        # Mỗi dòng một mục. '#" bắt đầu chú thích. Dòng trống bỏ qua.
        #
        # Hai cách viết:
        #   Cách đúng = các cách model hay nghe nhầm, phân tách bằng dấu phẩy
        #   cách sai => cách đúng
        #
        # Ví dụ (bỏ dấu # ở đầu dòng để dùng):
        # tủ điểm = tủ điểm, tử điểm, tủ điễm
        # quy hoạch = quy hoạch, qui hoạch, quy hoặch
        # Nguyễn Du = Nguyễn Du, Nguyễn Đu
        #
        # Khớp theo cả từ, không khớp chuỗi con: mục "bàn" không đụng vào "bàn bạc".
    """.trimIndent()
}