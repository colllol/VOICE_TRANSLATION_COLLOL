# LiveVoice — Plugin dịch giọng nói thời gian thực

Ứng dụng Android dạng **plugin chạy nền**: một bên (A) cài đặt và điều khiển toàn bộ,
bên còn lại (B) **không cần cài gì**. A nghe B bằng tiếng Việt và/hoặc B nghe A bằng
ngôn ngữ của B, tuỳ chế độ một chiều hay hai chiều.

> Nhánh này là bản viết lại từ đầu (orphan branch, không kế thừa mã nguồn prototype cũ).
> Prototype cũ vẫn nằm nguyên trên `dev-mobile` / `DEV`.

## Trạng thái

| Hạng mục | Trạng thái |
|---|---|
| Thiết kế, sơ đồ, contract | ✅ hoàn tất (P0) |
| Engine Python (ASR/NMT/TTS/VAD) | 🚧 đang triển khai |
| Android app (setup + overlay) | 🚧 đang triển khai |
| Bộ 6 ngôn ngữ (vi, en, zh, ja, ko, de) | 🚧 hạ tầng xong, chưa có số đo cho zh/ja/ko/de |
| Demo end-to-end | ⬜ chưa |
| Đo chất lượng ≥ 80% | ⬜ chưa |

Bảng trạng thái chi tiết: [`docs/PLAN.md`](docs/PLAN.md).

## Kiến trúc trong một câu

Điện thoại A chạy **app + overlay plugin**; một **engine Python** (FastAPI/WebSocket)
chạy trên máy của A — Silero VAD → Faster-Whisper → NLLB-200 → Google Cloud TTS —
và trả PCM về loa của A. Toàn bộ suy luận nằm ở phía A.

```
Điện thoại A ──ws──► Engine của A (VAD→ASR→MT→TTS) ──ws──► loa A
```

## Bắt đầu nhanh

```bash
# 1. Engine
cd engine && python -m venv .venv && . .venv/Scripts/activate
pip install -e ".[dev]"
python -m livevoice_engine --host 0.0.0.0 --port 8765

# 2. Android
cd android && ./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Hướng dẫn đầy đủ: [`docs/USER-GUIDE.md`](docs/USER-GUIDE.md) (viết ở P5).

### Phát hành bản build lên GitHub Releases

```bash
scripts/release_android.sh              # build lại rồi phát hành
scripts/release_android.sh --no-build   # dùng APK đã build sẵn
```

Mỗi lần chạy tạo một tag `v<versionName>-b<N>` trên nhánh `voice-plugin-v2`, một
release **prerelease** kèm `livevoice-<version>-b<N>-debug.apk`, và ghi commit +
SHA-256 vào mô tả release. Script tự chặn khi working tree bẩn, khi HEAD chưa
push, hoặc khi tag đã tồn tại.

## Tài liệu

| File | Nội dung |
|---|---|
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Sơ đồ dự án, sơ đồ luồng, use-case, state machine |
| [`docs/CONTRACT.md`](docs/CONTRACT.md) | Giao thức WebSocket (hợp đồng chung giữa app và engine) |
| [`docs/LANGUAGES.md`](docs/LANGUAGES.md) | 6 ngôn ngữ hỗ trợ, định tuyến dịch qua tiếng Anh, giới hạn |
| [`docs/PLAN.md`](docs/PLAN.md) | Plan chính, chia phase, checkbox tiến độ |
| [`docs/PLAN-AGENTS.md`](docs/PLAN-AGENTS.md) | Plan phân công agent, phạm vi, nghiệm thu |
| [`docs/adr/`](docs/adr/) | Các quyết định kiến trúc kèm lý do |

## Giới hạn đã biết (đọc trước khi kỳ vọng)

1. **Không thể chèn audio vào app bên thứ ba** (Zalo/Messenger/Zoom) khi chưa root.
   Android không có API công khai cho việc này. Vì vậy:
   - **Chế độ VoIP dự án kiểm soát**: hai chiều đầy đủ, chất lượng tốt nhất.
   - **Chế độ Overlay**: chỉ dịch chiều *vào* (B→A) với các app cho phép
     `AudioPlaybackCapture`; chiều ra dùng relay qua loa–mic, chất lượng hạn chế.
   - **Chế độ Root**: thử nghiệm, không cam kết.
2. **Độ trễ < 1 s** là mục tiêu đo được, không phải mặc định. Máy CPU không GPU
   hiện tại thường 1.2–3 s; cần GPU hoặc cloud streaming để chắc chắn < 1 s.
3. **Giữ giọng** (voice cloning) là tuỳ chọn; mặc định Google Cloud TTS cho giọng
   tự nhiên nhưng **không phải giọng gốc** của người nói.

Chi tiết và bằng chứng: [`docs/ARCHITECTURE.md#giới-hạn`](docs/ARCHITECTURE.md).
