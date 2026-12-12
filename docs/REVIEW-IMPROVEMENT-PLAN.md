# Rà soát `cải tiến.md` (PLAN-IMPROVEMENT + PLAN-NEXT-HORIZON)

Ngày: 2026-12-12 · Nhánh: `voice-plugin-v2` @ `8314393` · Người rà: Hermes
Đối tượng: bản kế hoạch do người dùng và Qwen-4-Max soạn, chưa thực thi.

Quy ước bằng chứng: **[ĐO]** = chạy/lệnh trên máy này hôm nay; **[ĐỌC CODE]** = đọc
file:dòng trong repo; **[API]** = gọi API công khai (Hugging Face) để xác nhận license.

Mục tiêu của bản rà này không phải khen/chê bản kế hoạch, mà là tách **cái đã đúng và
đã kiểm chứng** khỏi **cái sai, cái lỗi thời, cái mâu thuẫn với số đo trong repo**, để
roadmap không bị xây trên chỗ trống.

---

## 1. Những kết luận của bản kế hoạch đã được kiểm chứng

| # | Bản kế hoạch nói | Bằng chứng |
|---|---|---|
| 1 | Android không cho app thường thu tiếng cuộc gọi VoIP của app khác | **[ĐO]** Bật `SOURCE_CALL` (MediaProjection) đúng lúc Telegram đang gọi: logcat `playback: frames=1000 bytes=640000 silent=1000` trong hơn 20 s, kèm `AudioRecordImpl [audioRecordData][mute] ... uid 10312 sessionId 42585`, và `chưa nhận được âm thanh cuộc gọi sau 15000 ms`. `audio_policy` lúc đó: `AudioRecord Clients (1): uid 10340 ... Source: 7 (VOICE_COMMUNICATION)`. Xem `.agent-teams/reports/telegram-live-call.md` |
| 2 | Nhánh `USAGE_VOICE_COMMUNICATION` trong `openPlaybackRecord` là dead path | **[ĐỌC CODE]** `android/app/src/main/java/com/livevoice/app/TranslationService.kt:1065-1072` — `makers[1]`. Mạnh hơn "dead": `AudioPlaybackCaptureConfiguration.Builder.addMatchingUsage()` của AOSP chỉ chấp nhận `USAGE_MEDIA/USAGE_GAME/USAGE_UNKNOWN`, mọi usage khác ném `IllegalArgumentException`, nên cấu hình này không bao giờ build xong — nó luôn rơi vào `catch` ở `:1081-1083` rồi `continue` |
| 3 | NLLB là rủi ro license cao nhất đang tồn tại trong đường chạy | **[ĐỌC CODE]** `engine/livevoice_engine/config.py:103` mặc định `LV_MT_MODEL=facebook/nllb-200-distilled-600M`; `providers/registry.py:99-101` chuỗi dự phòng `opus-mt -> nllb/fake`. **[API]** `facebook/nllb-200-distilled-600M` = `cc-by-nc-4.0`; `Helsinki-NLP/opus-mt-en-vi` = `apache-2.0`; `facebook/m2m100_418M` = `mit`. **[ĐỌC CODE]** `docs/adr/ADR-007-on-device-runtime.md:56` đã loại NLLB khỏi baseline on-device — tức ADR và code engine đang nói hai điều khác nhau |
| 4 | `pipeline.load()` chạy trên main thread | **[ĐỌC CODE]** `TranslationService.kt:221` (`onStartCommand` → `startLocalSession`) → `:265 val report = pipeline.load()`. Không có `Thread`/`Dispatcher` nào bọc; các `Thread(...)` chỉ xuất hiện ở `:243,301,349,351,353`, đều **sau** dòng 265 |
| 5 | WS: `tMs` phải là Long | **[ĐỌC CODE]** `Protocol.kt:88 put("tMs", tMs.toInt())`, `Protocol.kt:99 put("t", tMs.toInt())`. Nguồn là `SystemClock.elapsedRealtime()` (`TranslationService.kt:734`), Long, tràn `Int` sau 2^31 ms ≈ 24,8 ngày uptime → timestamp âm, mọi số latency sai. Nặng hơn mô tả trong kế hoạch ("tách seq khỏi timestamp" là chưa đủ) |
| 6 | Phải đếm frame rơi khi `send()` trả false | **[ĐỌC CODE]** `WsClient.kt:61-65`: `ws.send(payload)` — giá trị Boolean bị bỏ, không log, không đếm |
| 7 | Chưa có IME / `ACTION_PROCESS_TEXT` / a11y / QS Tile | **[ĐỌC CODE]** grep `InputMethodService|PROCESS_TEXT|AccessibilityService|TileService` trên `AndroidManifest.xml` + `app/src/main/java/**` = **0 hit**. Đây là đất trống thật, không phải "đã có một nửa" |
| 8 | Chưa có `THIRD-PARTY-NOTICES` | **[ĐỌC CODE]** không tồn tại file nào như vậy ở gốc repo |
| 9 | sherpa-onnx + zipformer vi là nguồn phù hợp | **[API]** `stdo/PengChengStarling`: `cardData.license=apache-2.0`, `language` gồm `vi`, **đã có sẵn ONNX transducer** (`encoder/decoder/joiner-epoch-75-avg-11-chunk-16-left-128.onnx`), `tokens.txt`, `bpe.model`, `config.json`, và file `errs-gigaspeech2-vi_cuts_test_lowercase-...txt` (lỗi từng câu ⇒ tính được WER vi thật thay vì tin con số trên model card) |
| 10 | Piper có giọng tiếng Việt permissive | **[API]** `rhasspy/piper-voices` có `vi/vi_VN/{vais1000, 25hours_single, vivos}`; `vais1000` vừa được regenerate ("Regenerate en_US sam, vi_VN vais1000…") |

