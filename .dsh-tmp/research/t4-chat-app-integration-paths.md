# t4 — Các con đường chạy LiveVoice song song với app trò chuyện (Zalo / Messenger / Telegram / Viber)

> Phạm vi: Android (LiveVoice hiện chỉ có bản Android). Mọi kết luận dưới đây gắn với
> bằng chứng cụ thể: mã nguồn AOSP, `android.jar` API 36 trên máy này, và mã LiveVoice trong repo.
> Ngày khảo sát: 2026-12-09. Người thực hiện: chatapp-scout (task t4).

## 0. TL;DR — 6 đường, xếp theo "làm được ngay"

| # | Đường | Làm được gì khi **chưa root** | Điều kiện tiên quyết | Chặn cứng (cần root / system) |
|---|---|---|---|---|
| **a** | Overlay + Accessibility đọc chữ | Dịch **chữ** đang hiện trên màn hình app chat, hiện phụ đề nổi trên app đó | Quyền `SYSTEM_ALERT_WINDOW`; user bật Accessibility service trong Settings; app chat phải expose text node | Không đọc được text nếu app vẽ bằng canvas/RN không có node; không lấy được **âm thanh** cuộc gọi |
| **a'** | Overlay + `AudioPlaybackCapture` (MediaProjection) | Dịch **audio media** (tin nhắn thoại, video, voice note) của app chat | User bấm đồng ý chia sẻ màn hình **mỗi phiên**; app kia không opt-out; usage ∈ {UNKNOWN, MEDIA, GAME} | **Không** lấy được `USAGE_VOICE_COMMUNICATION` → cuộc gọi VoIP bị loại |
| **a''** | Overlay + Shizuku (`REMOTE_SUBMIX`, uid 2000) | Lấy được cả `USAGE_VOICE_COMMUNICATION` (**đã đo 3/3 trên K70**, chưa e2e với Zalo thật) | Cài Shizuku + bật wireless debugging (1 lần/boot) | Vẫn **không bơm** PCM vào mic app khác; Shizuku là "root nhẹ" về mặt tin cậy, không phải API công khai |
| **b** | IME (bàn phím) dịch trước khi gửi | Dịch **chữ mình sắp gửi**, chèn lại vào ô soạn của Zalo/Messenger/Telegram/Viber | User bật + chọn bàn phím LiveVoice | Không đọc được tin người kia, không thấy audio, không bấm được nút Send tuỳ biến của app |
| **c** | Share-intent / `ACTION_PROCESS_TEXT` | Gửi text sang LiveVoice để dịch; hoặc dịch đoạn bôi đen qua menu chọn văn bản | Không (chỉ cần activity có intent-filter) | Chỉ **một chiều**, do user khởi phát; không tự động, không realtime |
| **d** | Notification listener | Dịch tin nhắn **đến** trong notification; trả lời qua `RemoteInput` | User cấp "Notification access" | Nội dung bị cắt/không có lịch sử; OTP bị redact (Android 15+); app không có reply action thì không trả lời được |
| **e** | Screen capture + OCR | Dịch chữ **bất kỳ** thứ gì hiện trên màn hình, kể cả app không expose node | MediaProjection (đồng ý mỗi phiên) **hoặc** a11y `takeScreenshot` (333 ms/lần) | Cửa sổ `FLAG_SECURE` → ảnh đen (`ERROR_TAKE_SCREENSHOT_SECURE_WINDOW`); OCR trễ 300 ms–1 s |
| **f** | VoIP riêng của LiveVoice | Dịch **hai chiều, realtime, kiểm soát 100%** — nhưng chỉ trong cuộc gọi của chính LiveVoice | Server/SFU + WebRTC; hoặc `ConnectionService` self-managed để hiện trong UI gọi | Không chen được vào cuộc gọi Zalo/Messenger/Telegram/Viber |

**Câu chốt:** *chạy "cùng app" thì làm được ngay bằng overlay/a11y/IME/share/notification; "chèn audio vào cuộc gọi của app khác" thì không có API công khai nào — chỉ root (hook `AudioRecord`) hoặc HAL.*

---

## 1. Hai thứ khác nhau, đừng gộp

Task yêu cầu phân biệt rõ:

1. **Chạy cùng app (co-exist)** — LiveVoice hiện diện *bên cạnh* app chat: cửa sổ nổi, bàn phím, notification, share target. App chat không biết và không cần biết. **Không cần root**, chỉ cần quyền người dùng cấp.
2. **Chèn audio vào cuộc gọi của app khác (inject)** — PCM tiếng Việt đã dịch phải trở thành "micro" của Zalo/Messenger. Đây là thứ **không có API công khai**, và là ranh giới root.

Chiều ngược lại — **lấy audio cuộc gọi ra (capture)** — nằm giữa hai thứ trên: không cần root nếu dùng Shizuku/`REMOTE_SUBMIX` (đã đo), nhưng không phải đường chính thức.

---

## 2. Nền tảng: những gì đã kiểm chứng bằng bằng chứng gốc

