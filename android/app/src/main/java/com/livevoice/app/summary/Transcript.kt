package com.livevoice.app.summary

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Một lượt nói đã dịch xong.
 *
 * Vì sao lưu cả câu gốc lẫn bản dịch: bản tóm tắt cần bám nghĩa gốc (người nói nói gì),
 * nhưng người đọc lại đọc bằng tiếng Việt. Giữ cả hai thì khi model tóm tắt sai có thể
 * đối chiếu ngược lại câu gốc thay vì tin vào bản dịch đã qua hai lớp máy.
 */
data class TranscriptLine(
    val seq: Int,
    val atMs: Long,
    val source: String,
    val translated: String,
)

/**
 * Nhật ký hội thoại trong bộ nhớ của phiên đang chạy.
 *
 * Vì sao không ghi xuống Room/file ngay: nội dung hội thoại là dữ liệu riêng tư nhất của app
 * này ("mọi thứ trên thiết bị"). Chỉ giữ trong RAM, chết cùng tiến trình, và chỉ rời máy khi
 * người dùng chủ động bấm "Tóm tắt" với một endpoint họ tự cấu hình.
 *
 * Giới hạn [MAX_LINES]: một phiên dịch liên tục có thể sinh hàng nghìn câu; giữ tất cả sẽ
 * phình RAM vô ích vì prompt tóm tắt cũng chỉ dùng phần cuối.
 */
object Transcript {

    /** Số câu tối đa giữ lại; câu cũ nhất bị bỏ khi vượt. */
    const val MAX_LINES = 300

    private val lock = Any()
    private val buf = ArrayDeque<TranscriptLine>(MAX_LINES)
    private var nextSeq = 1
    private var startedAtMs = 0L

    private val _lines = MutableStateFlow<List<TranscriptLine>>(emptyList())

    /** Danh sách câu đã hoàn tất, cũ → mới. Compose đọc trực tiếp được. */
    val lines: StateFlow<List<TranscriptLine>> = _lines.asStateFlow()

    /** Gọi khi bắt đầu phiên mới: xoá sạch để tóm tắt không lẫn phiên trước. */
    fun start() {
        synchronized(lock) {
            buf.clear()
            nextSeq = 1
            startedAtMs = System.currentTimeMillis()
            _lines.value = emptyList()
        }
    }

    /**
     * Thêm một câu. Trả về bản ghi vừa thêm, hoặc null nếu cả hai chuỗi đều rỗng.
     *
     * `atMs` là mốc tương đối so với đầu phiên (không phải epoch) — mốc tuyệt đối vô nghĩa
     * trong bản tóm tắt, còn "phút thứ 3" thì người đọc dùng được.
     */
    fun append(source: String, translated: String): TranscriptLine? {
        val s = source.trim()
        val t = translated.trim()
        if (s.isEmpty() && t.isEmpty()) return null
        val line: TranscriptLine
        val snapshot: List<TranscriptLine>
        synchronized(lock) {
            if (buf.size == MAX_LINES) buf.removeFirst()
            line = TranscriptLine(
                seq = nextSeq++,
                atMs = (System.currentTimeMillis() - startedAtMs).coerceAtLeast(0L),
                source = s,
                translated = t,
            )
            buf.addLast(line)
            snapshot = buf.toList()
        }
        _lines.value = snapshot
        return line
    }

    fun snapshot(): List<TranscriptLine> = synchronized(lock) { buf.toList() }

    fun size(): Int = synchronized(lock) { buf.size }

    fun clear() = synchronized(lock) {
        buf.clear()
        nextSeq = 1
        startedAtMs = System.currentTimeMillis()
        _lines.value = emptyList()
    }
}
