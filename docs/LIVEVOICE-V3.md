# LiveVoice V3 — Hướng dẫn chạy

## 1. Dịch trên điện thoại

**dev7-b2** (code `9`, `3.0.0-dev7-b2`) yêu cầu Android 8.0+ và `arm64-v8a`. [Build APK từ mã nguồn](../README.md) hoặc dùng đúng tệp dev7-b2 khi đã phát hành. Trên máy mới không cần chép model thủ công. Lần mở đầu tiên có thể chậm vì ứng dụng sao chép và kiểm tra tệp trước khi dùng. Nếu thiếu chỗ, giải phóng dung lượng và mở lại; không cần xóa dữ liệu hay mẫu giọng.

| Thành phần | Mặc định trên máy mới | Thư mục dưới `files/models/offline-v7/` |
|---|---|---|
| Nhận dạng tiếng Việt | **PhoWhisper base Q5_1 (ưu tiên, đóng gói trong APK)** | `asr/` |
| Nhận dạng đa ngôn ngữ | Whisper base Q5_1 (dự phòng) | `asr/` |
| Dịch | M2M100 418M, 30 chiều giữa Việt, Anh, Trung, Nhật, Hàn, Đức | `mt/` |
| Đọc tiếng Trung | MeloTTS | `zh/` |
| Đọc năm ngôn ngữ còn lại | Supertonic 3, [điều kiện OpenRAIL-M](offline-licenses/OpenRAIL-M.txt) | `super/` |

Khi nâng cấp, ứng dụng **ưu tiên theo model trước, thư mục sau**: với nguồn tiếng Việt, PhoWhisper trong APK thắng Whisper generic cũ trong `files/models/whisper/`; cùng một model mới ưu tiên bản người dùng đã cài. Bộ OPUS-MT đủ tệp cho đúng chiều trong `files/models/opus/<nguồn>-<đích>/` vẫn được ưu tiên tương tự. Đây là dữ liệu riêng của ứng dụng, không phải nơi lưu mẫu giọng. Nếu model tiếng Việt ưu tiên không dùng được, phiên ghi đồng thời cảnh báo bản dịch dự phòng, ASR fallback và TTS khi có liên quan. Nhãn độ trễ local là `ASR+MT`; chế độ máy chủ ghi `Xử lý (máy chủ)`. [Cách chép model cũ bằng ADB](ONDEVICE-BENCH.md) chỉ cần cho cấu hình thủ công hoặc bản dev6. Bằng chứng build/kiểm tra b2: [DEV7-B2-VERIFICATION.md](DEV7-B2-VERIFICATION.md).

**Kiểm tra ngoại tuyến:** bật chế độ máy bay, chọn **Điện thoại → Micro**, chọn hai ngôn ngữ khác nhau và bật **Đọc bản dịch**. Chọn **AI ngoại tuyến** nếu đã từng lưu giọng hệ thống. Dừng phiên trước khi đổi chiều. Với đích tiếng Anh, tắt **Giọng cá nhân** nếu muốn thử giọng tích hợp thay vì mẫu đã lưu.

**Kiểm tra trên PC:** sau khi tải model bằng hai script Python trong README, chạy `:mtcore:test` bằng Gradle từ `android/`. Để kiểm tra tín hiệu của sáu giọng, cài `sherpa-onnx==1.13.8` trong môi trường Python riêng rồi chạy `python scripts/check_offline_voices.py` từ gốc dự án. Hai phép thử không dùng micro và không xác nhận chất lượng nghe trên Android.

## 2. Chuẩn bị engine trên PC

**Windows 10/11 64-bit, một lệnh:** `py -3.14 scripts/install_windows.py` (tạo venv `.venv-windows`, tải và kiểm SHA-256 bộ model đã đo vào `models/windows-v3/`, rồi chạy `run_v3.py` ở `127.0.0.1:8767`). Chi tiết, cờ `--setup`/`--offline`/`--port` và số đo vòng 1: [WINDOWS-V3.md](WINDOWS-V3.md).

Dùng môi trường Python riêng. Từ thư mục gốc, chạy các lệnh sau trong môi trường đã kích hoạt:

```bash
cd engine
python -m pip install -e ".[dev,realtime,asr,nmt,local-voice]"
python run_v3.py --help
```