### 2.1. `AudioPlaybackCapture` chỉ lấy được 3 usage

`frameworks/base/media/java/android/media/AudioPlaybackCaptureConfiguration.java:34-53` (AOSP master, tải về máy):

```
34:  *  When capturing audio signals played by other apps (and yours),
38:  *  <li> the usage value MUST be {@link AudioAttributes#USAGE_UNKNOWN} or
39:  *       {@link AudioAttributes#USAGE_GAME}
40:  *       or {@link AudioAttributes#USAGE_MEDIA}. All other usages CAN NOT be captured. </li>
41:  *  <li> AND the capture policy ... is {@link AudioAttributes#ALLOW_CAPTURE_BY_ALL}, whichever is the most strict. </li>
44:  *  <li> AND their app attribute allowAudioPlaybackCapture in their manifest MUST either be: "true"
47:  *       <li> not set, and their {@code targetSdkVersion} MUST be equal to or greater than Q ...
51:  *  <li> AND their apps MUST be in the same user profile as your app
```

Và `AudioAttributes.java:129-134`: `USAGE_VOICE_COMMUNICATION = 2` là *"voice communications, such as telephony or VoIP"*.

→ **Cuộc gọi VoIP (Zalo/Messenger/Telegram/Viber) dùng `USAGE_VOICE_COMMUNICATION` ⇒ `AudioPlaybackCapture` không bao giờ lấy được.** Đây là lý do gốc, không phải "app chặn".

Hệ quả trực tiếp lên mã hiện tại: `android/app/src/main/java/com/livevoice/app/TranslationService.kt:820-894` (`openPlaybackRecord`) có nhánh dự phòng thứ 2 thêm `USAGE_VOICE_COMMUNICATION` (dòng 830-834) với comment "chỉ dùng được khi máy cấp `CAPTURE_VOICE_COMMUNICATION_OUTPUT` (máy thường không có)". Theo AOSP ở trên, usage đó **không thể** được capture bởi bất kỳ app thường nào — nhánh này chỉ tốn thời gian khởi tạo rồi thất bại. Nên ghi nhận là **dead path**, không phải phương án dự phòng.

### 2.2. Quyền hệ thống: mức bảo vệ thật

`frameworks/base/core/res/AndroidManifest.xml` (AOSP master, tải về máy):

| Dòng | Quyền | protectionLevel | Ghi chú của AOSP |
|---|---|---|---|
| 6503-6508 | `CAPTURE_AUDIO_OUTPUT` | `signature\|privileged\|role` | *"Not for use by third-party applications."* |
| 6541-6544 | `CAPTURE_VOICE_COMMUNICATION_OUTPUT` | `signature\|privileged\|role` | *"Not for use by third-party applications."* |
| 6576-6580 | `MODIFY_AUDIO_ROUTING` | `signature\|privileged\|role` | *"Not for use by third-party applications."* |
| 4444-4450 | `SYSTEM_ALERT_WINDOW` | `signature\|setup\|appop\|installer\|pre23\|development` | user duyệt qua `ACTION_MANAGE_OVERLAY_PERMISSION`, kiểm bằng `Settings.canDrawOverlays()` |
| 5486-5491 | `BIND_ACCESSIBILITY_SERVICE` | `signature` | *"Must be required by an AccessibilityService, to ensure that only the system can bind to it."* |
| 7291-7297 | `BIND_NOTIFICATION_LISTENER_SERVICE` | `signature` | tương tự |
| 5466-5471 | `BIND_INPUT_METHOD` | `signature` | tương tự |
| 3122-3136 | `BIND_TELECOM_CONNECTION_SERVICE` | `signature\|privileged` | `BIND_CONNECTION_SERVICE` (cũ) đã deprecated |

**Đọc đúng chỗ này rất quan trọng:** `BIND_*` là `signature` **không** có nghĩa "app thường không làm được Accessibility/IME/Notification listener". Đó là quyền mà **bên bind** (system) phải giữ; app ta chỉ *khai báo* `android:permission="android.permission.BIND_..."` trên service của mình để chặn app khác bind. Cổng thật sự là **người dùng bật trong Settings** (`Settings.ACTION_ACCESSIBILITY_SETTINGS`, `ACTION_NOTIFICATION_LISTENER_SETTINGS`, `ACTION_INPUT_METHOD_SETTINGS` — đều xác nhận có trong `android.jar` API 36).

Còn `CAPTURE_AUDIO_OUTPUT` / `CAPTURE_VOICE_COMMUNICATION_OUTPUT` / `MODIFY_AUDIO_ROUTING` là **quyền ta phải giữ** để gọi API — app thường không xin được. Đó là ranh giới root/system thật.

### 2.3. Không có "virtual microphone" công khai

