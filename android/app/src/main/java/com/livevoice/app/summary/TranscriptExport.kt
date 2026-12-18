package com.livevoice.app.summary

import java.util.Locale

/**
 * Xuất hội thoại thành văn bản thuần để chia sẻ/copy.
 *
 * Vì sao tách khỏi UI: người dùng cần lấy được biên bản kể cả khi không bật tính năng tóm tắt
 * (không có mạng, không muốn gửi dữ liệu đi). Đây là đường "không rời máy" của cùng dữ liệu.
 */
object TranscriptExport {

    fun plainText(lines: List<TranscriptLine>): String {
        if (lines.isEmpty()) return ""
        val sb = StringBuilder()
        for (l in lines) {
            val mm = l.atMs / 60_000
            val ss = (l.atMs % 60_000) / 1000
            sb.append(String.format(Locale.ROOT, "%02d:%02d", mm, ss)).append("  ")
            sb.append("${l.sourceLang.uppercase()}: ").append(l.source.ifBlank { "(không nghe rõ)" }).append('\n')
            if (l.translated.isNotBlank()) {
                sb.append("      ${l.targetLang.uppercase()}: ").append(l.translated).append('\n')
            }
        }
        return sb.toString()
    }
}