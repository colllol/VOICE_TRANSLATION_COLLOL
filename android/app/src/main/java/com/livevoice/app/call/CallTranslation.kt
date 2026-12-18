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
                // Cố ý KHÔNG start service ở đây: `captureLoopRemote` chờ track remote theo từng
                // nhịp `TAKE_TIMEOUT_MS` (200 ms). Sau 15 s không có PCM nào nó **chỉ cảnh báo**
                // trên UI (`NO_REMOTE_AUDIO_NOTE`) rồi **tiếp tục chờ** — vòng lặp không tự kết
                // thúc, chỉ dừng khi phiên dừng. Vì vậy bật dịch ở CONNECTED không phải để khỏi
                // hết giờ, mà vì đó là mốc duy nhất chắc chắn track đã tồn tại: bật sớm chỉ tổ
                // dựng pipeline ASR/MT trong khi người dùng còn đang chép SDP qua kênh khác.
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
                // `force`: phải hạ service vô điều kiện. Giữa cuộc gọi, `ACTION_STOP` đã bị
                // service cố ý bỏ qua phần `stopSelf()` (R2-2) để không cắt micro của cuộc gọi;
                // nếu lần cuối này còn phép thử `running` thì không ai gửi lệnh nữa và foreground
                // service ở lại mãi với notification. Lúc này `inCall` đã false nên service sẽ
                // thật sự dừng (xem `stopSession()` trong `TranslationService`).
                stop(context, force = true)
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

    /**
     * Tắt phiên dịch (cuộc gọi kết thúc, hoặc người dùng bấm dừng). Idempotent.
     *
     * [force] bỏ qua phép thử `running`. Cần vì `TranslationService` **giữ lại chính nó** khi
     * nhận `ACTION_STOP` giữa cuộc gọi (R2-2): rút foreground type `microphone` giữa cuộc gọi là
     * Android 14 cắt micro của cả tiến trình. Nghĩa là sau một lần "dừng dịch" giữa cuộc gọi,
     * `running` đã `false` nhưng service **vẫn sống** — nếu lần dừng cuối vẫn thử `running` thì
     * chẳng ai gửi lệnh thứ hai và service nằm lại mãi với notification. Vì vậy lúc cuộc gọi
     * kết thúc phải gửi **vô điều kiện**.
     */
    fun stop(context: Context, force: Boolean = false) {
        if (!running && !force) return
        running = false
        val intent = Intent(context, TranslationService::class.java).apply {
            action = TranslationService.ACTION_STOP
        }
        runCatching { context.startService(intent) }
            .onFailure { t -> Log.w(TAG, "khong gui duoc lenh dung phien dich", t) }
        Log.i(TAG, "ket thuc phien dich cua cuoc goi")
    }
}
