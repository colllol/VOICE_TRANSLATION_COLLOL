# Quyết định thư viện WebRTC cho gọi 1-1 (LiveVoice)

Trạng thái: **Đã chốt** · Nhánh `feat/webrtc-1on1-call` · Người chốt: sdk-scout (task t1)
Phạm vi: chỉ chọn thư viện + giới hạn nền tảng. Không bao gồm thiết kế UI gọi, không sửa code app.

Nhãn bằng chứng: **[ĐÃ ĐO]** = tự đo/tự tải trong phiên này; **[ĐỌC CODE]** = đọc file trong repo;
**[SUY LUẬN]** = suy ra từ dữ kiện, chưa kiểm chứng trực tiếp.

---

## 1. Artifact, phiên bản, kích thước, license

**Chốt: `io.github.webrtc-sdk:android:150.7871.10`** (Maven Central, AAR, package `org.webrtc`).

| # | Lựa chọn | Phiên bản | Có trên repo dùng được? | Kích thước / phụ thuộc | License | Kết luận |
|---|---|---|---|---|---|---|
| A | **`io.github.webrtc-sdk:android`** | **150.7871.10** | ✅ Maven Central (repo `mavenCentral()` đã khai báo ở `android/settings.gradle.kts:9`) **[ĐỌC CODE]** | AAR **49.295.056 B (47,01 MB)**; **chỉ phần arm64 thực sự vào APK: `libjingle_peerconnection_so.so` 12.328.304 B + classes ~1,08 MB** **[ĐÃ ĐO]** | BSD-3-Clause (POM `<license>`) — cho phép dùng thương mại, phát hành binary, chỉ cần giữ copyright notice **[ĐÃ ĐO]** | **CHỌN** |
| B | `io.github.webrtc-sdk:android-prefixed` | 150.7871.10 | ✅ Maven Central | Bằng A (cùng `libjingle_*`, đổi package thành `livekit.org.webrtc`) **[ĐÃ ĐO — README]** | BSD-3-Clause | Dự phòng nếu sau này có xung đột package |
| C | `org.webrtc:google-webrtc` | 1.0.32006 (cuối cùng) | ❌ **404 trên Maven Central và trên `dl.google.com/dl/android/maven2`** **[ĐÃ ĐO]** | ~7 MB (chỉ arm64) [SUY LUẬN từ kích thước bản cũ] | BSD-3-Clause | **Loại** — không còn kênh phân phối, bản 2021, thiếu fix AEC/mạng |
| D | `io.livekit:livekit-android` | 2.x | ✅ Maven Central | Lớn hơn nhiều: kéo Ktor/OkHttp/WebSocket + signaling riêng **[SUY LUẬN]** | Apache-2.0 | **Loại** — SDK bậc cao, bắt buộc có LiveKit server; ta cần trao đổi SDP thủ công, không server |

Bằng chứng phiên bản/kích thước (tái lập được):

```bash
curl -s https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/maven-metadata.xml   # latest = 150.7871.10
curl -so android-150.7871.10.aar https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/150.7871.10/android-150.7871.10.aar
# 49295056 bytes, sha256 A7FCE0BD117E52E7DCF5F89A8A706FF4B7C03FB54F496FB404A03F87B215E343
```
AAR chỉ chứa `jni/{arm64-v8a,armeabi-v7a,x86_64,x86}/libjingle_peerconnection_so.so`, `classes.jar`, `AndroidManifest.xml`, `R.txt`, `proguard.txt`; **không khai báo permission nào** **[ĐÃ ĐO]**.
Vì `android/app/build.gradle.kts:29-32` đã `abiFilters += listOf("arm64-v8a")`, Gradle chỉ đóng gói `.so` arm64.

