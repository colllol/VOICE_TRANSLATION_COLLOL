# LiveVoice V3 trên Windows — vòng tối ưu 4 (`v3.0.0-win4-b1`)

Bản đóng gói tệp văn bản/Python (52 mục, không chứa weights hay venv). Commit nguồn:
`3a233a93509e1719632082c79935f86a4b3fe710`.

## Thay đổi so với `v3.0.0-win3-b1`

- **VAD không còn cần `torch`.** `livevoice_engine/providers/silero.py` gọi thẳng
  `onnxruntime.InferenceSession` với `silero_vad.onnx` (state `(2,1,128)`, context 64
  sample), giữ đường torch làm dự phòng. `silero_vad.onnx` (2.204.103 bytes, SHA-256
  `f6f4407b…9b31`, `snakers4/silero-vad` v6.3, MIT) thành asset thứ 26 trong
  `scripts/windows-models.json` và installer truyền `LV_VAD_ONNX`; bỏ `silero-vad>=5`
  khỏi installer và `engine/pyproject.toml`.
- **Dịch (`OpusCt2`) mặc định `beam_size=2`** thay vì greedy, chỉnh bằng `LV_MT_BEAM=1`
  để lấy tốc độ tối đa.
- **Cầu PC có `--topology custom`** cho ứng dụng khác ngoài Telegram: nhận hai bus ảo
  khác nhau cùng họ (VB-Cable A/B, Voicemeeter VAIO/AUX, BlackHole, Virtual In/Out/Bus),
  vẫn bắt mic/tai nghe vật lý riêng, cấm loa/Stereo Mix/loopback/ID trùng, giữ mono
  PCM16 16 kHz. Mặc định vẫn `cable-ab`.
- `docs/WINDOWS-V3.md` thêm mục 6 “Vòng tối ưu 4 — năm trục”; `docs/PC-BRIDGE.md` thêm
  §2.1; `THIRD-PARTY-NOTICES.md` cập nhật Silero v6.3 ONNX.

## Số đo (máy Windows 8 lõi)

| Hạng mục | Trước | Sau |
|---|---|---|
| VAD so torch vs ONNX trực tiếp (6 fixture, `hangover_ms=0`) | torch 23,8–30,7 ms | ONNX 15,8–23,0 ms (~28–34%) |
| Quyết định speech VAD | — | **0 lệch / 1051 frame**; xác suất chunk lệch tối đa 0.0 |
| Cỡ venv cài bằng `scripts/install_windows.py` | 984 MB (có torch+silero_vad) | **399 MB** (26/26 model đúng SHA-256) |
| Import `torch` trong đường VAD | ~2,06 s / ~566 MB | không còn (`find_spec('torch')` None) |
| MT `vi_02` / `vi_03` (vi→en) | “scheduled…” / “Send me a bill…” | “has been moved…” / “Please send me a bill…” |
| MT en→vi | — | giữ nghĩa, chỉ khác “gửi/gởi” |

E2E trên cài đặt sạch từ `scripts/install_windows.py` (3 lượt × 6 fixture): **0 lỗi**,
6/6 text ổn định, median asr 500–613 ms, mt 71–117 ms, tts 108–256 ms.

E2E từ gói zip win4 (3 lượt × 6 fixture, cổng 8776): **0 lỗi**, 6/6 ổn định, median
asr 449–562 ms, mt 73–116 ms, tts 101–260 ms, e2e 3294–4588 ms.

## Giới hạn còn lại

- Chưa thử cầu PC với phần cứng thật (mới kiểm bằng thiết bị giả); chưa có giọng
  người thật/tiếng ồn/câu dài ngoài 6 fixture.
- Installer đã chạy trọn tạo venv + cài gói + kiểm digest 26/26 model từ layout đã tải
  sẵn trên máy này; chưa tải 26 model qua mạng vào thư mục trống trên máy mới.
- Android chưa build/test trong vòng này (thiếu JDK/`JAVA_HOME` trên máy).
