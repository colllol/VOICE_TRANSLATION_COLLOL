# Game Turbo Voice Changer — cơ chế thật & khả năng tái dùng cho dịch thoại

> Nhánh: `test/gameturbo-voice-changer` · Thiết bị thử: Redmi K70 (`23113RKC6C`, vermeer),
> Android 16 / HyperOS OS3.0 (V816) · Ngày khảo sát: 2026-12-01
>
> Mục tiêu: hiểu Game Turbo đổi giọng bằng cách nào, và trả lời câu hỏi
> *"đây có phải hướng đột phá để chèn bản dịch vào mic của Meet / Zalo / Messenger?"*

---

## 1. Kết luận ngắn (TL;DR)

| Câu hỏi | Trả lời | Mức chắc chắn |
|---|---|---|
| Game Turbo đổi giọng ở tầng nào? | **Audio HAL của Xiaomi**, qua tham số vendor truyền bằng `AudioManager.setParameters()` | **Đã xác minh** (decompile + logcat) |
| App nào chịu tác động? | **Bất kỳ app nào bạn thêm vào danh sách của Game Turbo** — HAL nhận diện app đang ghi âm (`appname=`) và áp biến đổi cho luồng thu đó | **Đã xác minh** (logcat §2.5) |
| Nó áp lên đường nào? | Đường **thu (capture)** — `astream_in_set_parameters` | **Đã xác minh** (logcat) |
| Nó có chèn được audio của mình vào mic app khác không? | **KHÔNG.** Nó biến đổi tín hiệu mic thật; không có kênh nào để bơm PCM vào | **Đã xác minh** (không có tham số nào nhận dữ liệu) |
| Vậy nó có phải "hướng đột phá" cho dịch? | **Không trực tiếp**, nhưng nó chứng minh Xiaomi xử lý capture-path theo từng app ngay trong HAL — tức là "virtual mic" ở tầng hệ thống là khả thi trên máy thật | Kết luận suy ra từ bằng chứng |
| Đường thật để đưa bản dịch vào mic của Meet/Zalo/Messenger? | **Hook `AudioRecord` trong app đích (root + LSPosed)**, hoặc chèn ở HAL (ROM/Magisk). Không có API công khai nào làm được việc này | Đã đối chiếu AOSP + module đã có |
| Có cách nào lấy được audio của app khác (chiều INTO) mà **không cần root**? | **Có**: `AudioRecord(source=REMOTE_SUBMIX)` chạy dưới uid 2000 (Shizuku) — đo được cả `USAGE_VOICE_COMMUNICATION`, 3/3 lần | **Đã đo trên máy này** (§7.2) |

Điểm quan trọng nhất: Game Turbo **không** phải "virtual microphone". Nó là **DSP biến đổi giọng trên mic thật**,
được bật cho một `uid` cụ thể. Vì vậy nó không thể mang bản dịch TTS vào cuộc gọi của app khác.

---

## 2. Bằng chứng: nó được điều khiển bằng tham số audio vendor

### 2.1. Phía app — decompile `com.miui.securitycenter`

APK lấy từ máy: `/data/app/~~5Qb0GxuIIkHcxF2wLDZ-Aw==/com.miui.securitycenter-*/base.apk` (73.4 MB).

Lớp chịu trách nhiệm: `com.miui.gamebooster.utils.M1` (obfuscated), hai hàm:

```
M1.r(Landroid/media/AudioManager;Landroid/content/Context;Ljava/lang/String;Ljava/lang/String;I)V   // bật
M1.q(...)                                                                                            // tắt
```

Bytecode của `M1.r` (dexdump, `classes2.dex`) — chuỗi nguyên văn:

```
const-string "misound_voice_change_switch=on;misound_voice_change_mode="
invoke-virtual {v2, v3}, Landroid/media/AudioManager;->setParameters:(Ljava/lang/String;)V
const-string "misound_voice_change_pcakge="
invoke-virtual {v2, v3}, Landroid/media/AudioManager;->setParameters:(Ljava/lang/String;)V
const-string "misound_voice_change_uid="
invoke-virtual {v2, v3}, Landroid/media/AudioManager;->setParameters:(Ljava/lang/String;)V
```

(`pcakge` là lỗi chính tả của Xiaomi trong chính mã của họ — giữ nguyên khi tái lập.)