Kết luận nền của bản kế hoạch (§0) là **đúng và giờ đã có số đo**, không còn là suy luận
từ mã nguồn AOSP.

---

## 2. Chỗ sai, chỗ lỗi thời — phải sửa trước khi dùng làm roadmap

| # | Bản kế hoạch viết | Thực tế trong repo |
|---|---|---|
| E1 | Track A: "Port fix round-3 (bọc `RejectedExecutionException`, join 500 ms) về `voice-plugin-v2`" | **Đã xong** từ trước khi merge: `TranslationService.kt:1284 CAPTURE_JOIN_MS = 500L`, `:1148 capture?.join(CAPTURE_JOIN_MS)`, `:503` và `:518` xử lý `RejectedExecutionException`. Đây không còn là việc |
| E2 | Nghiệm thu: "158+ test pass" | **[ĐO]** 241 test: Android **149 test / 16 class / 0 fail / 0 skip** (`app/build/test-results/testDebugUnitTest`) + engine **92 passed, 4 skipped** |
| E3 | "Xóa dead path … (`TranslationService.kt:830-834`)" | Sai vị trí. `:830-834` là vòng đọc/resample (`resampler.feed`). Dead path nằm ở `:1065-1072` |
| E4 | "Trọng số zipformer … **tự convert**" | Không cần convert: repo HF đã export ONNX đúng chuẩn sherpa-onnx. Việc thật là tải 3 file ONNX + `tokens.txt` + `bpe.model`, khớp tên file với loader, rồi đo |
| E5 | "Thay NLLB → **M2M-100 (MIT)** hoặc bỏ" | Không cần và có hại. `opus-mt` đã `apache-2.0` và **đang là đường mặc định** (`LV_MT=auto` → opus, `registry.py:99`); NLLB chỉ là fallback. M2M-100 418M thêm ~1,8 GB, en↔vi yếu hơn NLLB, chậm hơn opus trên CPU. Cách đúng: **bỏ `nllb` khỏi chuỗi mặc định** (hoặc gate sau cờ + cảnh báo), giữ opus; M2M-100 chỉ để dành cho cặp ngôn ngữ hiếm nếu có ngày cần |
| E6 | Track B: "WER vi ≤ 0,13" | Mốc này không nói đo trên bộ nào. `docs/QUALITY-REPORT.md:41` đã ghi WER trung bình **0,080** (5/6 câu, `small` beam 1) trên 6 fixture; fixture `local_vi40` là bộ khác. Nếu không chỉ rõ bộ + reference, tiêu chí này "đạt" một cách vô nghĩa |
| E7 | Track B: "RTF < 0,5" | **Đã đạt sẵn**: decode 1013–1080 ms cho 3,29–3,48 s audio ⇒ RTF 0,29–0,31 (đo hôm nay, PhoWhisper-base beam 2 trên CPU này). RTF không phải nút thắt; nút thắt là **wall-clock** sau khi dứt câu: hangover 250 + decode ~1000 + MT ~350 = **1,67–1,79 s** |
| E8 | Bảng chọn MT chỉ có "NLLB → M2M-100 hoặc bỏ" | **Bỏ sót EnViT5** — repo đã có provider opt-in và số đo: chrF++ `vi→en` 0,5671 → **0,6835**, `en→vi` 0,3961 → **0,7419** (`docs/USER-GUIDE.md:59`, `docs/LANGUAGES.md:75`), license openrail (không NC). Đây là mức tăng chất lượng lớn nhất **đang có sẵn**, rẻ hơn mọi track khác, mà bản kế hoạch không nhắc một chữ |

