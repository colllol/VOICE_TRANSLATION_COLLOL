package com.livevoice.app.call

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import org.webrtc.AudioTrack
import org.webrtc.IceCandidate

/**
 * Cửa duy nhất cho UI điều khiển một cuộc gọi 1-1 audio-only.
 *
 * Lớp này giữ đúng một [CallSession] sống tại một thời điểm, chuyển lời gọi UI (main thread)
 * sang [CallSession] (thread `livevoice-call-signaling`) và đưa callback trạng thái về main
 * thread. Không có thao tác WebRTC nào chạy trên main thread.
 *
 * Trình tự trao đổi SDP thủ công (không trickle ICE, theo docs/WEBRTC-DECISION.md §4):
 * - Bên gọi: [startCall] → chờ [Listener.onLocalOffer] → gửi chuỗi đó cho bên kia →
 *   khi nhận answer thì gọi [applyAnswer].
 * - Bên nhận: khi có offer thì gọi [acceptOffer] → chờ [Listener.onLocalAnswer] → gửi ngược lại.
 * - Candidate đã nằm trong SDP; [addRemoteCandidate] chỉ dùng khi đối phương gửi candidate rời.
 *
 * Dùng kèm `SignalingCodec` (cùng package) để nén SDP thành chuỗi ngắn trước khi gửi qua chat.
 *
 * **Bản phát hành phải cấu hình TURN** qua [iceConfig]; STUN mặc định chỉ đủ cho LAN/đa số NAT
 * thông thường, CGNAT và NAT đối xứng cần TURN mới nối được.
 */
class CallController(context: Context) {

    /** Trạng thái hiển thị trên UI. */
    enum class CallState { IDLE, CONNECTING, CONNECTED, FAILED }

    /** Callback ra UI; mọi hàm được gọi trên main thread. */
    interface Listener {
        fun onStateChanged(state: CallState)

        /** Offer đã gom ICE candidate — encode rồi gửi cho bên kia. */
        fun onLocalOffer(sdp: String)

        /** Answer đã gom ICE candidate — encode rồi gửi ngược lại bên gọi. */
        fun onLocalAnswer(sdp: String)

        /**
         * Track audio của đối phương (PCM sau giải mã/jitter buffer). Lớp ASR gắn
         * `AudioTrack.addSink(AudioTrackSink)` vào đây; **không** dispose track này.
         */
        fun onRemoteAudioTrack(track: AudioTrack)

        fun onError(message: String)
    }

    private val appContext: Context = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lock = Any()

    /** UI đặt callback tại đây (trước hoặc sau khi gọi đều được). */
    @Volatile
    var listener: Listener? = null

    /**
     * Cấu hình ICE cho cuộc gọi kế tiếp. Phải đặt trước [startCall]/[acceptOffer].
     * Mặc định: STUN Google, không TURN.
     */
    @Volatile
    var iceConfig: CallSession.IceConfig = CallSession.IceConfig()

    /**
     * Ngôn ngữ cho lớp dịch của cuộc gọi kế tiếp: **người kia nói gì** → **mình đọc bằng tiếng
     * nào**. Phải đặt trước [startCall]/[acceptOffer]; `null` = gọi được nhưng không dịch.
     *
     * Vì sao ở controller chứ không ở UI: việc bật dịch xảy ra khi `PeerConnection` báo
     * CONNECTED, tức là sau khi người dùng đã bấm nút và có thể đã rời màn hình. Đặt cấu hình
     * ở đây thì đường nối không phụ thuộc vòng đời Activity.
     */
    @Volatile
    var translationConfig: TranslationConfig? = null

    /** Chiều dịch của cuộc gọi: tiếng người kia (nguồn) → tiếng mình (đích). */
    data class TranslationConfig(
        val remoteLang: String,
        val myLang: String,
        val readAloud: Boolean = true,
    )

    /** Trạng thái mới nhất. */
    @Volatile
    var state: CallState = CallState.IDLE
        private set

    /**
     * Track audio của đối phương (nếu đã tới). Giữ ở đây để lớp nối ASR lấy được kể cả khi
     * nó đăng ký listener sau khi track đã về.
     */
    @Volatile
    var remoteAudioTrack: AudioTrack? = null
        private set

    private var session: CallSession? = null

    // ------------------------------------------------------------------ API

    /**
     * Bắt đầu cuộc gọi với vai trò bên gọi: tạo offer và trả qua [Listener.onLocalOffer].
     * Nếu đang có cuộc gọi dở thì từ chối (gọi [hangUp] trước).
     */
    fun startCall() {
        val created = synchronized(lock) {
            if (session != null) {
                emitError("Dang co cuoc goi mo; goi hangUp() truoc")
                return
            }
            newSession().also { session = it }
        }
        created.startOutgoing()
    }

    /**
     * Bắt đầu cuộc gọi với vai trò bên nhận từ SDP offer của đối phương.
     * Trả về `false` nếu SDP rỗng hoặc đang có cuộc gọi khác.
     */
    fun acceptOffer(sdp: String?): Boolean {
        if (sdp.isNullOrBlank()) {
            emitError("SDP offer rong")
            return false
        }
        val created = synchronized(lock) {
            if (session != null) {
                emitError("Dang co cuoc goi mo; goi hangUp() truoc")
                return false
            }
            newSession().also { session = it }
        }
        created.acceptRemoteOffer(sdp)
        return true
    }

