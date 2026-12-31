# LiveVoice V3 Windows — bản cài một lệnh, vòng tối ưu 1

Nhánh: `voice-plugin-v2` · Commit: `de1311a` · Đóng gói ngày 2026-12-28.

## Cài đặt (Windows 10/11 64-bit, Python 3.12+)

Giải nén `livevoice-windows-v3-20261228T091536Z.zip`, rồi từ thư mục `livevoice-windows-v3`:

```powershell
py -3.14 scripts/install_windows.py
```

Script tạo venv `.venv-windows`, tải 25 tệp model (~880 MB) vào `models/windows-v3/`, kiểm SHA-256 từng tệp theo `scripts/windows-models.json`, rồi chạy `engine/run_v3.py` ở `127.0.0.1:8767`. Chạy lại không tải lại file đã đúng digest. Tùy chọn: `--setup` (chỉ cài), `--offline` (không tải), `--port 8771`, `--host`.

Kiểm tra: `curl http://127.0.0.1:8767/health` — xem `providers` và `fallbacks`.

| Asset | Kích thước | SHA-256 |
|---|---|---|
| `livevoice-windows-v3-20261228T091536Z.zip` | 110.954 bytes | `978b997c9af211afff61038afcb496d32daaaaf3b231e66d848f7f0768316e17` |

Zip gồm script cài đặt, lock model, mã nguồn engine, tài liệu hướng dẫn và giấy phép; **không nhét sẵn model hay venv** (tự tải + kiểm digest ở bước cài).

## Vòng tối ưu 1: route ASR tiếng Anh `tiny.en`

Biến môi trường tường minh `LV_ASR_MODEL_EN`; không tự bật theo `speed_profile`. Lỗi nạp hoặc lúc chạy của model riêng tự lùi về model đa ngôn ngữ và ghi `fallback_reason` một lần.

- **Route tiếng Anh**: `tiny.en` thay `base` cho nguồn tiếng Anh. Trên 3 fixture TTS `en_01..03`, đo trực tiếp provider (beam=1, lặp 3): 819–873 ms so với `base` 1061–1971 ms (lượt 1); 492–617 ms so với 1059–1211 ms (lượt 2).
- **Qua WebSocket server thật**, 3 lượt × 6 fixture, `errors=[]`: `asrMs` tiếng Anh median **553–622 ms** so với baseline `base` **1252–1379 ms**; text đúng cả 3 câu. Tiếng Việt giữ nguyên PhoWhisper (`asrMs` 1137–1813 ms).
- **Silero VAD trên Windows**: thêm fallback ONNX khi `torch.jit.load` không còn (Python 3.14 / torch 2.16).
- **Test**: `197 passed, 8 skipped` (engine), `3 tests OK` (installer lock).

## Đã kiểm chứng nguồn model

25/25 file trong lock khớp SHA-256 với bản đã đo; cả 3 ASR tải lại từ HF `cmp` byte-identical; OPUS CT2 `dekthedev/*-ct2-int8` cho output giống hệt model Android trên 4 câu kiểm chứng (median MT 84–112 ms); Piper tải lại khớp digest bản Android.

## Chưa kiểm chứng

- Chưa chạy trọn `install_windows.py` trên máy sạch (tạo venv + tải model từ đầu bằng chính script); đã kiểm các bước tương đương bằng venv/model có sẵn trên máy này, giải nén zip và chạy server từ gói: `/health` đủ providers, `fallbacks=[]`, e2e 6/6 `errors=[]`, `en_01..03` `asrMs` 527/491/504 ms.
- Chưa có thử nghiệm giọng người thật, tiếng ồn, câu dài, thiết bị cáp âm thanh thật hay Telegram Web.
- `vi_01` vẫn mất từ đầu (“Xin chào”) do VAD cắt cụm đầu — tồn tại từ trước.

Chi tiết số đo và hướng dẫn: `docs/WINDOWS-V3.md`. Giấy phép: `THIRD-PARTY-NOTICES.md`, `docs/offline-licenses/`.
