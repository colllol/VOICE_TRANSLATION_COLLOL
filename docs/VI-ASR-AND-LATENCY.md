# Chất lượng ASR tiếng Việt và độ trễ thật của pipeline LAN

> Đo trên máy dev Windows (Ryzen/8 lõi, không GPU rời dùng được), engine chạy
> `LV_SPEED_PROFILE=fast LV_VAD_HANGOVER_MS=250 LV_WARMUP=1`, WAV 16 kHz mono
> của bộ fixture `test/fixtures/wav/vi_0{1,2,3}.wav`. Mọi số dưới đây là **[ĐO]**
> bằng `.dsh-tmp/latency_probe.py` (nối WebSocket như client Android thật, gửi
> 20 ms mỗi nhịp, tính `sinceSpeechEndMs` từ khung cuối có năng lượng tới lúc
> nhận message), trừ khi ghi rõ **[ĐỌC CODE]**.

## 1. Ba lỗi làm chất lượng tiếng Việt kém — đã sửa

| Lỗi | Bằng chứng trước khi sửa | Sau khi sửa |
|---|---|---|
| Hangover áp hai lớp: `SileroVad(hangover_ms=240)` **và** `Segmenter(hangover_ms=250)` | đặt `LV_VAD_HANGOVER_MS=250` nhưng câu chỉ chốt sau ~550 ms | chỉ `Segmenter` giữ hangover |
| Warmup chỉ nóng `en→vi` | câu `vi→en` đầu tiên tốn **3981 ms** MT | nóng cả hai chiều ⇒ **86–465 ms** |
| Pre-roll 2 khung = 40 ms | `vi_02` mất tiếng đầu: ASR trả `"học đã được…"` thay vì `"cuộc họp đã được…"` | `LV_VAD_PRE_ROLL_MS=200` ⇒ trả đúng `"cuộc họp …"` |

## 2. Chọn model ASR cho tiếng Việt (cùng tốc độ, khác hẳn chất lượng)

> **Đã chốt lại ngày 2026-12-13 — đọc §2.1 trước bảng dưới.** Bảng này là số **giải mã
> nguyên file WAV (không qua VAD)** đo trước ngày đó, dùng để so tốc độ giữa các cỡ model.
> Nó **không** phải điều kiện engine chạy và **không** dùng để chọn model nữa.

Giải mã nguyên file (không qua VAD), CTranslate2 int8, CPU, mỗi model chạy nóng 1 lần
rồi lấy min của 2 lần:

| Model | `vi_02` (3,29 s) | `vi_03` (3,48 s) | Text `vi_02` |
|---|---|---|---|
| `whisper tiny` | 441 ms | 502 ms | `Cục học đại được dởi sang ba dở chiếu máy.` |
| `whisper base` | **989 ms** | **972 ms** | `Cục hợp đã được dựa săng 3 giờ chụp máy.` |
| `PhoWhisper-base` | 897 ms | 977 ms | `cuộc họp đã được giờ sang ba giờ chiều mai.` |
| `whisper small` | 2910 ms | 3063 ms | `Cuộc hợp đã được giờ sang 3 giờ chiều mai.` |
| `PhoWhisper-small` | 2893 ms | 3108 ms | `cuộc họp đã được đời sang ba giờ chiều mai.` |

### 2.1 Baseline chốt (2026-12-13)

Đo lại cả ba model dưới **đúng** điều kiện engine: `SileroVad(hangover_ms=0)` +
`Segmenter(hangover_ms=250, pre_roll_frames=10)`, frame 640 byte, 16 kHz mono, beam 2,
int8, chạy trong process (không HTTP). Mỗi cặp (model, fixture) chạy **2 lần**, text
giống hệt nhau. Bằng chứng: `test/quality/asr_phowhisper_small_vs_base.json`;
script: `.dsh-tmp/asr_small_vs_base_measure.py`.

Cột "cụm đầu" là cụm mà `Segmenter` trả về trước — đúng cái engine đưa cho ASR:

| Model | `vi_01` | `vi_02` | `vi_03` |
|---|---|---|---|
| `diepho/PhoWhisper-base-ct2` | 0,8889 · sai chữ đầu · `tranh chào và hẹn gặp lại.` | 0,1000 · `cuộc họp đã được giờ sang…` | 0,0000 |
| `diepho/PhoWhisper-small-ct2` | 0,7778 · `xin chào.` | 0,1000 · `cuộc học đã được đời sang…` | 0,0000 |
| `whisper small` (đa ngữ) | 0,7778 · `Xin chào.` | 0,3000 · `Cuộc hợp đã được giờ sang…` | 0,0909 · `hóa`/`hoá` |
| `whisper base` (đa ngữ, đường đi nếu không đặt model riêng) | 0,7778 · `Xin chào!` | **0,7000** · `dựa sáng 3 giờ chụy máy` | 0,0909 |

