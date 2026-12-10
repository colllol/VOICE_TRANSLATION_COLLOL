# Bộ 6 ngôn ngữ — phạm vi, định tuyến, giới hạn

Cập nhật: 2026-12-04 · Nhánh `voice-plugin-v2`

D4 của dự án yêu cầu *"≥ 80 % câu đạt trên bộ 6 ngôn ngữ"* nhưng trước đây danh sách
6 ngôn ngữ chưa được viết ở đâu, chỉ có câu "thiếu 4 ngôn ngữ" trong báo cáo chất
lượng. Tài liệu này chốt danh sách, chốt đường đi của một câu qua hệ thống, và ghi rõ
phần nào **đã có hạ tầng** so với phần nào **chưa có số đo**.

## 1. Danh sách chuẩn

| Mã | Ngôn ngữ | ASR (whisper) | MT OPUS-MT | TTS edge-tts | TTS Google (BCP-47) |
|---|---|---|---|---|---|
| `vi` | Tiếng Việt | ✅ đa ngữ + PhoWhisper (on-device) | ✅ trực tiếp với `en` | `vi-VN-HoaiMyNeural` | `vi-VN` |
| `en` | English | ✅ đa ngữ | ✅ trực tiếp với mọi ngôn ngữ còn lại | `en-US-AriaNeural` | `en-US` |
| `zh` | 中文 | ✅ đa ngữ | ✅ trực tiếp với `en` | `zh-CN-XiaoxiaoNeural` | `zh-CN` |
| `ja` | 日本語 | ✅ đa ngữ | ✅ trực tiếp với `en` | `ja-JP-NanamiNeural` | `ja-JP` |
| `ko` | 한국어 | ✅ đa ngữ | ✅ trực tiếp với `en` | `ko-KR-SunHiNeural` | `ko-KR` |
| `de` | Deutsch | ✅ đa ngữ | ✅ trực tiếp với `en` | `de-DE-KatjaNeural` | `de-DE` |

Nguồn chuẩn duy nhất: `engine/livevoice_engine/langs.py` → `SUPPORTED_LANGS`. Cùng
danh sách đó được:

- `/health` trả về trong trường `languages` (kèm tên hiển thị);
- `LANGS` của `MainActivity.kt` dùng để vẽ danh sách chọn (thứ tự và nội dung phải khớp);
- `test/quality/lang_cases.json` khai báo ở khoá `languages`, và
  `engine/tests/test_langs.py` **chặn** nếu hai bên lệch nhau.

## 2. Một câu đi qua hệ thống

```
mic/call audio → VAD (Silero) → ASR (Faster-Whisper) → MT → TTS → loa
                                     │                  │
                              ngôn ngữ nhận được   ngôn ngữ đích
```

- **ASR**: Faster-Whisper `small`/`base` là model đa ngữ, phủ cả 6. Tiếng Việt có
  thêm PhoWhisper (fine-tune, tốt hơn hẳn — xem `docs/ONDEVICE-BENCH.md`).
- **MT**: hai lựa chọn, xem mục 3.
- **TTS**: engine dùng Google Cloud TTS, thiếu key thì lùi về edge-tts, thiếu mạng nữa
  thì `tone-tts` (tiếng bíp) và `/health` ghi rõ trong `fallbacks`. Trên máy, app dùng
  TTS hệ thống — máy không có gói giọng ngôn ngữ đó thì app báo rõ chứ không im lặng.

## 3. Định tuyến MT: trực tiếp hay qua tiếng Anh

OPUS-MT phát hành **một model cho mỗi cặp**, và các model dự án dùng đều là `X-en`.
Vì vậy trong bộ 6:

| Cặp | Đường đi | Số chặng |
|---|---|---|
| `en → X` và `X → en` (X ∈ vi, zh, ja, ko, de) | trực tiếp | 1 |
| `X → Y` với X, Y ≠ en (ví dụ `vi → de`, `zh → ja`) | `X → en → Y` | 2 (pivot) |

Quyết định này nằm ở `langs.plan_route()` và trả về `"direct"`, `"pivot"`, `"same"`
hoặc `None`. `OpusMt.supports()` dùng đúng hàm đó, nên **không có cặp nào trong bộ 6 bị
bỏ trống** — có test `test_every_supported_pair_is_translatable_without_a_gap` chặn.

Hệ quả phải đọc trước khi tin số đo:

1. **Chất lượng**: pivot là hai lần dịch, sai số nhân lên. Câu đúng ở `en→de` có thể
   sai ở `vi→de→…`. Đừng lấy điểm cặp trực tiếp để suy ra điểm cặp pivot.
2. **Độ trễ**: pivot gấp đôi số lần gọi model (≈ 0,7–0,9 s thay vì 0,35 s mỗi câu trên
   CPU), làm ngân sách 900 ms càng khó giữ.
3. **NLLB** là đường lùi một model duy nhất cho cả 6 ngôn ngữ, nhưng chậm hơn nhiều
   (xem `docs/QUALITY-REPORT.md`). Nó cũng bị giới hạn trong bộ 6: hỏi ngôn ngữ ngoài
   danh mục sẽ trả `supports() == False`.

### Nâng chất lượng riêng cho cặp vi↔en (tùy chọn)

Hai biến sau **không đổi** đường đi pivot của 4 ngôn ngữ còn lại, và mặc định để trống:

| Biến | Giá trị | Hiệu ứng |
|---|---|---|
| `LV_ASR_MODEL_VI` | `diepho/PhoWhisper-small-ct2` | Khi `session.start` khai báo nguồn `vi`, dùng model fine-tune thay vì whisper đa ngữ. **Chưa khuyến khích**: xem cảnh báo bên dưới. |
| `LV_MT_VI_EN` | `envit5` | Chỉ cặp `vi↔en` dùng EnViT5; các cặp khác vẫn OPUS-MT. chrF++ trung bình: `vi→en` 0,5671 → 0,6835, `en→vi` 0,3961 → 0,7419 |

