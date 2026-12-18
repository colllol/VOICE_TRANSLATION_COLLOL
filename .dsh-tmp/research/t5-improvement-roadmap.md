# t5 — Phương hướng cải tiến LiveVoice theo mô hình Cicada · 知了

**Người làm:** synthesizer · **Ngày:** 2026-12-09 · **Bản sửa:** 2026-12-09 (sau t6) · **Nguồn:** 4 file kết quả của t1–t4 (xem §0) + kiểm chứng trực tiếp trong repo LiveVoice + `t6-source-verification.md`.
**Quy tắc:** mọi dòng dưới đây phải truy được về t1–t4 hoặc về lần kiểm tra trực tiếp ghi rõ ở §0.3. Không có tuyên bố mới nào ngoài hai nguồn đó.
**Trạng thái:** bản này đã được vá theo 12 lỗi của t6 (4 blocking). Đọc §0.0 trước khi trích dẫn.

## 0. Cách đọc

### 0.0. ĐÍNH CHÍNH bắt buộc trước khi dùng tài liệu này (từ t6)

t6 đã kiểm chứng 238 dòng của tài liệu này và tìm 12 lỗi, **4 blocking**. Bốn điểm dưới đây đã được sửa tại chỗ, nhưng ghi lại để không ai trích dẫn bản cũ:

1. **VAD**: KHÔNG phải "app không có VAD". On-device có **energy VAD** (`PcmFrames.kt:19,34,88-92`) nối tại `TranslationService.kt:653-655`; chỉ thiếu **Silero/ONNX**. → I12, M8, §1 trục 11 đã sửa.
2. **"repo cấm third-party dependency" là SAI** — đó là quy tắc của **Cicada** (`.dsh-tmp/research/docs_android-plan.md:33`). LiveVoice dùng Compose/okhttp/onnxruntime, vendor `third_party/whisper.cpp`. → I17/I18 đã hạ chi phí.
3. **"audio không rời máy" SAI không điều kiện**: `WsClient.kt:29,61-65` gửi PCM thô qua `ws://.../ws/session` (nhánh `TranslationService.kt:180-184,655`). Chỉ chế độ local giữ audio.
4. **Vòng lặp tự dịch chỉ còn ở đường WS/AudioPlayer**: đường local đã chống bằng `AndroidTts.kt:252-280` → `STREAM_NOTIFICATION` (`:277`), nối qua `capturingCall = source == SOURCE_CALL` (`TranslationService.kt:227`) và `speak(..., separateFromCapture = capturingCall)` (`:521`). → I1 đã thu hẹp.

Lỗi gốc nằm ở `t3-ecosystem-survey.md` §12 #4 và `t4-chat-app-integration-paths.md` §9.2 — cả hai đã được vá. Chi tiết: `t6-source-verification.md`.

### 0.1. Nhãn

| Nhãn | Nghĩa |
|---|---|
| **[ĐKC]** *đã kiểm chứng* | Có bằng chứng nguyên văn trong t1–t4 (file:dòng, URL, hoặc số đo), hoặc tôi đã tự grep/đọc trực tiếp trong repo ở §0.3 và ghi lại đường dẫn |
| **[SL]** *suy luận* | Tôi suy ra từ các bằng chứng [ĐKC] — không phải câu khẳng định đã được đo |
| **[CHƯA]** | Nguồn gốc tự ghi "chưa xác minh / chưa đo" — không được dùng làm căn cứ cam kết |

### 0.2. Nguồn

| Mã | File | Nội dung |
|---|---|---|
| t1 | `.dsh-tmp/research/cicada-architecture-t1-cicada-scout.md` | Kiến trúc Cicada từ mã nguồn thật, repo `wquguru/cicada` @ `c69f6bf0` |
| t2 | `.dsh-tmp/research/t2-android-platform-boundaries.md` | Ranh giới nền tảng Android, trích developer.android.com |
| t3 | `.dsh-tmp/research/t3-ecosystem-survey.md` | ~50 repo/model đã kiểm HTTP + license, xếp hạng A–D |
| t4 | `.dsh-tmp/research/t4-chat-app-integration-paths.md` | 6 con đường chạy song song app chat, đối chiếu AOSP + `android.jar` API 36 |
| t6 | `.dsh-tmp/research/t6-source-verification.md` | Kiểm chứng độc lập 238 dòng của t5: 12 lỗi E1–E12 (4 blocking), 20 tuyên bố đã xác nhận đúng |

### 0.3. Kiểm chứng trực tiếp của tôi trong repo LiveVoice (dùng cho bảng §1)

