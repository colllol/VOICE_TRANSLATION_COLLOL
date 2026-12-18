# 🎙️ LiveVoice V3 · Dịch giọng nói ngoại tuyến

![Android 8.0 trở lên](https://img.shields.io/badge/Android-8.0%2B-15803d?logo=android&logoColor=white) ![ARM64](https://img.shields.io/badge/ABI-arm64--v8a-0369a1) ![Bản thử nghiệm dev7-b2](https://img.shields.io/badge/3.0.0--dev7--b2-th%E1%BB%AD%20nghi%E1%BB%87m-7c3aed)

Nói một câu, xem phụ đề gốc và bản dịch, rồi nghe câu trả lời bằng ngôn ngữ đích. Bản **dev7-b2** (code `9`) gói sẵn bộ nhận dạng, dịch và đọc trong một APK. Chế độ **Điện thoại** không cần máy chủ hay chép model bằng ADB. Nguồn tiếng Việt được ưu tiên dùng PhoWhisper đóng gói; nếu model tiếng Việt có sẵn không dùng được, phiên ghi cảnh báo ASR fallback và khôi phục gói PhoWhisper. Nhãn độ trễ trên máy ghi đúng `ASR+MT` (không gồm VAD, hàng đợi, TTS hoặc phát lại).

**Tiếng Việt · English · 中文 · 日本語 · 한국어 · Deutsch**

[Hướng dẫn V3](docs/LIVEVOICE-V3.md) · [Các bản đã phát hành](https://github.com/colllol/VOICE_TRANSLATION_COLLOL/releases) · [Kết nối PC](docs/PC-BRIDGE.md) · [Giấy phép model](docs/offline-licenses/NOTICE.txt)

> [!IMPORTANT]
> Hướng dẫn này dành cho mã nguồn dev7. [APK dev6](https://github.com/colllol/VOICE_TRANSLATION_COLLOL/releases/tag/v3.0.0-dev6-b1) chỉ có sẵn Pocket TTS, **không** kèm model nhận dạng và dịch.

## 🚀 Thử một câu trên điện thoại

1. Cài APK dev7-b2 trên Android 8.0 trở lên, kiến trúc `arm64-v8a`. Tệp debug **1.224.152.270 bytes** (SHA-256 `208f3293da417e7dece8ec25e04aeda8550ab8b50d383fecc561adedf1ccba9b`, build máy cục bộ 2026-12-18). Chừa thêm dung lượng để ứng dụng giải nén model vào vùng riêng khi mở lần đầu.
2. Chọn **Điện thoại → Micro**, đặt nguồn **Việt**, đích **Nhật**. Bật **Đọc bản dịch** và cấp quyền micro khi ứng dụng hỏi.
3. Bắt đầu phiên và nói “Nhà ga ở đâu?”. Để đổi chiều, dừng phiên rồi chọn **Nhật → Việt**. Khi dịch ngoại tuyến, chọn rõ hai ngôn ngữ khác nhau.

Trong **Cài đặt**, chọn ngôn ngữ đầu ra, nghe thử **AI ngoại tuyến** hoặc **Hệ thống**, rồi chỉnh tốc độ, cao độ, âm lượng và ngắt câu. Nếu không nghe thấy tiếng, kiểm tra âm lượng, dung lượng trống và thử lại với giọng khác.

## Chọn cách dịch

| Chế độ | Cách bắt đầu | Âm thanh đi đâu? |
|---|---|---|
| **Điện thoại** | Chọn **Micro**, đặt ngôn ngữ nguồn và đích rồi bật **Đọc bản dịch** nếu cần. | Whisper → M2M100 → Supertonic 3 hoặc MeloTTS. Có thể chọn bộ đọc Android. |
| **Qua PC** | [Khởi động engine V3](docs/LIVEVOICE-V3.md), nhập địa chỉ IP của PC và cổng `8767` vào hai ô riêng. | Điện thoại gửi âm thanh qua WebSocket đến PC và nhận kết quả. Chỉ dùng trên mạng tin cậy. |

Chế độ **Qua PC** không tự đưa giọng dịch vào cuộc gọi của ứng dụng khác. Nếu dùng ứng dụng gọi trên máy tính, xem [cách cấu hình hai cáp âm thanh ảo và kiểm tra trước khi chạy](docs/PC-BRIDGE.md).

## Thử Giọng cá nhân

1. Dừng phiên dịch và cuộc gọi. Mở **Cài đặt → Giọng cá nhân**, đồng ý và thu **6 giây** bằng giọng của chính bạn.
2. Chọn **Nghe lại bản thu** rồi **Nghe thử tiếng Anh** để nghe một câu mới. Nếu hài lòng, chọn **Lưu mẫu giọng** và bật **Dùng cho bản dịch tiếng Anh**.
3. Chọn **Điện thoại → Micro**, đặt **Việt → Anh**, bật **Đọc bản dịch** rồi bắt đầu phiên mới.

Mẫu được mã hóa và lưu riêng trên máy, không gửi đến PC. Tắt công tắc để dùng lại giọng đã chọn hoặc chọn **Xóa mẫu giọng** để xóa. Tính năng này không áp dụng cho cuộc gọi hay chế độ **Qua PC**.

Trong phép thử dev6 trên Redmi K70, Whisper nhận lại sai hoặc thiếu từ đầu ở cả 3 đoạn tổng hợp từ mẫu thử. Đây là kết quả nhận dạng lại, không phải đánh giá độ giống giọng bằng tai. Xem [số đo và cách tự kiểm tra](docs/superpowers/plans/2026-12-15-livevoice-dev6.md).

## Cài đặt và build

Nếu tải APK có sẵn, mở tệp trên điện thoại hoặc cài từ máy tính đã kết nối ADB:

```bash
adb install -r livevoice-3.0.0-dev7-b2-debug.apk
```

Để build từ mã nguồn, dùng JDK 17, Android SDK 36, NDK `27.3.13750724`, CMake `3.22.1` và Python 3.11+. Chạy từ thư mục gốc bằng Bash. Lần đầu cần mạng để tải thư viện và các model.

```bash
bash scripts/fetch_whisper_cpp.sh
python scripts/fetch_personal_voice.py
python scripts/fetch_offline.py
cd android
bash gradlew :app:assembleDebug :app:testDebugUnitTest :mtcore:test :app:lintDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

[Script phát hành](scripts/release_android.sh) tạo tag `v<versionName>-b<N>` và tải APK kèm SHA-256 lên GitHub Releases dưới dạng **Pre-release**. Chỉ chạy sau khi kiểm tra và push đúng commit lên nhánh phát hành.

## 🧪 Kiểm tra dev7-b2

| Phạm vi | Kết quả trên máy build |
|---|---|
| Android và `mtcore` | **206 + 16 test đạt, 0 lỗi, 0 bỏ qua.** Lint: **0 lỗi, 34 cảnh báo, 2 gợi ý**. |
| Chất lượng dịch (ngữ nghĩa) | **5/6 ca đạt, 1 ca hỏng:** `zh→vi` dịch `火车站在哪里？` thành “Tàu ở đâu?”, mất khái niệm “nhà ga”. Task riêng `:mtcore:offlineMtQuality` **đỏ** — không được coi là sẵn sàng phát hành ngữ nghĩa. |
| Smoke kỹ thuật dịch | 30/30 chiều cho kết quả khác câu nguồn. Chỉ chứng minh pipeline chạy, **không** chứng minh đúng nghĩa. |
| Giọng đọc | Cả 6 ngôn ngữ tạo được âm thanh có tín hiệu ở 44,1 kHz trên PC. Chưa đánh giá bằng tai trên điện thoại. |
| APK debug b2 | `1.224.152.270` bytes; verifier `ok`; 29 mục ngoại tuyến incl. `ggml-PhoWhisper-base-q5_1.bin`; `assets/build-provenance.json` (1.763 file nguồn, commit `09743f5…`, dirty); chữ ký v2, `zipalign -P 16`, SHA-256 `208f3293…1ccba9b`. Xem [DEV7-B2-VERIFICATION.md](docs/DEV7-B2-VERIFICATION.md). |

**Chưa xác nhận trên Redmi K70:** cài mới, dịch ở chế độ máy bay, phát âm đầu/cuối câu, độ giống giọng và độ trễ. Android không cung cấp API công khai cho ứng dụng thông thường thay micro của ứng dụng khác.

**Điều kiện sử dụng:** trọng số và kiểu giọng Supertonic 3 chịu [OpenRAIL-M, mục 5 và Phụ lục A](docs/offline-licenses/OpenRAIL-M.txt). Các giới hạn này áp dụng khi sử dụng và phân phối lại. Xem [nguồn và SHA-256](scripts/offline-models.json).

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
| [`docs/LANGUAGES.md`](docs/LANGUAGES.md) | Định tuyến qua tiếng Anh của engine cũ, không phải M2M100 trên dev7 |
| [`docs/ONDEVICE-BENCH.md`](docs/ONDEVICE-BENCH.md) | Cách đo và số đo hiệu năng trên thiết bị thật |
| [`docs/PLAN-ONDEVICE.md`](docs/PLAN-ONDEVICE.md) | Kế hoạch và hạng mục chế độ trên máy |
| [`docs/USER-GUIDE.md`](docs/USER-GUIDE.md) | Hướng dẫn cấu hình cũ (cổng `8765`) |
| [`docs/QUALITY-REPORT.md`](docs/QUALITY-REPORT.md) | Bộ tiêu chí chất lượng và số đo trước V3 |
| [`docs/QUALITY-UPGRADE-PLAN.md`](docs/QUALITY-UPGRADE-PLAN.md) | Kế hoạch nâng chất lượng |
| [`docs/GLOSSARY.md`](docs/GLOSSARY.md) | Bảng thuật ngữ và từ điển sửa lỗi phát âm |
| [`docs/PLAN.md`](docs/PLAN.md) | Plan chính, chia phase, checkbox tiến độ |
| [`docs/PLAN-AGENTS.md`](docs/PLAN-AGENTS.md) | Plan phân công agent, phạm vi, nghiệm thu |
| [`docs/adr/`](docs/adr/) | Các quyết định kiến trúc kèm lý do |