# LiveVoice V3 Windows — vòng tối ưu 2 (win2-b1)

Nhánh: `voice-plugin-v2` · Commit: `44add07` · Đóng gói ngày 2026-12-28.

## Cài đặt (Windows 10/11 64-bit, Python 3.12+)

Giải nén `livevoice-windows-v3-20261228T094322Z.zip`, rồi từ thư mục `livevoice-windows-v3`:

```powershell
py -3.14 scripts/install_windows.py
```

Script tạo venv `.venv-windows`, tải 25 tệp model (~880 MB) vào `models/windows-v3/`, kiểm SHA-256 từng tệp theo `scripts/windows-models.json`, rồi chạy `engine/run_v3.py` ở `127.0.0.1:8767`. Chạy lại không tải lại file đã đúng digest. Tùy chọn: `--setup` (chỉ cài), `--offline` (không tải), `--port 8771`, `--host`.

Kiểm tra: `curl http://127.0.0.1:8767/health` — xem `providers` và `fallbacks`.

| Asset | Kích thước | SHA-256 |
|---|---|---|
| `livevoice-windows-v3-20261228T094322Z.zip` | 112.394 bytes | `80a6afb16b3ca2a731ce551d5e3412ef1408b899d600bdead62d49098527f3c6` |

Zip gồm script cài đặt, mã nguồn engine, lock model, tài liệu hướng dẫn và giấy phép; **không nhét sẵn model hay venv** (tự tải + kiểm digest ở bước cài). Tài liệu đi kèm: `docs/WINDOWS-V3.md` (vòng 1 + vòng 2), `docs/LIVEVOICE-V3.md`, `docs/PC-BRIDGE.md`, `THIRD-PARTY-NOTICES.md`, `README.md`.

## Vòng tối ưu 2: tắt timestamp token ở bản cuối (`without_timestamps=True`)

`FasterWhisperAsr.transcribe` truyền thêm `without_timestamps=True` — bản cuối không cần mốc thời gian từng token; chữ tạm (`transcribe_words`) giữ nguyên `word_timestamps=True`. Test khóa hành vi: `engine/tests/test_asr_final_decode.py`.

Rà soát `vi_01` cho thấy cụm Segmenter bắt đầu ở 40 ms, gần như trọn câu — nguyên nhân là decode của PhoWhisper-base chứ không phải VAD cắt mất tiếng. Hai hướng đã thử và loại có số đo:

- **Im lặng dẫn vào trước ASR** (200–800 ms): chỉ đúng lẻ ở 600/800 ms, làm các câu khác hỏng WER → loại.
- **`cpu_threads` cố định 0/4/6/8** (5 lượt/fixture): mặc định ≈ 4 (vi median 1027–1222 ms), 6/8 chậm thêm, text không đổi → không sửa engine.

Đo trực tiếp `WhisperModel` (5 lượt/fixture, median, int8):

| Fixture | `without_timestamps=False` | `without_timestamps=True` | Text lệch |
|---|---|---|---|
| `vi_01` | 1061 ms | 1033 ms | `thân trào…` → `xin chào bạn có nghe rõ tôi nói không.` |
| `vi_02` | 998 ms | 1020 ms | không đổi (vẫn thiếu “dời”) |
| `vi_03` | 1131 ms | 1150 ms | không đổi |
| `en_01` | 536 ms | 503 ms | không đổi |
| `en_02` | 514 ms | 528 ms | không đổi (`3 o'clock`) |
| `en_03` | 524 ms | 535 ms | không đổi |

Qua WebSocket server thật (code mới, cùng layout model, profile `fast`, cổng 8773), 3 lượt × 6 fixture, `errors=[]`, text ASR giống nhau cả 3 lượt:

| Fixture | `asrMs` median | `mtMs` | `ttsMs` | `firstPcmMs` | `e2eMs` |
|---|---|---|---|---|---|
| `vi_01` | 1118 | 61 | 113 | 1223 | 4312 |
| `vi_02` | 1068 | 75 | 203 | 1346 | 4248 |
| `vi_03` | 1133 | 91 | 165 | 1390 | 4472 |
| `en_01` | 485 | 58 | 110 | 595 | 3037 |
| `en_02` | 503 | 76 | 152 | 728 | 4489 |
| `en_03` | 521 | 106 | 202 | 836 | 4018 |

`vi_01` trước đây ra thành “thân trào”/“thinh chào” (bản dịch thành “Shut up.”); giờ ra đúng “xin chào” ở cả 3 lượt, bản dịch “Hello, do you hear me?”. `vi_02` vẫn mất “dời” — nằm ngoài thay đổi này.

- **Test**: `199 passed, 8 skipped` (thêm 2 test mới so với `197 passed` của win1-b1).

## Chưa kiểm chứng

- Chưa chạy trọn `install_windows.py` trên máy sạch (tạo venv mới + tải 25 model từ đầu bằng chính script); đã kiểm các bước tương đương bằng venv/model có sẵn, giải nén zip win1-b1 và chạy server từ gói. Zip win2 kiểm bằng CRC và nội dung trong zip chứa đúng bản sửa; môi trường đo e2e win2 dùng trực tiếp mã nguồn repo (`44add07`) với cùng layout model.
- Chưa có giọng người thật, tiếng ồn, câu dài, thiết bị cáp âm thanh thật hay Telegram Web — chỉ 3 câu TTS tiếng Việt và 3 câu TTS tiếng Anh.
- Số đo trên một máy Windows 8 lõi; máy khác sẽ khác.

Chi tiết số đo: `docs/WINDOWS-V3.md` mục 3. Giấy phép: `THIRD-PARTY-NOTICES.md`, `docs/offline-licenses/`.

## So với win1-b1

- ASR bản cuối nhanh hơn hoặc tương đương ở mọi fixture (không tăng độ trễ), `vi_01` đúng ở cả hai chiều.
- Không đổi model, lock, giao thức hay cấu hình mặc định; env `LV_*` giữ nguyên.
