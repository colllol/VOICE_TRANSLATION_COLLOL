# LiveVoice V3 — Hướng dẫn chạy

## 1. Dịch trên điện thoại

APK dev6 chỉ dành cho `arm64-v8a`, Android 8.0 trở lên. Xem [tệp cài đặt và mã SHA-256](../README.md). Cài model vào vùng riêng của gói `com.livevoice.app` trước khi dịch. Không đặt mẫu giọng cá nhân trong các thư mục model.

| Thư mục trong dữ liệu ứng dụng | Nội dung |
|---|---|
| `files/models/whisper/` | `ggml-PhoWhisper-base-q5_1.bin` cho tiếng Việt hoặc `ggml-base-q5_1.bin` đa ngôn ngữ. Xem [tên, kích thước và SHA-256](../android/app/src/main/java/com/livevoice/app/asr/AsrModels.kt). |
| `files/models/opus/vi-en/` | `tok.txt`, `encoder_model_quantized.onnx`, `decoder_model_merged_quantized.onnx` cho Việt → Anh. |
| `files/models/opus/en-vi/` | Ba tệp tương ứng của model Anh → Việt, không dùng lại trọng số chiều ngược. |

Xem [ví dụ chép model bằng ADB](ONDEVICE-BENCH.md). Nếu đã cài bản dev6, bỏ qua bước build trong tài liệu đó. Khi thiếu model dịch đúng chiều, ứng dụng có thể chỉ hiện kết quả nhận dạng. Cách thử **Giọng cá nhân** và các giới hạn của bản dev6 nằm trong [biên bản kiểm tra](superpowers/plans/2026-12-15-livevoice-dev6.md).

## 2. Chuẩn bị engine trên PC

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
