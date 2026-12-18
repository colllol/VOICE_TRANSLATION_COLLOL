package com.livevoice.app.local

/** Mỗi điều kiện là một dòng độc lập; lỗi MT không được che việc ASR fallback. */
object LocalSessionNotes {
    fun build(
        sourceLang: String,
        targetLang: String,
        mtOk: Boolean,
        mtMissing: List<String>,
        asrFallback: Boolean,
        asrModelId: String,
        ttsNote: String? = null,
    ): String? = listOfNotNull(
        if (!mtOk) {
            val reason = if (mtMissing.isEmpty()) "không nạp được model" else mtMissing.joinToString(", ")
            "Thiếu model dịch $sourceLang-$targetLang ($reason). " +
                "Kiểm tra gói mô hình; hiện chỉ có chữ nhận dạng, chưa dịch."
        } else null,
        if (asrFallback) "Không có model ưu tiên cho '$sourceLang' — đang dùng $asrModelId. " +
            "Khôi phục gói PhoWhisper để dùng model tiếng Việt ưu tiên." else null,
        ttsNote?.takeIf { it.isNotBlank() },
    ).joinToString("\n").ifBlank { null }
}