| Kiểm tra | Kết quả | Lệnh/đường dẫn |
|---|---|---|
| Quyền trong manifest APK | đúng 7 quyền: `INTERNET`, `RECORD_AUDIO`, `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_MICROPHONE`, `FOREGROUND_SERVICE_MEDIA_PROJECTION`, `POST_NOTIFICATIONS`, `SYSTEM_ALERT_WINDOW`; **không** có service Accessibility/IME/Notification-listener/share-target | `android/app/src/main/AndroidManifest.xml:4-16,43-53` |
| FGS type cho projection | `android:foregroundServiceType="microphone\|mediaProjection"` — đã đúng yêu cầu Android 14 của t2 §2 | `AndroidManifest.xml:46` |
| `MediaProjection.Callback` | đã đăng ký — đúng yêu cầu t2 §2 | `.../TranslationService.kt:699` |
| `excludeUid` / `USAGE_ASSISTANT` trong toàn bộ mã Android | **0 kết quả** (quét `android/**/*.kt`,`*.java`) | grep toàn thư mục `android/` |
| Usage của TTS | `AudioPlayer.kt:70-73` dùng `USAGE_MEDIA` (đường WS); **đường local tách khỏi capture** bằng `AndroidTts.kt:277` `STREAM_NOTIFICATION` | `AudioPlayer.kt:70-73`, `AndroidTts.kt:252-280`, `TranslationService.kt:227,521` (t6 E4) |
| Cờ overlay | `TYPE_APPLICATION_OVERLAY` (dòng 538), `FLAG_NOT_FOCUSABLE` + `FLAG_SECURE` + `TRANSLUCENT` ở cả hai cửa sổ | `.../OverlayService.kt:121-124,305-308,538` |
| Nhánh capture VoIP | `addMatchingUsage(USAGE_VOICE_COMMUNICATION)` vẫn tồn tại | `.../TranslationService.kt:820-833` |
| OCR trong APK | không có (deps: Compose, okhttp, `mtcore`, onnxruntime) | `android/app/build.gradle.kts:65-79` |
| Provider của engine | `base, edge_tts, energy, fake, gcloud_tts, hear, nllb, opus_mt, silero, tone_tts, whisper` | `engine/livevoice_engine/providers/` |
| `asr.partial` trong hợp đồng | có khai báo | `docs/CONTRACT.md:65,69-71` |
| Silero VAD trong tài liệu kiến trúc | có ghi "Kotlin + Compose + AudioRecord + Silero VAD" | `docs/ARCHITECTURE.md:62` |
| Manifest Cicada Android có a11y/IME/notification-listener? | **không** — chỉ có `BIND_QUICK_SETTINGS_TILE`, `BIND_JOB_SERVICE`; manifest **79 dòng**. **Có** share-target `ACTION_SEND` cho audio/video, intent-filter ở dòng 55–64 — đính chính t6 E6, đừng nói Cicada không có share-target nào **[ĐKC]** | `.dsh-tmp/research/manifest_AndroidManifest.xml:55-64,71,75` |
| Diarization / voiceprint trong LiveVoice? | **0 hit** (`diariz\|speaker\|voiceprint`) trên `engine/livevoice_engine/**/*.py` và `android/**/*.kt` | grep toàn hai cây |

---

## 1. Bảng so sánh: LiveVoice hiện tại vs Cicada

Ô "LiveVoice" lấy từ §0.3 + t3/t4; ô "Cicada" lấy từ t1 (+ manifest ở §0.3).