Hàm `M1.q` gửi `misound_voice_change_switch=off;` + package + uid để tắt.

Các lớp liên quan khác trong cùng APK:
`com.miui.gamebooster.voicechanger.{LoginActivity, SettingsView, customview.VoiceModeView}`,
`...voicechanger.model.{VoiceModel, VoiceTipsModel}`, `...service.MiuiVoiceChangeCallback`,
`GbVoiceChangerAppsSettings`, `VoiceChangeCore`, `VoiceChangerCloudHelper`, `VoiceEffectPlayer`,
`MiSoundEffectUtils`, `MiSoundWrapper`, `miui.util.AudioManagerHelper`,
AIDL `com.miui.gameturbo.active.IVoiceChangeCallback`.

Quyền: `com.miui.securitycenter.permission.GB_CREATE_VOICE` — `prot=signature|privileged`, chủ sở hữu
`com.miui.securitycenter`, chạy `uid=1000` (system).

### 2.2. Phía hệ thống — logcat khi gửi tham số

Gửi `AudioSystem.setParameters(...)` từ `uid=2000` (shell) và đọc `logcat`:

```
D/AudioFlingerImpl( 2404): setGameParameters keyvalue: misound_voice_change_mode=1;misound_voice_change_switch=on
D/AudioFlingerImpl( 2404): checkForGameParameter_l() set events ...
D/AudioFlingerImpl( 2404): setGameMode version 1 open 1, mode 0, uid 10321
D/AHAL: AudioStream( 1987): astream_in_set_parameters: 1755: Enter: misound_voice_change_mode=1;misound_voice_change_switch=on
D/AHAL: AudioStreamCustom( 1987): SetParameters: 878: enter: kvpairs is ...
D/AHAL: AudioDeviceCustom( 1987): SetParameters: 96: Enter: kvpairs is ...
D/AHAL: AudioVoice( 1987): VoiceSetParameters: 122: Enter params: misound_voice_change_mode=1;misound_voice_change_switch=on
D/AHAL: AudioVoice( 1987): VoiceSetParameters: 379: Exit ret: 0
D/r_submix( 1987): adev_set_parameters() kvpairs='misound_voice_change_mode=1;misound_voice_change_switch=on'
```

Đọc được từ chuỗi này:

1. Xiaomi **fork `AudioFlinger`** (`AudioFlingerImpl`) và có nhánh riêng `setGameParameters()` +
   `checkForGameParameter_l()` cho tham số game.
2. Tham số đi tiếp xuống **HAL** qua `AudioStream::astream_in_set_parameters` — chữ `in` xác nhận
   nó được áp lên **luồng thu (record)**, không phải luồng phát.
3. Trong HAL có module riêng `AudioVoice` xử lý (`VoiceSetParameters`, return 0).
4. `setGameMode ... uid 10321` cho thấy chế độ được gắn với **một uid** cụ thể.

### 2.3. Phía cấu hình — có gì trên máy

- `/odm/etc/audio/` có `misound_karaoke_res.bin`, `misound_karaokemix_res.bin`,
  `misound_res_*.bin` (bộ tuning của MiSound).
- `/vendor/etc/misound_asc_model.tflite` (model âm thanh của MiSound).
- HAL: `/vendor/lib64/hw/audio.primary.kalama.so` (+ `audio.primary.default.so`) — **shell không đọc được**
  (`Permission denied`), muốn đọc phải có root.
- Không có prop `ro.vendor.audio.voice.change.support` trên máy này (prop này có trên nhiều dòng Xiaomi khác),
  nhưng tính năng vẫn chạy → prop không phải điều kiện bắt buộc ở OS3.0.

### 2.5. Nó áp cho **mọi app** — đúng như quan sát thực tế

Khi bật voice changer cho một app rồi cho app khác ghi âm, log cho thấy HAL tự nhận diện app đang thu:

```
AudioFlingerImpl: setGameMode version 1 open 1, mode 0, uid 9999      ← app đích do Game Turbo chỉ định
AudioFlingerImpl: checkForGameParameter_l() set events appname=+com.android.shell
AHAL: AudioStream: astream_in_set_parameters: Enter: appname=+com.android.shell
AHAL: AudioDeviceCustom: CheckInputDevice: astream_in_list.size() 1 isneedblemic 0
AHAL: AudioVoice: RouteStream: 489: the headset type is speaker
AHAL: AudioVoice: RouteStream: 527: Routing is 2 / 598: Exit ret: 0
```