`run_v3.py` bật chế độ offline cho Hugging Face. Chuẩn bị model Faster Whisper và OPUS-MT cho hai chiều trong cache trước. Trong thư mục truyền cho `--models`, tạo thư mục con `piper/` với hai cặp tệp:

- `en_US-ljspeech-medium.onnx` và `en_US-ljspeech-medium.onnx.json`.
- `vi_VN-vais1000-medium.onnx` và `vi_VN-vais1000-medium.onnx.json`.

Các giọng Piper trên PC khác với Pocket TTS trong APK. Có thể dùng `--moon-vi` và `--moon-en` để chỉ định thư mục model streaming. Nếu chọn `--opus-ct2`, cài thêm `python -m pip install -e ".[mt-ct2]"` và chuẩn bị hai model `vi-en`, `en-vi` đã chuyển đổi.

## 3. Kết nối

Từ `engine/`, thay đường dẫn ví dụ bằng thư mục model thực tế:

```bash
python run_v3.py --models ../models/livevoice-v3 --glossary glossary.example.tsv
```

Mặc định engine chỉ lắng nghe `127.0.0.1:8767`. Từ cửa sổ khác, kiểm tra `curl http://127.0.0.1:8767/health` và xem `providers`, `fallbacks` trước khi thử dịch. `/health` phản hồi không có nghĩa là mọi model đã hoạt động.

- **Điện thoại nối USB qua ADB:** chạy `adb reverse tcp:8767 tcp:8767`, chọn **Qua PC**, nhập `127.0.0.1` và cổng `8767`. Kết thúc thử nghiệm bằng `adb reverse --remove tcp:8767`.
- **Điện thoại trong cùng LAN:** thêm `--host` kèm địa chỉ LAN của PC vào lệnh khởi động. Dùng chính IP đó thay cho `127.0.0.1` khi kiểm tra và trên điện thoại. Không nhập `http://` hay `/ws/session` vào ô địa chỉ. WebSocket không mã hóa; không mở cổng ra Internet.
- **Ứng dụng gọi trên PC:** giữ địa chỉ loopback và làm theo [hướng dẫn cầu âm thanh](PC-BRIDGE.md). Kiểm tra định tuyến bằng `--dry-run` trước khi mở thiết bị.

## 4. Kiểm tra

Từ thư mục `engine/`, chạy `python -m pytest -q -rs`. Các test cần model thực hoặc dịch vụ mạng có thể bị bỏ qua. Kết quả kiểm tra phiên bản Android hiện tại nằm trong [README](../README.md). Phần dưới là thông tin hồi quy của bản dev3, không phải kết quả nghiệm thu dev6.

## 5. Hồi quy dev3 trên Redmi K70, Android 16

- Gói `3.0.0-dev3`, code 4, nâng cấp bằng `adb install -r` để giữ dữ liệu ứng dụng. Xác minh SHA-256 trên APK và `pm path` sau cài.
- Bản dev3 bổ sung giới hạn 15 giây cho `session.ready`; khi hết hạn, socket bị huỷ và service dọn tài nguyên rồi báo hướng xử lý. Mỗi kết nối lại dùng chung hạn chờ đến khi nhận đúng `sessionId`, tránh socket treo vô hạn.
- Bộ phụ đề phân làn giữ cặp nguồn/bản dịch theo `utteranceId`; bỏ qua kết quả cũ và partial tới sau final. Quy tắc bù thời gian chỉ áp dụng giờ đơn khớp, không suy đoán phần giờ viết bằng chữ có ngữ cảnh mâu thuẫn.
- Kiểm thử đơn vị bao gồm timeout, huỷ deadline, ID không thứ tự, partial ASR bất đồng bộ và giờ viết bằng tiếng Việt. Kiểm thử đơn vị không thay cho kiểm tra âm thanh trên thiết bị.
- Khi thiết bị đích online: xác minh đúng model, màn hình mở khoá, foreground LiveVoice, quyền mic đã có, không có phiên thu đang chạy trước mọi phép thử. Không thực hiện nếu preflight không đạt; không ghép đôi máy mới hoặc in endpoint/code. Không lưu PCM hay âm thanh môi trường.
- WebRTC loopback là tự kiểm tra luồng nội bộ, không chứng minh dịch cuộc gọi Telegram. WAV qua WebSocket không đo trễ tới loa. Chỉ báo cáo chất lượng/độ trễ thật khi có đầu ra đo mới gắn đúng SHA APK.