- `android.media.MediaRecorder.AudioSource` (API 36) chỉ có `MIC, VOICE_CALL, VOICE_DOWNLINK, VOICE_UPLINK, VOICE_COMMUNICATION, VOICE_RECOGNITION, VOICE_PERFORMANCE, CAMCORDER, REMOTE_SUBMIX, UNPROCESSED, DEFAULT` — **không có nguồn nào để ta "phát" PCM cho app khác đọc**.
- `AudioRecord.Builder` chỉ có `setAudioSource` / `setAudioPlaybackCaptureConfig` — không có API ghi vào input path.
- `docs/research/GAMETURBO-VOICE-CHANGER.md:20` kết luận cùng điều: *"Đường thật để đưa bản dịch vào mic của Meet/Zalo/Messenger? **Hook `AudioRecord` trong app đích (root + LSPosed)**, hoặc chèn ở HAL (ROM/Magisk). Không có API công khai nào làm được việc này"* — và đã đối chiếu AOSP + PhantomMic/GlassMic.

### 2.4. Mic thứ hai trong lúc gọi: bị silence

`AudioRecordingConfiguration.isClientSilenced()` tồn tại trong `android.jar` API 36 (cùng `AudioManager.getActiveRecordingConfigurations()`). Đây là API để **phát hiện** mình có bị hệ thống bóp im lặng khi app khác (cuộc gọi) đang giữ mic. Chưa đo trên K70 → xem §9 câu hỏi mở. Nếu bị silence thì đường "để loa ngoài rồi thu bằng mic" **chết ngay trong lúc đang gọi**, chỉ còn giá trị khi gọi qua loa ngoài của máy khác.

### 2.5. LiveVoice hiện có gì

`android/app/src/main/AndroidManifest.xml:4-25`: chỉ có `INTERNET`, `RECORD_AUDIO`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `POST_NOTIFICATIONS`, `SYSTEM_ALERT_WINDOW`. **Chưa có** service Accessibility, IME, Notification listener, share target nào.

`android/app/src/main/java/com/livevoice/app/OverlayService.kt:118-129` và `:536-542`: overlay đã đúng chuẩn `TYPE_APPLICATION_OVERLAY` (fallback `TYPE_PHONE` < API 26), `FLAG_NOT_FOCUSABLE | FLAG_LAYOUT_NO_LIMITS | FLAG_SECURE`, `PixelFormat.TRANSLUCENT`. Đây là **hạ tầng hiển thị dùng lại được cho mọi đường bên dưới** — chỉ thiếu nguồn chữ.

`android/app/src/main/java/com/livevoice/app/AudioPlayer.kt:70-73`: TTS phát ra bằng `USAGE_MEDIA` + `CONTENT_TYPE_SPEECH` → **sẽ bị chính `AudioPlaybackCapture` của mình thu lại** nếu không `excludeUid(getUid())`. Đây là lý do kỹ thuật cho "vòng lặp tự dịch lời mình" mà `AndroidTts.kt:257` đã cảnh báo.

`android/app/src/main/java/com/livevoice/app/SummaryScreens.kt:152,233,592`: đã dùng `Intent.ACTION_SEND` để **xuất** bản ghi — tức chiều "LiveVoice → app chat" đã có; chiều ngược lại (app chat → LiveVoice) chưa có.

---

## 3. (a) Overlay đọc và dịch phụ đề

### 3.1. Cơ chế
Hai lớp tách rời:
- **Lấy chữ**: `AccessibilityService.onAccessibilityEvent` → `getRootInActiveWindow()` → duyệt `AccessibilityNodeInfo.getText()` / `findAccessibilityNodeInfosByText()`; cần `android:canRetrieveWindowContent="true"` và (để thấy nhiều cửa sổ) `FLAG_RETRIEVE_INTERACTIVE_WINDOWS` (xác nhận có trong `AccessibilityServiceInfo` API 36).
- **Hiện chữ**: overlay sẵn có (`OverlayService.kt`), thêm một cửa sổ "phụ đề" thứ hai dưới bubble.

### 3.2. Điều kiện tiên quyết
| Điều kiện | Cách kiểm | Ghi chú |
|---|---|---|
| Quyền vẽ đè | `Settings.canDrawOverlays(ctx)` | mở bằng `ACTION_MANAGE_OVERLAY_PERMISSION`; Android 11+ mở **danh sách tất cả app**, phải chỉ user bấm tên LiveVoice |
| Accessibility bật | `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` chứa component | mở bằng `ACTION_ACCESSIBILITY_SETTINGS`; user phải tự bật (không có API bật hộ) |
| App chat expose text | thử `uiautomator dump` / `android_ui_tree` khi đang mở Zalo | **Chưa kiểm chứng trên 4 app** — xem §9 |
| Không bị `FLAG_SECURE` | ảnh chụp màn hình | `FLAG_SECURE` **không** chặn a11y đọc text, chỉ chặn ảnh — nên a11y vẫn hơn OCR ở điểm này |