**Tác động lên APK:** APK hiện tại 33.766.549 B (`README.md`, bản `livevoice-2.0.0-b4-debug.apk`) **[ĐỌC CODE]** → dự kiến **≈ 46,5–47,5 MB** (native lib không nén + dex tăng ~0,6–0,9 MB) **[SUY LUẬN]**. `release` đang `isMinifyEnabled = false` nên không cần ProGuard rule cho `org.webrtc` ở bản này **[ĐỌC CODE]**.

**Tương thích nền tảng:** AAR khai `minSdkVersion 21` < app `minSdk 26` ✅. `.so` arm64 có **`p_align = 16384` (16 KiB) trên cả 3 PT_LOAD** → đạt yêu cầu page size 16 KB của Android 15+ / `targetSdk 36` **[ĐÃ ĐO bằng đọc header ELF]**.

---

## 2. Lấy PCM của track remote để đưa vào ASR

**Chốt: `org.webrtc.AudioTrack.addSink(AudioTrackSink)`** — không cần WebAudio, không cần tự viết OpenSL.

- Interface: `org.webrtc.AudioTrackSink` với đúng một hàm
  `void onData(ByteBuffer audioData, int bitsPerSample, int sampleRate, int numberOfChannels, int numberOfFrames, long captureTimeNs)` **[ĐÃ ĐO — `javap` trên `classes.jar`]**.
- Gắn/gỡ: `AudioTrack.addSink(AudioTrackSink)` / `removeSink(AudioTrackSink)` **[ĐÃ ĐO]**.
- Đây là PCM **sau giải mã + sau jitter buffer**, tức đúng thứ ASR cần; không phụ thuộc loa/tai nghe, không quan tâm route.
- **Không** dùng `JavaAudioDeviceModule.Builder.setPlaybackSamplesReadyCallback(...)` cho việc này: nó bám vào thiết bị playout chung (nhận cả TTS/nhạc nếu sau này playout chung), còn sink thì đúng một track remote — đúng phạm vi cần.
  (`setSamplesReadyCallback` là phía micro, không liên quan.)

Xử lý trong `onData` (chạy trên audio thread của WebRTC — **không được block**):
1. `audioData` chỉ hợp lệ trong lời gọi → copy ngay ra `ByteArray`.
2. Đưa sang một executor 1 thread, **downmix stereo→mono** rồi `CaptureResampler(sampleRate, 16000).feed(...)` — class này đã có sẵn (`android/.../local/CaptureResampler.kt:14`), đang được dùng cho playback capture **[ĐỌC CODE]**.
3. Bơm vào `UtteranceSegmenter`/pipeline hiện có thay cho frame 320 sample đọc từ `AudioRecord` (frame 20 ms ở `TranslationService.kt:592-637`) **[ĐỌC CODE]**.

**Chiều ngược lại (đẩy PCM do ta tạo vào cuộc gọi — ví dụ TTS gửi cho đầu bên kia): KHÔNG làm được bằng Java API của AAR này.** Không có class `WebAudioDevice`/`AudioDeviceModule` kiểu inject PCM; `org.webrtc.audio.AudioDeviceModule` chỉ có `setSpeakerMute/setMicrophoneMute` + `getNativeAudioDeviceModulePointer()` **[ĐÃ ĐO — liệt kê toàn bộ `org/webrtc/audio/*`]**. Muốn inject phải viết ADM native riêng. Vì vậy kiến trúc chốt: **mỗi máy tự TTS phần đã dịch tại chỗ**, không truyền TTS qua mạng.

---

## 3. Manifest & foreground service

App **đã có đủ** cho cuộc gọi micro **[ĐỌC CODE — `AndroidManifest.xml`]**:
`INTERNET`, `RECORD_AUDIO`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `POST_NOTIFICATIONS`, `<uses-feature android.hardware.microphone required="true">`, và `.TranslationService` đã `foregroundServiceType="microphone|mediaProjection"`.

Phải thêm / cân nhắc thêm:

| Quyền | Bắt buộc? | Vì sao (bằng chứng) |
|---|---|---|
| `android.permission.ACCESS_NETWORK_STATE` | **Có** | `NetworkMonitorAutoDetect` gọi `ConnectivityManager.getActiveNetworkInfo/registerNetworkCallback/getAllNetworks` **[ĐÃ ĐO — bytecode]**. Thiếu → không theo dõi được thay đổi mạng (rớt Wi-Fi→4G là rớt call). |
| `MODIFY_AUDIO_SETTINGS` | Không bắt buộc cho WebRTC, **nên thêm** | Bản 150.7871.10 **không** gọi `AudioManager.setMode/setSpeakerphoneOn` (grep toàn jar: chỉ thấy hằng `MODE_IN_COMMUNICATION` dùng để log) **[ĐÃ ĐO]**. Nhưng app sẽ cần chính nó khi thêm nút loa ngoài (`setSpeakerphoneOn`, API < 31) — quyền normal, không prompt. |
| `ACCESS_WIFI_STATE` | Không | Chỉ để `WifiInfo.getSSID()` phục vụ log/metric của monitor **[ĐÃ ĐO]**. |
| `BLUETOOTH_CONNECT` | Không (chỉ khi hỗ trợ tai nghe BT) | API 31+ cần cho route SCO; để giai đoạn sau. |

Foreground service type: **`microphone` là đủ** cho một cuộc gọi thoại WebRTC thuần (app đã khai). **Không cần** type `phoneCall` (type đó dành cho `ConnectionService`/telecom, đòi `MANAGE_OWN_CALLS` hoặc `ROLE_DIALER`). **Không cần** `mediaProjection` cho cuộc gọi — chỉ dùng cho mode playback-capture hiện có.
Khuyến nghị: **tái dùng `TranslationService`** với thêm một mode `call` (đã có tiền lệ 2 mode `ws`/`local` và hàm `startForegroundCompat(...)` ở `TranslationService.kt:970-991`), **không** tạo FGS thứ hai — hai FGS cùng giữ micro sẽ tranh nhau quyền sở hữu `AudioRecord` (xem mục 5).

---

## 4. STUN / TURN

- Thư viện **không** tự cấu hình ICE server; danh sách server do app truyền vào `PeerConnection.RTCConfiguration(List<IceServer>)` **[ĐÃ ĐO — `javap`]**.
- STUN mặc định nên khai: `stun:stun.l.google.com:19302` (+ `stun:stun1.l.google.com:19302`). Đây là *không bắt buộc về mặt kỹ thuật* nhưng thiếu STUN thì hầu như chỉ nối được trong cùng LAN.
- **TURN: bắt buộc phải có cấu hình** cho bản phát hành thật. Với trao đổi SDP thủ công (không trickle ICE), hai bên phải gom xong candidate rồi mới gửi offer/answer; mạng di động CGNAT và NAT đối xứng thường **không** nối được P2P. TURN chỉ *được dùng* khi bước kiểm tra cặp candidate thất bại — đúng tinh thần "TURN chỉ khi NAT chặn", nên **cứ cấu hình sẵn, không cần bật/tắt bằng tay**.
  Đề xuất: TURN qua **UDP 3478 + TCP/TLS 443** (`IceServer.Builder().setTlsCertPolicy(...)` có sẵn) để thoát mạng công ty chặn UDP.
- `SignalingCodec` hiện có (`android/.../call/SignalingCodec.kt`, `MAX_SDP_BYTES = 64 * 1024`, `MAX_RECOMMENDED_CHARS = 1_200`) đã **gộp candidate vào SDP trước khi nén** — khớp đúng mô hình không-trickle **[ĐỌC CODE]**. Lưu ý: TURN kéo thêm candidate → SDP dài hơn; offer thật đo được ~1,6 KB → ~1.070 ký tự sau nén, vẫn dưới ngưỡng khuyến nghị **[ĐỌC CODE — `SignalingCodecTest.kt`]**.

---

## 5. Rủi ro xung đột với `AudioRecord`/`AudioPlaybackCapture` và cách tránh

