# LiveVoice V3 — Dịch giọng nói Việt ↔ Anh

LiveVoice nhận giọng nói, hiện phụ đề và đọc bản dịch. Bạn có thể xử lý ngay trên điện thoại Android hoặc gửi âm thanh tới engine chạy trên PC trong mạng nội bộ.

**[Tải APK cho Android](https://github.com/colllol/VOICE_TRANSLATION_COLLOL/releases/download/v3.0.0-dev6-b1/livevoice-3.0.0-dev6-b1-debug.apk)** · [Ghi chú phát hành](https://github.com/colllol/VOICE_TRANSLATION_COLLOL/releases/tag/v3.0.0-dev6-b1) · [Hướng dẫn chạy V3](docs/LIVEVOICE-V3.md) · [Cầu âm thanh trên PC](docs/PC-BRIDGE.md)

## Bản thử nghiệm 3.0.0-dev6

| | Thông tin |
|---|---|
| Bản build | [`v3.0.0-dev6-b1`](https://github.com/colllol/VOICE_TRANSLATION_COLLOL/releases/tag/v3.0.0-dev6-b1) · nhánh `voice-plugin-v2` · `versionCode` 7 |
| Thiết bị | Android 8.0 (API 26) trở lên · `arm64-v8a` |
| Tệp cài đặt | `livevoice-3.0.0-dev6-b1-debug.apk` · 265.314.221 byte · ký bằng debug key |
| SHA-256 | `61d084158f7bcca6ca4547892ce99323ca5e4e19ab7d7a189b59d6e7883bd15d` |

> **Cài mới:** APK có sẵn Pocket TTS để thử giọng cá nhân, nhưng **không kèm bộ nhận dạng và dịch**. Nếu chọn **Điện thoại**, hãy [chuẩn bị model](docs/LIVEVOICE-V3.md) trước khi dịch. Đây là bản thử nghiệm, không phải bản phát hành chính thức.

## Chọn cách dịch

| Chế độ | Cách bắt đầu | Âm thanh đi đâu? |
|---|---|---|
| **Điện thoại** | Cài model, chọn **Micro**, đặt ngôn ngữ nguồn và đích rồi bật **Đọc bản dịch** nếu cần. | Xử lý trên Android bằng whisper.cpp và OPUS-MT. Giọng đọc mặc định dùng TTS hệ thống. |
| **Qua PC** | [Khởi động engine V3](docs/LIVEVOICE-V3.md), nhập địa chỉ IP của PC và cổng `8767` vào hai ô riêng. | Điện thoại gửi âm thanh qua WebSocket đến PC và nhận kết quả. Chỉ dùng trên mạng tin cậy. |

Chế độ **Qua PC** không tự đưa giọng dịch vào cuộc gọi của ứng dụng khác. Nếu dùng ứng dụng gọi trên máy tính, xem [cách cấu hình hai cáp âm thanh ảo và kiểm tra trước khi chạy](docs/PC-BRIDGE.md).

## Thử Giọng cá nhân

1. Dừng phiên dịch và cuộc gọi. Mở **Cài đặt → Giọng cá nhân**, đồng ý và thu **6 giây** bằng giọng của chính bạn.
2. Chọn **Nghe lại bản thu** rồi **Nghe thử tiếng Anh** để nghe một câu mới. Nếu hài lòng, chọn **Lưu mẫu giọng** và bật **Dùng cho bản dịch tiếng Anh**.
3. Chọn **Điện thoại → Micro**, đặt **Việt → Anh**, bật **Đọc bản dịch** rồi bắt đầu phiên mới.

Mẫu được mã hóa và lưu riêng trên máy, không gửi đến PC. Tắt công tắc để dùng lại giọng hệ thống hoặc chọn **Xóa mẫu giọng** để xóa. Tính năng này không áp dụng cho cuộc gọi hay chế độ **Qua PC**.

Trên Redmi K70, Whisper nhận lại sai hoặc thiếu từ đầu ở cả 3 đoạn tổng hợp từ mẫu thử. Đây là kết quả nhận dạng lại, không phải đánh giá độ giống giọng bằng tai. Xem [số đo và cách tự kiểm tra](docs/superpowers/plans/2026-12-15-livevoice-dev6.md).

## Cài đặt và build

Nếu tải APK có sẵn, mở tệp trên điện thoại hoặc cài từ máy tính đã kết nối ADB:

```bash
adb install -r livevoice-3.0.0-dev6-b1-debug.apk
```

Để build từ mã nguồn, dùng JDK 17, Android SDK 36, NDK `27.3.13750724`, CMake `3.22.1` và Python 3.11+. Chạy từ thư mục gốc bằng Bash. Lần đầu cần mạng để tải thư viện và model giọng đọc.

```bash
bash scripts/fetch_whisper_cpp.sh
python scripts/fetch_personal_voice.py
cd android
bash gradlew :app:assembleDebug :app:testDebugUnitTest :mtcore:test :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

[Script phát hành](scripts/release_android.sh) tạo tag `v<versionName>-b<N>` và tải APK kèm SHA-256 lên GitHub Releases dưới dạng **Pre-release**. Chỉ chạy sau khi kiểm tra và push đúng commit lên nhánh phát hành.

## Kết quả kiểm tra dev6

| Phạm vi | Kết quả |
|---|---|
| Android | 193 test ứng dụng và 9 test `mtcore` đạt. Lint: 0 lỗi, 34 cảnh báo, 2 gợi ý. |
| Engine Python | 191 test đạt, 6 bỏ qua do cần cấu hình model thực hoặc kết nối dịch vụ mạng. |
| APK | Đã kiểm tra chữ ký, căn chỉnh ZIP, 7 thư viện ARM64 và 11 tệp Pocket TTS. |

Đã thử tổng hợp trên Redmi K70. Chưa xác nhận độ giống giọng, độ trễ hội thoại thực tế hay việc người bên kia nghe được bản dịch trong ứng dụng gọi của bên thứ ba. Android không cung cấp API công khai để ứng dụng thông thường thay thế micro của ứng dụng khác.

## Số đo tham khảo từ các cấu hình trước

| Môi trường | Cấu hình | Kết quả | Nguồn |
|---|---|---|---|
| PC, engine LAN | whisper `small`, provider lạnh | RTF **3,4964** | [`docs/USER-GUIDE.md`](docs/USER-GUIDE.md) |
| PC, engine LAN | `LV_SPEED_PROFILE=fast` + `LV_WARMUP=1` (`base`) | RTF **1,5176** | [`docs/USER-GUIDE.md`](docs/USER-GUIDE.md) |
| Điện thoại `23113RKC6C`, on-device | whisper `base`, câu ngắn | RTF **0,587** | [`docs/ONDEVICE-BENCH.md`](docs/ONDEVICE-BENCH.md) |
| Điện thoại `23113RKC6C`, on-device | whisper `small`, câu ngắn | RTF **2,44** — không dùng được cho streaming | [`docs/ONDEVICE-BENCH.md`](docs/ONDEVICE-BENCH.md) |

Con số RTF ở bảng trên thuộc **từng cấu hình cụ thể**, không phải đặc tính chung của
ứng dụng. Chưa có phép đo A/B trên âm thanh micro thật, dài và ồn cho hai chế độ.

## Tài liệu

Ưu tiên [hướng dẫn V3](docs/LIVEVOICE-V3.md) khi cài đặt. Các tài liệu thiết kế và phép đo bên dưới có thể mô tả các phiên bản cũ.

| File | Nội dung |
|---|---|
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Sơ đồ dự án, sơ đồ luồng, use-case, state machine |
| [`docs/CONTRACT.md`](docs/CONTRACT.md) | Giao thức WebSocket (hợp đồng chung giữa app và engine) |
| [`docs/LANGUAGES.md`](docs/LANGUAGES.md) | 6 ngôn ngữ trong giao diện, định tuyến dịch qua tiếng Anh, giới hạn |
| [`docs/ONDEVICE-BENCH.md`](docs/ONDEVICE-BENCH.md) | Cách đo và số đo hiệu năng trên thiết bị thật |
| [`docs/PLAN-ONDEVICE.md`](docs/PLAN-ONDEVICE.md) | Kế hoạch và hạng mục chế độ trên máy |
| [`docs/USER-GUIDE.md`](docs/USER-GUIDE.md) | Hướng dẫn cấu hình cũ (cổng `8765`) |
| [`docs/QUALITY-REPORT.md`](docs/QUALITY-REPORT.md) | Bộ tiêu chí chất lượng và số đo trước V3 |
| [`docs/QUALITY-UPGRADE-PLAN.md`](docs/QUALITY-UPGRADE-PLAN.md) | Kế hoạch nâng chất lượng |
| [`docs/GLOSSARY.md`](docs/GLOSSARY.md) | Bảng thuật ngữ và từ điển sửa lỗi phát âm |
| [`docs/PLAN.md`](docs/PLAN.md) | Plan chính, chia phase, checkbox tiến độ |
| [`docs/PLAN-AGENTS.md`](docs/PLAN-AGENTS.md) | Plan phân công agent, phạm vi, nghiệm thu |
| [`docs/adr/`](docs/adr/) | Các quyết định kiến trúc kèm lý do |
