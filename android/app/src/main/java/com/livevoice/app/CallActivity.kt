package com.livevoice.app

import android.Manifest
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import com.livevoice.app.call.CallController
import com.livevoice.app.call.CallScreen
import com.livevoice.app.call.CallUi
import com.livevoice.app.call.SignalingCodec
import org.webrtc.AudioTrack

/**
 * Màn hình cuộc gọi 1-1 tối thiểu — điểm vào duy nhất tạo [CallController].
 *
 * Vì sao phải có lớp này: trước đó `CallController` không được khởi tạo ở đâu cả nên toàn bộ
 * đường WebRTC là mã chết trong APK (F1 của review t6). Nó nằm ở package gốc
 * `com.livevoice.app`, **không** nằm trong `com.livevoice.app.call`: tầng `call` là engine
 * (session/controller/sink), còn đây là chỗ duy nhất được phép nối engine với vòng đời màn hình
 * và quyền của người dùng.
 *
 * Phạm vi cố ý hẹp — chỉ chứng minh đường chạy, không phải màn hình gọi hoàn chỉnh:
 * - gọi / nhận, hiện chuỗi SDP để chia sẻ qua bất kỳ kênh chat nào, ô dán SDP của bên kia;
 * - tắt micro, loa ngoài, gác máy;
 * - chọn ngôn ngữ: **người kia nói gì** (nguồn ASR) và **mình đọc bằng tiếng nào** (đích).
 *
 * Trao đổi SDP là thủ công theo quyết định trong `docs/WEBRTC-DECISION.md`: không có máy chủ
 * signaling, hai bên tự gửi chuỗi `LV1.…` cho nhau. Vì vậy chuỗi phải hiện ra, chọn được và
 * sao chép được — dán vào chat là xong.
 */
class CallActivity : ComponentActivity() {

    private lateinit var controller: CallController

    /** Trạng thái UI. Giữ ngoài composition để listener của controller ghi thẳng vào được. */
    private var ui by mutableStateOf(CallUi())

    /** Hành động chờ cấp quyền micro: bấm gọi/nhận trước khi có quyền thì chạy lại sau. */
    private var pendingAction: (() -> Unit)? = null