Bối cảnh hiện tại **[ĐỌC CODE — `TranslationService.kt`]**: mode `local` mở `AudioRecord` với `MediaRecorder.AudioSource.VOICE_RECOGNITION` 16 kHz (`openRecord()`, dòng 592-637); mode `ws` mở playback capture qua `MediaProjection` với `USAGE_MEDIA/UNKNOWN/GAME`, `excludeUid(Process.myUid())` (dòng 721-902); code đã ghi nhận việc app khác bị "mute" micro (`[mute] f:0`) khi app này giữ micro.

| # | Rủi ro | Mức | Cách tránh (chốt) |
|---|---|---|---|
| R1 | **Hai `AudioRecord` cùng lúc trong một app**: WebRTC tự mở `AudioRecord` (source mặc định `VOICE_COMMUNICATION`) trong khi `openRecord()` vẫn chạy → Android 10+ cho phép, nhưng một số ROM OEM cấp micro cho client mở sau và trả buffer rỗng cho client trước (đúng hiện tượng `[mute] f:0` đã ghi trong code) → ASR câm hoặc cuộc gọi câm. | Cao | **Một chủ sở hữu micro duy nhất.** Khi mode `call` bật: **không** gọi `openRecord()`; ASR ăn PCM từ `AudioTrackSink` của track remote (mục 2). `openRecord()`/`VOICE_RECOGNITION` chỉ dùng cho mode `local` (không gọi). |
| R2 | **TTS loa ngoài bị gửi ngược về đầu bên kia.** AEC3 của WebRTC chỉ lấy *playout của chính nó* làm reference; TTS phát qua `AudioTrack` khác (TTS engine) **không** nằm trong reference → micro thu lại tiếng TTS và gửi sang bên kia (vòng lặp echo). | Cao | Trong mode `call`: **mặc định TTS = phụ đề** (chỉ hiện chữ), hoặc nếu bật TTS thì **mute micro trong lúc TTS đang nói** (`AudioDeviceModule.setMicrophoneMute(true)` — có sẵn, chỉ set cờ trong `WebRtcAudioRecord` **[ĐÃ ĐO]**) + guard ~200 ms, hoặc bắt buộc tai nghe. |
| R3 | **Playback capture vô nghĩa/ lỗi trong cuộc gọi.** `AudioPlaybackCaptureConfiguration` với rule `USAGE_VOICE_COMMUNICATION` cần `CAPTURE_VOICE_COMMUNICATION_OUTPUT` (chỉ system app) → `getValidCaptureConfig()` trả null, đúng như fallback hiện có; và playout WebRTC mang đúng UID của mình nên đã bị `excludeUid` loại. | Trung bình | Gỡ `startCapturePlayback()` khỏi mode `call`; ASR chỉ đọc track remote. |
| R4 | **Audio mode/route bị đổi.** WebRTC bản này **không** gọi `setMode` **[ĐÃ ĐO]**, nhưng playout của nó mặc định `USAGE_VOICE_COMMUNICATION` + `CONTENT_TYPE_SPEECH` **[ĐÃ ĐO — bytecode `WebRtcAudioTrack`: `setUsage(2)`, `setContentType(1)`]** → âm thanh remote đi ra loa thoại/tai nghe, và **bị loại khỏi** capture `USAGE_MEDIA/UNKNOWN/GAME`. | Thấp | Không đụng `AudioManager.setMode` trong mode `call` (giữ `MODE_NORMAL` cho TTS/ASR); muốn loa ngoài thì dùng `AudioManager.setSpeakerphoneOn`/`setCommunicationDevice` + quyền `MODIFY_AUDIO_SETTINGS`. |
| R5 | **Rò native → micro bị giữ vĩnh viễn.** Đóng sai thứ tự (`PeerConnection`/`AudioTrack`/`AudioSource`/`PeerConnectionFactory`/`initialize(null)`) để lại `AudioRecord` native → lần bật ASR sau mở micro thất bại. | Cao | Đóng đúng thứ tự ngược lúc tạo, trên đúng một signaling thread; coi "factory đã dispose" là điều kiện tiên quyết trước khi `openRecord()` lần sau. |
| R6 | **Hai FGS tranh notification/type.** | Thấp | Tái dùng `TranslationService` + thêm mode, không tạo service thứ hai (mục 3). |

