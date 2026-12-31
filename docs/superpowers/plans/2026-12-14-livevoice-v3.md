# LiveVoice V3 — kế hoạch triển khai

Mục tiêu: dịch Việt ↔ Anh trên PC qua WebSocket với Android làm client, thêm đường âm thanh PC cục bộ, làm mới giao diện và giao APK debug. Giữ v2 để đối chứng. Không thử K70, không dùng tài khoản, không gọi hay ghi âm, không thay cấu hình hệ thống. Kiểm tra máy thật thuộc người dùng và tác vụ chính ở đợt sau.

| Wave | Task | Agent | Owned files |
|---|---|---|---|
| 1 | UI | UI | `MainActivity.kt`, `CallActivity.kt`, `ui/*.kt` |
| 1 | PC hai chiều | Bridge | `engine/livevoice_engine/pc_bridge.py`, `engine/tests/test_pc_bridge.py`, `docs/PC-BRIDGE.md` |
| 1 | ASR | Moon | `engine/livevoice_engine/providers/moonshine_asr.py`, `engine/tests/test_moonshine_asr.py`, `test/quality/moonshine_bench.py` |
| 1 | Streaming, MT, phát giọng, benchmark | Chính | Các file engine khác, `AudioPlayer.kt`, `Protocol.kt`, `TranslationService.kt`, Gradle, test, hướng dẫn |
| 2 | Rà soát, sửa lỗi, đo và đóng gói | Chính | Toàn bộ thay đổi V3, chỉ sau bàn giao |

- [x] P0: đo riêng từng chiều từ khung cuối có tiếng đến gói PCM có tiếng. Xem [kết quả V3](../../LIVEVOICE-V3.md), không tính là phát thật.
- [x] P1: Moonshine streaming theo từng chiều, bật bằng tham số; giữ Whisper đối chứng/dự phòng.
- [x] P2–4: bản dịch nháp, kiểm tra trước khi phát, Piper cục bộ và OPUS CT2 tùy chọn. Engine: 193 test đạt, 4 bỏ qua.
- [x] P5: cầu PC yêu cầu chỉ rõ đường vào/ra; đã kiểm tra bằng dữ liệu thử, chưa nối thiết bị âm thanh thật.
- [x] Android: Compose, thứ tự PCM, 156 test JVM đạt, Lint không lỗi, APK `3.0.0-dev1` arm64 đã kiểm tra gói và chữ ký v2.
- [ ] P6–8: chờ thử máy thật; chỉ công nhận ≤1.000 ms và >85% sau kiểm tra âm thanh người nhận, chấm độc lập và đối chứng cùng dữ liệu.

**Tiếp theo (đợi người dùng):** thử giao diện và đường micro → PC → loa ở K70 trước. Kiểm tra riêng hai đầu âm thanh cuộc gọi; không tự gọi hoặc nhận cuộc gọi.