### 3.3. Giới hạn khi chưa root
- Không có API "subscribe tin nhắn mới của app X". Chỉ có event `TYPE_WINDOW_CONTENT_CHANGED` / `TYPE_VIEW_TEXT_CHANGED` → phải **poll/parse cây view**, dễ vỡ khi app đổi layout.
- App dùng React Native / Flutter / Compose không set semantics → cây a11y **rỗng text** (chỉ còn 1 node không nhãn). Messenger là React Native; mức expose của Zalo/Telegram/Viber chưa đo.
- Không phân biệt được "tin của mình" vs "tin người kia" một cách chắc chắn nếu không đọc được cấu trúc (thường dựa vào vị trí/bounds hoặc resource-id — giòn).
- Không dịch được **âm thanh** — đây chỉ là đường chữ.

### 3.4. Rủi ro chính sách
Google Play hạn chế dùng Accessibility API cho mục đích không phải trợ năng; app dịch "đọc màn hình app khác" thường phải phát hành ngoài Play (APK trực tiếp) hoặc chấp nhận rủi ro bị gỡ. Cần nêu trong phần rủi ro của bản tổng hợp.

---

## 4. (a') Audio chiều INTO — ba tầng, khác nhau hoàn toàn

Đây là phần dễ kết luận sai nhất, nên tách theo tầng.

| Tier | Cách | Cần | Lấy được gì | Không lấy được gì |
|---|---|---|---|---|
| **0** | MediaProjection + `AudioPlaybackCapture` (đang có trong `TranslationService.openPlaybackRecord`) | user đồng ý chia sẻ màn hình **mỗi phiên**; `allowAudioPlaybackCapture` của app kia; usage ∈ {UNKNOWN, MEDIA, GAME} | voice note, video, tin nhắn thoại, nội dung media | **cuộc gọi VoIP** (`USAGE_VOICE_COMMUNICATION`) |
| **1** | Shizuku user-service (uid 2000) + `AudioRecord(REMOTE_SUBMIX)` | cài Shizuku, bật wireless debugging 1 lần/boot | **đã đo được `USAGE_VOICE_COMMUNICATION` 3/3** (`docs/research/GAMETURBO-VOICE-CHANGER.md:262-287`): rms 1424.4/1424.4/1663.9, biên độ 440 Hz 1007/1007/1052 — không cần hộp thoại MediaProjection, không phụ thuộc app opt-out | **chưa e2e với Zalo thật**; `MEDIA` lại không ổn định trong probe (0.0 / 545.3 / 0.0) — chưa giải thích được |
| **2** | Hook `AudioRecord` trong app đích (LSPosed) hoặc vá HAL | **root** + unlock bootloader | mọi thứ, kể cả chiều OUT | — |

Ghi chú kỹ thuật cho tier 1: `REMOTE_SUBMIX` chạy được vì **uid 2000 (shell) giữ `CAPTURE_AUDIO_OUTPUT`/`MODIFY_AUDIO_ROUTING`** — xem `GAMETURBO-VOICE-CHANGER.md:133-138`; app ta (uid 10312) không có `CAPTURE_VOICE_COMMUNICATION_OUTPUT`. Vì vậy tier 1 là "mượn quyền shell", **không phải API công khai**, và là quyết định sản phẩm (bắt user cài Shizuku + ADB) chứ không phải kỹ thuật thuần.

### 4.1. Probe không cần root để biết app nào capture được
`AudioManager.getActivePlaybackConfigurations()` → `AudioPlaybackConfiguration.getAudioAttributes()` → `getUsage()` + `getAllowedCapturePolicy()` (cả hai đã xác nhận trong `android.jar` API 36; `AudioAttributes.getAllowedCapturePolicy()` map `ALLOW_CAPTURE_BY_NONE` ↔ `FLAG_NO_MEDIA_PROJECTION|FLAG_NO_SYSTEM_CAPTURE`, `AudioAttributes.java:740-748`).

→ Trước khi hứa "dịch được voice note của Zalo", LiveVoice có thể **đo tại chỗ**: đang phát voice note → đọc usage + policy → nếu usage = MEDIA và policy = ALLOW_CAPTURE_BY_ALL thì mới bật nút "dịch". Đây là cách biến giả định thành tính năng tự kiểm.

---

## 5. (b) Bàn phím IME dịch trước khi gửi

### 5.1. Cơ chế
`InputMethodService` (API công khai) → `getCurrentInputConnection()` → `InputConnection.getTextBeforeCursor()` đọc chữ đang soạn → dịch → `InputConnection.setComposingText()` (xem trước) hoặc `commitText()` (chốt) → `performEditorAction(EditorInfo.IME_ACTION_SEND)` nếu app khai báo.

Đã xác nhận trong `android.jar` API 36: `InputMethodService.getCurrentInputConnection()`, `getCurrentInputEditorInfo()`, `onStartInput(EditorInfo, boolean)`; `InputConnection.commitText(CharSequence,int)`, `setComposingText`, `deleteSurroundingText`, `getSelectedText(int)`, `performEditorAction(int)`, `sendKeyEvent(KeyEvent)`.

