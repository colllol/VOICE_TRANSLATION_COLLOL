package com.livevoice.app.summary

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Một endpoint kiểu `/chat/completions` dựng sẵn.
 *
 * Vì sao dùng chung một giao thức: gần như mọi nhà cung cấp (Groq, OpenRouter, Google AI Studio,
 * Ollama, vLLM...) đều phơi đúng schema này. Nhờ vậy chỉ cần một client, người dùng đổi nhà
 * cung cấp bằng cách chọn preset hoặc tự nhập baseUrl.
 */
data class SummaryPreset(
    val id: String,
    val label: String,
    val baseUrl: String,
    val model: String,
    val needsKey: Boolean,
    val note: String,
)

object SummaryPresets {

    /**
     * Thứ tự có chủ ý: miễn phí trước, trả phí sau, cuối cùng là tự chạy trong LAN.
     * Người dùng yêu cầu "model trả phí hoặc free" nên cả hai nhóm đều có sẵn.
     */
    val ALL: List<SummaryPreset> = listOf(
        SummaryPreset(
            id = "groq",
            label = "Groq — miễn phí có hạn mức",
            baseUrl = "https://api.groq.com/openai/v1",
            model = "llama-3.3-70b-versatile",
            needsKey = true,
            note = "Free tier, nhanh; hết hạn mức/ngày thì báo lỗi 429.",
        ),
        SummaryPreset(
            id = "openrouter-free",
            label = "OpenRouter — model :free",
            baseUrl = "https://openrouter.ai/api/v1",
            model = "meta-llama/llama-3.3-70b-instruct:free",
            needsKey = true,
            note = "Model gắn hậu tố :free, có giới hạn request/phút.",
        ),
        SummaryPreset(
            id = "openai",
            label = "gpt-4o-mini — trả phí theo token",
            baseUrl = "https://api.openai.com/v1",
            model = "gpt-4o-mini",
            needsKey = true,
            note = "Chất lượng tóm tắt ổn định nhất trong các preset; key lấy ở nền tảng khớp baseUrl.",
        ),
        SummaryPreset(
            id = "gemini",
            label = "Google AI Studio — có hạn mức miễn phí",
            baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
            model = "gemini-2.5-flash",
            needsKey = true,
            note = "Dùng endpoint tương thích chat/completions của Google, key lấy ở AI Studio.",
        ),
        SummaryPreset(
            id = "ollama",
            label = "Ollama trong LAN — không cần key",
            baseUrl = "http://127.0.0.1:11434/v1",
            model = "qwen2.5:7b",
            needsKey = false,
            note = "Chạy trên PC cùng mạng; đổi 127.0.0.1 thành IP của PC nếu cần.",
        ),
    )

    fun byId(id: String): SummaryPreset = ALL.firstOrNull { it.id == id } ?: ALL.first()
}

/**
 * Cấu hình tóm tắt do người dùng đặt trong app.
 *
 * API key nằm trong SharedPreferences riêng của app (MODE_PRIVATE) — không nằm trong repo,
 * không nằm trong log. Vẫn là bản rõ trên thiết bị: ai có root hoặc backup được app là đọc được.
 * Ghi rõ như vậy để không ai tưởng nó được mã hoá.
 */
data class SummaryConfig(
    val presetId: String = SummaryPresets.ALL.first().id,
    val baseUrl: String = SummaryPresets.ALL.first().baseUrl,
    val model: String = SummaryPresets.ALL.first().model,
    val apiKey: String = "",
    val enabled: Boolean = false,
) {
    /** Đủ điều kiện gọi mạng chưa: có endpoint, có model, và có key nếu preset đòi key. */
    fun readyToCall(): Boolean {
        if (!enabled) return false
        if (baseUrl.isBlank() || model.isBlank()) return false
        val needsKey = SummaryPresets.ALL.firstOrNull { it.id == presetId }?.needsKey ?: true
        return !needsKey || apiKey.isNotBlank()
    }
}

object SummaryPrefs {

    private const val FILE = "livevoice_summary"
    private const val K_PRESET = "presetId"
    private const val K_BASE = "baseUrl"
    private const val K_MODEL = "model"
    private const val K_KEY = "apiKey"
    private const val K_ENABLED = "enabled"

    fun load(ctx: Context): SummaryConfig {
        val sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        val preset = SummaryPresets.byId(sp.getString(K_PRESET, null) ?: SummaryPresets.ALL.first().id)
        return SummaryConfig(
            presetId = preset.id,
            // Mặc định lấy theo preset, nhưng tôn trọng giá trị người dùng đã sửa tay.
            baseUrl = sp.getString(K_BASE, null) ?: preset.baseUrl,
            model = sp.getString(K_MODEL, null) ?: preset.model,
            apiKey = sp.getString(K_KEY, null) ?: "",
            enabled = sp.getBoolean(K_ENABLED, false),
        )
    }

    /**
     * Số lần cấu hình đã đổi. UI quan sát số này để nạp lại [SummaryConfig] ngay sau khi
     * bấm Lưu — nếu chỉ `remember { load(ctx) }` thì tab Tóm tắt vẫn tưởng "chưa cấu hình"
     * cho tới khi bị huỷ khỏi composition.
     */
    private val _revision = MutableStateFlow(0)
    val revision: StateFlow<Int> = _revision.asStateFlow()

    fun save(ctx: Context, cfg: SummaryConfig) {
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString(K_PRESET, cfg.presetId)
            .putString(K_BASE, cfg.baseUrl)
            .putString(K_MODEL, cfg.model)
            .putString(K_KEY, cfg.apiKey)
            .putBoolean(K_ENABLED, cfg.enabled)
            .apply()
        _revision.value += 1
    }
}