---

## 6. Số đo trên máy thật (t8 — loopback trên Redmi K70, logcat `LV-SELFTEST`)

Ba số đo dưới đây **thay đổi yêu cầu kỹ thuật** so với phần suy luận ở trên; chúng đến từ self-test
loopback chạy trên thiết bị thật (t8), không phải từ đọc code.

### 6.1. Tắt màn hình = cuộc gọi chết im lặng (không phải lỗi WebRTC)

| Đo | Kết quả |
|---|---|
| PCM khi máy doze/khoá màn hình | toàn 0 — `rawPeak = 2` |
| ICE sau khi khoá màn hình | chuyển `DISCONNECTED` sau ~5 s |
| `AudioRecord` trực tiếp với `VOICE_COMMUNICATION` / `MIC` / `VOICE_RECOGNITION` khi loa đang phát | cả ba đều `rms=0 peak=0 nonzero=0` |
| Bật lại màn hình | có tiếng ngay lập tức |

Nguyên nhân là **hệ điều hành ngắt micro của tiến trình khi không còn foreground service kiểu
`microphone`**, không phải libwebrtc. Hệ quả bắt buộc:

- Cuộc gọi phải chạy trong **foreground service type `microphone`** và **không được `stopForeground`**
  khi đang gọi.
- Vòng đời FGS gắn với **cuộc gọi** (`CONNECTED → IDLE`), không gắn với phiên dịch.
- Nếu chỉ chạy từ Activity thì người dùng tắt màn hình là mất tiếng **mà không có lỗi nào**.

Đã làm theo hướng này: `CallTranslation` bật/tắt service theo trạng thái cuộc gọi; `CallSession`
giữ thêm `PARTIAL_WAKE_LOCK`; `CallActivity` đặt `FLAG_KEEP_SCREEN_ON`.

### 6.2. AEC khử rất mạnh — và khử luôn tiếng loa của chính máy

Cùng một giây có loa phát tone:

| Source | rms |
|---|---|
| `VOICE_COMMUNICATION` | ≈ 21,7 |
| `MIC` | ≈ 3368,6 |
| `VOICE_RECOGNITION` | ≈ 272,6 |

Trong loopback: pha im lặng `rms = 118,8`, nhưng **pha loa phát tone `rms` tụt còn `5,5`**.

Nghĩa là khi đang gọi, tiếng TTS phát ra loa bị AEC khử khỏi **luồng gửi đi**, nên bên kia **không
nghe được bản dịch**. Vì vậy R2 ở trên được chốt lại: trong chế độ gọi, TTS **chỉ để người dùng tự
nghe** (và nên phát qua loa trong/tai nghe riêng); **không** thiết kế theo hướng "đọc to bản dịch để
bên kia nghe". Nếu muốn bên kia nghe bản dịch thì phải đưa TTS vào chính `AudioTrack` của WebRTC
(qua `AudioDeviceModule`/mixer), không phải phát ra loa.

Điều kiện để AEC hoạt động đúng như số đo trên: **`AudioManager.setMode(MODE_IN_COMMUNICATION)`
phải thực sự có hiệu lực**. Một số ROM từ chối đổi mode mà không báo lỗi, nên `CallSession` đọc lại
`audioManager.mode` sau khi đặt và log cảnh báo nếu máy không nhận.

### 6.3. Định dạng PCM remote thật