Ngoài ra, bản `.md` gửi kèm bị escape `\*\*` toàn văn (lỗi export markdown) — chỉ là lỗi
trình bày, nhưng nếu đưa vào repo thì nên làm sạch.

---

## 3. Mâu thuẫn nội bộ trong repo sau khi merge (ưu tiên cao nhất)

Sau khi `feat/webrtc-1on1-call` vào `voice-plugin-v2`, tồn tại hai phát biểu trái nhau:

- **Code**: `config.py:79-97` — khi `speed_profile == "fast"` và `LV_ASR_MODEL_VI` rỗng,
  tự trả `diepho/PhoWhisper-base-ct2`; docstring ghi số đo 897/977 ms và ví dụ
  "`dời sang ba giờ chiều mai`" so với whisper-base "`dựa săng 3 giờ chụp máy`".
- **Docs**: `docs/LANGUAGES.md:81-85` và `docs/USER-GUIDE.md:57` — PhoWhisper "nghe sai
  (`cuộc học` thay vì `cuộc họp`, mất chữ đầu) và bịa thêm câu", **chưa khuyến khích**.

Cả hai đều có số đo đứng sau, nhưng đo hai thứ khác nhau: cảnh báo ở docs dựa trên
**PhoWhisper-small** trên audio đã qua VAD; số của nhánh call là **PhoWhisper-base, beam 2,
pre-roll 200 ms**. Để nguyên thì người đọc docs tưởng mặc định là whisper, còn code thì
mặc định chạy model mà docs cấm.

Việc cần làm (rẻ, ~1 ngày): đo `small` vs `base` trên **cùng** fixture và **cùng** điều kiện
VAD-cut, chốt **một** bảng, rồi hoặc sửa docs, hoặc bỏ auto-route. Không chốt chỗ này thì
mọi số WER của Track B đều vô nghĩa vì không biết baseline là gì.

Kèm theo: `vi_01` vẫn sai nội dung (`tranh chào và hẹn gặp lại.`, `tình trạng này.`) và chưa
ai giải thích. Phải xử lý trước khi tin bất kỳ WER nào của nhánh `vi`.

---

## 4. Kiến trúc 4 mode — đồng ý, nhưng trọng số phải đổi

Sơ đồ 4 mode khớp với những gì code đã có (`SOURCE_MIC` / `SOURCE_CALL` / `SOURCE_CALL_REMOTE`
+ WS LAN + on-device). Ba ghi chú:

1. **MODE MEDIA không bao giờ phục vụ cuộc gọi.** Đo hôm nay chứng minh điều đó bằng số
   (`silent == frames`). Giá trị còn lại của nó là YouTube / phim / voice note. Đừng để nó
   chiếm chỗ trong phần mô tả sản phẩm.
2. **MODE LISTEN (Shizuku) là đường duy nhất còn lại** cho "dịch cuộc gọi app khác" sau khi
   MediaProjection bị loại. Vì vậy nó xứng đáng được probe **trước** Track B, không phải sau.
