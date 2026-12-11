package com.livevoice.app.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.audio.JavaAudioDeviceModule
import java.util.concurrent.atomic.AtomicBoolean

/**
 * STUN mặc định (docs/WEBRTC-DECISION.md §4). Không có STUN thì hầu như chỉ nối được
 * trong cùng LAN; TURN chỉ được dùng khi bước kiểm tra cặp candidate P2P thất bại.
 */
private val DEFAULT_STUN_URLS = listOf(
    "stun:stun.l.google.com:19302",
    "stun:stun1.l.google.com:19302",
)

/** Tên stream dùng cho m-line audio duy nhất; không có ý nghĩa trên dây. */
private const val AUDIO_STREAM_ID = "livevoice-call"

/**
 * Chờ tối đa bao lâu cho ICE gathering xong trước khi gửi SDP với các candidate đã có.
 *
 * Vì trao đổi SDP thủ công (không trickle ICE) nên candidate phải nằm sẵn trong SDP lúc gửi.
 * Trên mạng chặn STUN, gathering có thể kéo dài tới hàng chục giây; chờ mãi thì người dùng
 * không có gì để copy. Hết hạn thì gửi `localDescription()` hiện tại (vẫn có candidate host,
 * đủ cho cùng LAN) và vẫn có thể nhận SDP còn lại sau đó.
 */
private const val ICE_GATHERING_TIMEOUT_MS = 6_000L

/**
 * Một cuộc gọi 1-1 audio-only, P2P, **không** qua server thoại.
 *
 * Trách nhiệm của lớp này chỉ là WebRTC: dựng một audio track từ micro, tạo/xử lý
 * offer–answer–candidate, và dispose đúng thứ tự. Việc lấy PCM của track remote để đưa vào
 * ASR do lớp khác gắn qua [Listener.onRemoteAudioTrack] (`AudioTrack.addSink`), không nằm ở đây.
 *
 * ## Luồng (không trickle ICE)
 * 1. Bên gọi: [startOutgoing] → tạo offer → chờ ICE gathering → [Listener.onLocalDescription]
 *    với `kind = OFFER`; UI mã hoá SDP đó (SignalingCodec) rồi gửi qua chat/SMS.
 * 2. Bên nhận: [acceptRemoteOffer] với SDP nhận được → tạo answer → chờ gathering →
 *    [Listener.onLocalDescription] với `kind = ANSWER`; gửi ngược lại.
 * 3. Bên gọi: [applyRemoteAnswer] với SDP answer.
 * 4. [addRemoteCandidate] chỉ dành cho trường hợp SDP được truyền tách rời candidate; với
 *    `SignalingCodec` (candidate đã gộp vào SDP) thì không cần gọi.
 *
 * ## Threading
 * Mọi thao tác trên [PeerConnection]/[PeerConnectionFactory]/[AudioSource]/[AudioTrack] chạy
 * trên **một** `HandlerThread` tên `livevoice-call-signaling`; không có lời gọi WebRTC nào từ
 * main thread. Callback của [PeerConnection.Observer] cũng đến trên thread đó (PeerConnection
 * được tạo từ chính thread này nên native lấy constraint của nó làm signaling thread).
 * Mọi callback ra ngoài ([Listener]) được chuyển về main looper.
 *
 * ## Dispose
 * [hangUp] xoá track/sender → audio source → peer connection → factory → audio device module
 * theo đúng thứ tự ngược lúc tạo, rồi dừng thread. Đây là điều kiện để `AudioRecord` native
 * được nhả: bỏ bước nào cũng có thể để micro bị giữ và lần mở ASR sau thất bại
 * (docs/WEBRTC-DECISION.md §5, R5).
 *
 * Không được tạo `AudioRecord`/playback-capture trong lúc cuộc gọi đang sống — WebRTC là chủ
 * sở hữu micro duy nhất (§5, R1).
 */