    private val requestMic = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        val action = pendingAction
        pendingAction = null
        if (granted) {
            action?.invoke()
        } else {
            ui = ui.copy(error = "Cần quyền micro để gọi. Hãy cấp trong Cài đặt.")
        }
    }

    /**
     * Android 12+: chuyển tuyến sang tai nghe Bluetooth cần `BLUETOOTH_CONNECT`.
     *
     * Xin **không chặn**: từ chối thì cuộc gọi vẫn chạy qua loa/tai nghe dây, chỉ mất tuyến BT.
     * Vì vậy callback không làm gì ngoài ghi log — không đặt lỗi, không huỷ cuộc gọi.
     */
    private val requestBluetooth = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> Log.i("LiveVoiceCall", "BLUETOOTH_CONNECT granted=$granted") }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Trong cuộc gọi màn hình không được tự tắt: đo trên Redmi K70 (t8), tắt màn hình làm
        // AudioRecord trả toàn số 0 và ICE rơi DISCONNECTED sau ~5 s — cuộc gọi chết mà không có
        // lỗi nào. Foreground service type `microphone` (do CallTranslation bật) là chốt chặn
        // chính; cờ này chỉ giữ màn hình sáng khi người dùng đang nhìn.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        controller = CallController(applicationContext).apply {
            listener = object : CallController.Listener {
                override fun onStateChanged(state: CallController.CallState) {
                    ui = ui.copy(state = state)
                }

                override fun onLocalOffer(sdp: String) {
                    // Hiện đúng chuỗi người dùng phải gửi đi, không phải SDP thô: chuỗi `LV1.`
                    // ngắn hơn nhiều và dán được vào chat/email.
                    //
                    // R2-4: dùng bản *Checked* để ngưỡng 1_600 đo được ở t10 có tác dụng thật.
                    // Bản `encodeOffer` im lặng khi vượt ngưỡng, nên trước đây người dùng chỉ
                    // thấy "kết nối mãi không được" khi ứng dụng chat cắt chuỗi. KHÔNG cắt chuỗi
                    // ở đây: cắt là mất candidate và cuộc gọi hỏng theo cách khó thấy hơn.
                    val encoded = SignalingCodec.encodeOfferChecked(sdp)
                    ui = ui.copy(
                        localOffer = encoded.text,
                        localAnswer = "",
                        sdpWarning = encoded.warning ?: "",
                    )
                }

                override fun onLocalAnswer(sdp: String) {
                    val encoded = SignalingCodec.encodeAnswerChecked(sdp)
                    ui = ui.copy(
                        localAnswer = encoded.text,
                        sdpWarning = encoded.warning ?: "",
                    )
                }

                override fun onRemoteAudioTrack(track: AudioTrack) {
                    // PCM của track này đã được CallController gắn vào CallAudioHub → pipeline
                    // ASR. Ở đây chỉ cần xác nhận bằng chữ cho người dùng thấy đường đã thông.
                    ui = ui.copy(remoteAudio = true)
                }

                override fun onError(message: String) {
                    ui = ui.copy(error = message)
                }
            }
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Color(0xFF3DDC84))) {
                Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF101214)) {
                    CallScreen(
                        ui = ui,
                        onMyLang = { ui = ui.copy(myLang = it) },
                        onRemoteLang = { ui = ui.copy(remoteLang = it) },
                        onReadAloud = { ui = ui.copy(readAloud = it) },
                        onPasteText = { ui = ui.copy(paste = it) },
                        onStartCall = { withMic { startCall() } },
                        onAccept = { withMic { accept(ui.paste) } },
                        onApplyAnswer = { applyAnswer(ui.paste) },
                        onMute = { mute ->
                            ui = ui.copy(muted = mute)
                            controller.setMuted(mute)
                        },
                        onSpeaker = { on ->
                            ui = ui.copy(speaker = on)
                            controller.setSpeakerphoneOn(on)
                        },
                        onHangUp = {
                            controller.hangUp()
                            ui = ui.copy(
                                localOffer = "",
                                localAnswer = "",
                                paste = "",
                                remoteAudio = false,
                                sdpWarning = "",
                            )
                        },
                    )
                }
            }
        }
    }

    /** Chạy [block] khi đã có quyền micro; chưa có thì xin rồi chạy lại. */
    private fun withMic(block: () -> Unit) {
        val granted = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            block()
        } else {
            pendingAction = block
            requestMic.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Xin `BLUETOOTH_CONNECT` (Android 12+) ở lần gọi đầu; không có cũng không sao. */
    private fun ensureBluetoothPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.BLUETOOTH_CONNECT,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            runCatching { requestBluetooth.launch(Manifest.permission.BLUETOOTH_CONNECT) }
        }
    }

    /**
     * Cấu hình ngôn ngữ **trước** khi tạo offer/answer.
     *
     * Chiều dịch cố định theo yêu cầu #5 của t4: nguồn = tiếng người kia (họ khai báo họ nói
     * tiếng gì), đích = tiếng mình. Không suy đoán từ máy, không hard-code en/vi: hai giá trị
     * này do người dùng chọn trên màn hình và được truyền nguyên vẹn xuống service.
     */
    private fun applyTranslationConfig() {
        controller.translationConfig = CallController.TranslationConfig(
            remoteLang = ui.remoteLang,
            myLang = ui.myLang,
            readAloud = ui.readAloud,
        )
    }

    private fun startCall() {
        applyTranslationConfig()
        ensureBluetoothPermission()
        ui = ui.copy(error = "", localOffer = "", localAnswer = "", paste = "")
        controller.setSpeakerphoneOn(ui.speaker)
        controller.startCall()
    }

    private fun accept(pasted: String) {
        val offered = SignalingCodec.decodeOffer(pasted)
        if (offered == null) {
            ui = ui.copy(error = "Chuỗi lời mời không hợp lệ. Kiểm tra đã dán đủ 'LV1.…' chưa.")
            return
        }
        applyTranslationConfig()
        ui = ui.copy(error = "", localOffer = "", localAnswer = "", paste = "")
        controller.setSpeakerphoneOn(ui.speaker)
        if (!controller.acceptOffer(offered)) {
            ui = ui.copy(error = "Không nhận được lời mời này.")
        }
    }

    private fun applyAnswer(pasted: String) {
        val answer = SignalingCodec.decodeAnswer(pasted)
        if (answer == null) {
            ui = ui.copy(error = "Chuỗi trả lời không hợp lệ. Kiểm tra đã dán đủ 'LV1.…' chưa.")
            return
        }
        ui = ui.copy(error = "", paste = "")
        if (!controller.applyAnswer(answer)) {
            ui = ui.copy(error = "Không áp dụng được câu trả lời.")
        }
    }

    override fun onDestroy() {
        // Chỉ nhả khi màn hình thật sự đóng: xoay máy không được làm rớt cuộc gọi (manifest khai
        // configChanges), nhưng vẫn kiểm tra isFinishing cho chắc.
        if (isFinishing || isDestroyed) {
            runCatching { controller.hangUp() }
            runCatching { controller.release() }
        }
        super.onDestroy()
    }

    /** Xoay máy: giữ nguyên Activity và controller, không dựng lại cuộc gọi. */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
    }
}