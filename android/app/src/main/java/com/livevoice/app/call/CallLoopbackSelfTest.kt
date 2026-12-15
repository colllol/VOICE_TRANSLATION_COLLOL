package com.livevoice.app.call

import android.Manifest
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.AudioTrackSink
import org.webrtc.CandidatePairChangeEvent
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.IceCandidateErrorEvent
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

/**
 * Self-test **chỉ dùng cho bản debug**: dựng một cuộc gọi WebRTC loopback trong **cùng một
 * process** (hai `PeerConnection` trao đổi SDP cục bộ qua [SignalingCodec]) để đo xem
 * `AudioTrackSink.onData` có thực sự giao PCM trên máy thật hay không.
 *
 * Vì sao cần: toàn bộ kết luận của `docs/WEBRTC-DECISION.md` về đường PCM remote mới chỉ là
 * suy luận từ javap + tài liệu. Chỉ có chạy thật mới trả lời được: native stack nạp được, ADM
 * mở được micro, ICE/DTLS/RTP chạy, track remote giao PCM, **định dạng thật** là gì, và chuỗi
 * [RemoteAudioSink] → [PcmResampler] có ra frame 16 kHz mono đúng hay không.
 *
 * Kích hoạt (không có UI, không ảnh hưởng bản phát hành):
 * ```
 * adb shell am start -n com.livevoice.app/.MainActivity --es lv_selftest webrtc-loopback
 * adb logcat -d -s LV-SELFTEST
 * ```
 * [MainActivity] chỉ gọi lớp này khi ứng dụng là bản debuggable, nên đường code này không chạy
 * trong bản release dù ai đó gửi intent.
 *
 * **Không sửa hành vi** của [CallSession]/[CallController]/[RemoteAudioSink]/[PcmResampler]:
 * ở đây chỉ *dùng* chúng đúng như service sẽ dùng. Nếu số đo sai, đó là phát hiện để báo cáo.
 *
 * Khác một chi tiết so với mô tả task: dùng **một** `PeerConnectionFactory` + **một** ADM cho
 * **hai** `PeerConnection`, không phải hai factory. Hai ADM trong cùng process sẽ cùng đòi
 * `AudioRecord` — đúng ràng buộc R1 của `docs/WEBRTC-DECISION.md` §5 ("chỉ một chủ sở hữu
 * AudioRecord"). Một factory vẫn tạo ra hai peer độc lập với hai SDP riêng, nên phép đo
 * (ICE/DTLS/RTP/track remote/PCM) không mất giá trị, và bản thân nó cũng là bằng chứng cho R1.
 */
object CallLoopbackSelfTest {

    private const val TAG = "LV-SELFTEST"

    /** Giá trị của intent extra `lv_selftest` để chạy bài này. */
    const val TRIGGER_LOOPBACK = "webrtc-loopback"

    /** Thời gian đo sau khi hai peer đã CONNECTED. Nửa đầu im lặng, nửa sau bật âm chuẩn. */
    private const val MEASURE_MS = 8_000L
    private const val TONE_AFTER_MS = 4_000L
    private const val CONNECT_TIMEOUT_MS = 15_000L
    private const val SDP_TIMEOUT_MS = 8_000L
    private const val TAKE_TIMEOUT_MS = 200L

    /** Tần số lấy mẫu của phép đo micro trực tiếp và của tín hiệu kiểm resampler. */
    private const val MIC_PROBE_RATE = 48_000
    private const val MIC_PROBE_MS = 1_000L
    private const val SYNTH_RATE = 48_000

    private val running = AtomicBoolean(false)

    fun isTrigger(value: String?): Boolean = value == TRIGGER_LOOPBACK

    /** Bản cài này có phải debuggable không (đọc từ chính APK, không cần BuildConfig). */
    fun isDebuggable(context: Context): Boolean =
        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    /**
     * Điểm vào duy nhất cho UI: chỉ chạy khi APK là bản debug **và** intent extra khớp
     * [TRIGGER_LOOPBACK]. Bản release luôn trả về `false` dù ai đó gửi intent.
     */
    fun maybeStart(context: Context, trigger: String?): Boolean {
        if (!isDebuggable(context) || !isTrigger(trigger)) return false
        start(context)
        return true
    }