class CallSession(
    context: Context,
    private val listener: Listener,
    private val iceConfig: IceConfig = IceConfig(),
) {

    /** Trạng thái mà UI cần hiển thị. `IDLE` = chưa gọi hoặc đã đóng. */
    enum class State { IDLE, CONNECTING, CONNECTED, FAILED }

    /** Loại SDP mà [Listener.onLocalDescription] trả ra. */
    enum class DescriptionKind { OFFER, ANSWER }

    /**
     * Cấu hình ICE. TURN để trống nghĩa là chỉ P2P/STUN — chấp nhận được khi phát triển trong
     * LAN, nhưng **bản phát hành phải cấu hình TURN** vì CGNAT/NAT đối xứng thường không nối
     * được P2P (docs/WEBRTC-DECISION.md §4). TURN chỉ được dùng khi P2P thất bại.
     */
    data class IceConfig(
        val stunUrls: List<String> = DEFAULT_STUN_URLS,
        val turnUrls: List<String> = emptyList(),
        val turnUsername: String? = null,
        val turnCredential: String? = null,
    ) {
        val hasTurn: Boolean get() = turnUrls.isNotEmpty()
    }

    /** Callback ra UI. Tất cả được gọi trên main looper. */
    interface Listener {
        fun onStateChanged(state: State)

        /** SDP đã gom xong ICE candidate; đây là chuỗi cần trao đổi thủ công. */
        fun onLocalDescription(kind: DescriptionKind, sdp: String)

        /**
         * Track audio của đầu bên kia. Lớp ASR gắn `AudioTrack.addSink(...)` vào đây để lấy PCM;
         * **không** dispose track này (PeerConnection sở hữu nó).
         */
        fun onRemoteAudioTrack(track: AudioTrack)

        fun onError(message: String)
    }

    private val appContext: Context = context.applicationContext

    /** Thread duy nhất sở hữu mọi đối tượng native của WebRTC. */
    private val signalingThread = HandlerThread("livevoice-call-signaling").apply { start() }
    private val signalingHandler = Handler(signalingThread.looper)
    private val mainHandler = Handler(Looper.getMainLooper())

    private val started = AtomicBoolean(false)
    private val disposed = AtomicBoolean(false)
    private val released = AtomicBoolean(false)

    // --- Chi duoc cham tu signaling thread ---
    private var factory: PeerConnectionFactory? = null
    private var audioDeviceModule: JavaAudioDeviceModule? = null
    private var audioSource: AudioSource? = null
    private var localTrack: AudioTrack? = null
    private var localSender: RtpSender? = null
    private var peerConnection: PeerConnection? = null
    private var pendingLocalKind: SessionDescription.Type? = null
    private var remoteAudioTrack: AudioTrack? = null

    @Volatile
    private var currentState: State = State.IDLE
    @Volatile
    private var muted: Boolean = false
    @Volatile
    private var speakerphone: Boolean? = null

    /** `MODE_IN_COMMUNICATION` đã bật cho session này chưa; chỉ đổi mode khi cờ này lật. */
    private var callAudioModeEntered = false

    /** Giữ CPU chạy khi màn hình tắt trong cuộc gọi (xem [enterCallAudioMode]). */
    private var wakeLock: PowerManager.WakeLock? = null

    private val gatheringTimeout = Runnable {
        // Het han cho: gui SDP hien tai (da co candidate host / srflx nao gom duoc).
        emitLocalDescription()
    }

    val state: State get() = currentState
    val isDisposed: Boolean get() = disposed.get() || released.get()
    val isMuted: Boolean get() = muted

    // ------------------------------------------------------------------ API

    /**
     * Bên gọi: dựng tài nguyên, tạo offer, chờ gathering rồi trả SDP qua
     * [Listener.onLocalDescription] (`OFFER`). Chỉ gọi được một lần cho mỗi session.
     */
    fun startOutgoing() = begin { createOffer() }

    /**
     * Bên nhận: nạp offer của đối phương (`sdp` là SDP gốc sau khi giải mã), tạo answer, chờ
     * gathering rồi trả SDP qua [Listener.onLocalDescription] (`ANSWER`).
     */
    fun acceptRemoteOffer(sdp: String) = begin { applyRemoteOffer(sdp) }

    /** Bên gọi: nạp answer của đối phương để hoàn tất thương lượng. */
    fun applyRemoteAnswer(sdp: String) {
        if (sdp.isBlank()) {
            deliverError("SDP answer rong")
            return
        }
        post {
            val pc = peerConnection
            if (pc == null) {
                fail("Chua co PeerConnection de nhan answer", null)
                return@post
            }
            pc.setRemoteDescription(
                object : SdpObserverAdapter() {
                    override fun onSetSuccess() {
                        Log.i(TAG, "setRemoteDescription(answer) OK")
                    }

                    override fun onSetFailure(error: String?) {
                        fail("setRemoteDescription(answer) that bai: ${error ?: "?"}", null)
                    }
                },
                SessionDescription(SessionDescription.Type.ANSWER, sdp),
            )
        }
    }

    /**
     * Nạp một ICE candidate rời. Không cần khi candidate đã gộp vào SDP (mô hình không trickle
     * của t1), nhưng giữ để UI có thể dán candidate thủ công nếu đối phương gửi tách rời.
     */
    fun addRemoteCandidate(candidate: IceCandidate) {
        post {
            val pc = peerConnection
            if (pc == null) {
                fail("Chua co PeerConnection de them candidate", null)
                return@post
            }
            if (!pc.addIceCandidate(candidate)) {
                Log.w(TAG, "addIceCandidate tra false: ${candidate.sdp}")
            }
        }
    }

    /** Tắt/bật micro phía gửi. Dùng khi TTS loa ngoài đang nói (tránh vòng lặp echo, §5 R2). */
    fun setMuted(mute: Boolean) {
        muted = mute
        post {
            try {
                audioDeviceModule?.setMicrophoneMute(mute)
            } catch (t: Throwable) {
                Log.w(TAG, "setMicrophoneMute($mute) loi", t)
            }
        }
    }

    /**
     * Loa ngoài. Cần quyền `MODIFY_AUDIO_SETTINGS` (quyền normal, đã khai trong manifest).
     *
     * Chế độ âm thanh cuộc gọi (`MODE_IN_COMMUNICATION`) do [enterCallAudioMode] bật khi session
     * dựng tài nguyên và [exitCallAudioMode] trả lại `MODE_NORMAL` khi kết thúc — xem chú thích
     * ở đó để biết vì sao không thể chỉ đặt cờ `isSpeakerphoneOn`.
     */
    fun setSpeakerphoneOn(on: Boolean) {
        speakerphone = on
        post { applySpeakerphone(on) }
    }

    /**
     * Kết thúc cuộc gọi và giải phóng toàn bộ native resource. Idempotent; sau khi gọi, session
     * coi như chết — muốn gọi lại phải tạo [CallSession] mới.
     */
    fun hangUp() {
        if (!released.compareAndSet(false, true)) return
        mainHandler.post { listener.onStateChanged(State.IDLE) }
        currentState = State.IDLE
        if (!disposed.compareAndSet(false, true)) return
        post { disposeNative() }
    }

    // ------------------------------------------------------------- lifecycle

    private inline fun begin(crossinline action: () -> Unit) {
        if (released.get()) {
            deliverError("Cuoc goi da ket thuc")
            return
        }
        if (!started.compareAndSet(false, true)) {
            deliverError("Cuoc goi da bat dau; goi hangUp() truoc khi bat dau lai")
            return
        }
        post {
            try {
                ensureResources()
                publishState(State.CONNECTING)
                action()
            } catch (t: Throwable) {
                fail("Khong dung duoc cuoc goi", t)
            }
        }
    }

    /**
     * Tao factory + audio device module + audio source/track + PeerConnection.
     * Phải chạy trên signaling thread (native lấy thread hiện tại làm signaling thread).
     */
    private fun ensureResources() {
        if (peerConnection != null) return

        if (nativeInitialized.compareAndSet(false, true)) {
            PeerConnectionFactory.initialize(
                PeerConnectionFactory.InitializationOptions.builder(appContext)
                    .setEnableInternalTracer(false)
                    .createInitializationOptions(),
            )
        }

        // ADM tuong minh: kiem soat source (VOICE_COMMUNICATION = co AEC cua he thong) va co
        // the mute micro khi TTS dang noi. WebRTC khong tu goi AudioManager.setMode.
        enterCallAudioMode()
        val adm = JavaAudioDeviceModule.builder(appContext)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseHardwareAcousticEchoCanceler(JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported())
            .setUseHardwareNoiseSuppressor(JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported())
            .setUseStereoInput(false)
            .setUseStereoOutput(false)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .createAudioDeviceModule()
        audioDeviceModule = adm
        adm.setMicrophoneMute(muted)

        val factory = PeerConnectionFactory.builder()
            .setOptions(
                PeerConnectionFactory.Options().apply {
                    // Can ACCESS_NETWORK_STATE: NetworkMonitorAutoDetect theo doi doi mang
                    // (Wi-Fi -> 4G) de cap nhat candidate. Tat thi mat kha nang do.
                    disableNetworkMonitor = false
                },
            )
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()
        this.factory = factory

        val source = factory.createAudioSource(MediaConstraints())
        val track = factory.createAudioTrack("livevoice-mic", source)
        track.setEnabled(true)
        audioSource = source
        localTrack = track

        val pc = factory.createPeerConnection(buildRtcConfiguration(), observer)
            ?: throw IllegalStateException("createPeerConnection tra ve null")
        peerConnection = pc

        // Dung mot m-line audio duy nhat: sendrecv (gui mic, nhan track cua doi phuong).
        localSender = pc.addTrack(track, listOf(AUDIO_STREAM_ID))
        speakerphone?.let(::applySpeakerphone)
        Log.i(TAG, "PeerConnection san sang (turn=${iceConfig.hasTurn})")
    }

    private fun buildRtcConfiguration(): PeerConnection.RTCConfiguration {
        val iceServers = ArrayList<PeerConnection.IceServer>(iceConfig.stunUrls.size + iceConfig.turnUrls.size)
        iceConfig.stunUrls.forEach { url ->
            iceServers += PeerConnection.IceServer.builder(url).createIceServer()
        }
        iceConfig.turnUrls.forEach { url ->
            val builder = PeerConnection.IceServer.builder(url)
            iceConfig.turnUsername?.let(builder::setUsername)
            iceConfig.turnCredential?.let(builder::setPassword)
            iceServers += builder.createIceServer()
        }
        return PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            // Gom ICE một lần rồi gửi SDP kèm candidate: đúng mô hình trao đổi thủ công.
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
    }

    // ------------------------------------------------------------------ SDP

    private fun createOffer() {
        val pc = peerConnection ?: return fail("PeerConnection chua san sang", null)
        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }
        pc.createOffer(
            object : SdpObserverAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    if (sdp == null) {
                        fail("createOffer tra ve SDP null", null)
                        return
                    }
                    pc.setLocalDescription(
                        object : SdpObserverAdapter() {
                            override fun onSetSuccess() = awaitIceGathering(SessionDescription.Type.OFFER)

                            override fun onSetFailure(error: String?) =
                                fail("setLocalDescription(offer) that bai: ${error ?: "?"}", null)
                        },
                        sdp,
                    )
                }

                override fun onCreateFailure(error: String?) =
                    fail("createOffer that bai: ${error ?: "?"}", null)
            },
            constraints,
        )
    }

    private fun applyRemoteOffer(sdp: String) {
        if (sdp.isBlank()) return fail("SDP offer rong", null)
        val pc = peerConnection ?: return fail("PeerConnection chua san sang", null)
        pc.setRemoteDescription(
            object : SdpObserverAdapter() {
                override fun onSetSuccess() = createAnswer(pc)

                override fun onSetFailure(error: String?) =
                    fail("setRemoteDescription(offer) that bai: ${error ?: "?"}", null)
            },
            SessionDescription(SessionDescription.Type.OFFER, sdp),
        )
    }

    private fun createAnswer(pc: PeerConnection) {
        // Audio-only: khong nhan video (OfferToReceiveVideo=false do da dat o offer; answer
        // theo dung m-line ma offer mo ra).
        pc.createAnswer(
            object : SdpObserverAdapter() {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    if (sdp == null) {
                        fail("createAnswer tra ve SDP null", null)
                        return
                    }
                    pc.setLocalDescription(
                        object : SdpObserverAdapter() {
                            override fun onSetSuccess() = awaitIceGathering(SessionDescription.Type.ANSWER)

                            override fun onSetFailure(error: String?) =
                                fail("setLocalDescription(answer) that bai: ${error ?: "?"}", null)
                        },
                        sdp,
                    )
                }

                override fun onCreateFailure(error: String?) =
                    fail("createAnswer that bai: ${error ?: "?"}", null)
            },
            MediaConstraints(),
        )
    }

    /**
     * Chờ ICE gathering xong để SDP gửi đi có candidate. Không block: đăng ký hẹn giờ và
     * dựa vào [PeerConnection.Observer.onIceGatheringChange].
     */
    private fun awaitIceGathering(kind: SessionDescription.Type) {
        pendingLocalKind = kind
        if (peerConnection?.iceGatheringState() == PeerConnection.IceGatheringState.COMPLETE) {
            emitLocalDescription()
        } else {
            signalingHandler.removeCallbacks(gatheringTimeout)
            signalingHandler.postDelayed(gatheringTimeout, ICE_GATHERING_TIMEOUT_MS)
        }
    }

    private fun emitLocalDescription() {
        val kind = pendingLocalKind ?: return
        pendingLocalKind = null
        signalingHandler.removeCallbacks(gatheringTimeout)
        val sessionDescription = peerConnection?.localDescription
        val sdp = sessionDescription?.description
        if (sdp.isNullOrBlank()) {
            fail("Khong lay duoc localDescription($kind)", null)
            return
        }
        val outKind = if (kind == SessionDescription.Type.OFFER) DescriptionKind.OFFER else DescriptionKind.ANSWER
        Log.i(TAG, "Gui SDP ${outKind.name} (${sdp.length} ky tu)")
        mainHandler.post { listener.onLocalDescription(outKind, sdp) }
    }

    // ------------------------------------------------------------- observer

    private val observer: PeerConnection.Observer = object : PeerConnection.Observer {
        override fun onSignalingChange(newState: PeerConnection.SignalingState?) {
            Log.d(TAG, "onSignalingChange: $newState")
        }

        override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
            Log.d(TAG, "onIceConnectionChange: $newState")
        }

        override fun onIceConnectionReceivingChange(receiving: Boolean) {
            Log.d(TAG, "onIceConnectionReceivingChange: $receiving")
        }

        override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {
            if (newState == PeerConnection.IceGatheringState.COMPLETE && pendingLocalKind != null) {
                emitLocalDescription()
            }
        }

        override fun onIceCandidate(candidate: IceCandidate?) {
            // Khong trickle: candidate nam san trong SDP sau khi gathering xong.
            if (candidate != null) Log.v(TAG, "candidate: ${candidate.sdp}")
        }

        override fun onIceCandidatesRemoved(candidates: Array<IceCandidate>?) = Unit

        override fun onConnectionChange(newState: PeerConnection.PeerConnectionState?) {
            Log.i(TAG, "onConnectionChange: $newState")
            when (newState) {
                PeerConnection.PeerConnectionState.CONNECTED -> publishState(State.CONNECTED)
                PeerConnection.PeerConnectionState.CONNECTING -> {
                    if (currentState != State.CONNECTED) publishState(State.CONNECTING)
                }
                // DISCONNECTED con co the tu hoi (doi mang); chi bao CONNECTING, khong ket luan hong.
                PeerConnection.PeerConnectionState.DISCONNECTED -> {
                    if (currentState == State.CONNECTED) publishState(State.CONNECTING)
                }
                PeerConnection.PeerConnectionState.FAILED -> {
                    fail("ICE that bai — khong thiet lap duoc duong P2P/TURN", null)
                }
                PeerConnection.PeerConnectionState.CLOSED -> Unit
                else -> Unit
            }
        }

        override fun onAddStream(stream: MediaStream?) {
            stream?.audioTracks?.firstOrNull()?.let(::attachRemoteAudio)
        }

        override fun onRemoveStream(stream: MediaStream?) = Unit

        override fun onDataChannel(dataChannel: DataChannel?) = Unit

        override fun onRenegotiationNeeded() {
            Log.d(TAG, "onRenegotiationNeeded (bo qua: 1-1 audio-only, khong doi track)")
        }

        override fun onAddTrack(receiver: RtpReceiver?, mediaStreams: Array<MediaStream>?) {
            attachRemoteAudio(receiver?.track())
        }

        override fun onTrack(transceiver: RtpTransceiver?) {
            attachRemoteAudio(transceiver?.receiver?.track())
        }
    }

    private fun attachRemoteAudio(track: MediaStreamTrack?) {
        val audio = track as? AudioTrack ?: return
        if (remoteAudioTrack === audio) return
        remoteAudioTrack = audio
        audio.setEnabled(true)
        Log.i(TAG, "Nhan duoc track audio cua doi phuong: ${audio.id()}")
        mainHandler.post { listener.onRemoteAudioTrack(audio) }
    }

    // -------------------------------------------------------------- dispose

    private fun disposeNative() {
        signalingHandler.removeCallbacks(gatheringTimeout)
        pendingLocalKind = null

        val pc = peerConnection
        val track = localTrack
        if (pc != null && track != null) {
            try {
                localSender?.let { pc.removeTrack(it) }
            } catch (t: Throwable) {
                Log.w(TAG, "removeTrack loi", t)
            }
        }
        localSender = null

        // Thu tu nguoc luc tao. Bo buoc nao cung co the de AudioRecord native bi giu (§5 R5).
        try {
            track?.setEnabled(false)
            track?.dispose()
        } catch (t: Throwable) {
            Log.w(TAG, "dispose local AudioTrack loi", t)
        }
        localTrack = null

        try {
            audioSource?.dispose()
        } catch (t: Throwable) {
            Log.w(TAG, "dispose AudioSource loi", t)
        }
        audioSource = null

        remoteAudioTrack = null

        try {
            pc?.close()
        } catch (t: Throwable) {
            Log.w(TAG, "close PeerConnection loi", t)
        }
        try {
            pc?.dispose()
        } catch (t: Throwable) {
            Log.w(TAG, "dispose PeerConnection loi", t)
        }
        peerConnection = null

        try {
            factory?.dispose()
        } catch (t: Throwable) {
            Log.w(TAG, "dispose PeerConnectionFactory loi", t)
        }
        factory = null

        try {
            audioDeviceModule?.release()
        } catch (t: Throwable) {
            Log.w(TAG, "release AudioDeviceModule loi", t)
        }
        audioDeviceModule = null

        exitCallAudioMode()

        Log.i(TAG, "Da dispose cuoc goi; micro duoc nha")
        signalingThread.quitSafely()
    }

    // ---------------------------------------------------------------- helper

    private fun fail(message: String, cause: Throwable?) {
        Log.e(TAG, message, cause)
        publishState(State.FAILED)
        mainHandler.post { listener.onError(if (cause == null) message else "$message (${cause.javaClass.simpleName})") }
        // Khong de ro ri native khi cuoc goi da hong: tu dispose, UI chi can goi hangUp()
        // de dua state ve IDLE (hangUp idempotent).
        if (disposed.compareAndSet(false, true)) {
            post { disposeNative() }
        }
    }

    private fun publishState(newState: State) {
        if (currentState == newState) return
        currentState = newState
        mainHandler.post { listener.onStateChanged(newState) }
    }

    private fun deliverError(message: String) {
        Log.w(TAG, message)
        mainHandler.post { listener.onError(message) }
    }

    private fun applySpeakerphone(on: Boolean) {
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        try {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = on
        } catch (t: Throwable) {
            Log.w(TAG, "setSpeakerphoneOn($on) loi", t)
        }
    }

    /**
     * Vào chế độ âm thanh cuộc gọi: `MODE_IN_COMMUNICATION`.
     *
     * Vì sao bắt buộc, không chỉ đặt `isSpeakerphoneOn`: trên `MODE_NORMAL` Android không chuyển
     * tuyến ra loa ngoài theo ý ta cho luồng `VOICE_COMMUNICATION` — `isSpeakerphoneOn = true`
     * vẫn phát qua tai nghe thoại. Đổi mode mới thực sự mở tuyến loa ngoài, đồng thời bật đường
     * tiếng thoại (độ trễ thấp) mà WebRTC cần.
     *
     * Chỉ gọi trên signaling thread, và chỉ đổi mode **một lần** cho mỗi session; [exitCallAudioMode]
     * trả lại `MODE_NORMAL` đúng một lần. Nếu đặt mode hỏng (một số ROM chặn) thì vẫn giữ cuộc gọi
     * chạy được — chỉ mất loa ngoài, nên nhánh lỗi chỉ ghi log.
     */
    private fun enterCallAudioMode() {
        if (callAudioModeEntered) return
        acquireWakeLock()
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        val previous = runCatching { audioManager.mode }.getOrDefault(AudioManager.MODE_NORMAL)
        runCatching { audioManager.mode = AudioManager.MODE_IN_COMMUNICATION }
            .onSuccess {
                callAudioModeEntered = true
                // Đọc lại chứ không tin lệnh đã đặt: AEC phần cứng chỉ chạy đúng khi mode thật
                // sự là IN_COMMUNICATION (đo t8: VOICE_COMMUNICATION rms 21,7 vs MIC 3368,6 —
                // tức là mode sai thì lọc gần như khử sạch mọi thứ). Một số ROM từ chối đặt mode
                // mà không ném lỗi, nên phải log giá trị thật để còn đối chiếu logcat.
                val actual = runCatching { audioManager.mode }.getOrDefault(-1)
                if (actual == AudioManager.MODE_IN_COMMUNICATION) {
                    Log.i(TAG, "mode am thanh $previous -> MODE_IN_COMMUNICATION (xac nhan)")
                } else {
                    Log.w(
                        TAG,
                        "dat MODE_IN_COMMUNICATION nhung may bao mode=$actual " +
                            "(AEC co the xu ly sai)",
                    )
                }
            }
            .onFailure { t -> Log.w(TAG, "khong dat duoc MODE_IN_COMMUNICATION", t) }
    }

    /**
     * Trả chế độ âm thanh về `MODE_NORMAL` sau cuộc gọi.
     *
     * Bắt buộc phải làm dù chỉ để "sạch": để nguyên `MODE_IN_COMMUNICATION` thì phiên dịch
     * `MODE_LOCAL` tiếp theo (micro → ASR) chạy ở chế độ thoại và loa ngoài còn bật, tức là bản
     * đọc TTS bị đổi tuyến ngoài ý muốn. `isSpeakerphoneOn` cũng hạ về `false` vì đó là trạng
     * thái mặc định của app ngoài cuộc gọi.
     */
    private fun exitCallAudioMode() {
        releaseWakeLock()
        if (!callAudioModeEntered) return
        callAudioModeEntered = false
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        runCatching {
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = false
            audioManager.mode = AudioManager.MODE_NORMAL
        }.onSuccess {
            Log.i(TAG, "mode am thanh -> MODE_NORMAL")
        }.onFailure { t ->
            Log.w(TAG, "khong tra duoc MODE_NORMAL", t)
        }
    }

    private fun post(block: () -> Unit) {
        signalingHandler.post(block)
    }

    /**
     * Giữ CPU chạy suốt cuộc gọi.
     *
     * Vì sao cần dù đã có foreground service: đo trên Redmi K70 (t8) cho thấy khi máy doze, PCM
     * từ `AudioRecord` về toàn số 0 và ICE rơi `DISCONNECTED` sau ~5 s, bật màn hình là có tiếng
     * ngay. FGS type `microphone` giữ tiến trình khỏi bị đóng băng, còn wake lock partial giữ CPU
     * khỏi ngủ sâu giữa hai lần callback âm thanh — hai lớp cho hai cơ chế khác nhau.
     *
     * Không giới hạn thời gian: vòng đời khoá đúng bằng vòng đời session, và [exitCallAudioMode]
     * luôn nhả trong `disposeNative()`. Khoá bị rò là pin tụt, nên mọi nhánh thoát đều đi qua đó.
     */
    private fun acquireWakeLock() {
        if (wakeLock != null) return
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        runCatching {
            pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKE_LOCK_TAG).apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onSuccess { lock ->
            wakeLock = lock
            Log.i(TAG, "giu CPU thuc (partial wake lock)")
        }.onFailure { t ->
            // Không có wake lock thì cuộc gọi vẫn chạy khi màn hình sáng; chỉ mất trường hợp
            // tắt màn hình. Ghi log để không phải đoán vì sao im tiếng trên máy khoá màn hình.
            Log.w(TAG, "khong lay duoc wake lock", t)
        }
    }

    private fun releaseWakeLock() {
        val lock = wakeLock ?: return
        wakeLock = null
        runCatching { if (lock.isHeld) lock.release() }
            .onSuccess { Log.i(TAG, "nha wake lock") }
            .onFailure { t -> Log.w(TAG, "nha wake lock loi", t) }
    }

    /** Adapter rong cho [SdpObserver]; phai `open` vi duoc dung lam lop cha cua object expression. */
    private open class SdpObserverAdapter : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) = Unit
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = Unit
        override fun onSetFailure(error: String?) = Unit
    }

    private companion object {
        const val TAG = "LiveVoiceCall"

        /** Tên wake lock hiện trong `dumpsys power`; đặt rõ để còn truy được khi pin tụt. */
        const val WAKE_LOCK_TAG = "LiveVoice:call"

        /** `PeerConnectionFactory.initialize` chi can chay mot lan moi process. */
        val nativeInitialized = AtomicBoolean(false)
    }
}
