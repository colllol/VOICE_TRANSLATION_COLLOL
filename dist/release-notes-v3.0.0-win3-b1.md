# LiveVoice V3 trên Windows — vòng tối ưu 3 (`v3.0.0-win3-b1`)

Bản đóng gói tệp văn bản/Python (52 mục, không chứa weights hay venv). Commit nguồn:
`5fd472c3f85d89f3ccbf9c5229906534e57dc875`.

## Thay đổi so với `v3.0.0-win2-b1`

- **Model tiếng Việt đổi từ `diepho/PhoWhisper-base-ct2` (290 MB) sang
  `diepho/PhoWhisper-tiny-ct2` (151 MB).** `scripts/windows-models.json` thay 3 tệp
  `models/asr-pho/*` bằng 3 tệp `models/asr-pho-tiny/*` (revision `02117b5c…`,
  SHA-256 ghi trong lock); `scripts/install_windows.py` đặt
  `LV_ASR_MODEL_VI` tới `asr-pho-tiny`. Số tệp model vẫn 25, tổng dung lượng tải
  giảm còn khoảng 740 MB.
- Engine không đổi mặc định: không đặt `LV_ASR_MODEL_VI` thì `speed_profile=fast`
  vẫn tự route `diepho/PhoWhisper-base-ct2` như trước; `compute_type`, beam, VAD,
  `without_timestamps=True` giữ nguyên.
- `THIRD-PARTY-NOTICES.md`: ghi license khai báo trên HF cho
  `diepho/PhoWhisper-tiny-ct2` là `apache-2.0` (trường `license` của API HF,
  kiểm 2026-12-28).
- `docs/WINDOWS-V3.md`: thêm mục 5 “Vòng tối ưu 3” với số đo đầy đủ; mục cũ 5
  “Chưa kiểm chứng” thành mục 6.

## Số đo (máy Windows 8 lõi, fixture TTS trong repo)

Đo trực tiếp qua `SileroVad + Segmenter`, beam=2, int8, median 5 lần:

| Fixture | `pho-base` | `pho-tiny` | Text |
|---|---|---|---|
| `vi_01` | 853 ms | 421 ms | `xin chào bạn có nghe rõ tôi nói không.` |
| `vi_02` | 833 ms | 424 ms | `cuộc họp đã được dời sang ba giờ chiều mai.` |
| `vi_03` | 934 ms | 521 ms | `vui lòng gửi cho tôi hóa đơn trước cuối tuần này.` |

`pho-base` thiếu “dời” ở `vi_02` (WER 0,100); `pho-tiny` đúng cả 3 câu.

Giọng người thật VIVOS 40 câu (cùng đường Segmenter + decode):

| Model | WER | Wall 40 câu |
|---|---|---|
| `pho-base` beam=2 | 49/492 = 0,0996 | 41 s |
| `pho-tiny` beam=1 | 50/492 = 0,1016 | 22,1 s |
| `pho-tiny` beam=2 | 46/492 = 0,0935 | 20,7 s |

Không câu nào bị tách cụm (`0/40`). Giữ beam=2.

Qua WebSocket server thật (cổng 8773, 3 lượt × 6 fixture, `errors=[]`):

| Fixture | `asrMs` vòng 2 | `asrMs` vòng 3 | Text ASR vòng 3 |
|---|---|---|---|
| `vi_01` | 1118 ms | 477 ms | `xin chào bạn có nghe rõ tôi nói không.` |
| `vi_02` | 1068 ms | 462 ms | `cuộc họp đã được dời sang ba giờ chiều mai.` |
| `vi_03` | 1133 ms | 511 ms | `vui lòng gửi cho tôi hóa đơn trước cuối tuần này.` |
| `en_01` | 485 ms | 446 ms | `Hello, can you hear me clearly now?` |
| `en_02` | 503 ms | 444 ms | `The meeting has been moved to 3 o'clock tomorrow afternoon.` |
| `en_03` | 521 ms | 450 ms | `Please send me the invoice before the end of this week.` |

## Kiểm tra

- `engine/tests`: `199 passed, 8 skipped`.
- `scripts/tests/test_install_windows.py`: 3 test OK (lock 25 asset duy nhất, có
  `asr-pho-tiny`, biến môi trường trong installer).
- `git diff --check` sạch; zip CRC OK, 52 mục, `VERSION.json` trỏ đúng commit
  `5fd472c…`, script trong zip dùng `asr-pho-tiny` và không còn `asr-pho` cũ.
- SHA-256 gói: `48327f8d695003fa727c7ad2d293be02880d4ef3f1c2b8a12f8b136ecd6cfc28`.

## Chưa kiểm chứng

- Chưa chạy trọn `scripts/install_windows.py` trên máy sạch (tạo venv mới + tải
  25 model qua mạng từ đầu); các phép đo dùng venv và model đã có trong scratch
  với cùng layout thư mục.
- Chưa chạy e2e trực tiếp từ zip win3.
- Chất lượng `pho-tiny` trên giọng người thật mới đo trên 40 câu VIVOS; chưa có
  tiếng ồn, câu dài hay nhiều vùng giọng.