Thời gian giải mã cùng điều kiện (cụm `vi_02` dài 2,74 s): bản `base` 890–902 ms,
bản `small` 2700–2821 ms, whisper `small` 2875–2938 ms, whisper `base` 883 ms.

> **Cột thời gian ở trên không phải hằng số.** Đo lại trên cùng máy ngày 2026-12-13:
> máy nhàn rỗi 1075–1096 ms, còn khi engine đang chạy song song (process thứ hai cũng nạp
> torch/ct2) thì 1777–1840 ms. Chỉ bảng WER là tái lập được; muốn trích độ trễ thì phải
> đo lại bằng `test/quality/ws_latency_probe.py`. Ma trận `cpu_threads` × `beam` cho thấy
> sàn giải mã là **~1,1 s** cho câu 2,74 s và beam 2 **không** tốn thêm thời gian so với
> beam 1.

**Quyết định (áp dụng trong code): giữ auto-route.** Bản `base` không thắng 2/3 fixture
— thua `vi_01` và bịa thêm `và hẹn gặp lại`, hoà ở `vi_02`/`vi_03` — nhưng quy tắc
"không thắng thì bỏ auto-route" chỉ đúng nếu đường thay thế tốt hơn. Đường thay thế là
whisper `base` **đa ngữ**, và bản đó tệ hơn hẳn ở câu thật (`vi_02`: 0,7000 so với
0,1000) mà **không** nhanh hơn. Vì vậy `Settings.effective_asr_model_vi()` vẫn trả
`diepho/PhoWhisper-base-ct2` ở profile `fast`, `/health` báo
`faster-whisper:base|vi:diepho/PhoWhisper-base-ct2`, và `LV_ASR_MODEL_VI` dùng để
**ép** model khác (ví dụ bản `small` khi không cần độ trễ) hoặc tắt định tuyến bằng
`LV_ASR_MODEL`.

**`vi_01` vẫn sai nội dung, và lý do không phải model.** Cụm đầu `Segmenter` trả chỉ dài
**1,00 s** trong câu 3,43 s — câu bị ngắt sau "Xin chào," lâu hơn hangover 250 ms. Nối cả
câu thì bản `small` và whisper `small` đều đạt **WER 0,0000**, còn bản `base` vẫn sai chữ
đầu (`thinh chào bạn có nghe rõ tôi nói không`). Đây là việc của ngưỡng VAD
(`LV_VAD_HANGOVER_MS`, `LV_VAD_MIN_SPEECH_MS`), không phải của việc chọn model — và nó
cũng có nghĩa WER `vi_01` trong bảng trên **không** dùng để xếp hạng model.

**Beam cho nhánh tiếng Việt phải là 2, không phải 1.** Beam = 1 (mặc định cũ) nuốt
từ đầu câu: `vi_02` → `"học đã được dời…"`. Beam = 2 tốn thêm 150/54 ms và trả lại
`"cuộc họp…"`; beam = 5 không tốt hơn mà chậm hơn ⇒ `LV_ASR_BEAM_VI=2`. Beam này chỉ
áp dụng khi nhánh `vi` **có** model riêng; profile `fast` tự đặt nên mặc định đã dùng
beam 2, còn nếu `LV_ASR_MODEL` bị đặt tay thì nhánh `vi` dùng model chung với beam 1.

## 3. Độ trễ end-to-end đo được (sau khi sửa)

Hai lượt mỗi fixture, engine `fast` + hangover 250 ms + pre-roll 200 ms:

> Số trong mục này đo **trước** 2026-12-13, khi profile `fast` còn tự dùng
> `PhoWhisper-base` — tức **đúng** đường đi mặc định hiện tại, vì auto-route vẫn giữ
> (§2.1). Không cần đặt biến gì để tái lập.

| Fixture | `asr.final` sau khi hết tiếng | `asrMs` | `mt.final` sau khi hết tiếng | `mtMs` |
|---|---|---|---|---|
| `vi_02` | 1341 / 1373 ms | 1013 / 1031 | 1673 / 1733 ms | 341 / 365 |
| `vi_03` | 1378 / 1398 ms | 1071 / 1080 | 1786 / 1758 ms | 409 / 355 |

Trước các fix này cùng cấu hình cho `vi_02`/`vi_03` là **1500–1610 ms** (bản dịch
cuối) và chữ sai nghĩa (`The joint was based on three hours of sewing`). Nay
`vi_02` ra `The meeting is three o'clock tomorrow afternoon.` và `vi_03` ra
`Please send me a bill by the end of the week.`

### Kết luận về mục tiêu ≤ 1000 ms

**Chưa đạt, và không đạt được bằng faster-whisper trên CPU của máy này.** Sàn độ
trễ = hangover (250 ms) + thời gian giải mã + MT:

- giải mã `PhoWhisper-base` cho một câu 3,3 s tốn ~900–1100 ms (RTF ≈ 0,3 nhưng
  cộng overhead cố định ~600 ms của whisper trên cửa sổ ngắn);
- MT `opus-mt` 280–480 ms, TTS không nằm trên đường hiển thị.

Muốn ≤ 1 s phải đổi loại ASR, không phải chỉnh tham số: ASR streaming thật
(sherpa-onnx/zipformer hoặc Vosk) trả chữ theo khung 100–200 ms, hoặc chạy
CTranslate2 trên GPU. `whisper tiny` đủ nhanh (441 ms) nhưng sai quá nhiều
(`Cục học đại được dởi sang ba dở chiếu máy`) nên không dùng được.

#### Đo lại end-to-end qua WS (2026-12-13)

Đo bằng `test/quality/ws_latency_probe.py` — client gửi frame 640 B theo nhịp thật tới
`/ws/session`, rồi tách độ trễ từ chính message của engine. Máy chỉ có **một** engine,
cấu hình mặc định (`hangover 400`, `pre-roll 200`), profile `fast`:

| File | `asr.final` sau hết tiếng | `asrMs` | `mt.final` sau hết tiếng | `mtMs` |
|---|---|---|---|---|
| `vi_01` | 1371 ms | 873 ms | 1624 ms | 244 ms |
| `vi_02` | 1389 ms | 878 ms | 1641 ms | 241 ms |
| `vi_03` | 1449 ms | 931 ms | 1805 ms | 354 ms |

Một bản đo trước đó ra `asrMs` 1895 ms và `asr.final` 2240 ms — số đó **sai do cách đo**:
lúc ấy trên máy còn một engine cũ vẫn giữ cổng 8765, nên hai process Python cùng tranh 4
core. Trước khi trích số, phải kiểm `netstat -ano | grep :8765` xem có mấy process nghe
cổng, và chỉ để đúng một engine.

Khoảng cách còn lại so với mốc 1 s là 370–450 ms, nằm ở `asrMs` (≈0,9 s): hangover 400 ms
là phần bắt buộc để biết câu đã kết thúc, còn giải mã PhoWhisper-base int8 cho câu 2–3 s
đã sát sàn ~0,9–1,1 s. Muốn ≤1 s phải đổi ASR (streaming) chứ không phải chỉnh VAD.

## 4. Chữ tạm (partial) — đã có, đang TẮT mặc định

Cơ chế: giải mã lại phần đã nói trong lúc người kia vẫn nói, chốt dần từng từ có
`word.end <= audio_ms - lag_ms` (`word_timestamps=True`, lag 600 ms). Đã kiểm
chứng chuỗi từ chốt tăng đơn điệu, không đảo, trên `vi_02`/`vi_03`.

Nhưng đo end-to-end thì **không có lợi trên CPU này**:

- lượt giải mã 0,9 s audio tốn **1133 ms** (ASR + MT) ⇒ chữ tạm đầu tiên hiện ở
  **1705 ms tính từ lúc bắt đầu nói**;
- lượt kế tiếp xong sau khi câu đã chốt nên bị huỷ (`partial bỏ: câu đã chốt
  trong lúc giải mã (audioMs=2040)`);
- bản cuối chậm đi ~260 ms vì tranh CPU: **1976 ms** so với 1714 ms khi tắt partial.

⇒ `LV_PARTIAL` mặc định **False**. Chỉ bật khi ASR là streaming thật hoặc có GPU.

## 5. Hai hướng đã thử và loại bỏ

- **LocalAgreement-2** (so tiền tố hai lần giải mã liên tiếp): với whisper tiếng
  Việt, cửa sổ 0,8 s và 1,9 s cho hai chuỗi gần như khác hẳn nhau nên không có
  tiền tố ổn định để chốt.
- **`initial_prompt` nối chuỗi chữ đã chốt**: sinh vòng lặp `do do do do…` và lệch
  hẳn bản cuối.

## 6. Cách chạy lại phép đo

```bash
cd engine && PYTHONPATH=. LV_PORT=8801 LV_SPEED_PROFILE=fast \
  LV_VAD_HANGOVER_MS=250 LV_WARMUP=1 py -3.14 -u -m livevoice_engine
# cửa sổ khác, tại gốc repo
py -3.14 .dsh-tmp/latency_probe.py --wav test/fixtures/wav/vi_02.wav \
  --port 8801 --source vi --target en
```

Probe in ra `firstAsrPartial`/`firstMtPartial`/`asrFinal`/`mtFinal` kèm
`sinceSpeechEndMs`. Đừng coi "pytest xanh" là chất lượng đạt: `pytest` chỉ kiểm
luồng dữ liệu, còn chất lượng phải chấm bằng bộ câu có đáp án.
