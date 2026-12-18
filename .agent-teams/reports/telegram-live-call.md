# Đo trực tiếp cuộc gọi Telegram trên Redmi K70 (Android 16, không root)

Thiết bị `23113RKC6C`, ADB wireless `adb-73e8640c-PJ1A4O._adb-tls-connect._tcp`,
bootloader locked, không root. Người dùng gọi tới `@Collol00` (chat Telegram trên
máy tính này) và nghe máy trên điện thoại. Mọi mục đều ghi rõ loại bằng chứng.

## 1. Cuộc gọi thật đang chạy [ĐO]

Bộ theo dõi `dumpsys audio` mỗi 3 s (136 mẫu, 15:03:46–15:10:45) thấy cuộc gọi chạy
liên tục 15:04:59–15:10:45: **113/113 mẫu** mang `org.telegram.messenger` với
`usage=USAGE_VOICE_COMMUNICATION`. Trong cùng khoảng đó:

- `Mode: MODE_IN_COMMUNICATION`.
- AudioRecord client `pid 3413 uid 10340 org.telegram.messenger`,
  **Source: 7 (`AUDIO_SOURCE_VOICE_COMMUNICATION`)**, `Sample rate 48000`,
  `Format: AUDIO_FORMAT_PCM_16_BIT`, `AUDIO_EFFECT_TYPE_ACOUSTIC_ECHO_CANCELLATION`
  và `AUDIO_EFFECT_TYPE_NOISE_SUPPRESSION` bật — đây là chiều micro Telegram.
- `dumpsys audio` (focus stack): `pack: org.telegram.messenger — client:
  org.telegram.messenger.voip.VoIPService`, `attr: usage=USAGE_VOICE_COMMUNICATION
  content=CONTENT_TYPE_SPEECH`, `gain: GAIN_TRANSIENT`, `uid: 10340`.
- `dumpsys media.audio_policy` — bằng chứng mạnh nhất:
  `AudioRecord Clients (1): 1. Port ID: 6575; Session ID: 42553; uid 10340;
  State: Active`, `AUDIO_FORMAT_PCM_16_BIT; 48000; Channel mask: 0x10`,
  `Source: 7; Flags: 00000000`, kèm 2 effect `Acoustic Echo Canceler` và
  `Noise Suppression` đều `Enabled; Active`.
- `dumpsys media.audio_flinger`: track `6327`, `pid 3413/uid 10340`, session 42537,
  **active**, 48 kHz / PCM 16-bit, nằm trên `AudioOut_4D` (`MIXER`). Đây là chiều
  nghe (downlink) của Telegram.

`dumpsys media.audio_policy` có `AUDIO_DEVICE_OUT_REMOTE_SUBMIX` /
`AUDIO_DEVICE_IN_REMOTE_SUBMIX`, nhưng đó là thiết bị đặc quyền, app thường không
được phép mở (xem báo cáo `telegram-capture.md`).

## 2. LiveVoice đọc tiếng cuộc gọi bằng MediaProjection — thất bại [ĐO]

Đặt app vào chế độ **trên máy này**, nguồn **"Âm thanh cuộc gọi (Meet/Zalo đang phát)"**
(`SOURCE_CALL` → `AudioPlaybackCapture`), rồi bấm Bắt đầu trong lúc cuộc gọi còn chạy.
Logcat (`LiveVoice/Svc`, uid 10312) lặp lại trong hơn 20 giây:

```
15:23:31.938 I LiveVoice/Svc: playback: frames=200 bytes=128000 silent=200
15:23:35.939 I LiveVoice/Svc: playback: frames=400 bytes=256000 silent=400
15:23:42.946 W LiveVoice/Svc: chưa nhận được âm thanh cuộc gọi sau 15000 ms
15:23:43.938 I LiveVoice/Svc: playback: frames=800 bytes=640000 silent=800
```

**Mọi frame đều là im lặng** (`silent == frames`), và hệ thống ghi
`AudioRecordImpl: [audioRecordData][mute] ... pid 31143 uid 10312 sessionId 42585 sr 16000`.
Không có audio Telegram nào chảy vào app. Khớp với [ĐỌC CODE] AOSP:
`AudioPlaybackCaptureConfiguration` chỉ cho phép `USAGE_MEDIA`, `USAGE_GAME`,
`USAGE_UNKNOWN`; track `USAGE_VOICE_COMMUNICATION` bị loại.

## 3. Micro của app khi **không có** cuộc gọi — hoạt động bình thường [ĐO]

Chuyển nguồn sang "Micro của máy", bấm Bắt đầu sau khi cuộc gọi kết thúc:

```
15:25:40 D AudioRecordImpl: [audioRecordData][fine] 5s(f:5000 m:119 s:0) sr 16000 ch 1
15:25:55 D AudioRecordImpl: [audioRecordData][fine] 20s(f:20001 m:119 s:0) sr 16000 ch 1
```

`f` tăng đều ⇒ micro của LiveVoice tự nó không hỏng. (Chưa đo được giá trị `f`
trong lúc cuộc gọi còn chạy — xem mục "chưa kiểm chứng" bên dưới.)

## 4. WebRTC self-test của chính app — PASS [ĐO]

`adb shell am start -n com.livevoice.app/.MainActivity --es lv_selftest webrtc-loopback`
trên máy đã mở khoá: `CONNECTED setupMs=527`, `onData.calls=813`,
`sinkBlocks=808`, `bytesPerSec=97487 ≈ 96000`, PCM s16/48 kHz/mono,
`rawRms=248.3 peak=10341`, `drop=0`, `VERDICT PASS`. Nghĩa là luồng PCM từ
**cuộc gọi do chính LiveVoice thực hiện** (WebRTC) chạy tốt — khác với việc thu
tiếng của Telegram (app bên thứ ba).

## 5. Kết luận

- Không root, bootloader locked: **app thường không thu được tiếng cuộc gọi
  Telegram**. Đường `AudioPlaybackCapture` đã thử thật và trả toàn frame im lặng.
  AOSP chặn `REMOTE_SUBMIX/VOICE_CALL/VOICE_DOWNLINK/VOICE_UPLINK` với app thường;
  `CAPTURE_VOICE_COMMUNICATION_OUTPUT` là quyền `signature|privileged|role`.
- Các hướng còn lại, đã phân loại ở `telegram-capture.md`: UID shell/ADB/Shizuku
  thu một chiều (cần chạy lệnh thủ công, không đưa vào app được); inject bản dịch
  vào micro Telegram cần root/LSPosed ⇒ không khả thi ở máy này.
- Hướng thực tế: dùng **chính Telegram Web trên máy tính** làm nguồn âm thanh và
  thu loopback/output của PC (điều mà engine PC có thể làm), hoặc dùng luồng gọi
  WebRTC do LiveVoice tự tạo (`CallTranslation.kt`) thay vì đi thu app khác.

## Chưa kiểm chứng

- Giá trị `[mute]`/`[fine]` của micro LiveVoice **trong lúc** Telegram còn gọi —
  cuộc gọi kết thúc trước khi chuyển sang thử micro. Cần một lần gọi lại để đo.
- Nội dung lời nói thực tế của chiều downlink (chỉ có bằng chứng track active +
  MediaProjection trả im lặng).