| # | Trục | LiveVoice hiện tại | Cicada · 知了 | Khoảng cách |
|---|---|---|---|---|
| 1 | Nền tảng | Android + engine LAN (Python) **[ĐKC t4 §0, `docs/ARCHITECTURE.md:63`]** | macOS (bản chính) + `windows/`,`linux/`,`android/`,`ios/` **[ĐKC t1 §0,§4]** | Cicada đa nền tảng; LiveVoice 1 nền tảng **[ĐKC]** |
| 2 | Nghe audio của app khác | `AudioPlaybackCapture` cho `USAGE_MEDIA/UNKNOWN/GAME`; **không** `excludeUid` **[ĐKC §0.3, t4 §4]** | Android: cùng 3 usage **+ `excludeUid(ownUid)`** (`Capture.kt:59-72`); macOS: process tap toàn hệ thống trừ chính mình (`SystemAudioTap.swift:130,135`); Windows: `Process_Loopback` (`win_SystemAudioTap.cs:7,135`) **[ĐKC t1 §1]** | Thiếu `excludeUid` ⇒ **đường WS/`AudioPlayer`** (USAGE_MEDIA) tự thu lời mình; đường local đã chống bằng `STREAM_NOTIFICATION` (t6 E4). Thiếu đường desktop **[ĐKC]** |
| 3 | Nghe **cuộc gọi VoIP** (Zalo/Messenger) | **Không** — chỉ còn nhánh `USAGE_VOICE_COMMUNICATION` là dead path **[ĐKC t4 §2.1, §12]** | **Không**, cùng lý do; tài liệu Cicada tự ghi "通话和会议 app…系统不让采集" và "put the call on speaker and switch to In person" **[ĐKC t1 §1]** | **Ngang nhau — ranh giới nền tảng, không phải nhược điểm riêng** **[ĐKC t2 §1, t4 §11]** |
| 4 | Nói vào cuộc gọi của app khác | Không có; TTS ra loa bằng `USAGE_MEDIA` (đường `AudioPlayer`) **[ĐKC §0.3]** | Không có trên Android/iOS ("It can't speak into other apps"); có **virtual mic cấp OS** trên macOS (BlackHole 2ch, verify SHA-256), Windows (VB-Cable), Linux (Cicada Microphone) **[ĐKC t1 §3]** | Trên Android **ngang nhau**; LiveVoice phát TTS bằng `USAGE_MEDIA` nên **đường WS** bị chính nó thu lại; **đường local đã an toàn** nhờ `STREAM_NOTIFICATION` (t6 E4). Cicada dùng `USAGE_ASSISTANT` **[ĐKC t1 §3 `Voice.kt:34-36,67-107` + §0.3]** |
| 5 | Hiển thị bản dịch trên app khác | `TYPE_APPLICATION_OVERLAY` + `FLAG_NOT_FOCUSABLE` + **`FLAG_SECURE` luôn bật**; có **2 cửa sổ overlay** (hai khối `LayoutParams` riêng ở `:121-124` và `:305-308`) **[ĐKC §0.3, t4 §2.5]** | Android: cùng kiểu + `FLAG_SECURE` **bật/tắt được** (`showInCapture`), badge "对方可见", 3 chế độ subtitles/bubble/card (`Overlay.kt:61-73,75-79,110-117`); macOS `NSPanel` non-activating `sharingType=.none`; iOS PiP **[ĐKC t1 §2]** | Hạ tầng hiển thị **đã tương đương**; thiếu chế độ "cho phép chụp màn hình" có cảnh báo **[ĐKC t1 vs §0.3]** |
| 6 | Đọc **chữ** trong app chat | **Không có** (không a11y/IME/notification/share) **[ĐKC §0.3, t4 §2.5]** | **Không có a11y/IME/notification-listener** — nhưng **có** share-target `ACTION_SEND` (audio/video) ở `.dsh-tmp/research/manifest_AndroidManifest.xml:55-64` (t6 E6) **[ĐKC §0.3]** | **Cả hai đều trống ở tầng đọc chữ trực tiếp**; Cicada nhỉnh hơn đúng 1 điểm: đã có share-target, ta thì chưa (I3). Không phải "Cicada có, ta thiếu" toàn bộ **[ĐKC]** |
| 7 | ASR trên máy | **Có**: whisper.cpp + PhoWhisper-base q5_1 (WER 9,96 % vs 30,28 % của whisper-base trên VIVOS) + engine LAN faster-whisper **[ĐKC t3 §1, §11]** | Android: **cloud** (`core_ListenEngine.kt:207` gửi audio lên Ling); on-device chỉ voiceprint (C lib 13 MB) **[ĐKC t1 §4]** | **LiveVoice hơn Cicada ở chỗ có ASR on-device**; nhưng "audio không rời máy" là **SAI không điều kiện** (t6 E3): `WsClient.kt:29,61-65` gửi PCM thô qua `ws://$host:$port/ws/session` (nhánh `TranslationService.kt:180-184,655`). Chỉ chế độ local giữ audio lại **[ĐKC]** |
| 8 | Dịch | OPUS-MT (apache-2.0 / cc-by-4.0 tuỳ cặp) ở cả engine LAN và Android `mtcore`; **NLLB dự phòng = cc-by-nc-4.0** **[ĐKC t3 §3, §11]** | Ling (dịch vụ thương mại, có key) + fallback Google `translate_a/single` **[ĐKC t1 §4]** | LiveVoice **có nợ license**, Cicada thì không (nhưng phụ thuộc dịch vụ) **[ĐKC t3 §11]** |
| 9 | TTS | TTS hệ thống Android (on-device) + `edge-tts` (**LGPLv3**, endpoint không chính thức) + `gcloud_tts` **[ĐKC t3 §4, §11 + §0.3]** | Ling TTS cloud (`audio/speech`) + TTS điện thoại **[ĐKC t1 §4]** | Tương đương về năng lực; LiveVoice có thêm nợ license + rủi ro ToS **[ĐKC t3 §4]** |
| 10 | `asr.partial` (phụ đề chạy chữ) | Hợp đồng có khai báo, nhưng whisper.cpp **không sinh partial thật** **[ĐKC t3 §12 + `docs/CONTRACT.md:65,69-71`]** | Không có thông tin trong t1 **[CHƯA]** | Không so được với Cicada; nhưng đây là nút cổ chai độ trễ của chính LiveVoice **[ĐKC t3 §12]** |
| 11 | VAD on-device | **Có energy VAD**: `PcmFrames.kt:19` `VAD_THRESHOLD=1500`, `:34` `SOFT_THRESHOLD=800`, `hasSpeech()` `:88-92`, nối tại `TranslationService.kt:653-655` và cặp `startsSpeech`/`keepsSpeech` `:406-412`, `:782-789`; **thiếu** Silero/ONNX. `docs/ARCHITECTURE.md:62` ghi "Silero VAD" → lệch ở **tên mô hình**, không phải "không có VAD" (đính chính t6 E1) **[ĐKC]** | `Capture.kt` không nêu VAD trong phần t1 trích **[CHƯA]** | Lệch nhãn mô hình giữa tài liệu và mã; cắt cụm offline **vẫn chạy** — nợ nội bộ nhỏ **[ĐKC]** |
| 12 | Tách người nói | **Không có** (grep `diariz\|speaker\|voiceprint` trong `engine/livevoice_engine/**` và `android/**/*.kt` = 0 hit); tách theo nguồn âm thanh (mic vs playback) **[ĐKC §0.3 + t3 §6]** | macOS Core ML `SpeakerID.swift` on-device; Android C `voiceprint.c` **[ĐKC t1 §4]** | Cicada hơn ở họp nhiều người; **không cần cho gọi 2 người** **[ĐKC t3 §6]** |
| 13 | Transport | WebSocket JSON tự định nghĩa, không SDK realtime — t3 đánh giá là **lựa chọn đúng** cho phạm vi hiện tại **[ĐKC t3 §7]** | Không có thông tin trong t1 **[CHƯA]** | Không so được; **đừng thêm LiveKit/Pipecat** **[ĐKC t3 §7,§12]** |

