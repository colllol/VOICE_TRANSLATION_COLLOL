# LiveVoice V3 trên Windows — cài một lệnh và số đo vòng 1

## 1. Cài và chạy

Yêu cầu: Windows 10/11 64-bit, Python 3.12+ (bản cài từ python.org có `pip`/`ensurepip`), mạng ở lần đầu để tạo venv và tải model. Từ thư mục gốc repo (hoặc thư mục đã giải nén gói phát hành):

```powershell
py -3.14 scripts/install_windows.py
```

Script tạo venv `.venv-windows`, cài các gói engine cần trên CPU, tải 25 tệp model (~880 MB) vào `models/windows-v3/`, đối chiếu SHA-256 với `scripts/windows-models.json` rồi chạy `engine/run_v3.py` ở `127.0.0.1:8767`.

- Chỉ cài, không chạy server: `py -3.14 scripts/install_windows.py --setup`
- Dùng model đã có, không tải (báo lỗi nếu thiếu/sai digest): thêm `--offline`
- Đổi cổng: `--port 8771`
- Kiểm tra sau khi server lên: `curl http://127.0.0.1:8767/health` — xem `providers` và `fallbacks`. `/health` trả lời không có nghĩa mọi model đã chạy câu đầu.

Model đã pin (đúng bản đã đo trên máy Windows 8 lõi):

| Thư mục | Nội dung | Dùng cho |
|---|---|---|
| `asr-base/` | `Systran/faster-whisper-base` | ASR đa ngôn ngữ (dự phòng) |
| `asr-pho/` | `diepho/PhoWhisper-base-ct2` | ASR nguồn tiếng Việt |
| `asr-tiny.en/` | `Systran/faster-whisper-tiny.en` | ASR nguồn tiếng Anh (chỉ bật khi đặt `LV_ASR_MODEL_EN`; script đặt sẵn) |
| `opus-ct2/vi-en`, `opus-ct2/en-vi` | `dekthedev/opus-mt-*-ct2-int8` | MT OPUS-MT int8 hai chiều |
| `piper/` | `en_US-ljspeech-medium`, `vi_VN-vais1000-medium` | TTS Piper |

Không có `LV_ASR_MODEL_EN` thì route tiếng Anh không tự bật — tiếng Anh đi model đa ngôn ngữ như trước. Model tiếng Việt/tiếng Anh lỗi khi nạp hoặc lúc chạy thì tự lùi về model đa ngôn ngữ và ghi `fallback_reason` một lần.

## 2. Vòng tối ưu 1 — route ASR tiếng Anh bằng `tiny.en`

Nguồn thay đổi: `engine/livevoice_engine/config.py` (`LV_ASR_MODEL_EN`), `providers/whisper.py` (`LanguageRoutedAsr` chọn `vi`/`en`/chung, lùi model khi lỗi), `providers/registry.py`, `pc_bridge.py` (regex chấp nhận `|en:`), test `tests/test_asr_routing.py`, `tests/test_pc_bridge.py`. Ngoài ra `providers/silero.py` thêm fallback ONNX khi `torch.jit.load` không còn (torch 2.16 trên Python 3.14), có `tests/test_providers_vad.py`.

Đo trực tiếp provider (beam=1, lặp 3 lần, fixture TTS `test/fixtures/wav/en_01..03`):

| Fixture | `tiny.en` median | `base` đa ngôn ngữ median |
|---|---|---|
| `en_01` | 840,4 ms | 1971,0 ms |
| `en_02` | 819,0 ms | 1060,5 ms |
| `en_03` | 872,7 ms | 1173,3 ms |

Một lượt đo sau đó trên cùng máy cho `tiny.en` 492–617 ms so với `base` 1059–1211 ms; text ba câu đúng nghĩa ở cả hai. Số dao động giữa các lượt là bình thường trên CPU dùng chung.

Đo qua WebSocket server thật (`LV_ASR_MODEL=.../asr-base`, `LV_ASR_MODEL_VI=.../asr-pho`, `LV_ASR_MODEL_EN=.../asr-tiny.en`, profile `fast`), baseline là `base` không có route tiếng Anh, 3 lượt × 6 fixture, `errors=[]`:

| Nhóm | `asrMs` baseline (median) | `asrMs` có `tiny.en` (median) |
|---|---|---|
| Tiếng Anh (`en_01..03`) | 1252–1379 ms | 553–622 ms |
| Tiếng Việt (`vi_01..03`) | 1241–1383 ms | 1137–1813 ms (không đổi model) |

Text tiếng Anh sau ASR đúng cả 3 câu; bản dịch giữ nghĩa. Riêng `vi_01` vẫn mất từ đầu (“Xin chào” → “thân trào”) do VAD cắt cụm đầu — lỗi có từ trước, không do thay đổi này.

## 3. Đo lại từ gói đã giải nén

Giải nén gói phát hành ra thư mục riêng, trỏ model vào bản đã tải, chạy `engine/run_v3.py` trong gói ở cổng 8772. `/health` báo `asr=faster-whisper:...|vi:...|en:...`, `nmt=opus-ct2-int8`, `tts=piper-local`, `vad=silero-vad`, `fallbacks=[]`. Chạy `e2e_ws` 6 fixture: 6/6 có metrics, `errors=[]`; `en_01..03` `asrMs` 527 / 491 / 504 ms, `firstPcmMs` 973 / 726 / 801 ms.

## 4. Chưa kiểm chứng

- Chưa có giọng người thật, tiếng ồn hay câu dài ngoài 3 câu TTS tổng hợp.
- Số đo trên một máy Windows 8 lõi; máy khác sẽ khác.
- Cầu âm thanh hai cáp (`pc_bridge`) chưa thử với thiết bị thật — xem `docs/PC-BRIDGE.md`.
- `scripts/install_windows.py` được kiểm bằng test tĩnh (lock 25 model, tên biến môi trường) và bằng cách chạy tay các bước tương đương trên máy này (venv sẵn trong scratch, model sẵn); chưa chạy trọn quy trình tạo venv + tải model từ đầu bằng chính script trên máy sạch.
