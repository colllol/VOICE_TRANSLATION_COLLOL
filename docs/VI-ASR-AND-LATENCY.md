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

Giải mã nguyên file (không qua VAD), CTranslate2 int8, CPU, mỗi model chạy nóng 1 lần
rồi lấy min của 2 lần:

| Model | `vi_02` (3,29 s) | `vi_03` (3,48 s) | Text `vi_02` |
|---|---|---|---|
| `whisper tiny` | 441 ms | 502 ms | `Cục học đại được dởi sang ba dở chiếu máy.` |
| `whisper base` | **989 ms** | **972 ms** | `Cục hợp đã được dựa săng 3 giờ chụp máy.` |
| `PhoWhisper-base` | 897 ms | 977 ms | `cuộc họp đã được giờ sang ba giờ chiều mai.` |
| `whisper small` | 2910 ms | 3063 ms | `Cuộc hợp đã được giờ sang 3 giờ chiều mai.` |
| `PhoWhisper-small` | 2893 ms | 3108 ms | `cuộc họp đã được đời sang ba giờ chiều mai.` |

`PhoWhisper-base` là lựa chọn duy nhất **không tăng độ trễ** mà chữ đúng: profile
`fast` vốn hạ model chung xuống `base`, nên nhánh `vi` nay dùng
`diepho/PhoWhisper-base-ct2` (xem `Settings.effective_asr_model_vi`). `/health`
báo `faster-whisper:base|vi:diepho/PhoWhisper-base-ct2`.

**Beam cho nhánh tiếng Việt phải là 2, không phải 1.** Beam = 1 (mặc định cũ) nuốt
từ đầu câu: `vi_02` → `"học đã được dời…"`. Beam = 2 tốn thêm 150/54 ms và trả lại
`"cuộc họp…"`; beam = 5 không tốt hơn mà chậm hơn ⇒ `LV_ASR_BEAM_VI=2`.

## 3. Độ trễ end-to-end đo được (sau khi sửa)

Hai lượt mỗi fixture, engine `fast` + hangover 250 ms + pre-roll 200 ms:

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