### 5.2. Điều kiện tiên quyết
| Điều kiện | Cách |
|---|---|
| Khai báo IME | `<service android:permission="android.permission.BIND_INPUT_METHOD">` + `meta-data android:name="android.view.im"` + `input-method` XML |
| User bật | `ACTION_INPUT_METHOD_SETTINGS` (bật trong danh sách) |
| User chọn | `InputMethodManager.showInputMethodPicker()` — **không thể tự chọn hộ** |
| Ô soạn là `EditText` chuẩn | Zalo/Messenger/Telegram/Viber đều dùng `EditText` con → OK; nhưng **chưa kiểm chứng từng app** |

### 5.3. Giới hạn khi chưa root
- **Không đọc được tin người kia** — IME chỉ thấy ô soạn của mình. (Muốn dịch tin đến: dùng (a) hoặc (d).)
- **Không thấy audio**, không liên quan cuộc gọi.
- Không bấm được **nút Send tuỳ biến** của app (Telegram/Zalo vẽ nút riêng, không phải `EditorInfo` action) → kết thúc ở "chèn bản dịch", user tự bấm gửi. Trải nghiệm vẫn tốt: 1 chạm.
- Một số app chặn IME đọc text (`EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING`, hoặc set `inputType` đặc biệt) → phải test.
- Không chạy nền: IME chỉ sống khi là bàn phím đang chọn.

### 5.4. Vì sao đường này đáng làm
Nó là đường **duy nhất** dịch *chiều ra* (người dùng nói/viết tiếng Việt → gửi tiếng Anh) mà không cần root, không cần quyền đặc biệt, không cần MediaProjection. Và nó bổ trợ tự nhiên cho (a)/(d) (chiều vào).

---

## 6. (c) Share-intent gửi tin sang app dịch

### 6.1. Hai biến thể
| Biến thể | Action | Ai khởi phát | Chiều |
|---|---|---|---|
| Gửi sang LiveVoice | `Intent.ACTION_SEND` + `EXTRA_TEXT` (đã xác nhận API 36) | user bấm "Chia sẻ" trong app chat | chat → LiveVoice |
| Dịch đoạn bôi đen | `Intent.ACTION_PROCESS_TEXT` + `EXTRA_PROCESS_TEXT` + `EXTRA_PROCESS_TEXT_READONLY` | user bôi đen tin nhắn → menu chọn văn bản của Android | chat → LiveVoice → trả text về |

`ACTION_PROCESS_TEXT` là đường **rẻ nhất** để dịch tin của người kia: Android tự thêm activity `PROCESS_TEXT` vào floating toolbar của `TextView`. Không quyền, không service, không pin.

### 6.2. Điều kiện tiên quyết
- Activity `exported="true"` với `intent-filter`: `action.PROCESS_TEXT` + `category.DEFAULT` + `data mimeType="text/plain"`; và `ACTION_SEND` + `text/plain`.
- App chat phải dùng selection toolbar chuẩn. **Telegram/Zalo có menu chọn tuỳ biến** → có thể không hiện `PROCESS_TEXT`; **chưa kiểm chứng**.

### 6.3. Giới hạn khi chưa root
- Hoàn toàn **do user khởi phát**, không realtime, không tự động.
- Không có lịch sử, không có ngữ cảnh hội thoại (chỉ 1 đoạn text).
- Không liên quan audio.

### 6.4. Đánh giá
Đây là đường **bổ trợ**, không phải đường chính. Nhưng chi phí gần bằng 0 (1 activity + 2 intent-filter) và giải quyết đúng ca "tôi muốn dịch tin này ngay" — nên đưa vào như tính năng nhỏ, không phải trụ cột.

---

## 7. (d) Notification listener

### 7.1. Cơ chế
`NotificationListenerService.onNotificationPosted(StatusBarNotification)` → `getNotification()` → `extras.getCharSequence(Notification.EXTRA_TEXT)` / `EXTRA_TITLE` / `EXTRA_MESSAGES` (`Notification.MessagingStyle`), `CATEGORY_MESSAGE` = `"msg"`. Đã xác nhận tất cả trong `android.jar` API 36.

Trả lời: duyệt `notification.actions`, tìm action có `getRemoteInputs()` khác null, rồi `RemoteInput.addResultsToIntent(remoteInputs, intent, bundle)` + `action.actionIntent.send()`. Đã xác nhận `Notification.Action.getRemoteInputs()`, `getActionIntent()`, `RemoteInput.addResultsToIntent(...)`.

### 7.2. Điều kiện tiên quyết
| Điều kiện | Cách |
|---|---|
| Service khai báo | `android:permission="android.permission.BIND_NOTIFICATION_LISTENER_SERVICE"` + `intent-filter action.NOTIFICATION_LISTENER` |
| User cấp | `ACTION_NOTIFICATION_LISTENER_SETTINGS` (không có API xin hộ) |
| App chat post notification kiểu messaging | Zalo/Messenger/Telegram/Viber đều có, nhưng **nội dung có thể bị gộp** ("3 tin nhắn mới") |
| Có reply action | chỉ khi app khai báo `RemoteInput` trong notification |

