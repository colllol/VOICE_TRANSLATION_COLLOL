# Đo hiệu năng on-device — cách chạy và cách đọc số

> Cập nhật: 2026-11-29 · Nhánh `voice-plugin-v2`
> Trạng thái: đã có số MT + ASR + chuỗi đầy đủ trên máy thật (Redmi K70 / SM8550),
> kèm A/B model ASR (§12) và ba biến thể glossary (§13).
> Mọi con số trong tài liệu này ghi rõ nguồn: `desktop` (máy dev, ORT 1.31) hay
> `device` (điện thoại thật). Không trộn hai nguồn.

## 1. Chuẩn bị model trên máy

Model MT đặt trong bộ nhớ riêng của app, mỗi chiều một thư mục:

```
/data/data/com.livevoice.app/files/models/opus/vi-en/{tok.txt,encoder_model_quantized.onnx,decoder_model_merged_quantized.onnx}
/data/data/com.livevoice.app/files/models/opus/en-vi/{...}
```

Đẩy từ máy dev (dùng `run-as` cho app debug, không cần root):

```bash
cd android && ./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk

# copy vào /sdcard trước, rồi run-as chuyển vào files dir
adb shell mkdir -p /sdcard/lv-models/opus/vi-en
adb push D:/Android/models/opus/vi-en/tok.txt /sdcard/lv-models/opus/vi-en/
adb push D:/Android/models/opus/vi-en/encoder_model_quantized.onnx /sdcard/lv-models/opus/vi-en/
adb push D:/Android/models/opus/vi-en/decoder_model_merged_quantized.onnx /sdcard/lv-models/opus/vi-en/

adb shell "run-as com.livevoice.app mkdir -p files/models/opus/vi-en"
adb shell "run-as com.livevoice.app cp /sdcard/lv-models/opus/vi-en/* files/models/opus/vi-en/"
adb shell "run-as com.livevoice.app ls -l files/models/opus/vi-en"
```

`MtBenchActivity` nhận `--es dir` là đường dẫn **tuyệt đối app đọc được**. Trên Android 11+
`/sdcard` là scoped storage: app không có `READ_MEDIA_*`/`MANAGE_EXTERNAL_STORAGE` nên
`AssetManager`/`File` mở `/sdcard/...` sẽ ném `EACCES: Permission denied` (đã gặp thật trên
Android 16). Vì vậy **không** trỏ thẳng vào `/sdcard`; đẩy qua `/data/local/tmp` rồi `run-as`
chép vào `files/` như trên — đường này cũng đúng bằng đường production dùng (`filesDir`).

## 2. Chạy đo MT

```bash
adb shell am start -W -n com.livevoice.app/.bench.MtBenchActivity \
  --es dir /sdcard/lv-models/opus/vi-en --es pair vi-en \
  --ei warmup 2 --ei repeat 5 \
  --es out /sdcard/lv-models/mt_vi-en.json

adb shell "run-as com.livevoice.app cat /sdcard/lv-models/mt_vi-en.json" > mt_vi-en.json
# hoặc
adb pull /sdcard/lv-models/mt_vi-en.json
```

Logcat có dòng `MT_BENCH` kèm JSON; activity tự `finish()` khi xong.

Tham số:

| Tham số | Ý nghĩa | Mặc định |
|---|---|---|
| `--es dir` | thư mục model (**bắt buộc**) | — |
| `--es pair` | nhãn cặp ngôn ngữ trong JSON | tên thư mục |
| `--es text` | các câu, ngăn cách bằng `\|` | 4 câu vi-en |
| `--ei warmup` | số lần chạy trước khi đo (bị loại khỏi thống kê) | 1 |
| `--ei repeat` | số lần lặp mỗi câu | 3 |
| `--es out` | file JSON kết quả (**bắt buộc**) | — |

## 3. Đọc số

JSON gồm:

- `load_ms` — nạp session ORT (đọc file + khởi tạo), **chỉ một lần**, không nằm trong số đo câu.
- `threads` — số luồng ORT thực dùng (`availableProcessors().coerceIn(1,4)`).
- `runs[].median_ms` / `min_ms` / `max_ms` — độ trễ giải mã một câu.
- `runs[].ms_per_token` — chuẩn hoá theo số token sinh ra; đây là số so sánh được giữa các máy.
- `rss_kb` / `peak_rss_kb` — VmRSS / VmHWM đọc từ `/proc/self/status`, tức RSS thật của tiến
  trình (gồm trang native của ORT). Không dùng `Runtime.totalMemory()`: nó bỏ qua phần lớn
  bộ nhớ model.
- `error` + `missing` — nếu thiếu file model; activity không đo gì thêm.

Ba điều cấm khi báo cáo số:

1. Không lấy `min_ms` làm đại diện — dùng `median_ms`, kèm `max_ms` để thấy đuôi.
2. Không so `ms` tuyệt đối giữa hai máy khác nhau; so `ms_per_token`.
3. Không gộp lần chạy đầu (warm-up) vào thống kê — nó gồm page-in + JIT.

## 4. Mốc đã có

| Nguồn | Cấu hình | Kết quả |
|---|---|---|
| desktop | ORT 1.22 CPU, model merged int8, không GPU | 28,9 ms/token p50; decode 288,8 ms p50 / 571,3 ms p95 (6 câu bench) |
| desktop | cùng cấu hình, 1 câu ngắn "Cảm ơn bạn rất nhiều." | 28,4 ms/token, enc 3,2 ms + dec 170,6 ms |
| device | Redmi K70 (SM8550, Android 16), ORT Android 1.22, 4 thread | vi→en **12,6–13,8 ms/token**, câu ngắn 69 ms, câu dài nhất 139 ms |
| device | như trên | en→vi **13,6–14,4 ms/token**, 72–126 ms/câu |
| device | như trên | load session **118–254 ms**, RSS 0,32 GB, peak (VmHWM) 0,72 GB |