    /**
     * Bên gọi: nạp SDP answer của đối phương. Trả về `false` nếu chưa có cuộc gọi
     * (chưa [startCall]) hoặc SDP rỗng.
     */
    fun applyAnswer(sdp: String?): Boolean {
        if (sdp.isNullOrBlank()) {
            emitError("SDP answer rong")
            return false
        }
        val active = synchronized(lock) { session }
        if (active == null) {
            emitError("Chua co cuoc goi de nhan answer (phai startCall truoc)")
            return false
        }
        active.applyRemoteAnswer(sdp)
        return true
    }

    /**
     * Nạp một ICE candidate rời dạng JSON:
     * `{"candidate":"candidate:...","sdpMid":"0","sdpMLineIndex":0}`.
     * Không bắt buộc khi candidate đã gộp trong SDP.
     */
    fun addRemoteCandidate(json: String?): Boolean {
        if (json.isNullOrBlank()) {
            emitError("JSON candidate rong")
            return false
        }
        val candidateSdp: String
        val sdpMid: String?
        val sdpMLineIndex: Int
        try {
            val obj = JSONObject(json)
            candidateSdp = obj.optString("candidate", "")
            sdpMid = if (obj.isNull("sdpMid")) null else obj.optString("sdpMid").ifBlank { null }
            sdpMLineIndex = obj.optInt("sdpMLineIndex", 0)
        } catch (t: Throwable) {
            Log.w(TAG, "JSON candidate khong hop le", t)
            emitError("JSON candidate khong hop le")
            return false
        }
        if (candidateSdp.isBlank()) {
            emitError("JSON candidate thieu truong \"candidate\"")
            return false
        }
        val active = synchronized(lock) { session }
        if (active == null) {
            emitError("Chua co cuoc goi de them candidate")
            return false
        }
        active.addRemoteCandidate(IceCandidate(sdpMid, sdpMLineIndex, candidateSdp))
        return true
    }

    /** Tắt/bật micro phía gửi (dùng khi TTS loa ngoài đang nói để tránh echo). */
    fun setMuted(mute: Boolean) {
        synchronized(lock) { session }?.setMuted(mute)
    }

    /** Bật/tắt loa ngoài. Cần `MODIFY_AUDIO_SETTINGS` (đã khai trong manifest). */
    fun setSpeakerphoneOn(on: Boolean) {
        synchronized(lock) { session }?.setSpeakerphoneOn(on)
    }

    /**
     * Kết thúc cuộc gọi và giải phóng track/peerConnection/factory/ADM (nhả micro).
     * Idempotent; luôn đưa [state] về [CallState.IDLE].
     */
    fun hangUp() {
        val active = synchronized(lock) {
            val current = session
            session = null
            current
        }
        remoteAudioTrack = null
        active?.hangUp()
        emitState(CallState.IDLE)
    }

    /** Giải phóng tài nguyên khi Activity/Service đóng (gọi [hangUp] rồi bỏ listener). */
    fun release() {
        hangUp()
        listener = null
    }

    // ---------------------------------------------------------------- noi bo

    private fun newSession(): CallSession = CallSession(appContext, sessionListener, iceConfig)

    private val sessionListener = object : CallSession.Listener {
        override fun onStateChanged(state: CallSession.State) {
            if (state == CallSession.State.IDLE || state == CallSession.State.FAILED) {
                // CallSession tu dispose khi FAILED; bo tham chieu de startCall() lai duoc.
                synchronized(lock) {
                    if (session?.isDisposed == true) session = null
                }
                // Track remote đã chết cùng session: gỡ sink TRƯỚC khi báo trạng thái, để
                // captureLoopRemote không chờ một track không còn ai đẩy dữ liệu vào.
                CallAudioHub.detach()
            }
            val mapped = when (state) {
                CallSession.State.IDLE -> CallState.IDLE
                CallSession.State.CONNECTING -> CallState.CONNECTING
                CallSession.State.CONNECTED -> CallState.CONNECTED
                CallSession.State.FAILED -> CallState.FAILED
            }
            // Vòng đời lớp dịch bám vòng đời cuộc gọi, không bám màn hình gọi (F1c/F6).
            // Gọi TRƯỚC emitState để khi UI nhận CONNECTED thì service đã được yêu cầu chạy.
            CallTranslation.onCallState(appContext, mapped, translationConfig)
            emitState(mapped)
        }

        override fun onLocalDescription(kind: CallSession.DescriptionKind, sdp: String) {
            mainHandler.post {
                when (kind) {
                    CallSession.DescriptionKind.OFFER -> listener?.onLocalOffer(sdp)
                    CallSession.DescriptionKind.ANSWER -> listener?.onLocalAnswer(sdp)
                }
            }
        }

        override fun onRemoteAudioTrack(track: AudioTrack) {
            remoteAudioTrack = track
            // Điểm nối PCM của đối phương vào pipeline ASR on-device. Đặt ở controller (không
            // phải UI) để track đến lúc nào cũng được gắn sink, kể cả khi màn hình gọi đã đóng
            // hoặc listener của UI đăng ký muộn.
            CallAudioHub.attach(track)
            mainHandler.post { listener?.onRemoteAudioTrack(track) }
        }

        override fun onError(message: String) = emitError(message)
    }

    private fun emitState(newState: CallState) {
        if (state == newState) return
        state = newState
        mainHandler.post { listener?.onStateChanged(newState) }
    }

    private fun emitError(message: String) {
        Log.w(TAG, message)
        mainHandler.post { listener?.onError(message) }
    }

    private companion object {
        const val TAG = "LiveVoiceCall"
    }
}