### 1.1. Ba kết luận rút từ bảng

**K1 — "Chạy trên app chat" của Cicada không phải một cơ chế bí mật, mà là 3 trụ rời nhau** **[ĐKC t1 §3 ghi chú]**:
(a) nghe audio hệ thống trừ chính mình, (b) vẽ overlay cửa sổ hệ thống, (c) một virtual mic để app kia tự chọn. Không có trụ nào "chèn" vào tiến trình app khác, và trụ (c) **không tồn tại trên Android/iOS** **[ĐKC t1 §3]**.

**K2 — LiveVoice đã có 2/3 trụ, trên đúng nền tảng duy nhất nó hỗ trợ** **[ĐKC §0.3]**: overlay `TYPE_APPLICATION_OVERLAY` đã đúng chuẩn (dùng lại được cho mọi đường bên dưới — t4 §2.5 nói cùng điều), và `AudioPlaybackCapture` **đã có trong mã** (`openPlaybackRecord`, `TranslationService.kt:820-894`) — **chưa đo runtime** (t6 E5, xem M2/M3). Thiếu: (i) tầng chữ, (ii) `excludeUid` self-loop (chỉ đường WS), (iii) nhánh dead path. Trụ (c) thì **cả Cicada cũng không có trên Android** **[ĐKC t1 §3]**.

**K3 — Rủi ro phát hành lớn nhất hiện nay không phải kỹ thuật mà là license** **[ĐKC t3 §11]**: NLLB `cc-by-nc-4.0` đang là provider dự phòng; `edge-tts` là LGPLv3 + endpoint không chính thức. Hai thứ này không chặn tính năng nào nhưng chặn việc phát hành thương mại.

### 1.2. Hệ quả chiến lược **[SL]**

Nếu mục tiêu là "giống Cicada" thì phần **copy được đã copy xong** (bảng §1 dòng 5, 6). Giá trị còn lại nằm ở chỗ Cicada **không làm**: tầng chữ trên Android (a11y/IME/share/notification/OCR — t4 §3–§8) và chuỗi on-device vốn đã mạnh hơn Cicada Android (dòng 7). Nói cách khác: **đừng port Cicada, hãy lấp chỗ Cicada bỏ trống trên Android.**

---

## 2. Danh sách cải tiến xếp theo ROI

**Cách tính [SL]:** Tác động 1–5 (mức đóng góp vào mục tiêu "chạy trên app chat + dịch được"), Chi phí 1–5 (công + rủi ro + bảo trì), ROI = Tác động ÷ Chi phí.

**Đọc cột "Nhãn" cho đúng:** nhãn chỉ nói về **bằng chứng của việc đó và lý do xếp hạng**, không nói về điểm. Toàn bộ điểm Tác động / Chi phí / ROI là **đánh giá của tôi [SL]**, không phải số đo. Một việc **[ĐKC]** nghĩa là "sự tồn tại + lý do của nó có bằng chứng", không có nghĩa "điểm ROI đã được đo".

**⚑ = bắt buộc dù ROI thấp** (chặn phát hành, hoặc là điều kiện tiên quyết của nhóm khác).

### 2.1. Nhóm A — ROI cao (≥ 1,5): làm ngay

| ID | Việc | Tác động | Chi phí | ROI | Nhãn | Bằng chứng |
|---|---|---|---|---|---|---|
| **I1** | Thêm `excludeUid(getUid())` vào `AudioPlaybackCaptureConfiguration` (hoặc đổi TTS sang `USAGE_ASSISTANT`) — **chỉ còn hở ở đường WS/`AudioPlayer`** | 3 | 1 | **3,0** | **[ĐKC]** · ROI mới **[SL]** | Đính chính t6 E4: đường local **đã** chống lặp (`AndroidTts.kt:252-280`, `STREAM_NOTIFICATION` :277; nối `TranslationService.kt:227` + `:521`). Chỗ hở là `AudioPlayer.kt:72` dùng `USAGE_MEDIA`. Cicada làm đúng: `Capture.kt:59-72` `excludeUid(ownUid)`, `Voice.kt:34-36,67-107` `USAGE_ASSISTANT`. Phải đo cả 2 chế độ |
| **I2** | Bật nút "dịch voice note" **có điều kiện**: đọc `getActivePlaybackConfigurations()` → `usage` + `allowedCapturePolicy`, chỉ hiện nút khi `usage ∈ {MEDIA,UNKNOWN,GAME}` và policy `ALLOW_CAPTURE_BY_ALL` | 3 | 1 | **3,0** | **[ĐKC]** | t4 §4.1 (API xác nhận trong `android.jar` API 36), t2 §1 (điều kiện capture) |
| **I3** | Thêm `ACTION_PROCESS_TEXT` + `ACTION_SEND` intent-filter (dịch đoạn bôi đen / chia sẻ sang LiveVoice) | 2 | 1 | **2,0** | **[ĐKC]** (cơ chế) · **[CHƯA]** (menu tuỳ biến của 4 app) | t4 §6: "chi phí gần bằng 0 (1 activity + 2 intent-filter)"; rủi ro: Telegram/Zalo có menu chọn tuỳ biến → có thể không hiện `PROCESS_TEXT` (t4 §6.2) |
| **I4** | Xoá nhánh `addMatchingUsage(USAGE_VOICE_COMMUNICATION)` trong `openPlaybackRecord` | 2 | 1 | **2,0** | **[ĐKC]** | t4 §2.1 + §12 ("Không làm"); AOSP `AudioPlaybackCaptureConfiguration.java:38-40`: usage khác MEDIA/GAME/UNKNOWN "CAN NOT be captured"; §0.3 xác nhận nhánh còn ở `TranslationService.kt:830-833` |
| **I5** ⚑ | **Dọn license**: bỏ NLLB khỏi đường mặc định (thay `m2m100_418M` MIT), đưa `edge-tts` ra khỏi mặc định thành tuỳ chọn người dùng tự bật | 5 | 2 | **2,5** | **[ĐKC]** | t3 §11 (bảng rủi ro), §3 (NLLB `cc-by-nc-4.0`, M2M-100 MIT), §4 (edge-tts LGPLv3 + endpoint không chính thức). Đính chính t6 E8: `opus-mt-tc-big` **không** có trong t3 — bỏ khỏi phương án |
| **I6** | Overlay phụ đề + `AccessibilityService` đọc text của app chat (dùng lại `OverlayService`), kèm parser theo từng app | 5 | 3 | **1,67** | **[ĐKC]** (cơ chế + hạ tầng) · **[CHƯA]** (cây a11y của 4 app) | t4 §3, §12 P0; `canRetrieveWindowContent` bắt buộc (t2 §3); hạ tầng overlay đã có (§0.3) |
| **I7** ⚑ | Piper MIT + voice `vi_VN` thay TTS hệ thống | 3 | 2 | **1,5** | **[ĐKC]** (license + có voice vi) · **[CHƯA]** (chất lượng giọng) | t3 §4: `rhasspy/piper` MIT, `piper-voices` MIT có `vi/vi_VN/{25hours_single,vais1000,vivos}`; "tồn tại **đúng một** đường TTS tiếng Việt permissive" |