Chi tiết số MT on-device: `test/quality/mt_vi-en_device.json`, `test/quality/mt_en-vi_device.json`.

### Khác biệt int8 giữa ARM và x86 — đã đo, không phải lỗi port

Cùng file model, cùng `tok.txt`, cùng số token sinh ra, nhưng kernel int8 của ARM cho logit
khác x86 ở mức làm đổi **một** token:

| Câu | desktop (x86, ORT 1.31) | Redmi K70 (ARM, ORT 1.22) |
|---|---|---|
| `Hello, nice to meet you.` | Xin chào, rất vui được gặp **anh**. | Xin chào, rất vui được gặp **cô**. |

Lặp lại nhiều lần trên từng máy đều ổn định, nên đây là sai số lượng tử hoá khác nhau giữa hai
kiến trúc, không phải decode sai. Hệ quả khi nghiệm thu: **golden phải chụp riêng cho từng ABI**,
không dùng golden x86 để chấm test trên ARM. Các câu còn lại của bộ 7 câu vẫn trùng khít.

Ngưỡng tier (ADR-006) chỉ được điền sau khi có ít nhất một máy thật mỗi nhóm
(Qualcomm tầm trung, MediaTek tầm trung, máy 4 GB RAM). Trước đó mọi ngưỡng chỉ là giả thuyết
và phải ghi rõ là giả thuyết.

## 5. Chạy đo ASR

Harness ASR đã có từ OD-2 (`AsrBenchActivity`), gói trong `scripts/asr_bench.sh` (đẩy model
+ WAV lên máy rồi chạy một lượt). Cùng quy ước: warm-up tách khỏi số đo, báo RTF median +
p95 chứ không chỉ trung bình.

## 6. Nghiệm thu parity chất lượng (desktop)

`tools/mt_parity_check.py` chạy 6 câu của `test/quality/bench_real.json` qua model int8
bằng đường decode của Kotlin (một eos, KV cache), rồi so với bản dịch `opus-mt` của engine
cũ trên **cùng câu**:

| Chỉ số | Kết quả |
|---|---|
| chrF++ corpus (6 câu) | **78,55** |
| Câu trùng khít | **3/6** |
| chrF++ từng câu | 71,6 · 100 · 100 · 100 · 72,8 · 33,7 |
| decode p50 / p95 | 288,8 ms / 571,3 ms |
| ms/token p50 | 28,9 |

Đây là **parity với engine cũ**, không phải "hay hơn". Đọc kèm ba lưu ý:

- Câu 1 (`en_01`) engine cũ ra "Xin chào, anh nghe rõ chưa?", bản int8 ra "Xin chào, anh
  nghe thấy tôi nói chưa?" — cùng nghĩa, khác trật tự từ nên chỉ 71,6 dù không sai.
- Câu thấp nhất (33,7) là `vi_03`: ref "Send me a bill by the end of the week, please.",
  bản int8 ra "Send me a receipt before the weekend." — đúng ý nhưng khác từ vựng, và
  chrF++ một tham chiếu phạt rất nặng. Đây là hạn chế của **thước đo**, không phải của model.