| Thuộc tính | Giá trị đo được |
|---|---|
| Bit depth | 16-bit |
| Sample rate | 48 000 Hz |
| Kênh | **1 (mono)** — không phải stereo như giả định ban đầu |
| `framesPerCallback` | 480 (10 ms) |
| `wrongFormatBlocks` | 0 |
| `captureTimeNs` | **luôn = 0** → tuyệt đối không dùng timestamp này để đồng bộ |

Số liệu tham chiếu (8 giây loopback): 811 callback, 97 320 B/s (lý thuyết 96 000), resample ra
**406 frame × 640 B**, RMS ra 84,4 (không phải 0), setup 323 ms, block đầu sau `CONNECTED` chỉ 14 ms,
`droppedBlocks = 0`.

Nhánh downmix stereo của `PcmResampler` **không được dùng tới trên máy này** nhưng vẫn phải giữ để
phòng máy khác trả stereo — chỉ cần biết nó **chưa được chứng minh trên phần cứng thật**. Đường mono
48 kHz / block 960 B đã có test JVM bám đúng hình dạng đo được
(`PcmResamplerTest.mono_48k_block_10ms_dung_nhu_may_that`).

---

## Không chắc chắn (phải kiểm khi làm t3/t4)

1. ~~**Định dạng PCM thực tế trong `onData`**~~ — **ĐÃ ĐO (t8, xem 6.3)**: 16-bit / 48 000 Hz / **mono** /
   480 mẫu mỗi callback; `captureTimeNs` luôn 0. Còn lại: chưa đo máy khác có trả stereo không, nên
   nhánh downmix vẫn giữ nhưng chưa được chứng minh trên phần cứng.
2. ~~**Hành vi 2 `AudioRecord` cùng app trên ROM thật**~~ — **ĐÃ ĐO (t8, xem 6.1)**: vấn đề thật không
   phải tranh chấp giữa hai `AudioRecord` mà là **hệ điều hành ngắt micro khi mất FGS `microphone`**;
   cả ba source đều trả `rms=0` khi màn hình tắt dù loa đang phát. Tránh bằng FGS gắn vòng đời cuộc gọi.
3. **`p_align = 16384` có được giữ sau khi Android Gradle Plugin xử lý `.so`** (strip/zipalign) chưa kiểm bằng `zipalign -c -P 16` trên APK build thật.
4. **Kích thước APK tăng thực tế** (≈ +13 MB) là ước tính; chưa build thử với dependency mới.
5. **License**: POM ghi BSD-3-Clause nhưng chưa đối chiếu file `LICENSE` trong repo `webrtc-sdk/android`; nghĩa vụ thực tế là giữ copyright notice trong app/release notes.
6. **TURN server cụ thể** (nhà cung cấp, băng thông, chi phí) chưa chốt — đây là quyết định hạ tầng, không phải quyết định thư viện.
7. Chưa kiểm `NetworkMonitor` có thực sự cần thiết nếu ta tự theo dõi mạng; nếu tắt monitor (`PeerConnectionFactory.Options.disableNetworkMonitor = true`) thì có thể bỏ `ACCESS_NETWORK_STATE`, nhưng mất khả năng cập nhật candidate khi đổi mạng.

---

## Nguồn

- Maven Central metadata + AAR + POM: `https://repo1.maven.org/maven2/io/github/webrtc-sdk/android/` (150.7871.10, sha256 `A7FCE0BD…B215E343`)
- webrtc-sdk/android (README, 3 biến thể artifact): `https://github.com/webrtc-sdk/android`
- `org.webrtc:google-webrtc` không tồn tại trên Maven Central / Google Maven (HTTP 404 khi kiểm)
- Android FGS types & media projection: `https://developer.android.com/develop/background-work/services/fgs/service-types`
- Repo: `android/app/build.gradle.kts`, `android/settings.gradle.kts`, `android/app/src/main/AndroidManifest.xml`, `android/app/src/main/java/com/livevoice/app/TranslationService.kt`, `android/app/src/main/java/com/livevoice/app/call/SignalingCodec.kt`, `docs/adr/ADR-002-transport-hybrid.md`
