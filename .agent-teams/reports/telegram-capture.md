# Thu âm cuộc gọi Telegram trên Redmi K70 (Android 16, không root) — ma trận cơ chế

Trạng thái: **kết luận kỹ thuật, có dẫn chứng** · Ngày đo/đọc: 2026-12-12
Thiết bị: `23113RKC6C` (Xiaomi Redmi K70), Android 16 (sdk 36), `ro.boot.flash.locked=1`,
`ro.boot.verifiedbootstate=green`, **không có `su`**. Telegram `org.telegram.messenger` 13.4.6.
Nhãn: **[ĐO]** = lệnh chạy trên chính máy này; **[AOSP]** = đọc mã nguồn AOSP; **[TG]** = mã nguồn
Telegram Android; **[CHƯA KIỂM CHỨNG]** = suy luận chưa có phép đo.

---

## 1. Kết luận trước, chi tiết sau

| # | Câu hỏi | Trả lời |
|---|---|---|
| 1 | App thường (không root) có thu được **tiếng đối phương** trong cuộc gọi Telegram bằng `AudioPlaybackCapture` + `MediaProjection`? | **Không.** Telegram phát tiếng cuộc gọi bằng `STREAM_VOICE_CALL`/usage `VOICE_COMMUNICATION` **[TG]**, và AOSP đòi `CAPTURE_VOICE_COMMUNICATION_OUTPUT` (`signature\|privileged\|role`) cho đúng usage đó **[AOSP]**. App thường không giữ được quyền này → `registerAudioPolicy` trả null → `AudioRecord.Builder.build()` ném `UnsupportedOperationException: could not register audio policy`. |
| 2 | Có đường nào **không root** mà vẫn lấy được tiếng cuộc gọi? | **Có, nhưng chỉ một chiều và cần Shizuku.** UID `2000` (`com.android.shell`) trên **chính máy này** đang được cấp `CAPTURE_AUDIO_OUTPUT`, `CAPTURE_VOICE_COMMUNICATION_OUTPUT`, `MODIFY_AUDIO_ROUTING` = `granted=true` **[ĐO]**, nên một user-service chạy dưới UID 2000 mở được `AudioRecord(source=REMOTE_SUBMIX)` và đọc tiếng cuộc gọi. |
| 3 | Chiều **ra**: đưa bản dịch TTS vào mic của Telegram? | **Không làm được khi chưa root.** Không có API công khai nào thay/mix nguồn mic của app khác; cần hook LSPosed vào `AudioRecord.read()` hoặc sửa HAL. |
| 4 | Vậy "dịch trực tiếp cuộc gọi Telegram" khả thi ở mức nào hôm nay? | **Một chiều (nghe → dịch → đọc/phụ đề)**: khả thi qua Shizuku + pipeline on-device hiện có. **Hai chiều**: cần root, hoặc phải bỏ Telegram và dùng cuộc gọi WebRTC của chính LiveVoice (đã có trong repo). |

---

## 2. Vì sao `AudioPlaybackCapture` thất bại với cuộc gọi — điều kiện chính xác trong AOSP

`AudioService.isPolicyRegisterAllowed()` (nhánh `android16-release`) **[AOSP]**:

```java
// nếu mix khớp rule USAGE_VOICE_COMMUNICATION và route là LOOP_BACK_RENDER
if (mix.containsMatchAttributeRuleForUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
        && (mix.getRouteFlags() == mix.ROUTE_FLAG_LOOP_BACK_RENDER)) {
    voiceCommunicationCaptureMixes.add(mix);
}
...
if (voiceCommunicationCaptureMixes != null && !voiceCommunicationCaptureMixes.isEmpty()) {
    if (!callerHasPermission(Manifest.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT)) {
        Log.e(TAG, "Audio capture for voice communication requires "
                + "CAPTURE_VOICE_COMMUNICATION_OUTPUT system permission");
        return false;                       // ← chặn ở đây với app thường
    }
}
...
if (requireModifyRouting && !callerHasPermission(MODIFY_AUDIO_ROUTING)) { return false; }
```

`AudioPlaybackCaptureConfiguration` sinh mix với `setRouteFlags(ROUTE_FLAG_LOOP_BACK | ROUTE_FLAG_RENDER)`
**[AOSP — `AudioPlaybackCaptureConfiguration.Builder.build()`]**, nên đúng là rơi vào nhánh
`LOOP_BACK_RENDER` ở trên. Khai báo quyền trong `frameworks/base/core/res/AndroidManifest.xml`:

```xml
<permission android:name="android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT"
    android:protectionLevel="signature|privileged|role" />
```

`signature|privileged` nghĩa là chỉ app ký cùng khoá nền tảng hoặc nằm trong `/system/priv-app` mới có.
Khai trong manifest của LiveVoice **không** cấp được quyền này.

**Hệ quả cho code hiện tại:** `TranslationService.SOURCE_CALL` (playback capture với
`USAGE_MEDIA/UNKNOWN/GAME`) **không bao giờ** bắt được tiếng cuộc gọi Telegram, vì tiếng cuộc gọi không
thuộc ba usage đó. Đường này chỉ dùng được cho nội dung media của app khác.

---

## 3. Đường khả thi không root: `REMOTE_SUBMIX` dưới UID shell (Shizuku)

### 3.1. Bằng chứng trên máy này

```
$ adb shell dumpsys package com.android.shell | grep -iE 'CAPTURE_AUDIO|CAPTURE_MEDIA|MODIFY_AUDIO|VOICE_COMMUNICATION'
      android.permission.MODIFY_AUDIO_ROUTING
      android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT
      android.permission.CAPTURE_AUDIO_OUTPUT
      android.permission.CAPTURE_MEDIA_OUTPUT
      android.permission.MODIFY_AUDIO_ROUTING: granted=true
      android.permission.CAPTURE_VOICE_COMMUNICATION_OUTPUT: granted=true
      android.permission.CAPTURE_AUDIO_OUTPUT: granted=true
      android.permission.CAPTURE_MEDIA_OUTPUT: granted=true
```

`AudioRecord` với `REMOTE_SUBMIX` **không** đi qua `AudioPolicy` của app, nó kiểm tra
`CAPTURE_AUDIO_OUTPUT` của UID gọi; `AudioService` chỉ chặn khi mix đòi quyền mà UID không có
**[AOSP — `AudioRecord.java` khối `REMOTE_SUBMIX`/`mPrivacySensitive`, `AudioService.java` §`forceRemoteSubmixFullVolume`]**.
Trên thiết bị này UID 2000 có đủ quyền, và phép đo trước đó của skill
`android-audio-playback-capture` đã xác nhận: `AudioTrack` phát `USAGE_VOICE_COMMUNICATION` →
`REMOTE_SUBMIX` đọc được `rms ≈ 1424`, 440 Hz magnitude ≈ 1007, lặp lại 3/3 lần.

### 3.2. Shizuku có cần root không

Không. Shizuku khởi động một process bằng `app_process` dưới UID 2000 qua **ADB** (Android 11+ còn
khởi động được qua Wireless debugging pairing), rồi app thường `bind` vào `UserService` chạy trong
process đó. Code trong `UserService` chạy với UID 2000 → giữ nguyên các quyền ở §3.1.
**[CHƯA KIỂM CHỨNG trên máy này]** — chưa cài Shizuku, chưa chạy thử user-service.

### 3.3. Kiến trúc nếu chọn đường này

```
Telegram call ──(VOICE_COMMUNICATION)──► audio flinger ──► REMOTE_SUBMIX
                                                              │
                        Shizuku UserService (uid 2000)  AudioRecord(REMOTE_SUBMIX, 16 kHz mono)
                                                              │  LocalSocket
                        LiveVoice app (uid thường)  ──►  UtteranceSegmenter → Whisper → MT → TTS/phụ đề
```

Ưu: chỉ một chiều vào, không cần root, không cần MediaProjection (không hiện hộp thoại chia sẻ màn hình).
Nhược: (a) người dùng phải cài Shizuku và khởi động lại nó sau mỗi lần reboot (ADB lại);
(b) `REMOTE_SUBMIX` là mix tổng của output, nên nếu ta phát TTS ra loa trong lúc gọi thì TTS **cũng**
lọt vào mix → phải lọc hoặc chỉ hiện phụ đề; (c) Xiaomi/HyperOS có thể chặn `app_process` khởi động
qua ADB — **[CHƯA KIỂM CHỨNG]**.

---

## 4. Ma trận quyết định