- Câu 5 (`vi_02`) đầu vào là **rác ASR của engine cũ** ("Cục hợp đã được dựa săng 3 giờ
  chụp máy.") chứ không phải câu tiếng Việt sạch, nên nó đo cả lỗi ASR cũ, không riêng MT.

Kết quả thô: `test/quality/mt_parity.json`.

## 7. ASR on-device — `base` vs `small` (nguồn: **device**)

Máy: `23113RKC6C` (`vermeer`), arm64-v8a, 8 nhân khả dụng (`cpu_count=8`), whisper.cpp **1.9.6**,
`-O3`. Lượt đo `bash scripts/asr_bench.sh auto base small` — **cả hai model trong cùng một phiên**,
cùng nhiệt độ, cùng `threads=4`, nên so sánh được trực tiếp. Số dưới đây là **device**, không
trộn với bảng desktop ở mục 6.

### 7.1 Tốc độ

6 câu ngắn (2,9–4,2 s) + 1 câu dài 27,84 s (`vi_09_long` = `vi_03` lặp 8 lần, chỉ dùng để tách
chi phí cố định khỏi chi phí theo giây):

| Model | Dung lượng | Load | RTF ngắn (min–max) | RTF ngắn TB | RTF câu 27,84 s |
|---|---|---|---|---|---|
| `ggml-base-q5_1.bin` | 59,7 MB | 117 ms | 0,479–0,713 | **0,587** | **0,074** |
| `ggml-small-q5_1.bin` | 190,1 MB | 303 ms | 1,957–2,769 | **2,437** | **0,313** |

Chi phí cố định: `small` tốn ~8,0–8,7 s cho *mọi* file bất kể dài 2,9 s hay 27,8 s (RTF 2,77 ở
câu 2,9 s nhưng chỉ 0,313 ở câu 27,8 s); `base` tốn ~2,0 s mỗi cửa sổ. Hệ quả cho thiết kế:
**RTF của câu ngắn là con số đúng để đánh giá streaming**, còn RTF câu dài chỉ nói lên thông
lượng khi đã gom đủ cửa sổ.

Tái lập câu dài (lặp `vi_03` 8 lần, 3,48 s → 27,84 s), rồi đẩy lên máy như một fixture bình thường:

```bash
python - <<'EOF'
import wave
w = wave.open("test/fixtures/wav/vi_03.wav"); pcm = w.readframes(w.getnframes()); w.close()
with wave.open("test/quality/vi_09_long.wav", "wb") as f:
    f.setnchannels(1); f.setsampwidth(2); f.setframerate(16000); f.writeframes(pcm * 8)
EOF
```

### 7.2 Quét số luồng — 4 là điểm tốt nhất, không phải 8

| threads | base: RTF ngắn TB | base: câu 27,84 s | small: RTF ngắn TB | small: câu 27,84 s |
|---|---|---|---|---|
| 2 | 0,94 | 0,12 | – | – |
| **4** | **0,587** | **0,074** | **2,437** | **0,313** |
| 6 | 0,64 | 0,09 | 2,24 | 0,41 |
| 8 | 0,66 | 0,08 | – | – |

Thêm luồng **làm chậm** `small` trên câu dài (0,313 → 0,41) và không cải thiện `base`: máy chỉ có
4 nhân lớn, luồng thừa bị đẩy sang nhân nhỏ gây tranh chấp. `WhisperAsr.defaultThreads()` trả 4 —
giữ nguyên, đừng "tối ưu" bằng cách nâng lên 8.

### 7.3 Chất lượng — WER so với văn bản gốc của fixture

Chấm bằng `test/fixtures/make_fixtures.py` (văn bản tham chiếu nằm ngay trong `CASES`), chuẩn
hoá NFC + lowercase + bỏ dấu câu, Levenshtein ở mức từ:

| File | Ngôn ngữ | base WER | small WER | small đọc ra |
|---|---|---|---|---|
| `en_01` | en | 0,000 | 0,000 | Hello, can you hear me clearly now? |
| `en_02` | en | 0,000 | 0,091 | …moved to **3** o'clock… (số thay chữ "three") |
| `en_03` | en | 0,000 | 0,000 | Please send me the invoice before the end of this week. |
| `vi_01` | vi | 0,111 | **0,000** | Xin chào, bạn có nghe rõ tôi nói không? |
| `vi_02` | vi | 0,700 | **0,300** | Cuộc **hợp** đã được **giờ** sang 3 giờ chiều mai. |
| `vi_03` | vi | 0,182 | **0,091** | Vui lòng gửi cho tôi hóa đơn trước cuối tuần này. |
| **corpus** | | **0,169** (10/59) | **0,085** (5/59) | |

Đọc thẳng:

- `small` **giảm một nửa WER** (16,9 % → 8,5 %) và sửa hẳn `vi_01`, `vi_03`.
- `small` **không sửa được lỗi nặng nhất**: `vi_02` vẫn 30 %, sai đúng hai chỗ then chốt —
  "họp"→"hợp", "dời"→"giờ". Câu này là câu mang thông tin (giờ + ngày), nên 30 % WER ở đây
  tệ hơn 30 % ở câu xã giao.
- Tiếng Anh: `base` đã hoàn hảo trên cả 3 câu; `small` lại đổi "three" thành "3" (thêm 1 lỗi
  mà `base` không có) — đổi model không miễn phí.

Bộ 7 fixture này cũng là bằng chứng định tuyến trên máy: `test/quality/asr_route_auto.json`
(7 runs) cho `en_*` → `ggml-base-q5_1.bin` và `vi_*` → `ggml-PhoWhisper-base-q5_1.bin`, mọi
run `fallback: false`.

### 7.4 Kết luận cho OD-5

1. **`small` không dùng được cho streaming trên máy này.** RTF 2,44 ở câu 3 s nghĩa là nói 3 s
   phải đợi 8 s; đây là chi phí cố định của cửa sổ 30 s, cắt audio ngắn hơn cũng không cứu được.
2. **`base` là model streaming duy nhất đạt RTF < 1** trên thiết bị này (0,587 ngắn, 0,074 dài).
3. Vì vậy **hai đường**, không phải chọn một:
   - *Live*: `base`, hiển thị ngay.
   - *Chốt câu*: `small` chạy nền sau khi câu kết thúc rồi thay chữ — trễ ~8 s, chấp nhận được
     cho bản ghi cuối, không chấp nhận được cho phụ đề trực tiếp.
4. Ngưỡng "voice→text ≥ 95 %" **chưa đạt và không được công bố** cho tới khi có bộ test tiếng
   Việt lớn hơn 3 câu; 8,5 % WER trên 59 từ không đủ để nói 95 % — khoảng tin cậy quá rộng.
5. Tier theo máy: máy ≥ 8 nhân lớn / flagship có thể chạy `small` live nếu RTF đo được < 0,5;
   máy tầm trung dùng `base`. Chưa có máy thứ hai để điền bảng tier — vẫn là giả thuyết.

Kết quả thô: `test/quality/asr_ondevice_auto.json` (nguồn **device**).


---

## 8. PhoWhisper-base q5_1 trên máy — nguồn **device** `[LV-Q1]`

Mục đích: kiểm tra bản fine-tune tiếng Việt (đã nén q5_1, cùng cỡ `base`) có giữ được
tốc độ trên thiết bị hay không. Chất lượng thì chấm trên desktop bằng giọng người thật
(xem `docs/QUALITY-UPGRADE-PLAN.md` §1: WER **9,96 %** so với **30,28 %** của `base`).

Thiết bị `23113RKC6C` (8 luồng, `threads=4`), `language=vi`, whisper.cpp 1.9.6, 7 wav của harness:

| Model | Load | RTF ngắn TB | RTF `vi_09_long` (27,8 s) |
|---|---|---|---|
| `ggml-base-q5_1.bin` (59 707 625 B) | 145 ms | 0,697 | **0,072** |
| `ggml-PhoWhisper-base-q5_1.bin` (59 707 642 B) | 147 ms | **0,614** | 0,224 |

Nhận xét:

1. Cùng dung lượng, cùng thời gian load. Câu ngắn PhoWhisper **không chậm hơn**.
2. `vi_09_long` chậm gấp 3 là do file này là **một câu TTS lặp 8 lần**; PhoWhisper rơi vào vòng
   lặp giải mã nên sinh nhiều token. Đây là hành vi giải mã trên audio dị dạng, chưa phải
   chi phí kiến trúc — cần đo lại trên audio nói liên tục thật trước khi kết luận.
3. Lưu ý số cũ ở §7: `base` "WER corpus 0,169 (10/59)" là gộp cả câu tiếng Anh. Tách riêng
   tiếng Việt trên cùng fixture, `base` là **33,33 %** và `small` là **13,33 %**.

Kết quả thô: `test/quality/asr_phowhisper_vs_base_vi.json` (nguồn **device**),
`test/quality/asr_vivos_ab.json` (nguồn **desktop**, giọng người thật).

### 8.1 Cả pipeline trên máy, vi → en, 3 fixture (nguồn: **device**, 2026-12-13)

Chạy `LocalBenchActivity` (debug harness) với `src=vi tgt=en`, model
`phowhisper-base-q5_1`, `asr_fallback=false`, MT vi→en nạp 127 ms:

| File | Utterance (ms) | `asr_ms` | `mt_ms` | Nghe được | Dịch |
|---|---|---|---|---|---|
| `vi_01` | 3280 | 1766 | 1093 (nguội) | `xin chào bạn có nghe rõ tôi nói không.` | `Hello, do you hear me?` |
| `vi_02` | 3120 | 1862 | 154 | `cuộc họp đã được dời sang ba giờ chiều mai.` | `The meeting is scheduled for three o'clock tomorrow afternoon.` |
| `vi_03` | 3320 | 2061 | 121 | `vui lòng gửi cho tôi hoá đơn trước cuối tuần này.` | `Please send me a bill before the weekend.` |

Ba điều rút ra:

1. **Cả 3 câu đúng nội dung trên máy**, kể cả `vi_01` — bộ cắt câu on-device giữ nguyên
   3280 ms thành một utterance, không cắt còn 1,00 s như Silero phía engine PC. Vậy lỗi
   `vi_01` trên engine là của VAD, không phải của model.
2. **ASR on-device 1,77–2,06 s** cho câu ~3,2 s ⇒ chậm hơn PC (sàn ~1,1 s), nên đường
   on-device cũng không đạt ≤1000 ms.
3. **MT sai từ chuyên ngành**: `hoá đơn` → `bill` (đúng phải `invoice`), `dời` →
   `scheduled for`. Giới hạn của opus-mt/envit5, cần glossary.

Lệnh tái lập (wav phải nằm trong thư mục app vì scoped storage chặn `/sdcard/Download`):

```bash
adb push test/fixtures/wav/vi_0{1,2,3}.wav /data/local/tmp/
adb shell "run-as com.livevoice.app mkdir -p files/wav &&   run-as com.livevoice.app cp /data/local/tmp/vi_0{1,2,3}.wav files/wav/"
adb shell am start -W -n com.livevoice.app/.bench.LocalBenchActivity   --es wavdir /data/user/0/com.livevoice.app/files/wav --es src vi --es tgt en   --es out /data/user/0/com.livevoice.app/files/local_bench_vi.json
```

---

## 9. VIVOS on-device — 40 câu giọng thật (nguồn: **device**) `[LV-P0/P1]`

Mục đích: trả lời câu hỏi "bản fine-tune tiếng Việt có giữ được chất lượng **khi chạy trên
máy** không", chứ không chỉ trên desktop. Trước đây chưa có số nào cho việc này.

Thang đo: 40 câu test của VIVOS (`htdung167/vivos-preprocessed-v2`), tổng **492 âm tiết**,
cùng bộ đã dùng cho số desktop ở §1 của `docs/QUALITY-UPGRADE-PLAN.md`.

Cách chạy:

```bash
export ANDROID_SERIAL=<endpoint>          # máy hiện 2 endpoint, phải chỉ định
FIXTURE_DIR=/d/Android/models/vi-real/vivosb OUT_NAME=asr_route_auto_vivos \
  bash scripts/asr_bench.sh vi auto       # cú pháp: <lang> <model>
```

Model chọn tự động theo ngôn ngữ (`model_selection=auto`), mọi file đều dùng
`ggml-PhoWhisper-base-q5_1.bin`, `fallback=false`, load **84 ms**, `threads=4`.

| Nguồn | Model | WER **giữ dấu** (công bố) | WER bỏ dấu (tham khảo) | Ghi chú |
|---|---|---|---|---|
| desktop (`whisper-cli -l vi -nt`) | `whisper-base-q5_1` | 30,28 % (149/492) | 22,97 % (113/492) | baseline cũ |
| desktop (`whisper-cli -l vi -nt`) | `PhoWhisper-base-q5_1` | 9,96 % (49/492) | 7,52 % (37/492) | khớp `asr_vivos_ab.json` |
| **device** (harness, JNI đã sửa) | `PhoWhisper-base-q5_1` | **10,16 % (50/492)** | 7,72 % (38/492) | `no_timestamps=true` |
| **device** (harness, JNI cũ) | `PhoWhisper-base-q5_1` | *không chấm lại được* | 19,92 % (98/492) | JSON cũ đã bị lượt bench sau ghi đè |

Hai cột là **cùng một hypothesis**, chỉ khác cách chấm: cột giữ dấu coi `má` ≠ `ma`, cột
bỏ dấu thì không. Chênh lệch giữa hai cột là **2,2–2,4 điểm** trên mọi nhánh, nên trộn hai
thang là đủ để tạo ra một "cải tiến" giả. Vì vậy mọi số công bố dùng **cột giữ dấu**; cột
bỏ dấu chỉ để so với báo cáo quốc tế vốn bỏ dấu.

Dòng JNI cũ **không chấm lại được** vì `scripts/asr_bench.sh` xoá JSON cũ trước khi chạy và
lượt bench sau dùng lại đúng `OUT_NAME` đó; số 19,92 % là số đã chấm trước khi mất artifact.
Bằng chứng nhân quả thay thế nằm ở §9.1: A/B trên desktop, cùng model, cùng file, cùng thang,
chỉ đổi cờ timestamp.

Tốc độ cùng lượt chạy: RTF trung bình **0,677** (0,471–0,927), RTF toàn corpus **0,659**
(128,9 s audio → 85,0 s ASR). Tức là chạy nhanh hơn thời gian thực ~1,5× trên 4 luồng.

### 9.1 Nguyên nhân token rác — `no_timestamps`

Triệu chứng: mỗi transcript trên máy dư đúng một token vô nghĩa ở đầu câu (`blue`, `gold`,
`short`, `â`, `ượ`) rồi phần còn lại gần như nguyên vẹn. Cùng file model, cùng wav, desktop sạch.

Khoanh vùng bằng A/B **trên desktop**, chỉ đổi cờ timestamp, cùng model và cùng 40 file:

| Cờ | v000 | v003 | v004 |
|---|---|---|---|
| có timestamp (mặc định) | `gold trước hết bạn cần…` | `gametuy nhiên không ai…` | `by bảo thằng thắng quyết…` |
| `-nt` (tắt timestamp) | `trước hết bạn cần…` | `tuy nhiên không ai…` | `bỏ thẳng thắn quyết…` |

Chấm WER cả hai nhánh trên đúng 40 câu đó (492 âm tiết tham chiếu, cùng `whisper-cli`, cùng
`ggml-PhoWhisper-base-q5_1.bin`, cùng thang giữ dấu ở §9.2):

| Nhánh desktop | WER giữ dấu | WER bỏ dấu |
|---|---|---|
| có timestamp (mặc định) | **16,06 %** (79/492) | 14,43 % (71/492) |
| `-nt` (tắt timestamp) | **9,96 %** (49/492) | 7,52 % (37/492) |

Cơ chế lộ rõ khi so từng file: **40/40 file cho transcript khác nhau**, và trong **24 file** nhánh
bật timestamp **dài hơn** nhánh `-nt` đúng một token — **không file nào ngắn hơn**. Token thêm vào
là từ tiếng Anh hoặc mảnh âm tiết vô nghĩa: `gold` (6 lần), `a` (6), `on` (3), `by` (2), `blue` (2),
`o`, `han`, `udi`, `3`, `hanha`. Đây là dấu hiệu model dùng chỗ của mốc thời gian đầu tiên để nhả
token ảo giác, và đôi khi nuốt luôn âm tiết đầu (`ón hình ảnh…` thay vì `hình ảnh…`).

Vậy lỗi **không** thuộc model, không thuộc audio, không thuộc `WavReader`: `whisper_jni.cpp`
đặt `no_timestamps = false` trong khi lệnh desktop dùng để công bố số lại bật `-nt`. Bật
timestamp buộc model sinh token mốc thời gian, và trên audio VIVOS cắt sát tiếng nói nó nhả
token rác thay cho mốc đầu tiên, đồng thời nuốt âm tiết đầu.

Sửa: `android/app/src/main/cpp/whisper_jni.cpp` đặt `wparams.no_timestamps = true`. Đường ASR
của app chỉ cần chữ, không cần mốc thời gian, nên đây là cấu hình đúng chứ không phải mẹo
vá số đo. Trên cùng một thang, cờ này gây **+6,1 điểm WER** (9,96 % → 16,06 %, tức 49 → 79 âm
tiết sai trên 492) — lớn hơn nhiều khoảng cách device–desktop còn lại (10,16 % vs 9,96 %),
nên không thể coi là khác biệt nhiễu.

Hai nhánh transcript thô được lưu trong repo để chấm lại được:
`test/quality/asr_ts_ab/{with_ts,no_ts}.txt`, mỗi file 40 dòng `tên|transcript`.

### 9.1b Cách chấm lại tất cả các số trên

```bash
python scripts/wer_score.py --refs D:/Android/models/vi-real/vivosb/refs.jsonl \
  --device-json test/quality/asr_route_auto_vivos.json \
  --ab-json test/quality/asr_vivos_ab.json \
  --text test/quality/asr_ts_ab/with_ts.txt \
  --text test/quality/asr_ts_ab/no_ts.txt
```

In ra cả hai thang cho từng nguồn; mọi số trong mục này lấy ở cột `strict`.

### 9.2 Đọc số 10,16 %

1. **Chênh desktop 9,96 % đúng 0,2 điểm** (50 vs 49 âm tiết sai trên 492). Đây là **parity**:
   hai bên khác `threads` (4 vs 8) và khác đường đọc wav, nhưng chất lượng model giữ nguyên
   khi xuống máy. Không được đọc thành "on-device tốt hơn desktop".
2. 24/40 file còn sai, nhưng **toàn bộ là lỗi đồng âm hoặc một âm tiết**: "hại dùng tục" ↔
   "hài dung tục", "sào sát" ↔ "xao xác", "lệnh khần" ↔ "lăn tăn". Không còn hiện tượng mất
   chữ hàng loạt hay ảo giác cả câu.
3. Đây vẫn là **giọng đọc sạch, có transcript chuẩn**. Chưa đo được gì cho hội thoại tự nhiên,
   có ồn, nhiều người nói — không được lấy 10,16 % để công bố cho các tình huống đó.
4. **Mọi số WER trong tài liệu này chấm bằng thang giữ dấu**, không phải thang bỏ dấu. Hai
   thang lệch nhau 2,2–2,4 điểm trên cùng dữ liệu; chấm lại bằng
   `python scripts/wer_score.py --refs <refs.jsonl> --device-json <json>` để kiểm.

### 9.3 Một thang đo duy nhất — sự cố 7,72 % so với 9,96 %

Lượt chấm đầu tiên của tôi cho ra **7,72 %** và tôi đã suýt công bố "device tốt hơn desktop".
Sai. Cùng 40 file, cùng model, cùng hypothesis: chấm lại bằng `scripts/vivos_ab.py` (giữ dấu)
cho **9,96 %**, còn hàm chấm tay của lượt đó đã bỏ toàn bộ dấu tiếng Việt (`đ→d`, NFD rồi bỏ
`Mn`) nên coi "má" và "ma" là một. Bằng chứng: rescore `asr_vivos_ab.json` bằng hàm bỏ dấu ra
đúng 7,52 %, tức hai hàm chỉ khác nhau ở cách chấm, không phải ở model.

Đã xử lý:

- `scripts/wer_score.py` (mới) là **nguồn chấm duy nhất**, mặc định `strict` (giữ dấu), có
  `lenient` chỉ để tham khảo; chấm được cả JSON device, JSON `vivos_ab` và file text A/B.
- §9 và `docs/QUALITY-UPGRADE-PLAN.md` đã sửa về thang giữ dấu; số 7,72 % chỉ còn xuất hiện
  ở cột tham khảo.
- Commit `e457257` vẫn ghi 7,72 % trong message — **không sửa lịch sử**; đính chính bằng
  commit sau, ghi rõ số đúng.

Kết quả thô: `test/quality/asr_route_auto_vivos.json` (nguồn **device**, 40 runs).

## 10. Đường on-device chạy trọn trong app — cắt câu + ASR + MT `[LV-P0/P1]`

§7–§9 đo **từng model** trên cả file WAV. Người dùng không nói cả file: họ nói từng câu, có
khoảng lặng ở giữa. Mục này đo **chuỗi thật** mà `TranslationService` chạy khi
`EXTRA_MODE = "local"`:

```
PCM16 640 B/frame (20 ms) → PcmFrames.hasSpeech → UtteranceSegmenter → WhisperAsr → MtTranslator
```

Harness: `app/src/debug/java/com/livevoice/app/bench/LocalBenchActivity.kt` (chỉ có trong bản
debug). Nó **không** phải bản sao logic: VAD và đổi mẫu gọi chính `PcmFrames` mà service gọi,
nên con số dưới đây là của đường chạy thật, chỉ thiếu `AudioRecord`.

### 10.1 Kết quả — 40 câu VIVOS, máy 23113RKC6C

Nguồn: `test/quality/local_vi40.json`. Chấm bằng `scripts/wer_score.py --pipeline-json`.

| Đường chạy | strict (công bố) | lenient |
|---|---|---|
| ASR nguyên cả file (§9, `--device-json`) | 10,16 % (50/492) | 7,72 % (38/492) |
| **Cắt câu + ASR trong app (`--pipeline-json`)** | **10,37 % (51/492)** | 7,93 % (39/492) |

Chênh **1 âm tiết trên 492** ⇒ bước cắt câu gần như không mất gì. Đây là con số đúng để công
bố cho đường on-device, không phải 10,16 % (con số đó là ASR thuần, chưa qua VAD).

| Chỉ số | Giá trị |
|---|---|
| File / câu | 40 / 40 (mỗi file ra đúng **1** câu) |
| Câu bị bỏ vì ngắn hơn `minSpeech` | **0** |
| Lỗi | 0 |
| Tổng audio | 128,92 s |
| ASR | 82,89 s (RTF **0,643**) |
| MT (Marian ONNX) | 7,52 s (5,8 % thời lượng audio) |
| Độ dài câu (trung vị) | 3,12 s |
| ASR mỗi câu (trung vị) | 2,07 s |
| MT mỗi câu (trung vị) | 0,16 s |

Một câu 3,1 s → 2,07 s nhận dạng → 0,16 s dịch ≈ **2,2 s tới khi có chữ**. Với hội thoại
thì chậm; đây là `base` chạy 4 thread. Đây là lý do P3 (hai đường) vẫn cần, không phải tối ưu
vặt.

### 10.2 Kiểm chứng EN→VI (3 câu, cùng máy)

`test/quality/local_en_vi.json`, model `whisper-base-q5_1`, MT `opus/en-vi`:

| Nói | Nhận được | Dịch |
|---|---|---|
| Hello, can you hear me clearly now? | *Hello, can you hear me clearly now?* | Xin chào, anh nghe thấy tôi nói chưa? |
| The meeting has been moved to three o'clock tomorrow afternoon. | *The meeting has been moved to three o'clock tomorrow afternoon.* | Cuộc họp đã được chuyển đến 3 giờ trưa. |
| Please send me the invoice before the end of this week. | *Please send me the invoice before the end of this week.* | Hãy gửi hóa đơn cho tôi trước khi kết thúc tuần này. |

ASR đúng 3/3. MT câu 2 **sai** ("tomorrow afternoon" → "3 giờ trưa", mất "ngày mai"); câu 1 và
3 đúng nghĩa. Đây là chất lượng MT của `en-vi` hiện có, không phải lỗi đường truyền — đúng
tinh thần OD-3: MT on-device đạt 78,55 chrF++ trên bộ chuẩn, và sai kiểu này là phần còn thiếu.

### 10.3 Cái gì **chưa** chứng minh được ở đây

- **Chưa có `AudioRecord`**: harness đọc WAV từ bộ nhớ trong của app, không mở micro. Đường
  thu mic thật vẫn chưa có bằng chứng end-to-end (xem §11).
- **Chưa có TTS**: đường local trả **chữ**, không đọc thành tiếng. Không được mô tả khác đi.
- **MT chưa chấm được điểm chất lượng ở đây**: VIVOS không có bản dịch tham chiếu. Điểm MT
  vẫn lấy từ OD-3 (78,55 chrF++, host).

Lệnh chạy lại:

```bash
adb shell am start -W -n com.livevoice.app/.bench.LocalBenchActivity \
  --es wavdir /data/user/0/com.livevoice.app/files/benchwav/vi40 \
  --es src vi --es tgt en --es out local_vi40.json
adb shell run-as com.livevoice.app cat files/local_vi40.json > test/quality/local_vi40.json
python scripts/wer_score.py --refs .../vivosb/refs.jsonl \
  --pipeline-json test/quality/local_vi40.json --device-json test/quality/asr_route_auto_vivos.json
```

## 11. Thu tiếng thật qua micro (loa → không khí → mic)

§10 vẫn đọc WAV từ bộ nhớ. Chỗ dễ hỏng nhất của Android — `AudioRecord` với nguồn thu bị
chặn, AEC của MIUI nuốt tiếng loa, sample rate lệch — **không** suy ra được từ việc đọc file
chạy đúng. Mục này chứng minh đường thu chạy thật.

Harness: `app/src/debug/java/com/livevoice/app/bench/MicLoopBenchActivity.kt`. Nó phát WAV ra
loa bằng `AudioTrack` ở âm lượng tối đa, **đồng thời** thu bằng `AudioRecord` đúng cấu hình
service dùng (16 kHz mono PCM16, nguồn `MIC`), rồi chạy phần còn lại trên **bản ghi được**:

```
AudioTrack (loa) ──không khí──> AudioRecord (MIC) → PcmFrames → UtteranceSegmenter → ASR → MT
```

Nguồn `MIC` chứ không phải `VOICE_COMMUNICATION`: nguồn sau bật khử vọng và sẽ coi chính
tiếng loa là "vọng cần khử", xoá sạch đầu vào. Phát ở thread riêng, vì phát chung vòng lặp
với thu thì mỗi lần `write` chặn làm thời gian thu dài gấp ~2,8 lần thời gian phát.

### 11.1 Kết quả — 40 câu VIVOS, loa ngoài, phòng làm việc

Nguồn: `test/quality/micloop_vi40.json`, chấm `--pipeline-json` bằng cùng thang strict.

| Đường chạy | strict (công bố) | lenient |
|---|---|---|
| Cắt câu trên file, không qua loa (§10) | 10,37 % (51/492) | 7,93 % (39/492) |
| **Loa → không khí → micro (mục này)** | **12,40 % (61/492)** | 9,96 % (49/492) |

Đi qua loa và micro mất thêm **10 âm tiết / 492 (+2,0 điểm)**. Đó là chi phí thật của đường
âm học: loa điện thoại cắt tần số thấp, phòng có nhiễu nền, và micro thu cả tiếng phòng.
Không phải lỗi code — cùng model, cùng file, chỉ khác đầu vào.

| Chỉ số | Giá trị |
|---|---|
| File / câu | 40 / 40 (mỗi file đúng 1 câu) |
| Câu bị bỏ vì ngắn hơn `minSpeech` | **1** |
| Lỗi | 0 |
| Tỉ lệ frame được coi là có tiếng | **67,7 %** |
| Thời gian thu / thời gian phát | 1,37× (dư khoảng lặng cuối) |
| Tổng thời gian chạy | 182,5 s cho 128,9 s audio |
| ASR mỗi câu (trung vị) | 1 858 ms |
| MT mỗi câu (trung vị) | 157 ms |

ASR trung vị **1,86 s** cho câu **3,84 s** ⇒ RTF **0,48**. Nhanh hơn §10 (0,643) vì bản ghi
qua loa ngắn hơn một chút và một câu bị bỏ.

### 11.2 Cái gì vẫn **chưa** chứng minh

- **Chưa nói bằng giọng người thật vào micro.** Tiếng vẫn bắt nguồn từ file WAV, chỉ đi qua
  không khí. Điều này chứng minh **đường thu và đồng bộ thời gian** chạy, không chứng minh
  chất lượng với người nói thật trong phòng thật.
- **Chưa có TTS.** Đường local trả chữ, không đọc thành tiếng.
- **Chưa có bộ dữ liệu nói tự nhiên** (§P2): 40 câu VIVOS đều là giọng đọc sạch có transcript.

Lệnh chạy lại:

```bash
adb shell am start -W -n com.livevoice.app/.bench.MicLoopBenchActivity \
  --es wavdir /data/user/0/com.livevoice.app/files/benchwav/vi40 \
  --es src vi --es tgt en --es out micloop_vi40.json
adb shell run-as com.livevoice.app cat files/micloop_vi40.json > test/quality/micloop_vi40.json
python scripts/wer_score.py --refs .../vivosb/refs.jsonl --pipeline-json test/quality/micloop_vi40.json
```


## 12. Đổi model ASR có đáng không — A/B `base` vs `small` (nguồn: **device**) `[LV-P3]`

Cùng 40 file VIVOS, cùng máy 23113RKC6C, cùng harness `LocalBenchActivity` (cắt câu + ASR +
MT), chỉ đổi file model. Chấm bằng `scripts/wer_score.py --pipeline-json`.

| Model | strict, cả 40 câu | strict, held-out v020–v039 | RTF trung vị | ASR trung vị |
|---|---|---|---|---|
| `PhoWhisper-base-q5_1` (mặc định) | 10,37 % (51/492) | 9,50 % (23/242) | **0,66** | 2 071 ms |
| `PhoWhisper-small-f16` | **7,11 %** (35/492) | **4,96 %** (12/242) | 3,07 | 9 646 ms |

Nguồn: `test/quality/local_vi40.json`, `test/quality/local_vi40_small.json`.

`small` cắt được **47,8 %** số âm tiết sai trên nửa held-out (23 → 12). Nhưng RTF trung vị
**3,07** (max 4,23): một câu 3,1 s cần **9,6 s** mới ra chữ. Đó không phải phiên dịch thời gian
thực, đó là phiên dịch sau khi nói xong. Vì vậy:

- `base` vẫn là **mặc định**; lý do đã ghi trong comment `AsrModels.kt` kèm số đo, để lần sau
  không ai đổi mặc định theo cảm giác "model to hơn thì tốt hơn".
- `small` chỉ hợp lý cho chế độ *chất lượng cao, chấp nhận chờ* — chưa làm, chưa hứa.

Nghịch lý cần nói rõ: máy này (SM8550) chạy `base` nhanh hơn thời gian thực nhưng vẫn trễ
~2,2 s/câu vì ASR chỉ chạy **sau khi** câu kết thúc. Muốn < 1 s phải đổi kiến trúc (streaming
ASR), không phải đổi model.

## 13. Glossary — ba biến thể, và cái bẫy overfit `[LV-P4]`

Glossary là công cụ sửa hậu kỳ: người dùng khai trước cách viết đúng của tên riêng/thuật ngữ,
bộ lọc thay các biến thể gần âm. Câu hỏi của mục này: **nó có cải thiện WER không**, đo trên
dữ liệu không dùng để sinh luật.

Cách chấm: luôn chấm trên nửa **held-out v020–v039** (242 âm tiết). Nửa v000–v019 chỉ dùng để
sinh luật, không bao giờ dùng để báo cáo.

| Cấu hình glossary | strict held-out | so với không có glossary |
|---|---|---|
| Không glossary (mốc) | 9,50 % (23/242) | — |
| Bản đầu: luật đối xứng, không lọc biến thể | 12,40 % (30/242) | **+2,90 điểm (tệ hơn)** |
| Luật v2: chỉ giữ biến thể chưa từng thấy trong nửa dev | 9,92 % (24/242) | +0,42 điểm (tệ hơn) |
| Sinh từ lỗi model trên nửa dev (10 mục) | 9,50 % (23/242) | 0,00 |

### 13.1 Vì sao bản đầu làm chất lượng giảm

Bảng luật đối xứng kiểu `quản = quản, quảng` sửa **mọi** chỗ có "quảng" — kể cả câu mà "quảng"
mới là từ đúng. Biến thể nằm trong văn bản tham chiếu nghĩa là nó **là từ thật**; thay nó là
phá câu. Số đo: 9,50 % → 12,40 %, tức thêm 7 âm tiết sai. Luật v2 lọc đúng chỗ này (chỉ giữ
biến thể chưa xuất hiện trong nửa dev) nên hết phá câu, nhưng cũng gần như không còn tác dụng:
106 mục từ, **2 lượt sửa** trên 40 câu, trong đó 1 đúng (`chẻ → trẻ`, ở v019 — câu dev) và 1
sai (`quản → quảng`, ở v028).

### 13.2 Cái bẫy: học từ lỗi rồi chấm trên chính dữ liệu đó

Bản "học từ lỗi dev" cho **10,37 % → 7,72 %** nếu chấm cả 40 câu — nhìn như cải thiện 2,65
điểm. Nhưng chấm đúng nửa held-out thì **9,50 % → 9,50 %**, không đổi một âm tiết. Toàn bộ
phần "cải thiện" đến từ 20 câu đã dùng để sinh luật. Đây là overfit thuần, không phải cải tiến.

Kết luận cho P4: **không công bố glossary là cải tiến chất lượng.** Nó giữ nguyên vai trò ban
đầu — cho người dùng khai tên riêng/thuật ngữ mà model không thể đoán — và vẫn là tuỳ chọn:
chỉ áp dụng khi `files/glossary.txt` có mục từ thật (file mẫu toàn chú thích ⇒ `size = 0` ⇒
không sửa gì). Muốn glossary thành cải tiến đo được thì phải có tập đánh giá riêng chứa tên
riêng, không phải VIVOS tin tức.

Lệnh sinh lại cả ba biến thể:

```bash
python scripts/glossary_gen.py --refs .../vivosb/refs.jsonl --holdin 0-19   --mode rules --out test/quality/glossary_holdin_rules.txt
python scripts/glossary_gen.py --refs .../vivosb/refs.jsonl --holdin 0-19   --mode dev-errors --hyp-json test/quality/local_vi40.json   --out test/quality/glossary_dev.txt
```

## 14. TTS on-device — cái gì máy thật sự có `[LV-OD4]`

Nguồn số: **device** (Redmi K70, model 23113RKC6C), engine `com.xiaomi.mibrain.speech`,
APK debug dựng từ commit này, đo bằng `bench.TtsProbeActivity`:

```bash
adb shell am start -n com.livevoice.app/.bench.TtsProbeActivity
adb shell run-as com.livevoice.app cat files/tts_voices.json
```

### 14.1 Kết quả

| Câu hỏi | Kết quả đo |
|---|---|
| Engine có bao nhiêu voice | **4** (en-US, zh-Hans-CN, zh-CN, zh-Hant-TW) |
| Voice `en` offline | **1** — `en (q300)`, `isNetworkConnectionRequired=false` |
| Voice `vi` | **0** |
| Đọc thử tiếng Anh (API thô) | `onStart` sau **16–25 ms**, `onDone` sau **2,99–3,34 s** cho 6 từ |
| `AndroidTts.open("en")` | `ok=true`, `offline=true`, đọc được, `startLatencyMs=1` |
| `AndroidTts.open("vi")` | `ok=false` — "máy chưa có gói ngôn ngữ 'vi-VN' cho TTS" |

### 14.2 Đọc số này thế nào

**VI→EN đọc được, hoàn toàn offline.** Voice `en-US` của engine Xiaomi không cần mạng, và
độ trễ bắt đầu đọc 1–25 ms nằm dưới ngưỡng người nghe cảm nhận được — nó không phải nút cổ
chai của pipeline (ASR + MT mới là, xem §10–11).

**EN→VI không đọc được trên máy này.** Không phải lỗi code: engine không cài voice tiếng Việt
nào. App phải nói đúng lý do đó, không được im lặng hay hứa "sẽ đọc". Đây là lý do
`AndroidTts.Readiness` có trường `message`: UI hiện nguyên văn "máy chưa có gói ngôn ngữ
'vi-VN' cho TTS" thay vì giả vờ thành công.

Hệ quả cho tuyên bố sản phẩm: **"không phụ thuộc server" đúng cho dịch và cho chiều VI→EN.**
Chiều EN→VI cần người dùng cài gói TTS tiếng Việt (Google TTS hoặc engine khác) — vẫn
on-device, nhưng là bước cài đặt của người dùng, không phải thứ app tự có.

### 14.3 Cái gì **chưa** chứng minh

- Chưa đo `ttsMs` trong một phiên dịch thật (mic → ASR → MT → đọc). Số ở §14.1 là đo lớp TTS
  độc lập; độ trễ đầu-cuối khi có phiên chạy vẫn là câu mở.
- Chưa đo chất lượng nghe (MOS) — chỉ đo "có phát ra tiếng" và độ trễ.
- Chưa thử trên máy có Google TTS + gói tiếng Việt, nên chưa biết chiều EN→VI nghe thế nào.
