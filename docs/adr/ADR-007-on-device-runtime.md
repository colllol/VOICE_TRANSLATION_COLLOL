# ADR-007 — Runtime on-device: whisper.cpp cho ASR, ORT Mobile cho VAD và MT

Ngày: 2026-11-26 · Trạng thái: Proposed
Quan hệ: **thay §1 của [ADR-006](ADR-006-device-tiering.md)** (runtime nền). ADR-006 §2–§5 giữ nguyên.

## Bối cảnh

ADR-006 §1 chốt "ONNX Runtime Mobile là nền chung" cho **mọi** thành phần model. Đọc kỹ chi phí
của lựa chọn đó cho từng thành phần thì kết luận không giống nhau:

| Thành phần | Dùng ORT Mobile nghĩa là phải tự làm | Có sẵn nếu dùng runtime chuyên dụng |
|---|---|---|
| VAD (Silero) | chỉ cần chạy 1 graph nhỏ, ~30 dòng | — |
| **ASR (Whisper)** | mel spectrogram, padding/trim, encode, **decode loop autoregressive**, timestamp, tokenizer BPE, beam search, language detect | whisper.cpp gói **tất cả** trong một API C |
| MT (OPUS-MT) | tokenizer SentencePiece + decode loop + KV cache | không có runtime chuyên dụng; vẫn phải tự viết |

Whisper qua ONNX nghĩa là viết lại khoảng 1.500–2.000 dòng logic thuật toán bằng Kotlin/C++
và tự chịu sai số so với bản tham chiếu. Đó là rủi ro chất lượng không cần thiết, trong khi
whisper.cpp là MIT, có sẵn CMake, đã hỗ trợ Android và có lượng tử hoá integer.

## Quyết định

### 1. Baseline: hai runtime native, không phải một

```
AudioRecord
   ↓ VAD Silero           → ORT Mobile (C API), int8
   ↓ ASR Whisper          → whisper.cpp (JNI), ggml q5_1/q8_0
   ↓ MT OPUS-MT           → ORT Mobile (C API), int8 quantized
   ↓ TTS                  → android.speech.tts.TextToSpeech (Java API, 0 native lib)
   ↓ AudioTrack
```

Lý do hai runtime thay vì một:

- **ORT Mobile dùng chung cho VAD và MT** → chỉ link 1 lần, 1 bản `.so` cho mỗi ABI.
- **whisper.cpp chỉ gánh ASR** → nhưng gánh trọn phần khó nhất.
- Tổng: **2 thư viện native** (`libonnxruntime.so`, `libwhisper.so` + `libggml*.so`), không phải 3.

Đánh đổi phải nói rõ: **hai runtime = hai bản build native = hai nguồn lỗi ABI/CMake**. Chấp nhận
vì phương án ngược lại (một runtime) đẩy toàn bộ độ phức tạp thuật toán vào code của mình.

### 2. Model chốt cho baseline, kèm license đã kiểm

| Vai trò | Artifact | Dung lượng | License | Nguồn |
|---|---|---|---|---|
| ASR `standard` | `ggml-base-q5_1.bin` (multilingual) | **59,7 MB** | Whisper Apache-2.0, runtime MIT | `ggerganov/whisper.cpp` |
| ASR `lite` | `ggml-tiny-q5_1.bin` | **32,2 MB** | như trên | như trên |
| ASR `quality` | `ggml-small-q5_1.bin` | **190,1 MB** | như trên | như trên |
| MT vi→en | `Xenova/opus-mt-vi-en` `encoder_model_quantized.onnx` 47,1 MB + `decoder_model_merged_quantized.onnx` 54,4 MB | **101,5 MB** | **apache-2.0** | HF |
| MT en→vi | `Xenova/opus-mt-en-vi` cùng bộ | **101,5 MB** | **apache-2.0** | HF |
| VAD | Silero VAD ONNX (dùng lại của engine) | ~2 MB | MIT | repo `snakers4/silero-vad` |

Tổng gói `standard` ≈ **263 MB** (không phải 380 MB như ADR-006 §2 ước lượng).

**Loại khỏi baseline:** `facebook/nllb-200-distilled-600M` — **cc-by-nc-4.0**, cấm dùng thương mại.
Không đặt làm mặc định ở bất kỳ tier nào. Nếu sau này cần, phải có quyết định license riêng.
Engine Python cũng đã bỏ NLLB khỏi chuỗi dự phòng mặc định (2026-12-13); chỉ còn khi `LV_MT=nllb`.

### 3. Không bundle model trong APK

Giữ nguyên ADR-006 §3. APK chỉ chứa runtime + UI. Model tải theo nhu cầu, có SHA-256 trong manifest,
lưu ở `filesDir`, xoá được từ UI.

### 4. Ràng buộc đã biết, ghi trước khi code

- `minSdk = 26` (Android 8.0) — giữ nguyên, không nâng để đổi lấy API native.
- `arm64-v8a` là mục tiêu build đầu tiên. `armeabi-v7a` để sau, và **phải kiểm lại** vì
  whisper.cpp trên 32-bit chậm hơn đáng kể và giới hạn địa chỉ ảnh hưởng tới model lớn.
- NDK: chưa cài trên máy dev. Baseline build dùng **r27d (27.3.13750724)**.
- Nhiệt: hội thoại dài sẽ throttle; benchmark phải lấy số **ổn định**, không lấy burst.

## Hệ quả

- **Tốt:** phần khó nhất (Whisper decode + tokenizer) không phải tự viết; MT vẫn dùng chung ORT
  với VAD; license của toàn bộ đường mặc định cho phép dùng thương mại.
- **Xấu:** hai bộ toolchain native; APK có thêm ~15–25 MB thư viện native cho mỗi ABI;
  `libonnxruntime.so` bản đầy đủ khá lớn, phải dùng bản mobile/rút gọn.
- **Giữ nguyên từ ADR-006:** mục tiêu 95 % voice→text **không đúng cho mọi tier**; phải công bố
  ngưỡng theo tier đo được.
- **Chưa kiểm chứng:** RTF thật của whisper.cpp trên thiết bị arm64 tầm trung; độ trễ decode
  OPUS-MT trong ORT Android; chất lượng tiếng Việt của `base` multilingual. Cả ba nằm ở Gate 0
  của [`docs/PLAN-ONDEVICE.md`](../PLAN-ONDEVICE.md).

## Việc phải làm

1. Cài NDK r27d, dựng khung CMake, build `libwhisper.so` cho `arm64-v8a` (OD-1).
2. Chạy fixture WAV qua `ggml-base-q5_1` trên máy thật, đo RTF (OD-2).
3. Prototype tokenizer OPUS-MT trên Android **trước** khi viết `OpusMt.kt` (OD-3) — nếu tokenize
   sai thì mọi số đo phía sau vô nghĩa.
4. Ghi số thật vào `docs/ONDEVICE-BENCH.md`; sửa lại §2 ADR-006 nếu số đo khác ước lượng.
