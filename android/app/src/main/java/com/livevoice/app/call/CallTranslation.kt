package com.livevoice.app.call

import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.content.ContextCompat
import com.livevoice.app.SessionBus
import com.livevoice.app.TranslationService

/**
 * Nối vòng đời **cuộc gọi** với vòng đời **phiên dịch**.
 *
 * Vì sao cần một lớp riêng thay vì để UI tự start service: trạng thái "đã kết nối" đến từ
 * `PeerConnection` trên signaling thread, không phải từ thao tác bấm nút. Đặt ở đây thì cuộc
 * gọi tự mang theo lớp dịch dù màn hình gọi bị xoay, bị đóng, hay UI quên gọi.
 *
 * Hai cờ dưới đây là **hợp đồng với [TranslationService]**:
 * - [inCall] = đang có cuộc gọi sống. Service đọc cờ này trong `stopSession()` để **không** rút
 *   foreground: trên Android 14, rút FGS type `microphone` là hệ thống cắt micro của tiến trình,
 *   nên "dừng dịch" giữa cuộc gọi sẽ làm cuộc gọi mất tiếng (F6 của review t6).
 * - [running] = đã yêu cầu service chạy, để không start hai lần cho cùng một cuộc gọi.
 *
 * Không thread-safe theo nghĩa chặt: chỉ đọc/ghi cờ `@Volatile` từ main thread và từ service;
 * mọi thứ còn lại là `Intent`, vốn đã an toàn.
 */
object CallTranslation {

    private const val TAG = "LiveVoiceCall"

    /** Đang có cuộc gọi (CONNECTING hoặc CONNECTED). Service dùng để giữ foreground (§F6). */
    @Volatile
    var inCall: Boolean = false
        private set

    /** Đã gửi yêu cầu chạy phiên dịch cho cuộc gọi hiện tại. */
    @Volatile
    var running: Boolean = false
        private set

    /** Ngôn ngữ của cuộc gọi hiện tại, chỉ để log/UI đọc lại; `null` khi chưa cấu hình. */
    @Volatile
    var config: CallController.TranslationConfig? = null
        private set

    /**
     * Phản ứng với trạng thái cuộc gọi. Gọi từ [CallController] — tức là tầng điều khiển, không
     * phải UI, nên không phụ thuộc việc màn hình gọi còn sống hay không.
     */
    fun onCallState(
        context: Context,
        state: CallController.CallState,
        translation: CallController.TranslationConfig?,
    ) {
        when (state) {
            CallController.CallState.CONNECTING -> {
                // Đánh dấu ngay từ lúc dựng tài nguyên: micro của máy đã thuộc WebRTC, nên service
                // không được rút foreground dù phiên dịch chưa bắt đầu (F6).
                //
                // Cố ý KHÔNG start service ở đây: `captureLoopRemote` chờ track remote tối đa 15 s
                // rồi tự kết thúc. Trao đổi SDP là thủ công — người dùng phải chép chuỗi sang kênh
                // chat khác, nên khoảng CONNECTING có thể dài hàng chục giây. Bật dịch ở CONNECTED
                // là mốc duy nhất chắc chắn track sắp có.
                inCall = true
                config = translation
                if (translation == null) {
                    Log.w(TAG, "chua co cau hinh ngon ngu -> cuoc goi chay, chua dich")
                }
            }

            CallController.CallState.CONNECTED -> {
                inCall = true
                config = translation
                if (translation == null) {
                    // Không im lặng: thiếu cấu hình ngôn ngữ nghĩa là sẽ không có bản dịch nào,
                    // và người dùng phải biết vì sao.
                    Log.w(TAG, "ket noi xong nhung thieu cau hinh ngon ngu -> khong dich")
                } else {
                    start(context, translation)
                }
            }

            CallController.CallState.IDLE, CallController.CallState.FAILED -> {
                inCall = false
                stop(context)
                config = null
            }
        }
    }

    /**
     * Bật phiên dịch cho cuộc gọi: tiếng của **người kia** là nguồn, tiếng của **mình** là đích.
     *
     * `sourceLang` = ngôn ngữ người kia đang nói (ngôn ngữ họ khai báo khi vào cuộc), `targetLang`
     * = tiếng mình muốn đọc. Không suy đoán, không hard-code: cả hai đến từ
     * [CallController.TranslationConfig] do màn hình gọi đặt trước khi bắt máy.
     */
    fun start(context: Context, translation: CallController.TranslationConfig) {
        if (running) {
            Log.i(TAG, "phien dich cho cuoc goi da chay; bo qua yeu cau trung")
            return
        }
        val intent = Intent(context, TranslationService::class.java).apply {
            action = TranslationService.ACTION_START
            putExtra(TranslationService.EXTRA_MODE, TranslationService.MODE_LOCAL)
            putExtra(TranslationService.EXTRA_SRC, translation.remoteLang)
            putExtra(TranslationService.EXTRA_TGT, translation.myLang)
            putExtra(TranslationService.EXTRA_TTS, translation.readAloud)
            // Điểm nối then chốt: service chọn captureLoopRemote thay vì mở AudioRecord.
            putExtra(TranslationService.EXTRA_SOURCE, TranslationService.SOURCE_CALL_REMOTE)
        }
        runCatching { ContextCompat.startForegroundService(context, intent) }
            .onSuccess {
                running = true
                Log.i(
                    TAG,
                    "bat dau dich cuoc goi: '${translation.remoteLang}' -> '${translation.myLang}', " +
                        "tts=${translation.readAloud}",
                )
            }
            .onFailure { t ->
                // Android 12+ chặn startForegroundService từ background. Cuộc gọi vẫn chạy,
                // chỉ không có bản dịch — nói rõ thay vì để người dùng chờ một khung hình trống.
                Log.w(TAG, "khong bat duoc phien dich cho cuoc goi", t)
                // Dùng đúng kênh lỗi mà màn hình chính đang hiển thị, để thông báo không nằm
                // trong logcat của một máy không ai cầm.
                SessionBus.setError("Không bật được dịch trong cuộc gọi: ${t.javaClass.simpleName}")
            }
    }

    /** Tắt phiên dịch (cuộc gọi kết thúc, hoặc người dùng bấm dừng). Idempotent. */
    fun stop(context: Context) {
        if (!running) return
        running = false
        val intent = Intent(context, TranslationService::class.java).apply {
            action = TranslationService.ACTION_STOP
        }
        runCatching { context.startService(intent) }
            .onFailure { t -> Log.w(TAG, "khong gui duoc lenh dung phien dich", t) }
        Log.i(TAG, "ket thuc phien dich cua cuoc goi")
    }
}
