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
    val sourceLang: String = "en",
    val targetLang: String = "vi",
    val asrMs: Long? = null,
    val mtMs: Long? = null,
)

/**
 * Nhật ký hội thoại của phiên đang chạy, giữ trong bộ nhớ.
 *
 * Vì sao vẫn có tầng RAM dù đã ghi xuống SQLite: panel đang dịch cần đọc tức thời, không qua đĩa;
 * và Compose phải có một `StateFlow` đồng bộ để vẽ từng câu vừa xong. `TranscriptLog` ghi song
 * song xuống `livevoice.db` để phần lịch sử sống qua lần thoát app, còn object này lo phần "ngay
 * bây giờ".
 *
 * Về quyền riêng tư: dữ liệu vẫn chỉ nằm trên máy (SQLite trong bộ nhớ riêng của app), không gửi
 * đi đâu trừ khi người dùng bấm "Tóm tắt" tới endpoint họ tự cấu hình, hoặc chủ động "Chia sẻ".
 * Tab Lịch sử có nút xoá từng phiên và xoá toàn bộ.
 *
 * Giới hạn [MAX_LINES]: một phiên dịch liên tục có thể sinh hàng nghìn câu; giữ tất cả trong RAM
 * sẽ phình vô ích vì prompt tóm tắt cũng chỉ dùng phần cuối. Câu cũ hơn vẫn còn trong SQLite.
 */
object Transcript {

    /** Số câu tối đa giữ lại; câu cũ nhất bị bỏ khi vượt. */
    const val MAX_LINES = 300

    private val lock = Any()
    private val buf = ArrayDeque<TranscriptLine>(MAX_LINES)
    private var nextSeq = 1
    private var startedAtMs = 0L

    /**
     * Cặp ngôn ngữ của phiên đang chạy.
     *
     * Vì sao nằm ở đây: bản tóm tắt phải in nhãn đúng chiều (vi→en thì cột gốc là VI, cột dịch
     * là EN). Trước đây prompt dán cứng "EN:"/"VI:" nên phiên vi→en bị dán nhãn ngược và model
     * viết biên bản sai. Ngôn ngữ thuộc về phiên, nên nó thuộc về nhật ký phiên.
     */
    @Volatile
    var sourceLang: String = "en"
        private set

    @Volatile
    var targetLang: String = "vi"
        private set

    private val _lines = MutableStateFlow<List<TranscriptLine>>(emptyList())

    /** Danh sách câu đã hoàn tất, cũ → mới. Compose đọc trực tiếp được. */
    val lines: StateFlow<List<TranscriptLine>> = _lines.asStateFlow()

    /** Gọi khi bắt đầu phiên mới: xoá sạch để tóm tắt không lẫn phiên trước. */
    fun start(sourceLang: String = "en", targetLang: String = "vi") {
        synchronized(lock) {
            buf.clear()
            nextSeq = 1
            startedAtMs = System.currentTimeMillis()
            this.sourceLang = sourceLang
            this.targetLang = targetLang
            _lines.value = emptyList()
        }
    }

    /**
     * Thêm một câu. Trả về bản ghi vừa thêm, hoặc null nếu cả hai chuỗi đều rỗng.
     *
     * `atMs` là mốc tương đối so với đầu phiên (không phải epoch) — mốc tuyệt đối vô nghĩa
     * trong bản tóm tắt, còn "phút thứ 3" thì người đọc dùng được.
     */
    fun append(source: String, translated: String, asrMs: Long? = null, mtMs: Long? = null): TranscriptLine? {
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
                sourceLang = sourceLang, targetLang = targetLang,
                asrMs = asrMs, mtMs = mtMs,
            )
            buf.addLast(line)
            snapshot = buf.toList()
            _lines.value = snapshot
        }
        return line
    }

    fun snapshot(): List<TranscriptLine> = synchronized(lock) { buf.toList() }

    fun size(): Int = synchronized(lock) { buf.size }

    fun clear() = synchronized(lock) {
        buf.clear()
        _lines.value = emptyList()
    }
}