### 2.2. Nhóm B — ROI trung bình (1,0–1,49): làm sau khi nhóm A xong

| ID | Việc | Tác động | Chi phí | ROI | Nhãn | Bằng chứng |
|---|---|---|---|---|---|---|
| **I8** | IME (`InputMethodService`) dịch trước khi gửi — chiều **ra** không cần root, đọc được ô soạn của mọi app | 4 | 3 | **1,33** | **[ĐKC]** (API) · **[CHƯA]** (từng app) | t4 §5. Đính chính t6 E10: không phải "đường duy nhất" — `ACTION_PROCESS_TEXT` (I3) và `RemoteInput` cũng gửi chữ đi, nhưng chỉ IME đọc được **nội dung ô soạn hiện tại**; không đọc được tin người kia, không bấm được nút Send tuỳ biến |
| **I9** ⚑ | sherpa-onnx streaming zipformer cho `asr.partial` | 4 | 3 | **1,33** | **[ĐKC]** (license sherpa-onnx) · **[CHƯA]** (license trọng số + số đo riêng) | t3 §1,§12 #2. Đính chính t6 E11: WER 7,09 vs 17,94 là **số model card công bố**, không phải đo của mình; repo đã đổi thành `PCL-Voice/PengChengStarling` (GitHub API `license: null` → "không có LICENSE" vẫn đúng), chỉ model card HF `stdo/PengChengStarling` là apache-2.0 |
| **I10** | Cho phép tắt `FLAG_SECURE` có badge cảnh báo (như `showInCapture` của Cicada) để chia sẻ màn hình | 2 | 2 | **1,0** | **[ĐKC]** | t1 §2 (`Overlay.kt:61-65,110-117`); LiveVoice luôn bật (§0.3). Cần vì `FLAG_SECURE` của chính overlay tạo "lỗ đen" khi OCR (t4 §8.2) |
| **I11** | Notification listener làm kênh phụ "có tin mới" | 2 | 2 | **1,0** | **[ĐKC]** (API) · **[CHƯA]** (nội dung bị gộp) | t4 §7: rẻ, hợp pháp, nhưng "chất lượng dữ liệu kém (1 dòng, không ngữ cảnh)"; chỉ dùng để chuyển sang I6 |
| **I12** ⚑ | **Đo chất lượng energy VAD hiện có**, rồi mới quyết thay bằng Silero hoặc sửa `docs/ARCHITECTURE.md:62` | 2 | 2 | **1,0** | **[ĐKC]** | Đính chính t6 E1: `PcmFrames.hasSpeech` (`VAD_THRESHOLD=1500`, `SOFT_THRESHOLD=800`) đã chạy tại `TranslationService.kt:653-655`; chỉ thiếu Silero/ONNX. silero-vad MIT, ONNX ~2 MB — **đo trước khi đổi**, đừng tưởng app không có VAD |
| **I13** | Oboe cho audio I/O (thay `AudioRecord` trần) | 2 | 2 | **1,0** | **[ĐKC]** (license) · **[CHƯA]** (độ trễ thực tế) | t3 §9,§12 #6: `google/oboe` Apache-2.0; "nếu độ trễ capture/playback là nút cổ chai (rất có thể…)" |
| **I14** | CTranslate2 cho engine LAN (giữ model, đổi runtime) | 2 | 2 | **1,0** | **[ĐKC]** (license) · **[CHƯA]** (số đo trên máy này) | t3 §3: MIT; "đường nâng cấp rẻ nhất cho engine LAN" |
| **I15** | Đo Voxtral-Mini-3B (apache-2.0) cho chế độ `hear` | 2 | 2 | **1,0** | **[ĐKC]** (license) · **[CHƯA]** (tiếng Việt) | t3 §5,§12 #5: `providers/hear.py` đã có interface 1-request; card khai ngôn ngữ **không có vi** → chỉ để đo |

