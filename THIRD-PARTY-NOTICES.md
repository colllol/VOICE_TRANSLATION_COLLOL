# Third-Party Notices — LiveVoice

Cập nhật: **2026-12-13**. Bảng dưới chỉ ghi những license đã **xác minh trực tiếp** trong
phiên rà ngày 2026-12-13 (cột "Đã xác minh?" = **có**, kèm cách xác minh). Mục nào chưa
kiểm thì ghi đúng chữ `chưa xác minh` — không suy đoán, không chép lại license từ trí nhớ.

## 1. Model MT (dịch máy)

| Thành phần | License | Nguồn | Đã xác minh? |
|---|---|---|---|
| `Helsinki-NLP/opus-mt-vi-en`, `Helsinki-NLP/opus-mt-en-vi` (và các cặp `opus-mt-*` khác dùng qua pivot tiếng Anh) | **apache-2.0** | Hugging Face API (`/api/models/...`, trường `cardData.license`) | có — HF API, 2026-12-13 |
| `facebook/m2m100_418M` | **mit** | Hugging Face API | có — HF API, 2026-12-13 |
| `facebook/nllb-200-distilled-600M` | **cc-by-nc-4.0** (phi thương mại) | Hugging Face API | có — HF API, 2026-12-13 |
| `stdo/PengChengStarling` | **apache-2.0** | Hugging Face API | có — HF API, 2026-12-13 |

**NLLB-200 (cc-by-nc-4.0) không nằm trong chuỗi MT mặc định.** `LV_MT=auto` chỉ đi
`opus-mt -> fake` (xem `ADR-007` §2 và `engine/livevoice_engine/providers/registry.py`);
NLLB chỉ được dựng khi đặt tường minh `LV_MT=nllb`, và lúc đó `/health` ghi kèm nhãn
`cc-by-nc-4.0 — chỉ dùng phi thương mại`. Dùng NLLB cho mục đích thương mại cần một
quyết định license riêng.

## 2. Model VAD / TTS

| Thành phần | License | Nguồn | Đã xác minh? |
|---|---|---|---|
| Silero VAD (`snakers4/silero-vad` v6.3 `silero_vad.onnx`, engine gọi trực tiếp qua onnxruntime, SHA-256 `f6f4407b…9b31`) | MIT | `https://raw.githubusercontent.com/snakers4/silero-vad/v6.3/LICENSE` | có — tải LICENSE gốc, 2026-12-28 |
| `rhasspy/piper-voices` (giọng TTS on-device) | MIT | theo repo Piper | có — theo repo Piper (như `ADR-007` ghi), 2026-12-13 |

## 3. Thành phần chưa xác minh

Các mục sau có mặt trong repo nhưng license **chưa được xác minh** trong phiên này; phải
kiểm lại trước khi phát hành thương mại:

| Thành phần | License | Nguồn | Đã xác minh? |
|---|---|---|---|
| Model ASR Whisper / faster-whisper (`small`, `base`, `diepho/PhoWhisper-tiny-ct2`) | `apache-2.0` (khai báo trên HF của `diepho/PhoWhisper-tiny-ct2`) | https://huggingface.co/diepho/PhoWhisper-tiny-ct2 | có — trường `license` API HF, 2026-12-28 |
| `edge-tts` (provider TTS tùy chọn) | `chưa xác minh` | — | chưa xác minh |
| Google Cloud TTS (provider TTS tùy chọn) | `chưa xác minh` (điều khoản dịch vụ, không phải license mã nguồn) | — | chưa xác minh |
| Thư viện Python của engine (`fastapi`, `uvicorn`, `transformers`, `torch`, `ctranslate2`, `numpy`, ...) | `chưa xác minh` | — | chưa xác minh |
| Runtime native Android (`whisper.cpp`, ONNX Runtime, `sherpa-onnx` nếu dùng) | `chưa xác minh` | — | chưa xác minh |
| `PySide6-Essentials` 6.11.0 + `shiboken6` 6.11.0 (GUI Windows, PySide6) | `LGPL-3.0-only OR GPL-2.0-only OR GPL-3.0-only` (METADATA của wheel; dùng LGPL) | https://www.qt.io/licensing/ | có — METADATA `pyside6_essentials-6.11.0.dist-info`, 2026-12-29 |