### 7.3. Giới hạn khi chưa root
- Chỉ thấy **notification**, không thấy lịch sử, không thấy tin đã đọc khi notification bị clear.
- Nội dung bị **cắt ngắn** (`EXTRA_TEXT` thường 1 dòng), nhiều app chỉ ghi "Bạn có tin nhắn mới".
- **Android 15+ redact notification chứa OTP** với listener — không đọc được (đúng thiết kế bảo mật).
- Trả lời qua `RemoteInput` phụ thuộc app; nếu app không có reply action → không gửi được gì (không thể "giả lập" gửi).
- Không liên quan audio.

### 7.4. Đánh giá
Rẻ, hợp pháp, nhưng **chất lượng dữ liệu kém** (1 dòng, không ngữ cảnh). Dùng làm "kênh phụ" để biết có tin mới rồi chuyển sang (a)/(e) đọc đầy đủ.

---

## 8. (e) Screen capture + OCR

### 8.1. Hai cách lấy ảnh, điều kiện khác nhau

| Cách | API | Điều kiện | Nhịp | Chặn |
|---|---|---|---|---|
| MediaProjection | `MediaProjectionManager.createScreenCaptureIntent()` → `getMediaProjection(resultCode, data)` → `VirtualDisplay` + `ImageReader` | user đồng ý **mỗi phiên**; Android 14+ bắt đăng ký `MediaProjection.Callback` trước khi dùng | tuỳ ta (1–5 fps) | cửa sổ `FLAG_SECURE` → đen |
| Accessibility screenshot | `AccessibilityService.takeScreenshot(int, Executor, TakeScreenshotCallback)` / `takeScreenshotOfWindow(...)` | service khai báo `android:canTakeScreenshot="true"` | **tối thiểu 333 ms** (`AccessibilityService.java:788`: `ACCESSIBILITY_TAKE_SCREENSHOT_REQUEST_INTERVAL_TIMES_MS = 333`) | `ERROR_TAKE_SCREENSHOT_SECURE_WINDOW = 6` |

Android 15+ thêm `MediaProjectionConfig.createConfigForUserChoice()` / `createConfigForDefaultDisplay()` (đã xác nhận API 36) → user có thể chọn **một app** thay vì cả màn hình. Đây là điểm cần nêu: nếu user chọn "chỉ Zalo" thì LiveVoice chỉ thấy Zalo — tốt cho privacy, nhưng overlay của chính LiveVoice có thể không nằm trong ảnh (mà ta không cần).

### 8.2. Điều kiện tiên quyết & giới hạn
- OCR cần model trên máy. **Đính chính (t6 E2):** LiveVoice **không** cấm third-party dependency — `android/app/build.gradle.kts` dùng Compose/okhttp/onnxruntime và vendor `third_party/whisper.cpp`; quy tắc "不用第三方依赖" là của **Cicada** (`.dsh-tmp/research/docs_android-plan.md:33`), không áp cho repo này. Ràng buộc thật chỉ là **kích thước APK + thêm runtime** (hiện có whisper.cpp/ORT — **chưa có OCR engine**). → chi phí: thêm một runtime OCR (Tesseract/PaddleOCR/ONNX model) và tăng APK.
- Trễ: 333 ms (a11y) hoặc 1 frame MediaProjection + OCR 100–500 ms → phụ đề chậm 0.5–1.5 s so với hội thoại. Với chat (không phải speech) thì chấp nhận được.
- `FLAG_SECURE`: Telegram "Secret Chat", một số màn hình ngân hàng, và **chính overlay LiveVoice** (`OverlayService.kt:123` đặt `FLAG_SECURE`) → ảnh sẽ có lỗ đen ở chỗ overlay. Nếu chụp để OCR thì phải tạm bỏ `FLAG_SECURE` hoặc chụp `takeScreenshotOfWindow` (bỏ qua overlay của chính mình — `AccessibilityService.java:2747-2752` nói rõ mục đích này).
- Không lấy được audio.

### 8.3. Khi nào OCR là đường duy nhất
Khi app chat vẽ text bằng canvas/RN/Flutter không expose a11y node, hoặc khi user đang xem **ảnh/sticker chứa chữ**. Đó là lúc (a) thất bại và (e) là lưới an toàn.

---

## 9. (f) VoIP riêng của dự án

### 9.1. Vì sao đây là đường duy nhất "đúng"
Trong cuộc gọi của **chính LiveVoice**, ta kiểm soát cả hai chiều PCM → dịch realtime, TTS, hiển thị song ngữ, không phụ thuộc app nào, không cần quyền đặc biệt ngoài `RECORD_AUDIO` + mạng.

