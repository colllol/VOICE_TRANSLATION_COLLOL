package com.livevoice.app.summary

import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.Call
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * Điều phối một lượt tóm tắt: đọc cấu hình + hội thoại, chạy request trên thread riêng,
 * công bố trạng thái qua [state] cho Compose.
 *
 * Vì sao không dùng ViewModel/CoroutineScope của Activity: phiên dịch chạy trong service, còn
 * bản tóm tắt phải sống tiếp khi người dùng rời màn hình (họ có thể bấm tóm tắt từ panel nổi).
 * Một object mức tiến trình là chỗ chứa trạng thái bền nhất mà không cần thêm hạ tầng.
 */
object SummaryController {

    sealed interface State {
        /** Chưa có gì để hiện. */
        object Idle : State

        /** Đang chờ model. */
        object Running : State

        data class Done(
            val text: String,
            val model: String,
            val lineCount: Int,
            val elapsedMs: Long,
        ) : State

        data class Failed(val message: String) : State
    }

    private val _state = MutableStateFlow<State>(State.Idle)
    val state: StateFlow<State> = _state.asStateFlow()

    private val exec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "lv-summary").apply { isDaemon = true }
    }
    private val main = Handler(Looper.getMainLooper())

    /**
     * Đếm số lượt gọi. Kết quả của lượt cũ về sau khi đã huỷ/gọi lại thì bị bỏ — nếu không,
     * bản tóm tắt của hội thoại trước sẽ đè lên bản mới.
     */
    private val generation = AtomicInteger(0)

    @Volatile
    private var inFlight: Call? = null

    /** Chạy tóm tắt trên toàn bộ hội thoại đang giữ trong RAM. Không chặn UI thread. */
    data class Selection(val id: String, val title: String, val lines: List<TranscriptLine>)
    private val _selection = MutableStateFlow<Selection?>(null)
    val selection = _selection.asStateFlow()

    fun select(value: Selection?) {
        cancel()
        _selection.value = value
    }

    fun summarize(ctx: Context) {
        select(null)
        summarize(ctx, Transcript.snapshot())
    }

    fun summarize(ctx: Context, lines: List<TranscriptLine>) {
        val cfg = SummaryPrefs.load(ctx)

        if (!cfg.readyToCall()) {
            _state.value = State.Failed(
                "Chưa bật hoặc chưa có API key cho phần tóm tắt. Mở \"Cài đặt tóm tắt\" để cấu hình."
            )
            return
        }
        if (lines.isEmpty()) {
            _state.value = State.Failed("Chưa có câu nào để tóm tắt.")
            return
        }
        if (_state.value == State.Running) return

        val myGen = generation.incrementAndGet()
        _state.value = State.Running
        // Chốt cặp ngôn ngữ cùng lúc với ảnh chụp hội thoại: nếu người dùng bắt đầu phiên mới
        // trong lúc chờ model, kết quả vẫn được dán nhãn theo phiên đã gửi đi.
        val srcLang = lines.first().sourceLang
        val tgtLang = lines.first().targetLang
        exec.execute {
            val t0 = System.currentTimeMillis()
            if (generation.get() != myGen) return@execute
            val result = Summarizer(cfg).summarizeBlocking(lines, srcLang, tgtLang) { call ->
                inFlight = call
                if (generation.get() != myGen) call.cancel()
            }
            val elapsed = System.currentTimeMillis() - t0
            main.post {
                if (generation.get() != myGen) return@post
                inFlight = null
                _state.value = result.fold(
                    onSuccess = { State.Done(it, cfg.model, lines.size, elapsed) },
                    onFailure = { State.Failed(it.message ?: "Lỗi không rõ") },
                )
            }
        }
    }

    /** Huỷ lượt đang chạy (đóng socket ngay, không đợi timeout). */
    fun cancel() {
        generation.incrementAndGet()
        runCatching { inFlight?.cancel() }
        inFlight = null
        _state.value = State.Idle
    }

    fun reset() {
        _state.value = State.Idle
    }
}