Số trên đo trên fixture TTS trong `test/quality/lang_cases.json`, dùng để **so hai cấu hình
với nhau**, không phải chất lượng tuyệt đối của giọng thật. Điểm khác biệt có ý nghĩa nằm
ở nghĩa: OPUS-MT bỏ "được dời" và "tomorrow", EnViT5 giữ lại cả hai.

**Cảnh báo về `LV_ASR_MODEL_VI`**: WER 0,0000 ở trên chỉ đo khi transcribe nguyên file WAV
(whole-file). Trên đường thật của engine — audio đã qua VAD, cắt theo utterance — PhoWhisper
small nghe sai ("cuộc **học**" thay vì "cuộc **họp**", mất chữ đầu "ng**gửi**") và bịa thêm
câu không có trong audio (hallucination), trong khi whisper-small mặc định sạch. Decode guards
(temperature, compression_ratio, no_speech/log_prob thresholds) không khắc phục được; thêm
đệm im lặng đuôi cũng không ổn định (cửa sổ hẹp, chạy lại cho kết quả khác nhau). Giữ mặc định
whisper-small cho đến khi có benchmark VAD-cut riêng.

Cả hai model nạp lười ở câu đầu tiên thuộc ngôn ngữ/cặp tương ứng, nên phiên không dùng
tiếng Việt không phải tải thêm weights. Lỗi nạp được hạ cấp về model cũ và báo qua
`runtime_fallbacks()` trong `/health`.

**Giấy phép**: hai repo CTranslate2 đã đo (`diepho/PhoWhisper-small-ct2`,
`diepho/PhoWhisper-base-ct2`) đều khai **apache-2.0** trên HuggingFace;
`VietAI/envit5-translation` là **openrail** (có điều khoản hạn chế mục đích dùng), nên
phải bật có ý thức khi phát hành thương mại. OPUS-MT (`apache-2.0`) vẫn là mặc định.

## 4. Kiểm tra ngôn ngữ ở biên phiên

`session.start` được kiểm **một lần** thay vì báo lỗi từng cụm nói:

- `targetLang` bắt buộc thuộc bộ 6;
- `sourceLang` được `auto` (ASR tự nhận diện) **trừ khi** `direction = "both"`, vì lane
  chiều về lấy `sourceLang` làm đích — `auto` ở đó tạo ra lane có đích không xác định;
- mã được chuẩn hoá trước khi vào pipeline (`en-US` → `en`), vì Whisper và OPUS-MT đều
  tra theo mã 2 ký tự.

Sai thì engine trả `error` với `code = UNSUPPORTED_LANG`, không mở phiên.

## 5. Giới hạn đang biết

1. **Bản dịch tham chiếu zh/ja/ko/de do AI soạn**, chưa qua người bản ngữ. Dùng để chấm
   hồi quy, **không** dùng để công bố chất lượng tuyệt đối. Ghi rõ trong
   `test/quality/lang_cases.json` (`reference_note`).
2. **Chưa có số đo cho 4 ngôn ngữ mới.** Harness đã sẵn sàng nhưng cần cài
   `transformers` + tải model OPUS-MT cho 4 cặp mới; môi trường dev hiện tại chưa có.
   Vì vậy D4 vẫn **chưa đạt** — không được đánh dấu đạt khi chưa chạy.
3. **Model MT on-device chỉ có `en ↔ vi`.** Chọn cặp khác ở chế độ "trên máy này" sẽ
   hiện "Thiếu model dịch X-Y" và chỉ hiện chữ nhận dạng; muốn dịch phải dùng chế độ
   qua server LAN.
4. **ASR on-device cho zh/ja/ko/de** dùng `whisper-base` đa ngữ; chưa đo WER trên máy
   cho bốn ngôn ngữ này.

## 6. Cách thêm hoặc bớt một ngôn ngữ

1. `engine/livevoice_engine/langs.py`: sửa `SUPPORTED_LANGS` + `LANG_NAMES`.
2. `engine/livevoice_engine/providers/edge_tts.py` (`DEFAULT_VOICES`) và
   `providers/gcloud_tts.py` (`_LANG_TO_BCP47`): thêm giọng/mã vùng.
3. `android/.../MainActivity.kt`: thêm vào `LANGS`.
4. `test/quality/lang_cases.json`: thêm khoá ngôn ngữ cho **mọi** câu + `voices`.
5. Chạy `python -m pytest engine/tests/test_langs.py -q` — test sẽ chặn nếu corpus và
   registry lệch nhau.

## 7. Lệnh kiểm thử

```powershell
# Registry + định tuyến (không cần model, chạy được ngay)
$env:PYTHONPATH="$pwd\engine"; python -m pytest engine/tests/test_langs.py -q

# Sinh audio 6 ngôn ngữ (cần mạng + edge-tts + PyAV)
python test/fixtures/make_fixtures.py

# Chấm WER + chrF++/adequacy: 10 cặp "star" (mọi ngôn ngữ <-> en)
python test/quality/eval_quality.py --asr-model small --pairs star

# Chấm cả 30 cặp có thứ tự (gồm 20 cặp pivot) — chậm hơn đáng kể
python test/quality/eval_quality.py --pairs all
```

Kết quả ghi vào `test/quality/eval_quality.json` (không commit). Mỗi dòng MT có trường
`route` = `direct`/`pivot` để không trộn hai loại số với nhau.