    /** Chạy bài đo trên thread riêng; trả về ngay. Chỉ chạy được một lần mỗi process. */
    fun start(context: Context) {
        if (!running.compareAndSet(false, true)) {
            Log.w(TAG, "self-test da chay, bo qua")
            return
        }
        val app = context.applicationContext
        val thread = HandlerThread("lv-selftest").apply { start() }
        Handler(thread.looper).post {
            try {
                run(app)
            } catch (t: Throwable) {
                Log.e(TAG, "FAIL ngoai le: ${t.javaClass.simpleName}: ${t.message}", t)
            } finally {
                Log.i(TAG, "END")
                thread.quitSafely()
            }
        }
    }

    // ------------------------------------------------------------------ chay

    private fun run(context: Context) {
        val t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "BEGIN device=${Build.MANUFACTURER} ${Build.MODEL} sdk=${Build.VERSION.SDK_INT} " +
            "debuggable=${isDebuggable(context)}")

        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            Log.e(TAG, "FAIL RECORD_AUDIO chua duoc cap; khong do duoc gi")
            return
        }
        Log.i(TAG, "RECORD_AUDIO granted")

        // --- dung tai nguyen -------------------------------------------------
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context)
                .setEnableInternalTracer(false)
                .createInitializationOptions(),
        )
        val adm = JavaAudioDeviceModule.builder(context)
            .setAudioSource(MediaRecorder.AudioSource.VOICE_COMMUNICATION)
            .setUseHardwareAcousticEchoCanceler(
                JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported(),
            )
            .setUseHardwareNoiseSuppressor(
                JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported(),
            )
            .setUseStereoInput(false)
            .setUseStereoOutput(false)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
            .createAudioDeviceModule()
        Log.i(TAG, "ADM: hwAEC=${JavaAudioDeviceModule.isBuiltInAcousticEchoCancelerSupported()} " +
            "hwNS=${JavaAudioDeviceModule.isBuiltInNoiseSuppressorSupported()}")

        val factory = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options().apply { disableNetworkMonitor = false })
            .setAudioDeviceModule(adm)
            .createPeerConnectionFactory()
        val source: AudioSource = factory.createAudioSource(MediaConstraints())
        val localTrack: AudioTrack = factory.createAudioTrack("lv-selftest-mic", source)
        localTrack.setEnabled(true)

        val sink = RemoteAudioSink()
        val probe = FormatProbe()
        val resampler = PcmResampler()

        val gatheringA = CountDownLatch(1)
        val gatheringB = CountDownLatch(1)
        val connectedA = CountDownLatch(1)
        val connectedB = CountDownLatch(1)
        val remoteTrackLatch = CountDownLatch(1)

        var remoteTrack: AudioTrack? = null
        var firstBlockAtMs = -1L
        var connectedAtMs = -1L

        fun attachRemote(track: MediaStreamTrack?) {
            val audio = track as? AudioTrack ?: return
            if (remoteTrack != null) return
            remoteTrack = audio
            audio.setEnabled(true)
            Log.i(TAG, "remote track: id=${audio.id()} kind=${audio.kind()}")
            // Gắn CẢ probe (đọc tham số thật của onData) lẫn sink production để đo đúng chuỗi thật.
            audio.addSink(probe)
            sink.attach(audio)
            remoteTrackLatch.countDown()
        }

        fun observer(name: String, gathering: CountDownLatch, connected: CountDownLatch) =
            object : PeerConnection.Observer {
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {
                    Log.i(TAG, "$name signaling=$s")
                }

                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    Log.i(TAG, "$name iceConnection=$s")
                }

                override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit

                override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) {
                    Log.i(TAG, "$name iceGathering=$s")
                    if (s == PeerConnection.IceGatheringState.COMPLETE) gathering.countDown()
                }

                override fun onIceCandidate(c: IceCandidate?) {
                    Log.i(TAG, "$name candidate mid=${c?.sdpMid} mline=${c?.sdpMLineIndex}")
                }

                override fun onIceCandidatesRemoved(c: Array<IceCandidate>?) = Unit

                override fun onAddStream(stream: MediaStream?) {
                    Log.i(TAG, "$name onAddStream tracks=${stream?.audioTracks?.size}")
                    stream?.audioTracks?.forEach { attachRemote(it) }
                }

                override fun onRemoveStream(stream: MediaStream?) = Unit

                override fun onDataChannel(dc: DataChannel?) = Unit

                override fun onRenegotiationNeeded() = Unit

                override fun onAddTrack(r: RtpReceiver?, streams: Array<MediaStream>?) {
                    Log.i(TAG, "$name onAddTrack kind=${r?.track()?.kind()}")
                    attachRemote(r?.track())
                }

                override fun onTrack(t: RtpTransceiver?) {
                    Log.i(TAG, "$name onTrack kind=${t?.receiver?.track()?.kind()}")
                    attachRemote(t?.receiver?.track())
                }

                override fun onConnectionChange(s: PeerConnection.PeerConnectionState?) {
                    Log.i(TAG, "$name state=$s")
                    if (s == PeerConnection.PeerConnectionState.CONNECTED) {
                        if (connectedAtMs < 0) connectedAtMs = SystemClock.elapsedRealtime()
                        connected.countDown()
                    }
                }

                override fun onStandardizedIceConnectionChange(
                    newState: PeerConnection.IceConnectionState?,
                ) = Unit

                override fun onSelectedCandidatePairChanged(event: CandidatePairChangeEvent?) {
                    Log.i(TAG, "$name selectedPair local=${event?.local?.sdpMid} " +
                        "remote=${event?.remote?.sdpMid} reason=${event?.reason}")
                }

                override fun onIceCandidateError(event: IceCandidateErrorEvent?) {
                    Log.w(TAG, "$name iceError url=${event?.url} " +
                        "code=${event?.errorCode} text=${event?.errorText}")
                }
            }

        // Loopback trong cùng process: candidate host là đủ, không phụ thuộc mạng/STUN. Việc
        // STUN có đi được hay không là phép đo khác (cần 2 máy hoặc 1 máy + mạng thật).
        val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            bundlePolicy = PeerConnection.BundlePolicy.MAXBUNDLE
            rtcpMuxPolicy = PeerConnection.RtcpMuxPolicy.REQUIRE
            iceTransportsType = PeerConnection.IceTransportsType.ALL
            tcpCandidatePolicy = PeerConnection.TcpCandidatePolicy.ENABLED
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val pcA = factory.createPeerConnection(
            rtcConfig,
            observer("caller", gatheringA, connectedA),
        ) ?: error("createPeerConnection(caller) tra ve null")
        val pcB = factory.createPeerConnection(
            rtcConfig,
            observer("callee", gatheringB, connectedB),
        ) ?: error("createPeerConnection(callee) tra ve null")
        val sender = pcA.addTrack(localTrack, listOf("lv-selftest"))
        Log.i(TAG, "caller addTrack -> sender=${sender != null}; callee chua co track (cho RTP)")

        var ok = false
        try {
            // --- thuong luong SDP thu cong qua SignalingCodec -------------------
            val offerT0 = SystemClock.elapsedRealtime()
            val offer = createOffer(pcA)
            Log.i(TAG, "offer SDP ${offer.length} chars")
            val offerGathered = gatheringA.await(SDP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val offerFull = createOffer(pcA, localOnly = true) // SDP da kem candidate sau khi gather
            Log.i(TAG, "caller gathered=$offerGathered after " +
                "${SystemClock.elapsedRealtime() - offerT0} ms; SDP kem candidate ${offerFull.length} chars")

            val encOfferChecked = SignalingCodec.encodeOfferChecked(offerFull)
            val encOffer = encOfferChecked.text
            // Nhãn lấy từ chính ngưỡng đang dùng (`size.limit`) thay vì viết cứng số — lần trước
            // nhãn còn "fits1200" trong khi ngưỡng đã là 1600 (R2-6). Viết thế này thì đổi ngưỡng
            // là nhãn tự đúng, không có cơ hội lệch nữa.
            Log.i(TAG, "encodeOffer -> ${encOfferChecked.size.chars} chars " +
                "fits${encOfferChecked.size.limit}=${encOfferChecked.fitsChatMessage}")
            val decOffer = SignalingCodec.decodeOffer(encOffer)
                ?: return logFail("decodeOffer tra null")
            Log.i(TAG, "decodeOffer -> ${decOffer.length} chars roundTrip=" +
                "${decOffer == offerFull}")

            setRemote(pcB, SessionDescription(SessionDescription.Type.OFFER, decOffer))

            val answerT0 = SystemClock.elapsedRealtime()
            val answer = createAnswer(pcB)
            val answerGathered = gatheringB.await(SDP_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val answerFull = createAnswer(pcB, localOnly = true)
            Log.i(TAG, "callee gathered=$answerGathered after " +
                "${SystemClock.elapsedRealtime() - answerT0} ms; answer ${answer.length} -> " +
                "${answerFull.length} chars")

            val encAnswerChecked = SignalingCodec.encodeAnswerChecked(answerFull)
            val encAnswer = encAnswerChecked.text
            Log.i(TAG, "encodeAnswer -> ${encAnswerChecked.size.chars} chars " +
                "fits${encAnswerChecked.size.limit}=${encAnswerChecked.fitsChatMessage}")
            val decAnswer = SignalingCodec.decodeAnswer(encAnswer)
                ?: return logFail("decodeAnswer tra null")
            Log.i(TAG, "decodeAnswer roundTrip=${decAnswer == answerFull}")

            setRemote(pcA, SessionDescription(SessionDescription.Type.ANSWER, decAnswer))

            // --- cho ket noi ------------------------------------------------
            val connected = connectedA.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            val setupMs = if (connectedAtMs > 0) connectedAtMs - t0 else -1
            Log.i(TAG, "caller CONNECTED=$connected setupMs=$setupMs " +
                "stateA=${pcA.connectionState()} stateB=${pcB.connectionState()}")
            if (!connected) {
                return logFail(
                    "khong CONNECTED sau ${CONNECT_TIMEOUT_MS}ms " +
                        "(stateA=${pcA.connectionState()} stateB=${pcB.connectionState()} " +
                        "iceA=${pcA.iceConnectionState()} iceB=${pcB.iceConnectionState()})",
                )
            }
            val gotTrack = remoteTrackLatch.await(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
            Log.i(TAG, "remoteTrackLatch=$gotTrack remoteTrack=${remoteTrack?.id()}")

            // --- do ---------------------------------------------------------
            val measureT0 = SystemClock.elapsedRealtime()
            var tone: ToneGenerator? = null
            var toneStarted = false
            var blocks = 0L
            var frames = 0L
            var resampledBytes = 0L
            var resampledSamples = 0L
            var sumSquares = 0.0
            var peak = 0
            var nonzeroSamples = 0L
            var rawSumSquares = 0.0
            var rawSamples = 0L
            var rawPeak = 0
            var framesSilent = 0L
            var firstHalfFrames = 0L
            var firstHalfSq = 0.0
            var firstHalfSamples = 0L
            var secondHalfFrames = 0L
            var secondHalfSq = 0.0
            var secondHalfSamples = 0L

            while (true) {
                val elapsed = SystemClock.elapsedRealtime() - measureT0
                if (elapsed >= MEASURE_MS) break
                if (!toneStarted && elapsed >= TONE_AFTER_MS) {
                    toneStarted = true
                    tone = runCatching {
                        ToneGenerator(AudioManager.STREAM_MUSIC, 55).also {
                            it.startTone(ToneGenerator.TONE_DTMF_5, 3_000)
                        }
                    }.onFailure { Log.w(TAG, "ToneGenerator loi: ${it.message}") }.getOrNull()
                    Log.i(TAG, "tone ON (TONE_DTMF_5, stream=MUSIC, volume=55) at +${elapsed}ms")
                }
                val block = sink.take(TAKE_TIMEOUT_MS) ?: continue
                if (firstBlockAtMs < 0) {
                    firstBlockAtMs = SystemClock.elapsedRealtime()
                    Log.i(TAG, "first block sau ${firstBlockAtMs - t0} ms " +
                        "(sau CONNECTED ${firstBlockAtMs - connectedAtMs} ms): " +
                        "bytes=${block.bytes} rate=${block.sampleRate} ch=${block.channels}")
                }
                blocks++
                rawSamples += block.bytes / 2
                var i = 0
                while (i + 1 < block.bytes) {
                    val s = ((block.pcm[i + 1].toInt() shl 8) or
                        (block.pcm[i].toInt() and 0xFF)).toShort().toInt()
                    rawSumSquares += (s.toDouble() * s)
                    val a = if (s < 0) -s else s
                    if (a > rawPeak) rawPeak = a
                    i += 2
                }
                val out = resampler.feed(block.pcm, block.sampleRate, block.channels, block.bytes)
                val inFirstHalf = SystemClock.elapsedRealtime() - measureT0 < TONE_AFTER_MS
                for (frame in out) {
                    frames++
                    if (inFirstHalf) firstHalfFrames++ else secondHalfFrames++
                    var silent = true
                    var k = 0
                    while (k + 1 < frame.size) {
                        val s = ((frame[k + 1].toInt() shl 8) or
                            (frame[k].toInt() and 0xFF)).toShort().toInt()
                        val d = s.toDouble()
                        sumSquares += d * d
                        if (inFirstHalf) firstHalfSq += d * d else secondHalfSq += d * d
                        resampledSamples++
                        if (inFirstHalf) firstHalfSamples++ else secondHalfSamples++
                        if (s != 0) {
                            nonzeroSamples++
                            silent = false
                        }
                        val a = if (s < 0) -s else s
                        if (a > peak) peak = a
                        k += 2
                    }
                    if (silent) framesSilent++
                    resampledBytes += frame.size
                }
                sink.recycle(block.pcm)
            }
            val measureMs = SystemClock.elapsedRealtime() - measureT0
            runCatching { tone?.stopTone() }
            runCatching { tone?.release() }
            if (toneStarted) Log.i(TAG, "tone OFF")

            val tail = resampler.flush()
            for (frame in tail) {
                frames++
                resampledBytes += frame.size
            }

            // --- ket luan so lieu ------------------------------------------
            val rawRms = if (rawSamples > 0) Math.sqrt(rawSumSquares / rawSamples) else 0.0
            val outRms = if (resampledSamples > 0) {
                Math.sqrt(sumSquares / resampledSamples)
            } else {
                0.0
            }
            val firstRms = if (firstHalfSamples > 0) {
                Math.sqrt(firstHalfSq / firstHalfSamples)
            } else {
                0.0
            }
            val secondRms = if (secondHalfSamples > 0) {
                Math.sqrt(secondHalfSq / secondHalfSamples)
            } else {
                0.0
            }
            val bytesPerSec = if (measureMs > 0) sink.receivedBytes * 1000.0 / measureMs else 0.0
            val expectedBytesPerSec = probe.sampleRate * probe.channels * 2.0

            Log.i(TAG, "RESULT measureMs=$measureMs")
            Log.i(TAG, "RESULT onData.calls=${probe.calls} sinkBlocks=$blocks " +
                "sinkReceivedBytes=${sink.receivedBytes} bytesPerSec=${"%.0f".format(bytesPerSec)} " +
                "expectedBytesPerSec=${"%.0f".format(expectedBytesPerSec)}")
            Log.i(TAG, "RESULT format bitsPerSample=${probe.bitsPerSample} " +
                "sampleRate=${probe.sampleRate} channels=${probe.channels} " +
                "framesPerCallback=${probe.frames} wrongFormatBlocks=${sink.wrongFormatBlocks}")
            Log.i(TAG, "RESULT resampler inRate=${probe.sampleRate} outRate=${PcmResampler.OUT_RATE} " +
                "frames20ms=$frames framesOut=${resampler.framesOut} " +
                "resampledBytes=$resampledBytes formatChanges=${resampler.formatChanges} " +
                "framesSilent=$framesSilent")
            Log.i(TAG, "RESULT pcm rawSamples=$rawSamples rawRms=${"%.1f".format(rawRms)} " +
                "rawPeak=$rawPeak outSamples=$resampledSamples " +
                "outRms=${"%.1f".format(outRms)} outPeak=$peak nonzeroSamples=$nonzeroSamples")
            Log.i(TAG, "RESULT phaseA(im lang) frames=$firstHalfFrames rms=${"%.1f".format(firstRms)} | " +
                "phaseB(am chuan) frames=$secondHalfFrames rms=${"%.1f".format(secondRms)}")
            Log.i(TAG, "RESULT latency setupMs=$setupMs " +
                "firstBlockAfterStartMs=${if (firstBlockAtMs > 0) firstBlockAtMs - t0 else -1} " +
                "firstBlockAfterConnectedMs=${if (firstBlockAtMs > 0) firstBlockAtMs - connectedAtMs else -1}")
            Log.i(TAG, "RESULT droppedBlocks=${sink.droppedBlocks} " +
                "attached=${sink.isAttached}")

            ok = probe.calls > 0 && sink.receivedBytes > 0 && frames > 0 && nonzeroSamples > 0
            Log.i(TAG, if (ok) "VERDICT PASS" else "VERDICT FAIL")
            if (!ok) {
                Log.w(TAG, "FAIL chi tiet: onData=${probe.calls} " +
                    "receivedBytes=${sink.receivedBytes} frames=$frames " +
                    "nonzeroSamples=$nonzeroSamples attached=${sink.isAttached}")
            }
        } finally {
            dispose(pcA, pcB, sender, localTrack, source, factory, adm, sink, probe)
            Log.i(TAG, "DISPOSED totalMs=${SystemClock.elapsedRealtime() - t0} ok=$ok")
            // Sau khi nha ADM: do micro truc tiep (khong qua WebRTC) de tach "micro may nay im"
            // khoi "ADM cua WebRTC lam im", va kiem toan hoc cua chuoi resample bang tin hieu
            // biet truoc. Hai phep nay khong phu thuoc phep loopback nen chay du no that bai.
            runCatching { micProbe() }.onFailure {
                Log.w(TAG, "MICPROBE loi ngoai le: ${it.javaClass.simpleName}: ${it.message}")
            }
            runCatching { resamplerSyntheticCheck() }.onFailure {
                Log.w(TAG, "SYNTH loi ngoai le: ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    // --------------------------------------------------------------- helper

    private fun logFail(message: String) {
        Log.e(TAG, "FAIL $message")
    }

    /**
     * Đo **micro trực tiếp** bằng [AudioRecord], không qua WebRTC. Mục đích duy nhất: khi PCM
     * nhận được toàn số 0, phép đo này tách được hai nguyên nhân khác nhau — máy/mic trả im lặng
     * (im ở đây luôn), hay chỉ ADM của WebRTC bị im.
     */
    private fun micProbe() {
        Log.i(TAG, "MICPROBE begin (AudioRecord truc tiep, sau khi da release ADM)")
        // Phat am chuan ra loa de chac chan co nang luong am thanh trong phong: neu mic that su
        // thu duoc thi RMS phai len ro ret. Im lang tuyet doi kem am chuan la bang chung manh
        // hon nhieu so voi chi do phong yen tinh.
        val tone = runCatching {
            ToneGenerator(AudioManager.STREAM_MUSIC, 90).also {
                it.startTone(ToneGenerator.TONE_DTMF_5, MIC_PROBE_MS.toInt() * 3 + 1_500)
            }
        }.onFailure { Log.w(TAG, "MICPROBE khong tao duoc tone: ${it.message}") }.getOrNull()
        Log.i(TAG, "MICPROBE tone ON (stream=MUSIC, volume=90)")
        val sources = listOf(
            "VOICE_COMMUNICATION" to MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            "MIC" to MediaRecorder.AudioSource.MIC,
            "VOICE_RECOGNITION" to MediaRecorder.AudioSource.VOICE_RECOGNITION,
        )
        for ((name, src) in sources) {
            var record: AudioRecord? = null
            try {
                val min = AudioRecord.getMinBufferSize(
                    MIC_PROBE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                )
                if (min <= 0) {
                    Log.w(TAG, "MICPROBE $name getMinBufferSize=$min -> bo qua")
                    continue
                }
                val bufSize = maxOf(min, MIC_PROBE_RATE)
                record = AudioRecord(
                    src,
                    MIC_PROBE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    bufSize,
                )
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    Log.w(TAG, "MICPROBE $name state=${record.state} -> bo qua")
                    continue
                }
                record.startRecording()
                Log.i(TAG, "MICPROBE $name start: state=${record.state} " +
                    "recordingState=${record.recordingState} minBuf=$min buf=$bufSize")
                val buf = ByteArray(MIC_PROBE_RATE / 20 * 2) // 50 ms
                var samples = 0L
                var sumSq = 0.0
                var peak = 0
                var nonzero = 0L
                val end = SystemClock.elapsedRealtime() + MIC_PROBE_MS
                while (SystemClock.elapsedRealtime() < end) {
                    val n = record.read(buf, 0, buf.size)
                    if (n <= 0) {
                        Log.w(TAG, "MICPROBE $name read=$n -> dung som")
                        break
                    }
                    var i = 0
                    while (i + 1 < n) {
                        val v = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF))
                            .toShort().toInt()
                        sumSq += v.toDouble() * v
                        samples++
                        if (v != 0) nonzero++
                        val a = if (v < 0) -v else v
                        if (a > peak) peak = a
                        i += 2
                    }
                }
                runCatching { record.stop() }
                val rms = if (samples > 0) Math.sqrt(sumSq / samples) else 0.0
                Log.i(TAG, "MICPROBE $name samples=$samples rms=${"%.1f".format(rms)} " +
                    "peak=$peak nonzero=$nonzero")
            } catch (e: SecurityException) {
                Log.w(TAG, "MICPROBE: không có quyền dùng micro, dừng kiểm tra")
                break
            } catch (t: Throwable) {
                Log.w(TAG, "MICPROBE $name loi: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { record?.release() }
            }
        }
        Log.i(TAG, "MICPROBE end")
        runCatching { tone?.stopTone() }
        runCatching { tone?.release() }
        Log.i(TAG, "MICPROBE tone OFF")
    }

    /**
     * Kiểm chuỗi [PcmResampler] (48 kHz mono → 16 kHz mono, frame 20 ms) bằng tín hiệu **biết
     * trước**: sine 440 Hz biên độ 8000. Nếu phần này ra số đúng thì mọi bất thường ở phép
     * loopback là chuyện của tín hiệu vào, không phải của toán hạ tần số.
     */
    private fun resamplerSyntheticCheck() {
        val rs = PcmResampler()
        val blockSamples = 480 // 10 ms o 48 kHz
        val pcm = ByteArray(blockSamples * 2)
        var phase = 0.0
        val step = 2.0 * Math.PI * 440.0 / SYNTH_RATE
        var frames = 0L
        var samples = 0L
        var sumSq = 0.0
        var peak = 0
        var minFrame = Int.MAX_VALUE
        var maxFrame = 0
        for (b in 0 until 100) { // 100 block = 1 s
            for (i in 0 until blockSamples) {
                val v = (Math.sin(phase) * 8000.0).toInt().coerceIn(-32768, 32767)
                pcm[i * 2] = (v and 0xFF).toByte()
                pcm[i * 2 + 1] = ((v shr 8) and 0xFF).toByte()
                phase += step
            }
            for (frame in rs.feed(pcm, SYNTH_RATE, 1, pcm.size)) {
                frames++
                if (frame.size < minFrame) minFrame = frame.size
                if (frame.size > maxFrame) maxFrame = frame.size
                var k = 0
                while (k + 1 < frame.size) {
                    val s = ((frame[k + 1].toInt() shl 8) or (frame[k].toInt() and 0xFF))
                        .toShort().toInt()
                    sumSq += s.toDouble() * s
                    samples++
                    val a = if (s < 0) -s else s
                    if (a > peak) peak = a
                    k += 2
                }
            }
        }
        val tail = rs.flush()
        for (frame in tail) {
            frames++
            samples += frame.size / 2
        }
        val rms = if (samples > 0) Math.sqrt(sumSq / samples) else 0.0
        Log.i(TAG, "SYNTH 48k->16k sine440A8000: frames=$frames samples=$samples " +
            "(1 s o 16 kHz = 16000 mau, 50 frame 320 mau) rms=${"%.1f".format(rms)} " +
            "peak=$peak frameBytes=[$minFrame..$maxFrame] formatChanges=${rs.formatChanges}")
    }

    private fun createOffer(pc: PeerConnection, localOnly: Boolean = false): String =
        negotiate(pc, isOffer = true, localOnly)

    private fun createAnswer(pc: PeerConnection, localOnly: Boolean = false): String =
        negotiate(pc, isOffer = false, localOnly)

    /**
     * `localOnly=false`: tạo SDP mới và đặt làm local description.
     * `localOnly=true`: chỉ đọc `localDescription` hiện tại (đã có candidate sau khi gather).
     */
    private fun negotiate(pc: PeerConnection, isOffer: Boolean, localOnly: Boolean): String {
        if (localOnly) {
            val local = pc.localDescription ?: error("localDescription null")
            return local.description
        }
        val latch = CountDownLatch(1)
        var result: SessionDescription? = null
        var failure: String? = null
        val observer = object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription?) {
                result = sdp
                latch.countDown()
            }

            override fun onCreateFailure(error: String?) {
                failure = error
                latch.countDown()
            }

            override fun onSetSuccess() = Unit
            override fun onSetFailure(error: String?) = Unit
        }
        val constraints = if (isOffer) {
            MediaConstraints().apply {
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "true"))
                mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
            }
        } else {
            MediaConstraints()
        }
        if (isOffer) pc.createOffer(observer, constraints) else pc.createAnswer(observer, constraints)
        check(latch.await(SDP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "timeout tao SDP" }
        val sdp = result ?: error("tao SDP that bai: $failure")
        setLocal(pc, sdp)
        return sdp.description
    }

    private fun setLocal(pc: PeerConnection, sdp: SessionDescription) {
        val latch = CountDownLatch(1)
        var failure: String? = null
        pc.setLocalDescription(
            object : SdpObserver {
                override fun onSetSuccess() = latch.countDown()
                override fun onSetFailure(error: String?) {
                    failure = error
                    latch.countDown()
                }

                override fun onCreateSuccess(sdp: SessionDescription?) = Unit
                override fun onCreateFailure(error: String?) = Unit
            },
            sdp,
        )
        check(latch.await(SDP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "timeout setLocalDescription" }
        check(failure == null) { "setLocalDescription that bai: $failure" }
    }

    private fun setRemote(pc: PeerConnection, sdp: SessionDescription) {
        val latch = CountDownLatch(1)
        var failure: String? = null
        pc.setRemoteDescription(
            object : SdpObserver {
                override fun onSetSuccess() = latch.countDown()
                override fun onSetFailure(error: String?) {
                    failure = error
                    latch.countDown()
                }

                override fun onCreateSuccess(sdp: SessionDescription?) = Unit
                override fun onCreateFailure(error: String?) = Unit
            },
            sdp,
        )
        check(latch.await(SDP_TIMEOUT_MS, TimeUnit.MILLISECONDS)) { "timeout setRemoteDescription" }
        check(failure == null) { "setRemoteDescription that bai: $failure" }
    }

    private fun dispose(
        pcA: PeerConnection,
        pcB: PeerConnection,
        sender: RtpSender?,
        track: AudioTrack?,
        source: AudioSource?,
        factory: PeerConnectionFactory?,
        adm: JavaAudioDeviceModule?,
        sink: RemoteAudioSink,
        probe: FormatProbe,
    ) {
        runCatching { sink.close() }.onFailure { Log.w(TAG, "sink.close loi: ${it.message}") }
        runCatching { probe.detach() }
        runCatching { sender?.let { pcA.removeTrack(it) } }
            .onFailure { Log.w(TAG, "removeTrack loi: ${it.message}") }
        runCatching {
            track?.setEnabled(false)
            track?.dispose()
        }.onFailure { Log.w(TAG, "dispose track loi: ${it.message}") }
        runCatching { source?.dispose() }.onFailure { Log.w(TAG, "dispose source loi: ${it.message}") }
        for ((name, pc) in listOf("callee" to pcB, "caller" to pcA)) {
            runCatching { pc.close() }.onFailure { Log.w(TAG, "close $name loi: ${it.message}") }
            runCatching { pc.dispose() }.onFailure { Log.w(TAG, "dispose $name loi: ${it.message}") }
        }
        runCatching { factory?.dispose() }.onFailure { Log.w(TAG, "dispose factory loi: ${it.message}") }
        runCatching { adm?.release() }.onFailure { Log.w(TAG, "release ADM loi: ${it.message}") }
    }

    /**
     * Đọc **tham số thật** mà libwebrtc báo cho `onData`. [RemoteAudioSink] chỉ giữ lại block
     * 16-bit nên không cho biết bitsPerSample gốc; probe này ghi lại đúng con số của lần gọi đầu
     * và đếm tổng số lần gọi.
     */
    private class FormatProbe : AudioTrackSink {
        @Volatile var calls: Long = 0
            private set
        @Volatile var bitsPerSample: Int = -1
            private set
        @Volatile var sampleRate: Int = -1
            private set
        @Volatile var channels: Int = -1
            private set
        @Volatile var frames: Int = -1
            private set

        private var track: AudioTrack? = null

        fun attach(audioTrack: AudioTrack) {
            track = audioTrack
            audioTrack.addSink(this)
        }

        fun detach() {
            track?.let { runCatching { it.removeSink(this) } }
            track = null
        }

        override fun onData(
            audioData: ByteBuffer,
            bitsPerSample: Int,
            sampleRate: Int,
            numberOfChannels: Int,
            numberOfFrames: Int,
            captureTimeNs: Long,
        ) {
            if (calls == 0L) {
                this.bitsPerSample = bitsPerSample
                this.sampleRate = sampleRate
                this.channels = numberOfChannels
                this.frames = numberOfFrames
                Log.i(TAG, "onData dau tien: bits=$bitsPerSample rate=$sampleRate " +
                    "ch=${numberOfChannels} frames=$numberOfFrames " +
                    "remaining=${audioData.remaining()} captureTimeNs=$captureTimeNs")
            }
            calls++
        }
    }
}
