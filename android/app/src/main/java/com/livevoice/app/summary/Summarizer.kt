package com.livevoice.app.summary

import android.util.Log
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/** Lỗi đã được diễn giải thành câu tiếng Việt để hiện thẳng lên UI. */
class SummaryException(message: String) : Exception(message)

/**
 * Gọi endpoint `/chat/completions` (schema phổ biến của mọi nhà cung cấp) và trả về bản tóm tắt.
 *
 * Chạy đồng bộ — [SummaryController] lo thread nền. Ở đây không tự bắt đầu thread vì đơn vị
 * công việc chỉ là một request HTTP, tách thread chỉ làm khó việc huỷ.
 */
class Summarizer(
    private val cfg: SummaryConfig,
    private val client: OkHttpClient = defaultClient(),
) {

    companion object {
        private const val TAG = "LiveVoice/Sum"
        private val JSON = "application/json; charset=utf-8".toMediaType()

        /**
         * Timeout rộng ở chiều đọc: model :free thường mất 30–60 s cho một bản tóm tắt dài.
         * Chiều ghi/connect vẫn chặt để lỗi mạng báo nhanh.
         */
        fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
            .readTimeout(120, TimeUnit.SECONDS)
            .callTimeout(150, TimeUnit.SECONDS)
            .build()

        /** Chấp nhận cả baseUrl trỏ gốc lẫn baseUrl đã có sẵn `/chat/completions`. */
        fun endpoint(baseUrl: String): String {
            val b = baseUrl.trim().trimEnd('/')
            return if (b.endsWith("/chat/completions")) b else "$b/chat/completions"
        }

        /** Dịch mã HTTP + thông điệp của nhà cung cấp thành câu người dùng hiểu được. */
        fun httpMessage(code: Int, raw: String): String {
            val detail = runCatching {
                JSONObject(raw).optJSONObject("error")?.optString("message")
            }.getOrNull().orEmpty()
            val head = when (code) {
                401, 403 -> "API key sai hoặc không có quyền"
                402 -> "Tài khoản hết tiền/hết credit"
                404 -> "Sai baseUrl hoặc model không tồn tại"
                413 -> "Hội thoại quá dài so với giới hạn của model"
                429 -> "Bị giới hạn tốc độ hoặc hết hạn mức miễn phí"
                in 500..599 -> "Nhà cung cấp lỗi phía server"
                else -> "HTTP $code"
            }
            return if (detail.isBlank()) head else "$head — $detail"
        }

        /** Rút `choices[0].message.content`; trả "" nếu thiếu. */
        fun extractContent(raw: String): String {
            val choices = JSONObject(raw).optJSONArray("choices") ?: return ""
            if (choices.length() == 0) return ""
            val msg = choices.optJSONObject(0)?.optJSONObject("message") ?: return ""
            return msg.optString("content", "")
        }
    }

    /**
     * @param sourceLang ngôn ngữ của cột gốc trong phiên (nhãn prompt + mô tả cho model).
     * @param targetLang ngôn ngữ của cột dịch; có thể không phải tiếng Việt (chiều vi→en).
     * @param onCall nhận `Call` để bên gọi huỷ được giữa chừng (nút "Huỷ" trên UI).
     */
    fun summarizeBlocking(
        lines: List<TranscriptLine>,
        sourceLang: String = "en",
        targetLang: String = "vi",
        onCall: (Call) -> Unit = {},
    ): Result<String> {
        if (lines.isEmpty()) return Result.failure(SummaryException("Chưa có câu nào để tóm tắt."))

        // Không log nội dung hội thoại, chỉ log mã/kích thước: log là chỗ rò rỉ dữ liệu riêng tư
        // dễ bị bỏ qua nhất.
        val body = SummaryPrompt.buildRequestBody(cfg.model, lines, sourceLang, targetLang)
            .toRequestBody(JSON)
        val builder = Request.Builder().url(endpoint(cfg.baseUrl)).post(body)
        if (cfg.apiKey.isNotBlank()) builder.header("Authorization", "Bearer ${cfg.apiKey}")
        // OpenRouter dùng header này để xếp hạng app; nhà cung cấp khác bỏ qua.
        builder.header("X-Title", "LiveVoice")

        val call = client.newCall(builder.build())
        onCall(call)
        val t0 = System.currentTimeMillis()
        return try {
            call.execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                Log.i(TAG, "HTTP ${resp.code} · ${raw.length} ký tự · ${System.currentTimeMillis() - t0} ms")
                if (!resp.isSuccessful) {
                    Result.failure(SummaryException(httpMessage(resp.code, raw)))
                } else {
                    val text = try {
                        extractContent(raw)
                    } catch (t: Throwable) {
                        return Result.failure(SummaryException("Không đọc được JSON trả về: ${t.message}"))
                    }
                    if (text.isBlank()) {
                        Result.failure(SummaryException("Model trả về nội dung rỗng."))
                    } else {
                        Result.success(text.trim())
                    }
                }
            }
        } catch (t: Throwable) {
            // OkHttp ném IOException cho mạng/DNS/TLS; message của nó thường đủ nghĩa để tự sửa.
            Result.failure(SummaryException("Không gọi được ${endpoint(cfg.baseUrl)}: ${t.message}"))
        }
    }
}