### 9.2. Điều kiện tiên quyết
| Thành phần | Ghi chú |
|---|---|
| WebRTC (hoặc SFU) | **Đính chính (t6 E2):** repo **không** cấm third-party dependency (quy tắc đó là của Cicada, `docs_android-plan.md:33`). Ràng buộc thật: kéo WebRTC/SFU vào là thay đổi kiến trúc lớn + tăng APK + cần signaling — quyết định kiến trúc, không phải bị cấm |
| Server/SFU + TURN | chi phí hạ tầng; hiện `server/` chỉ là Worker cho site/share |
| (tuỳ chọn) `ConnectionService` self-managed + `PhoneAccount` | để cuộc gọi LiveVoice hiện trong UI gọi của hệ thống; khai báo `android:permission="android.permission.BIND_TELECOM_CONNECTION_SERVICE"` trên service (system bind, ta không cần giữ quyền) |

### 9.3. Cái KHÔNG làm được
- **Không chen vào cuộc gọi Zalo/Messenger/Telegram/Viber.** Không có API. Kể cả `InCallService` cũng chỉ phục vụ cuộc gọi đi qua **telecom** (SIM hoặc app dùng `ConnectionService`), không thấy OTT VoIP — đúng như `GAMETURBO-VOICE-CHANGER.md:223-226` đã ghi nhận với `InCallAiServiceImpl` của Xiaomi.
- Không "mời" được người đang gọi Zalo vào phòng LiveVoice (trừ khi cả hai bên cài app).

### 9.4. Biến thể "bot tham gia cuộc gọi"
Một số sản phẩm (Otter, Fireflies) chèn bot vào **Meet/Zoom/Teams** qua API/SDK của nền tảng đó. Zalo/Messenger/Telegram/Viber **không có** SDK cho bot tham gia cuộc gọi → không khả thi. Cần nêu rõ để loại bỏ kỳ vọng.

---

## 10. Ma trận app × đường (mức tin cậy)