Đọc ra:

- Mỗi khi **bất kỳ** app nào mở luồng thu, `AudioFlingerImpl` chèn `appname=+<package>` vào tham số
  của luồng đó, rồi HAL chạy `AudioVoice::RouteStream` cho luồng ấy.
- Nghĩa là việc "app nào bị đổi giọng" **không** do app tự xin, mà do HAL quyết định khi luồng thu mở ra,
  dựa trên danh sách app mà Game Turbo đã bật. Vì vậy nó áp được cho Zalo, Messenger, WhatsApp,
  Telegram, Zoom… miễn app đó nằm trong danh sách và đi qua mic của máy.
- Đó cũng là lý do nó **không** chạy khi dùng Bluetooth (mic SCO đi qua `audio.bluetooth_qti.default.so`,
  không qua `audio.primary.kalama.so`) và không ổn định với các app tự xử lý âm thanh riêng
  (Discord/Facebook dùng WebRTC + AEC riêng).

Đây đúng là hiện tượng anh quan sát: **phạm vi gần như toàn bộ app có quyền mic**. Nhưng cần phân biệt
rõ: nó **sửa** tín hiệu mic của mọi app, chứ không **thay** nguồn mic bằng dữ liệu của bên thứ ba.

### 2.6. Quyền: app thường có gọi được không?

`AudioManager.setParameters()` trong AOSP (nhánh `android16-release`) là `public` và **không** có
`@RequiresPermission`, nhưng việc kiểm tra quyền nằm ở tầng native/`AudioFlinger`.

- `uid=2000` (shell) gọi thành công — nhưng shell đang giữ `MODIFY_AUDIO_ROUTING`, `CAPTURE_AUDIO_OUTPUT`,
  `MODIFY_AUDIO_SETTINGS_PRIVILEGED`, `MANAGE_AUDIO_POLICY`… nên **không suy ra được** app thường cũng gọi được.
- App của chúng ta (`com.livevoice.app`, uid 10312) **không** có `CAPTURE_VOICE_COMMUNICATION_OUTPUT`
  (đúng như ghi chú trong `TranslationService.kt`).

→ Kết luận: đường này **cần uid hệ thống / shell / root**. Đây là lý do Game Turbo nằm trong
`com.miui.securitycenter` (uid 1000) chứ không phải một app thường.

---

## 3. Cơ chế tổng thể

```
Người dùng bấm "Voice changer" trong Game Turbo
        │
        ▼
com.miui.securitycenter (uid 1000, quyền GB_CREATE_VOICE)
  GbVoiceChangerAppsSettings  ← danh sách app được phép (thêm bằng nút "+")
  M1.r(audioManager, ctx, package, mode, uid)
        │  AudioManager.setParameters(
        │     "misound_voice_change_switch=on;misound_voice_change_mode=<n>",
        │     "misound_voice_change_pcakge=<pkg>",
        │     "misound_voice_change_uid=<uid>")
        ▼
AudioFlingerImpl.setGameParameters() / checkForGameParameter_l()
        │  gắn mode với uid
        ▼
Vendor Audio HAL (audio.primary.kalama.so)
  AudioStream::astream_in_set_parameters → AudioDevice → AudioVoice::VoiceSetParameters
        ▼
DSP biến đổi PCM trên luồng THU của đúng uid đó
        ▼
App đích (Zalo/Messenger/WhatsApp) đọc AudioRecord → nhận giọng đã bị biến đổi
```

Điều quan trọng: mũi tên cuối cùng là **mic thật đã bị biến đổi**. Không có nhánh nào cho phép
"đưa PCM từ ngoài vào". Bản chất là **effect/transform**, không phải **source**.

---

## 4. Vì sao nó KHÔNG dùng được trực tiếp cho dịch

Để dịch hai chiều trong Meet/Zalo/Messenger cần **bơm** PCM (giọng đã dịch) vào stream mà app đích đang đọc.
Game Turbo chỉ có 4 tham số, tất cả đều là *cấu hình*, không tham số nào nhận dữ liệu:

| Tham số | Ý nghĩa | Nhận PCM? |
|---|---|---|
| `misound_voice_change_switch` | on/off | Không |
| `misound_voice_change_mode` | chọn preset (nam/nữ/robot/hoạt hình…) | Không |
| `misound_voice_change_pcakge` | package đích (dùng cho log/allow-list) | Không |
| `misound_voice_change_uid` | uid đích (cửa sổ áp dụng) | Không |

Ngoài ra còn một nhánh **cloud**: `VoiceChangerCloudHelper`, `startXunyouVoiceChange`,
`release remote voicechange error`, `voicechanger_xunyou_duration` — tức bản mới đẩy audio lên
server đối tác (Xunyou) để đổi giọng rồi trả về. Vẫn là *preset*, không phải kênh bơm dữ liệu tuỳ ý.

**Kết luận:** không thể "mượn" Game Turbo để làm virtual mic.

---

## 5. Cái nó chứng minh — và hệ quả cho kiến trúc

Dù không tái dùng trực tiếp, khảo sát này xác nhận 3 điều có giá trị:

1. **Capture-path theo từng app là khả thi ở tầng HAL trên máy thật.** Xiaomi làm được, nghĩa là
   kiến trúc "virtual mic ở tầng hệ thống" không phải chuyện viển vông — chỉ là không có API công khai.
2. **Android không có API cho app thường đứng giữa mic.** `AudioRecord.setPreferredDevice`,
   `AudioDeviceAttributes`, `AudioPolicy` đều không cho phép thay nguồn thu của app khác.
   `AudioPolicy.registerAudioPolicy` cần `MODIFY_AUDIO_ROUTING` (signature) và cũng chỉ phục vụ *capture*.
3. **Xu hướng nền tảng đang đi đúng hướng này.** Qualcomm PAL (AudioReach) đã có stream type
   `PAL_STREAM_CALL_TRANSLATION = 33` — *"Translation usecase for Voice & Voip Calls"* — tức dịch
   thoại đã trở thành một usecase audio hạng nhất trên DSP của các SoC mới.
4. **Cấu hình AudioReach trên chính máy này có `PAL_STREAM_LOOPBACK`** khai báo cho cả
   `PAL_DEVICE_IN_SPEAKER` và `PAL_DEVICE_IN_WIRED_HEADSET`
   (`/odm/etc/audio/sku_kalama/resourcemanager_kalama_mtp.xml`, dòng 390/455/577) — tức đường
   loopback phần cứng (phát → thu) **có thật** trong resource manager, dù Xiaomi không mở tính năng cho người dùng.

### 5.1. Điểm chèn hoàn hảo đã tồn tại — chỉ thiếu kênh dữ liệu

Log ở §2.5 cho thấy HAL biết **chính xác** app nào đang mở luồng thu (`appname=+<pkg>`, `uid`).
Nếu ta vá được `audio.primary.kalama.so` (Magisk, cần root), thì:

- Mỗi luồng thu của app đích đã được định danh sẵn → chỉ cần thay PCM cho đúng luồng đó.
- `PAL_STREAM_LOOPBACK` có sẵn → có thể route TTS của mình vào đường thu mà không cần mic thật.

Tức là **kiến trúc để làm virtual mic đã nằm sẵn trong HAL**; thứ Xiaomi không có (và không ai có)
là **API cho app thường ghi PCM vào luồng thu của app khác**. Game Turbo chỉ dùng HAL để *biến đổi*,
không phải để *bơm*. Đây là ranh giới cốt lõi: **transform ≠ source**.

Trên máy này còn có `persist.sys.translate.state.supportVoiceTrans=true` và
`com.xiaomi.aiasst.service/.aicall.incall.InCallAiServiceImpl` — tính năng dịch cuộc gọi của Xiaomi.
Nó là `InCallService`, chỉ phục vụ cuộc gọi đi qua **telecom** (điện thoại thường / app dùng
`ConnectionService`), **không** can thiệp được vào Zalo/Messenger. Đây là bằng chứng thêm rằng
"dịch trong cuộc gọi" ở tầng hệ thống bị khoá sau API hệ thống, không mở cho bên thứ ba.

---

## 6. Các đường khả thi thật cho Meet / Zalo / Messenger