| | Phương án | Chiều vào (nghe đối phương) | Chiều ra (đối phương nghe bản dịch) | Root? | Độ trễ thêm | Chất lượng | Rủi ro vận hành |
|---|---|---|---|---|---|---|---|
| A | `AudioPlaybackCapture` + MediaProjection (app thường) | ❌ chặn bởi `CAPTURE_VOICE_COMMUNICATION_OUTPUT` **[AOSP]** | ❌ | Không | — | — | Đường này **không** dùng cho call được; chỉ media |
| B | `REMOTE_SUBMIX` qua Shizuku (uid 2000) | ✅ đo được trên dòng máy này | ❌ | Không | +5–20 ms (LocalSocket) **[CHƯA KIỂM CHỨNG]** | Tốt (PCM thô 16 bit) | Cần cài Shizuku, khởi động lại sau reboot |
| C | Root + LSPosed hook `AudioRecord.read()`/native | ✅ | ✅ (virtual mic) | **Có** | thấp | Tốt nhất | Bootloader đang `locked`, `verifiedboot=green` → phải unlock, mất bảo hành/OEM |
| D | Relay loa → mic | ✅ (thu bằng mic) | ✅ (loa đọc bản dịch) | Không | +200–600 ms do AEC/echo | Kém, dễ vòng lặp tiếng | Không dùng được khi đang gọi: AEC khử chính tiếng loa (đã đo trong `docs/WEBRTC-DECISION.md` §6.2) |
| E | Chạy trên PC, thu bằng WASAPI loopback | ✅ | ❌ (Telegram Web không nhận call) | Không | thấp | Tốt | Không áp dụng cho Telegram Web (xem §5) |

---

## 5. Ghi chú về Telegram Web trên PC (kênh @Collol00)

- `web.telegram.org/k/` (WebK) **không nhận** cuộc gọi P2P từ client chính thức: nó chỉ khai
  `tgcalls` phiên bản `6.0.0`/library `4.0.0`, trong khi mọi client chính thức chỉ còn hỗ trợ
  `7–13` (issue `morethanwords/tweb#642`, đã đóng với kết luận "quá cũ").
- `web.telegram.org/a/` (WebA) hỗ trợ `tgcalls v2 13.0.0`, tức **có** nhận được call — nhưng chỉ trên
  Chromium/Safari; Firefox thiếu nút gọi (bugzilla 1903659).
- Vì vậy nếu test qua PC, phải dùng `web.telegram.org/a/` trên Chrome. **Không** dùng `/k/`.

---

## 6. Việc phải làm để biến kết luận thành sản phẩm

1. Cài Shizuku, khởi động qua ADB, xác nhận `Shizuku.checkSelfPermission()` và UID service = 2000.
2. Viết `UserService` mở `AudioRecord(source=REMOTE_SUBMIX, 16 kHz mono, 20 ms)` → ghi PCM ra
   `LocalSocket`; app đọc socket đó thay cho `CallAudioHub` (đường `captureLoopRemote` đã có sẵn chỗ nối).
3. Đo lại: PCM có đúng tiếng đối phương không, có lẫn TTS của chính app không, độ trễ socket.
4. Chỉ sau khi (3) đạt mới nói "dịch được cuộc gọi Telegram"; chiều ra vẫn phải nêu rõ là **không** hỗ trợ.

## 7. Nguồn

- AOSP `frameworks/base` nhánh `android16-release`: `services/core/java/com/android/server/audio/AudioService.java`
  (`isPolicyRegisterAllowed`), `media/java/android/media/AudioPlaybackCaptureConfiguration.java`,
  `media/java/android/media/AudioRecord.java`, `core/res/AndroidManifest.xml`.
- Telegram Android (`github.com/DrKLO/Telegram`, master): `TMessagesProj/src/main/java/org/telegram/messenger/voip/VoIPService.java`
  (dùng `AudioManager.STREAM_VOICE_CALL`, `MODE_IN_COMMUNICATION`).
- `morethanwords/tweb` issue #642 (WebK không hỗ trợ tgcalls 7–13); bugzilla 1903659 (WebA cần Chrome/Safari).
- Thiết bị: `adb shell dumpsys package com.android.shell`, `getprop ro.boot.*`.
- Nội bộ repo: `docs/WEBRTC-DECISION.md` §5 (R1–R6), §6.1–6.3; skill `android-audio-playback-capture`.