| | Zalo | Messenger | Telegram | Viber |
|---|---|---|---|---|
| (a) a11y đọc text | ⚠️ chưa đo | ⚠️ RN, nghi không expose node | ⚠️ chưa đo | ⚠️ chưa đo |
| (a') MediaProjection audio | ✅ voice note/video (usage MEDIA) — *suy luận từ AOSP, chưa đo* | ✅ như Zalo | ✅ như Zalo | ✅ như Zalo |
| (a') Shizuku REMOTE_SUBMIX | ⚠️ đo được usage VoIP trên probe tổng hợp; **chưa e2e** | ⚠️ chưa e2e | ⚠️ chưa e2e | ⚠️ chưa e2e |
| (b) IME | ✅ EditText chuẩn — *chưa test* | ✅ — *chưa test* | ✅ — *chưa test* | ✅ — *chưa test* |
| (c) share / PROCESS_TEXT | ⚠️ menu chọn tuỳ biến | ⚠️ | ⚠️ | ⚠️ |
| (d) notification | ✅ có notification messaging | ✅ | ✅ | ✅ |
| (e) OCR | ✅ | ✅ | ✅ (trừ Secret Chat) | ✅ |
| (f) VoIP riêng | ❌ không chen được | ❌ | ❌ | ❌ |

Ký hiệu: ✅ khả thi về mặt API · ⚠️ cần đo trên máy thật · ❌ không làm được khi chưa root.
**Không có ô nào đánh dấu ✅ cho "chèn audio vào cuộc gọi"** — đó là kết luận chính.

### Cách đo (để biến ⚠️ thành ✅/❌) — không cần root
1. `adb shell uiautomator dump` khi đang mở từng app, đếm số node có `text` khác rỗng → quyết định (a) có khả thi không.
2. Đang phát voice note trong app → `AudioManager.getActivePlaybackConfigurations()` → in `usage` + `allowedCapturePolicy` → quyết định (a') tier 0.
3. Đang gọi VoIP → lặp lại bước 2 → xác nhận usage = `USAGE_VOICE_COMMUNICATION` (dự đoán) → chứng minh tier 0 không dùng được cho cuộc gọi.
4. Bật ghi âm mic song song trong lúc gọi → đọc `AudioRecordingConfiguration.isClientSilenced()` → biết mic có bị bóp im không.
5. Cài Shizuku → chạy user-service ghi `REMOTE_SUBMIX` trong lúc gọi Zalo thật → e2e tier 1 (việc còn lại của `GAMETURBO-VOICE-CHANGER.md:314-317`).

---

## 11. Tổng hợp: cái gì KHÔNG làm được khi chưa root (liệt kê cứng)

1. **Nghe/ghi âm cuộc gọi VoIP của app khác bằng API công khai** — `AudioPlaybackCapture` loại `USAGE_VOICE_COMMUNICATION` (`AudioPlaybackCaptureConfiguration.java:38-40`). Ngoại lệ: Shizuku/uid 2000 + `REMOTE_SUBMIX` (không phải API công khai, đã đo 3/3 trên probe).
2. **Bơm PCM (bản dịch) vào micro của app khác** — không tồn tại API; cần hook `AudioRecord` (root/LSPosed) hoặc HAL.
3. **Đọc trực tiếp dữ liệu/nội dung của app khác** (DB, message store) — sandbox; chỉ còn a11y, notification, OCR.
4. **Tự động trả lời/thay user gõ trong app khác** — chỉ qua `RemoteInput` của notification (nếu app có) hoặc điền text bằng IME rồi user bấm gửi; a11y `ACTION_SET_TEXT` + `ACTION_CLICK` khả thi nhưng giòn và vi phạm chính sách Play.
5. **Can thiệp cuộc gọi qua Telecom** — `InCallService`/`CallScreeningService` chỉ thấy cuộc gọi telecom, không thấy OTT VoIP.
6. **Bắt buộc app khác dùng bàn phím của ta** — user phải tự chọn.
7. **Chặn app khác ghi âm màn hình của ta** — chỉ `FLAG_SECURE` (đã dùng cho overlay).

Với **root** (mở khoá bootloader + LSPosed/Magisk): (2) làm được (PhantomMic/GlassMic đã chứng minh với Messenger/Discord/Telegram/WhatsApp/Chrome), (1) làm được sạch, (3)(4) làm được nhưng càng giòn và càng dễ bị phát hiện.

---

## 12. Đề xuất thứ tự (đầu vào cho bản tổng hợp t5)

| Ưu tiên | Việc | Vì sao | Chi phí |
|---|---|---|---|
| **P0** | Overlay phụ đề + a11y đọc text (a), kèm probe usage/policy (4.1) | Không cần root, dùng lại `OverlayService`; đo được ngay trên 4 app để biết thật/hư | Trung bình (service + parser) |
| **P1** | IME dịch trước khi gửi (b) | Chiều ra duy nhất không cần root; bổ trợ P0 | Trung bình |
| **P2** | `ACTION_PROCESS_TEXT` (c) + notification listener (d) | Chi phí gần 0, tăng độ phủ ca "dịch nhanh 1 tin" | Thấp |
| **P3** | OCR (e) làm lưới an toàn | Cần thêm runtime OCR — đắt; chỉ làm sau khi P0 chứng minh thiếu | Cao |
| **P4** | Shizuku/REMOTE_SUBMIX (a' tier 1) | Đã có bằng chứng nguyên lý; cần e2e Zalo; là quyết định sản phẩm (bắt user cài Shizuku) | Trung bình + rủi ro UX |
| **P5** | VoIP riêng (f) | Đường duy nhất đúng cho "dịch cuộc gọi 2 chiều", nhưng là sản phẩm mới (WebRTC/SFU) | Rất cao |
| **Không làm** | Nhánh `USAGE_VOICE_COMMUNICATION` trong `openPlaybackRecord` (TranslationService.kt:830-834) | Theo AOSP là không thể; chỉ làm chậm khởi tạo | 0 (xoá) |

---

## 13. Câu hỏi mở (cần đo, không được đoán)

1. Cây a11y của Zalo/Messenger/Telegram/Viber có text node không? (Messenger nghi là không — React Native.)
2. `usage` thật của cuộc gọi từng app = `USAGE_VOICE_COMMUNICATION`? (dự đoán có; cần đo bằng `getActivePlaybackConfigurations`.)
3. Trong lúc gọi, mic của app thứ ba có bị `isClientSilenced()` không? (quyết định sống còn của đường "loa ngoài + mic".)
4. Shizuku `REMOTE_SUBMIX` có bắt được tiếng cuộc gọi Zalo thật không? (đã có nguyên lý, thiếu e2e.)
5. `ACTION_PROCESS_TEXT` có hiện trong menu chọn văn bản của 4 app không?
6. Telegram Secret Chat / Zalo "chế độ bảo mật" có bật `FLAG_SECURE` → OCR chết ở đó.

---

## 14. Phụ lục — bằng chứng tái lập được

| Bằng chứng | Vị trí |
|---|---|
| AOSP core manifest (protectionLevel) | `.dsh-tmp/research/aosp-core-manifest.xml` (tải từ `android.googlesource.com/.../core/res/AndroidManifest.xml?format=TEXT`) |
| AOSP capture semantics | `.dsh-tmp/research/AudioPlaybackCaptureConfiguration.java`, `.dsh-tmp/research/AudioAttributes.java` |
| AOSP a11y screenshot | `.dsh-tmp/research/AccessibilityService.java` (dòng 788, 2687-2705, 2737-2752) |
| Script tải + grep | `.dsh-tmp/research/check-aosp-perms.ps1`, `.dsh-tmp/research/fetch-media-src.ps1` |
| Kiểm API trên máy | `javap -classpath C:\Users\Admin\AppData\Local\Android\Sdk\platforms\android-36\android.jar -public <class>` |
| Đo trên thiết bị (trước đó) | `docs/research/GAMETURBO-VOICE-CHANGER.md` §6, §7.2, §7.4, §8 |
| Mã LiveVoice liên quan | `android/app/src/main/AndroidManifest.xml:4-25`; `.../TranslationService.kt:820-894`; `.../OverlayService.kt:118-129,536-542`; `.../AudioPlayer.kt:70-73`; `.../SummaryScreens.kt:152,233,592` |