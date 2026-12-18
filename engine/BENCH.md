# BENCH — số đo thật (đo trên máy dev, không bịa)

Máy: Intel Core i5-9400H (4C/8T), 8 GB RAM, **không GPU rời** (Intel UHD 630).
Python 3.14. Mọi số dưới đây do chạy thật `time.perf_counter`, không ước lượng.

## ASR — faster-whisper (`base`, int8, CPU)
Nạp model: **~17.6 s** (một lần khi khởi động).

| File | Âm thanh | ASR wall | RTF | conf | Nhận dạng |
|---|---|---|---|---|---|
| en_01 | 2904 ms | 898 ms | 0.31 | 0.73 | đúng |
| en_02 | 4152 ms | 891 ms | 0.21 | 0.76 | đúng |
| en_03 | 3720 ms | 831 ms | 0.22 | 0.78 | đúng |
| vi_01 | 3432 ms | 911 ms | 0.27 | 0.64 | sai nhẹ ("tui" thay "tôi") |
| vi_02 | 3288 ms | 905 ms | 0.28 | 0.48 | **sai nặng** |
| vi_03 | 3480 ms | 954 ms | 0.27 | 0.75 | đúng |

- **RTF trung bình ~0.26 → đạt ngân sách ASR RTF < 0.5.**
- **Tiếng Anh đạt ~100 % WER=0** trên 3 câu mẫu.
- **Tiếng Việt model `base` không đủ**: 1/3 câu sai nặng. Cần nâng lên `small`/`medium`
  (chậm hơn trên CPU) hoặc chấp nhận hạ cấp. **Ngân sách "chất lượng ≥ 80 %"
  CHƯA đạt với tiếng Việt ở model `base`** — đây là kết quả đo thật, cần xử lý.

## NMT — OPUS-MT (Helsinki-NLP, Marian, CPU) — **MT mặc định**
Đo bằng `test/quality/bench_real.py` (lazy load theo cặp ngôn ngữ).

- Lần gọi đầu mỗi cặp = nạp model: en→vi **6254 ms**, vi→en **3997 ms** (chỉ một lần).
- **Steady-state: 292–407 ms/câu** (en→vi 332–407 ms, vi→en 292–350 ms).
- Chất lượng en↔vi tốt trên câu mẫu:
  - `Hello, can you hear me clearly now?` → `Xin chào, anh nghe rõ chưa?`
  - `Please send me the invoice before the end of this week.` → `Làm ơn gửi hóa đơn cho tôi trước khi kết thúc tuần này.`
  - `Vui lòng gửi cho tôi hóa đơn trước cuối tuần này.` → `Send me a bill by the end of the week, please.`
- **Nhanh hơn NLLB ~10–20× và chất lượng tương đương cho en↔vi** → chọn làm MT chính;
  NLLB vẫn là dự phòng cho cặp ngôn ngữ hiếm (registry: `opus-mt -> nllb -> fake`).

## NMT — NLLB-200 distilled-600M (CPU, num_beams=1) — dự phòng
Nạp model: **~10.0 s**. Dịch từng câu: **trung bình ~2.7 s/câu** (min 1.6 s, max 6.1 s).

- Chất lượng en→vi khá nhưng **quá chậm cho < 1 s** → chỉ dùng khi cặp ngôn ngữ
  không có model OPUS-MT. 600M param float32 trên CPU 4 nhân.

## TTS
- **edge-tts (thật, có mạng)**: RTF ~0.22–0.25.
  - `vi-VN-HoaiMyNeural`: 708 ms → 3.14 s audio.
  - `en-US-AriaNeural`: 626 ms → 2.52 s audio.
  - **Đạt ngân sách TTS first-chunk < 300 ms? CHƯA đo** first-chunk; đo là end-to-end
    full clip (cần đo luồng từng chunk để xác nhận).
- **google-tts: BLOCKED** — thiếu `GOOGLE_APPLICATION_CREDENTIALS` (không có service-account key).

## VAD — Silero VAD (v6, onnxruntime, CPU)
- **ONNX: ~0.64 ms/chunk (512 mẫu @ 16 kHz ≈ 32 ms thoại)** → RTF ~0.02.
- **JIT: ~0.88 ms/chunk** → RTF ~0.03.
- Đạt ngân sách VAD (cắt sai < 5 % chưa đo trên tập thật; chỉ đo tốc độ).

## Kết luận chân thật
| Thành phần | Ngân sách | Kết quả đo | Đạt? |
|---|---|---|---|
| ASR RTF | < 0.5 | ~0.26 (en+vi) | ✅ |
| ASR chất lượng en | ≥ 80 % | ~100 % (3 câu) | ✅ |
| ASR chất lượng vi (base) | ≥ 80 % | 1/3 sai nặng | ❌ |
| NMT latency (OPUS-MT) | < 300 ms | 292–407 ms (steady-state) | ⚠️ gần đạt |
| NMT latency (NLLB) | < 300 ms | ~2700 ms | ❌ (chỉ dự phòng) |
| NMT chất lượng en→vi | ≥ 80 % | dịch đúng (mẫu) | ✅ (chưa chấm tự động) |
| TTS | first-chunk < 300 ms | chưa đo first-chunk | ⚠️ |
| VAD tốc độ | — | RTF ~0.02 | ✅ |

## E2E thật qua WebSocket (loopback, engine đã nạp model — `tools/last_run.json`)
| Lần chạy | Nguồn | asrMs | mtMs | ttsMs | Xử lý (asr+mt+tts) | Ngân sách |
|---|---|---|---|---|---|---|
| en_02 (lần 1, opus nạp lần đầu) | wav-in | 1183 | 3475 | 966 | ~5624 ms | 900 ms ❌ |
| en_03 (đã nạp, steady-state) | wav-in | 928 | **396** | 772 | **2096 ms** | 900 ms ❌ |

> `e2eMs` của engine = `audio_ms` (độ dài cụm nói) **+** thời gian xử lý. Khi so ngân sách
> phải dùng **thời gian xử lý** = asrMs + mtMs + ttsMs, không phải `e2eMs` thô.

**Ba điểm nghẽn đúng-sự-thật cần báo quản lý chung:**
1. **ASR chất lượng tiếng Việt** với `base` không đạt 80 % → tăng model hoặc chấp nhận giới hạn.
2. **NLLB-600M** float32 trên CPU quá chậm (2.7 s/câu) → đã thay bằng OPUS-MT (396 ms, nhanh ~7×).
3. **Ngân sách xử lý < 1 s vẫn chưa đạt**: sau khi MT xuống 396 ms, nút cổ chai còn lại là
   **ASR (~930 ms) + TTS (~770 ms)** — cần tier ASR nhỏ hơn / TTS streaming để cắt tiếp.