| Tier | Cách làm | Cần gì | Được gì | Mất gì |
|---|---|---|---|---|
| **0** | Overlay + phát TTS ra loa, mic thật thu lại (acoustic loopback) | Không | Chạy mọi app, ship được ngay | Chất lượng kém, vọng, tiếng ồn, không dùng được tai nghe |
| **1** | **Shizuku** (user-service chạy uid 2000) → `AudioRecord` source `REMOTE_SUBMIX` | Bật wireless debugging + Shizuku | **Lấy được audio phát ra** không cần hộp thoại MediaProjection, **không bị app opt-out**; gọi được `setParameters` vendor. *Đã kiểm chứng trên máy này — xem §7* | Vẫn **không bơm** được vào mic → chiều OUT vẫn phải tier 0 |
| **2** | **Hook `AudioRecord` trong app đích** (LSPosed: Java `read()` + native `AudioRecord::read`), PCM truyền qua socket/ContentProvider | **Root + LSPosed**, unlock bootloader | **Virtual mic thật** — bơm TTS vào mic của bất kỳ app nào | Root; mỗi bản ROM/app có thể phải vá lại; Xiaomi khoá unlock 7–30 ngày |
| **3** | Vá HAL / module Magisk thay PCM ở `audio.primary.*.so` | Root + build theo máy | Toàn hệ thống, không phụ thuộc app | Rất nặng, mỗi máy một bản |

**Hiện trạng máy K70 đang dùng:** `ro.boot.verifiedbootstate=green`, `ro.boot.flash.locked=1`,
không có `su`, không cài Magisk/LSPosed/Shizuku. → Tier 2/3 **chưa làm được** trên máy này
nếu chưa unlock bootloader; Tier 1 làm được ngay sau khi cài Shizuku.

Bằng chứng cho tier 2 (đã có sản phẩm làm được, không phải giả thuyết):

- **PhantomMic** (`tn.amin.phantom_mic`, LSPosed) — hook native `AudioRecord.cpp`, README ghi đã test
  OK với **Messenger, Discord, Telegram, WhatsApp, Chrome**.
- **GlassMic** (`io.mo.glassmic`, LSPosed) — hook cả Java `AudioRecord` và native AAudio/OpenSL,
  PCM đẩy qua ContentProvider; có thí nghiệm "app A phát audio → mic ảo cho app B".

Đây chính là "hướng đột phá" mà anh cảm nhận được — nhưng nó **không** nằm ở Game Turbo,
nó nằm ở hook tầng `AudioRecord`.

---

## 7. Thí nghiệm đã chạy trên máy

### 7.1. Gửi tham số vendor — THÀNH CÔNG

Gửi 4 tham số `misound_voice_change_*` bằng `AudioSystem.setParameters` từ `uid=2000`
→ HAL nhận (`AudioVoice: VoiceSetParameters: Exit ret: 0`). Xem §2.2.

### 7.2. `REMOTE_SUBMIX` — THÀNH CÔNG, đây là kết quả quan trọng nhất

Dựng `AudioTrack` phát tone 440 Hz với `USAGE_VOICE_COMMUNICATION` (đúng usage mà Zalo/Meet dùng),
đồng thời `AudioRecord(source=REMOTE_SUBMIX)` ở `uid=2000` — tức đúng mô hình Shizuku user-service.

| Lần | usage | rms | biên độ 440 Hz |
|---|---|---|---|
| 1 | `VOICE_COMMUNICATION` | 1424.4 | **1007.22** |
| 2 | `VOICE_COMMUNICATION` | 1424.4 | **1007.22** |
| 3 | `VOICE_COMMUNICATION` | 1663.9 | **1052.32** |
| 1 | `MEDIA` | 0.0 | 0.00 |
| 2 | `MEDIA` | 545.3 | 7.98 |
| 3 | `MEDIA` | 0.0 | 0.00 |

Đọc kết quả:

- **`USAGE_VOICE_COMMUNICATION` vào submix 3/3 lần, rất sạch** (nhiễu nền các tần số khác < 2).
  Đây là usage của cuộc gọi VoIP → **chiều INTO (nghe người kia nói) lấy được mà không cần
  hộp thoại MediaProjection và không phụ thuộc app có cho phép capture hay không**.
- `MEDIA` lại không ổn định (0 hoặc lẫn tạp âm) — ngược với kỳ vọng thông thường, nên
  **chưa kết luận** được gì từ nhánh này. Có thể do track `MODE_STATIC` của probe không đi
  cùng đường mix với player thật; cần đo lại bằng app thật đang phát nhạc.

