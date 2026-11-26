# Đo hiệu năng on-device — cách chạy và cách đọc số

> Cập nhật: 2026-11-26 · Nhánh `voice-plugin-v2`
> Trạng thái: **đã có số MT trên máy thật** (Redmi K70 / SM8550). ASR trên máy: đang đo.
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