### 2.3. Nhóm C — ROI thấp / có điều kiện: chỉ khi có yêu cầu cụ thể

| ID | Việc | Tác động | Chi phí | ROI | Nhãn | Bằng chứng |
|---|---|---|---|---|---|---|
| **I16** | Shizuku (uid 2000) + `REMOTE_SUBMIX` cho tier 1 audio | 3 | 4 | **0,75** | **[ĐKC]** (nguyên lý, đo 3/3) · **[CHƯA]** (e2e Zalo) | t4 §4 tier 1: đã đo `USAGE_VOICE_COMMUNICATION` 3/3 trên K70 nhưng "chưa e2e với Zalo thật"; là **quyết định sản phẩm** (bắt user cài Shizuku + ADB), không phải API công khai |
| **I17** | VoIP riêng của LiveVoice (WebRTC/SFU + `ConnectionService`) | 3 | 4 | **0,75** | **[SL]** (chi phí) · **[ĐKC]** (ràng buộc) | t4 §9: đường duy nhất "đúng" cho dịch 2 chiều. **Đính chính t6 E2:** repo **không** cấm third-party dependency (quy tắc đó của Cicada, `docs_android-plan.md:33`); chi phí thật là kiến trúc + signaling + APK, nên hạ 5→4 **[SL]**. Vẫn "Không chen vào cuộc gọi Zalo/Messenger/Telegram/Viber" |
| **I18** | Thêm runtime OCR (Tesseract/PaddleOCR/ONNX) làm lưới an toàn khi app không expose node | 2 | 3 | **0,67** | **[ĐKC]** | t4 §8.2: hiện có whisper.cpp/ORT — **chưa có OCR engine** → chi phí = thêm runtime + tăng APK; trễ 0,5–1,5 s. **Đính chính t6 E2:** "repo cấm third-party" là sai → chi phí hạ 4→3 **[SL]** |
| **I19** | sherpa-onnx speaker diarization | 1 | 3 | **0,33** | **[ĐKC]** | t3 §6,§12 #7: chỉ cần khi mở rộng họp nhóm; "Đừng đầu tư vào đây trước khi giải xong vấn đề capture" |

### 2.4. Nhóm D — **KHÔNG làm** (bằng chứng cứng, để khỏi tranh luận lại)

| Không làm | Lý do | Bằng chứng |
|---|---|---|
| Bơm PCM vào mic của app khác khi chưa root | Không tồn tại API; chỉ hook `AudioRecord`/HAL | t4 §11 #2, §2.3; t1 §3 |
| Bot tham gia cuộc gọi Zalo/Messenger/Telegram/Viber | 4 app không có SDK cho bot tham gia cuộc gọi | t4 §9.4 |
| Can thiệp cuộc gọi qua Telecom (`InCallService`) | Chỉ thấy cuộc gọi telecom, không thấy OTT VoIP | t4 §11 #5 |
| `TEN-VAD` | Apache-2.0 **+ điều khoản cấm cạnh tranh với Agora** | t3 §2 (LICENSE đọc nguyên văn) |
| `Piper1-gpl`, `espeak-ng` | GPL-3.0 → lan truyền khi nhúng APK | t3 §4 |
| `MMS-TTS-vie`, `F5-TTS-Vietnamese`, `SeamlessM4T v2`, `NLLB` | `cc-by-nc(-sa)-4.0` → phi thương mại | t3 §3,§4,§5 |
| LiveKit / Pipecat trong bản on-device | Không giải bài toán capture; thêm hạ tầng; WebSocket hiện tại đúng phạm vi | t3 §7,§12 |
| Coi `PROCESS_TEXT`/notification là trụ cột | Một chiều, do user khởi phát, dữ liệu 1 dòng | t4 §6.3,§7.3 |

---

## 3. Lộ trình chia phase

Nguyên tắc: **phase sau không mở khoá khi phase trước chưa có bằng chứng**. Không gắn thời lượng — nguồn không có số đo năng suất **[SL]**.

### Phase 0 — Sửa chỗ đang sai, dọn rủi ro phát hành

**Việc:** I1, I2, I4, I5, I10 (I10 là tuỳ chọn nhỏ, cùng vùng mã overlay).
**Exit criteria [ĐKC làm căn cứ]:**
- Không còn vòng tự dịch **ở cả hai chế độ**: đo riêng (a) local — đã có `STREAM_NOTIFICATION` qua `separateFromCapture` (`AndroidTts.kt:277`, `TranslationService.kt:227,521`), cần xác nhận bằng đo; (b) WS/`AudioPlayer` — cần `excludeUid` hoặc `USAGE_ASSISTANT` (t6 E4; t4 §2.5, t1 §3).
- Không còn provider `cc-by-nc` trên đường mặc định; `edge-tts` chỉ bật khi người dùng chọn (t3 §11).
- Không còn `addMatchingUsage(USAGE_VOICE_COMMUNICATION)` (t4 §12).
**Vì sao phase 0 trước:** tất cả đều rẻ, đều sửa lỗi đang chạy, và I1 là điều kiện để bất kỳ phép đo audio nào ở phase sau không bị nhiễu **[SL]**.