3. **MODE CHAT (IME)** là mảnh duy nhất chạm được mục tiêu "B không cài gì" ở chiều ra. Đồng ý.

---

## 5. Thứ tự tôi đề xuất (thay cho §7 "3 việc")

| Ưu tiên | Việc | Thời gian | Vì sao đứng ở đây |
|---|---|---|---|
| **P0** | Dọn rủi ro đang chạy: bỏ dead path `VOICE_COMMUNICATION`; `tMs` → Long; đếm frame drop; `pipeline.load()` ra khỏi main thread; NLLB ra khỏi chuỗi mặc định; `THIRD-PARTY-NOTICES` | 0,5–1 ngày | Không phải nghiên cứu, chỉ là sửa đúng. `pipeline.load()` trên main thread là nguồn ANR thật, và NLLB `cc-by-nc` đang nằm trong đường chạy của mọi bản cài |
| **P1** | Giải mâu thuẫn PhoWhisper (§3): đo small vs base cùng điều kiện → chốt một bảng → sửa docs hoặc bỏ auto-route | 1 ngày | Điều kiện tiên quyết để mọi số WER sau này có nghĩa; và đang có mặc định trái với tài liệu |
| **P2** | Probe Shizuku `REMOTE_SUBMIX` e2e với Telegram/Zalo thật | 1–2 ngày | Quyết định sống/chết của con đường **duy nhất** còn lại cho cuộc gọi app khác. Trượt thì ghi bằng chứng và đóng vĩnh viễn, đừng để treo |
| **P3** | Spike zipformer: WER vi trên `local_vi40` + RTF trên K70, **trước** khi viết AAR | ~1 tuần | Đòn bẩy trải nghiệm lớn nhất, nhưng chỉ có nghĩa sau P1 (có baseline đúng) |
| **P4** | IME dịch-trước-khi-gửi (`InputMethodService` + mic + `commitText`) | 1–2 tuần | Đường hợp pháp duy nhất cho chiều ra khi B không cài gì |
| **P5** | Bật EnViT5 cho `vi↔en` sau khi đo lại trên fixture mic thật | 0,5 ngày | Ăn ngay +0,12 chrF++ (vi→en), license sạch, không cần model mới |

---

## 6. Chỗ tôi không đồng ý về cách chia việc

- **Track A gộp "đo" với "dọn rủi ro" và làm gate cho C/D.** Năm probe trong A gồm cả
  `uiautomator dump` 4 app — cái đó chỉ cần cho Track C (a11y), không nên chặn D.
- **§7 "nếu chỉ làm được 3 việc" bỏ mất việc rẻ nhất và đang sai** (mâu thuẫn PhoWhisper,
  `tMs` Int). Ba việc đó đúng về mặt chiến lược nhưng để nguyên P0 thì sản phẩm vẫn đang
  chạy sai trong lúc làm ba việc lớn.
- **Track E đặt TURN/coturn lên đầu.** CALL đã chạy được trong LAN; thứ còn thiếu là **độ
  trễ sau khi có partial**, không phải hạ tầng TURN. TURN chỉ cần khi bán cho người ngoài LAN.
- **Nghiệm thu "không ANR start/stop"** trùng đúng với P0 (`pipeline.load()`), nên gộp lại
  chứ đừng để hai nơi.

---

## 7. Những gì bản kế hoạch làm tốt và nên giữ nguyên

- Tách rõ "app thường không làm được gì" bằng ba bằng chứng độc lập, không hứa hão.
- Nguyên tắc "license sạch / đo được mới hứa / không chống lại Android" — rất đúng, và đã
  được tuân thủ trong suốt bản kế hoạch.
- Ý "lõi nâng một lần, lợi cả 4 mode" — đúng về kỹ thuật, và code hiện tại đã gần như vậy
  (pipeline tách khỏi nguồn audio).
- Việc ghi ADR cho những thứ **không** làm (PSTN, voice cloning, OCR trước a11y) — nên làm
  thật, vì nó chặn được tranh luận lặp lại.