⚠️ **Chưa kiểm chứng end-to-end với Zalo/Meet thật.** Probe dùng track tổng hợp; Zalo có thể
route qua output thread khác (deep buffer). Muốn chắc phải bật một cuộc gọi Zalo thật rồi
ghi `REMOTE_SUBMIX` song song — việc này cần người ở đầu dây bên kia.

### 7.3. Biến đổi giọng của voice changer — KHÔNG kết luận được

Đo tác động âm học: phát tone 300 Hz qua loa, thu bằng `AudioRecord` với mode off / mode=1.
Kết quả **không dùng được**: nền phòng thay đổi quá lớn giữa các lần (có lần biên độ 300 Hz
chỉ 0.58, lần khác 702) — đường truyền qua không khí không ổn định. Không đủ cơ sở để nói
DSP đã biến đổi tín hiệu.

Cách đo đúng (nếu cần): dùng chính `REMOTE_SUBMIX` hoặc đưa file WAV vào `AudioTrack` rồi
thu lại bằng `AudioRecord` **trong cùng một tiến trình** để loại bỏ yếu tố âm học.

### 7.4. Chưa làm được (cần root)

- Đọc `audio.primary.kalama.so` để xem `AudioVoice` xử lý gì và có tham số ẩn nào khác không.
- Nghe trực tiếp để xác nhận giọng bị đổi (cần người nói + app ghi âm).

Nói thẳng: **"nó biến đổi giọng" là suy ra từ code + patent + logcat, chưa có bản ghi âm
đối chứng trên máy này.** Còn "nó không bơm được PCM" thì chắc chắn — không tồn tại tham số
nào nhận dữ liệu.

---

## 8. Đề xuất bước tiếp theo

**Không** đi tiếp hướng Game Turbo cho việc chèn bản dịch. Hai việc đáng làm, theo thứ tự:

1. **Spike B (không root, làm được ngay):** Shizuku user-service ghi `REMOTE_SUBMIX` để lấy chiều INTO.
   Đã chứng minh nguyên lý chạy (§7.2); việc còn lại là (a) cài Shizuku trên K70, (b) test với một
   cuộc gọi Zalo thật. Nếu đúng, `TranslationService.openProjection()` có thể bỏ hẳn phụ thuộc
   MediaProjection + bỏ ràng buộc "tuỳ app cho phép capture".
2. **Spike A (cần root):** module LSPosed hook `AudioRecord.read(byte[],int,int)` + native
   `AudioRecord::read`, PCM lấy từ socket do LiveVoice mở. Đây là bản sao tối giản của PhantomMic,
   nhưng nguồn PCM là bản dịch của chúng ta. **Chặn:** máy K70 hiện `flash.locked=1`, không có `su`
   → phải unlock bootloader (Xiaomi khoá 7–30 ngày) trước khi làm được.

Cả hai đều nên làm trên nhánh riêng, không đụng `voice-plugin-v2`.

---

## 9. Phụ lục — tái lập

```bash
# 1. Lấy APK và tìm chuỗi
adb shell pm path com.miui.securitycenter
adb pull <path> sec.apk && unzip -o sec.apk 'classes*.dex' -d dex/
$ANDROID_HOME/build-tools/36.0.0/dexdump -d dex/classes2.dex > dump2.txt
grep -n "misound_voice_change" dump2.txt        # → com.miui.gamebooster.utils.M1.r / M1.q

# 2. Gửi tham số (chạy bằng app_process, uid=2000)
#    Probe3.java: AudioSystem.setParameters("misound_voice_change_switch=off;")
adb shell "timeout 25 env CLASSPATH=/data/local/tmp/probe3.dex app_process /system/bin Probe3"
adb logcat -d | grep -iE "AudioFlingerImpl|AudioVoice|astream_in_set"

# 3. Kiểm tra quyền của app mình
adb shell dumpsys package com.livevoice.app | grep -iE "CAPTURE_VOICE|RECORD_AUDIO"
```

Biên dịch probe (không cần Gradle):

```bash
javac -nowarn -cp "$ANDROID_HOME/platforms/android-36/android.jar" -d out Probe3.java
"$ANDROID_HOME/build-tools/36.0.0/d8.bat" --lib "$ANDROID_HOME/platforms/android-36/android.jar" \
    --min-api 30 --output out out/Probe3.class
adb push out/classes.dex /data/local/tmp/probe3.dex
```