### Phase 1 — Tầng chữ: **đo trước, code sau**

**Việc:** 5 phép đo ở §4 (M1–M5) → rồi I6 (+ I3 nếu M5 dương tính).
**Exit criteria:**
- Có bảng "app × a11y node" cho Zalo/Messenger/Telegram/Viber (t4 §10 hướng dẫn đo bằng `uiautomator dump`).
- Overlay phụ đề chạy được trên **ít nhất 1** app có cây a11y đọc được; các app còn lại ghi rõ "không hỗ trợ".
- Nếu M1 âm tính toàn bộ (app không expose node) → **chuyển thẳng sang I18 (OCR)** hoặc dừng nhánh này, không viết parser cho app không đọc được **[SL]**.
**Rủi ro phải quyết tại phase này:** Play policy hạn chế Accessibility cho mục đích không phải trợ năng → cân nhắc kênh phát hành APK trực tiếp (t4 §3.4).

### Phase 2 — Chiều ra + kênh phụ

**Việc:** I8 (IME), I11 (notification listener).
**Exit criteria:** dịch được chữ mình sắp gửi và chèn lại ô soạn của cả 4 app; biết có tin mới qua notification và chuyển sang overlay đọc đầy đủ.
**Phụ thuộc:** cần kết quả M1 (nếu app chặn IME đọc text — t4 §5.3 — thì ghi nhận giới hạn, không che).

### Phase 3 — Chất lượng on-device

**Việc:** I9 (sherpa partial), I7 (Piper), I12 (VAD hoặc sửa docs), I13 (Oboe), I14 (CTranslate2), I15 (đo Voxtral).
**Điều kiện mở khoá cứng:** I9 **chỉ bắt đầu khi** có câu trả lời license cho trọng số streaming tiếng Việt (t3 §14 câu 1) — không mặc định Apache-2.0 chỉ vì sherpa-onnx là Apache-2.0 (t3 §1 cảnh báo).
**Exit criteria:** có số đo `asr.partial` end-to-end (độ trễ tới chữ đầu tiên) trên máy thật; `docs/ARCHITECTURE.md` khớp với mã.

### Phase 4 — Chỉ khi mở rộng phạm vi sản phẩm

**Việc:** I16 (Shizuku), I17 (VoIP riêng), I18 (OCR), I19 (diarization).
**Điều kiện:** I16/I17 là **quyết định sản phẩm** (bắt người dùng cài Shizuku + ADB; hoặc tự chọn đưa WebRTC/SFU vào — repo **không** cấm third-party, đính chính t6 E2 — t4 §4, §9.2), không phải quyết định kỹ thuật → cần người quyết trước khi làm **[SL]**.

---

## 4. Phải đo trước khi cam kết (gộp từ t3 §14 + t4 §13)

| Mã | Câu hỏi | Cách đo (nguồn) | Chặn cái gì |
|---|---|---|---|
| **M1** | Cây a11y của Zalo/Messenger/Telegram/Viber có text node không? | `adb shell uiautomator dump`, đếm node có `text` khác rỗng (t4 §10 bước 1) | Toàn bộ I6 |
| **M2** | `usage` thật của cuộc gọi từng app có phải `USAGE_VOICE_COMMUNICATION`? | `AudioManager.getActivePlaybackConfigurations()` khi đang gọi (t4 §10 bước 3) | Chứng minh I2/I4 đúng |
| **M3** | Trong lúc gọi, mic app thứ ba có bị `isClientSilenced()`? | `AudioRecordingConfiguration.isClientSilenced()` (t4 §2.4, §10 bước 4) | "Sống còn" của đường "loa ngoài + mic" (t4 §2.4) |
| **M4** | Shizuku `REMOTE_SUBMIX` có bắt được tiếng cuộc gọi Zalo thật? | e2e trên K70 (t4 §10 bước 5) | I16 |
| **M5** | `ACTION_PROCESS_TEXT` có hiện trong menu chọn của 4 app? | mở app, bôi đen, xem floating toolbar (t4 §13 câu 5) | I3 |
| **M6** | License trọng số streaming tiếng Việt (`csukuangfj*`, `stdo/PengChengStarling`) | xin xác nhận văn bản, hoặc tự convert từ `stdo/PengChengStarling` Apache-2.0 (t3 §14 câu 1) | I9 |
| **M7** | Chất lượng tiếng Việt của audio-LLM (Voxtral/Qwen2-Audio) | đo WER/BLEU trên fixture tiếng Việt trước khi đổi kiến trúc (t3 §14 câu 2) | I15 |
| **M8** | Energy VAD on-device cắt cụm có đủ tốt không (so với Silero)? | phát audio thật trên K70, đo tỉ lệ cắt sai/trễ; energy VAD **đã có** (`PcmFrames.hasSpeech`, `TranslationService.kt:653-655`) — t6 E1 | I12 |

---

## 5. Rủi ro

| Rủi ro | Mức | Bằng chứng | Cách xử |
|---|---|---|---|
| NLLB `cc-by-nc-4.0` đang trong đường dự phòng | **Cao** (chặn thương mại) | t3 §11 | I5 |
| `edge-tts` LGPLv3 + endpoint không chính thức | Trung bình–cao | t3 §4, §11 | I5 (ra khỏi mặc định) |
| Play policy với Accessibility API | Cao nếu phát hành qua Play | t4 §3.4 | Quyết kênh phát hành ở Phase 1 |
| `FLAG_SECURE` nội bộ làm đen ảnh OCR | Trung bình | t4 §8.2 (`OverlayService.kt:123`) | I10 + `takeScreenshotOfWindow` |
| MediaProjection consent mỗi phiên, token một lần (Android 14+) | Trung bình (UX) | t2 §2, t4 §8.1 | Thiết kế idempotent theo phiên — "không cache token" (t2 §7.5) |
| Shizuku = "root nhẹ", không phải API công khai | Trung bình (niềm tin người dùng) | t4 §4 ghi chú tier 1, §11 | I16 chỉ làm khi có quyết định sản phẩm |
| `FLAG_SECURE` chặn OCR ở Secret Chat | Thấp (phạm vi hẹp) **[SL]** — đây là câu hỏi mở của t4 §13, chưa đo | t4 §13 câu 6 | Ghi nhận giới hạn, không hứa |

---

## 6. Bảng truy vết: mỗi khẳng định của bản tổng hợp → nguồn

| Khẳng định trong tài liệu này | Nguồn |
|---|---|
| Cicada = tap audio hệ thống trừ self (macOS), process loopback (Windows) | t1 §1 |
| Cicada Android chỉ capture MEDIA/GAME/UNKNOWN, không bắt được cuộc gọi | t1 §1 (`Capture.kt:59-72`, `README.md:167`, `docs/android-plan.md:7,22,82-84`) + t2 §1 |
| Cicada overlay = `TYPE_APPLICATION_OVERLAY` / `NSPanel` / PiP, không inject view | t1 §2 |
| Cicada dùng virtual mic cấp OS (BlackHole/VB-Cable/Cicada Microphone); Android/iOS không có | t1 §3 |
| Cicada Android manifest không có a11y/IME/notification-listener (nhưng **có** share-target `ACTION_SEND` audio/video, 79 dòng) | §0.3 (đọc `manifest_AndroidManifest.xml:55-64,71,75`) |
| Cicada Android ASR trên cloud, on-device chỉ voiceprint | t1 §4 |
| LiveVoice on-device ASR + WER PhoWhisper 9,96 % vs 30,28 % | t3 §1 (`AsrModels.kt`, `docs/QUALITY-UPGRADE-PLAN.md`) |
| LiveVoice dùng `USAGE_MEDIA` cho TTS ở đường `AudioPlayer`, không `excludeUid`; **đường local đã tách khỏi capture** bằng `STREAM_NOTIFICATION` | §0.3 (`AudioPlayer.kt:70-73`, grep 0 hit) + `AndroidTts.kt:252-280,277`, `TranslationService.kt:227,521` (t6 E4) |
| LiveVoice overlay đã đúng chuẩn, luôn `FLAG_SECURE` | §0.3, t4 §2.5 |
| LiveVoice chưa có a11y/IME/notification/share trong manifest | §0.3 (manifest `AndroidManifest.xml:4-16,43-53`) + t4 §2.5 |
| Nhánh `USAGE_VOICE_COMMUNICATION` là dead path | t4 §2.1 + AOSP `AudioPlaybackCaptureConfiguration.java:38-40` |
| Không có API bơm PCM vào mic app khác khi chưa root | t4 §11 #2, §2.3 |
| `asr.partial` có trong hợp đồng nhưng whisper.cpp không sinh partial thật | t3 §12 #2 + `docs/CONTRACT.md:65,69-71` |
| Silero VAD có trong tài liệu (`docs/ARCHITECTURE.md:62`), trong mã chỉ có **energy VAD** (`PcmFrames.hasSpeech`, `TranslationService.kt:653-655`) — lệch ở tên mô hình | t3 §2 (đã đính chính theo t6 E1) |
| NLLB NC / edge-tts LGPL / M2M-100 MIT / Piper MIT có voice vi | t3 §3, §4, §11 |
| sherpa-onnx streaming vi WER 7,09 vs 17,94; license trọng số chưa xác định | t3 §1, §14 câu 1 |
| 6 đường chạy song song + giới hạn chưa root | t4 §0, §11 |
| Điều kiện tiên quyết a11y/overlay/projection theo API level | t2 §1–§6 |

---

## 7. Những gì tài liệu này **không** nói (để không bị đọc quá)

1. **Không** khẳng định LiveVoice "chạy được trên Zalo/Messenger" — chưa có phép đo nào trên 4 app (§4 M1, M2, M5) **[ĐKC t4 §13]**.
2. **Không** khẳng định chất lượng tiếng Việt của Piper/voxtral/sherpa tốt hơn stack hiện tại — chỉ khẳng định về license và các số đo của bên thứ ba **[ĐKC t3 §14 câu 2]**.
3. **Không** đưa ra thời lượng cho các phase: nguồn không có dữ liệu năng suất, và mọi con số sẽ là bịa **[SL]**.
4. **Không** khuyến nghị đổi sang Cicada/port Cicada — §1.2 kết luận ngược lại: phần copy được đã copy xong **[SL từ §1]**.
5. Các mục **[CHƯA]** trong §1 (dòng 10, 11, 13) là **ô trống của kiến thức**, không phải "Cicada không có". Muốn điền phải đọc thêm mã Cicada (t1 ghi rõ `ios/RoomListen.swift`, `SampleHandler.swift` còn ở mức "chưa đọc kỹ").
