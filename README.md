# LiveVoice — Plugin dịch giọng nói thời gian thực

Ứng dụng Android dạng **plugin chạy nền**: một bên (A) cài đặt và điều khiển toàn bộ,
bên còn lại (B) **không cần cài gì**. A nghe B bằng tiếng Việt và/hoặc B nghe A bằng
ngôn ngữ của B, tuỳ chế độ một chiều hay hai chiều.

> Nhánh này là bản viết lại từ đầu (orphan branch, không kế thừa mã nguồn prototype cũ).
> Prototype cũ vẫn nằm nguyên trên `dev-mobile` / `DEV`.

## Bản phát hành mới nhất

| | |
|---|---|
| Release | [`v2.0.0-b4`](https://github.com/colllol/VOICE_TRANSLATION_COLLOL/releases/tag/v2.0.0-b4) — prerelease, 2026-12-06 |
| Commit | `a7e82f4` trên nhánh `voice-plugin-v2` |
| APK | `livevoice-2.0.0-b4-debug.apk` — 33.766.549 bytes, `arm64-v8a` |
| SHA-256 | `4842111d4704efee91d4ab57e799014b5b8af51ff7978f58c26422db821d5051` |

APK ký bằng **debug key**, chưa phải bản phát hành cho người dùng cuối. Repo hiện
**không có GitHub Actions**: release được tạo thủ công bằng
[`scripts/release_android.sh`](scripts/release_android.sh). `versionCode` trong APK
vẫn là `1`, nên danh tính bản phát hành lấy theo tag `v<versionName>-b<N>`.

## Trạng thái

| Hạng mục | Trạng thái |
|---|---|
| Thiết kế, sơ đồ, contract | ✅ hoàn tất (P0) |
| Engine Python (ASR/NMT/TTS/VAD) | ✅ chạy được với provider thật (xem `/health`) |
| Android app (setup + overlay) | ✅ build và cài được trên thiết bị thật |
| Chế độ **Trên máy này** (offline) | ✅ whisper.cpp + Marian ONNX + TTS hệ thống |
| Chế độ **LAN** (engine trên PC) | ✅ chạy end-to-end; điện thoại gọi được `/health` qua LAN |
| Bộ 6 ngôn ngữ (vi, en, zh, ja, ko, de) | 🚧 hạ tầng xong; MT on-device mới chỉ `en ↔ vi`; chưa có số đo cho zh/ja/ko/de |
| Đo hiệu năng | ✅ có số đo trên thiết bị thật, xem [`docs/ONDEVICE-BENCH.md`](docs/ONDEVICE-BENCH.md) |
| Đo chất lượng ≥ 80% | ❌ chưa đạt, xem [`docs/QUALITY-REPORT.md`](docs/QUALITY-REPORT.md) |

Bảng trạng thái chi tiết: [`docs/PLAN.md`](docs/PLAN.md).

## Kiến trúc trong một câu

Có **hai chế độ**, cùng một giao diện:

- **Trên máy này** — mọi thứ chạy trên điện thoại, không cần PC cũng không cần mạng:
  VAD + gom câu → whisper.cpp → Marian ONNX → TTS hệ thống → overlay.
- **LAN** — engine Python chạy trên máy của A:
  Silero VAD → Faster-Whisper → OPUS-MT (pivot qua `en`) → Edge TTS, rồi trả PCM về loa A.
  NLLB là provider dự phòng; `google-tts` chỉ dùng khi có `GOOGLE_APPLICATION_CREDENTIALS`.
  Cho tiếng Việt có thể bật model dịch riêng chất lượng cao hơn (tùy chọn):
  `LV_MT_VI_EN=envit5` cho MT — xem `docs/USER-GUIDE.md` để biết số đo.
  `LV_ASR_MODEL_VI=diepho/PhoWhisper-small-ct2` hiện **chưa khuyến khích**: model này bịa
  thêm câu khi audio đã qua VAD, xem cảnh báo trong `docs/LANGUAGES.md`.

```
[Trên máy này]  mic → VAD/gom câu → whisper.cpp → OPUS-MT → TTS hệ thống → overlay
[LAN]           điện thoại A ──ws──► Engine của A (VAD→ASR→MT→TTS) ──ws──► loa A
```

## Bắt đầu nhanh

### Engine LAN

```bash
cd engine
python -m venv .venv && . .venv/Scripts/activate
pip install -e ".[dev,realtime,asr,nmt,tts]"

# Mặc định: whisper small, độ chính xác cao hơn nhưng chậm hơn
python -m livevoice_engine --host 0.0.0.0 --port 8765

# Nhanh hơn (~1,5 RTF thay vì ~3,5 trên PC đo được): model base + warm-up lúc khởi động
$env:LV_SPEED_PROFILE="fast"; $env:LV_WARMUP="1"
python -m livevoice_engine --host 0.0.0.0 --port 8765
```

Kiểm tra: `curl http://localhost:8765/health` — trường `providers` và `config`
cho biết provider thật có được dùng hay đang rơi về fallback. Trên điện thoại điền
`http://<IP-LAN-của-PC>:8765` (cổng mặc định trong app là `8765`).

> `LV_ASR_MODEL` ghi đè `LV_SPEED_PROFILE`. Có thể bật audio-LLM thay cho cặp ASR+MT
> bằng `LV_HEAR_BASE`, `LV_HEAR_MODEL`, `LV_HEAR_KEY`; thiếu một trong ba thì tự động
> dùng lại đường ASR+MT.

### Android

```bash
cd android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Chế độ **Trên máy này** cần đặt model trên thiết bị trước; xem
[`docs/ONDEVICE-BENCH.md#1-chuẩn-bị-model-trên-máy`](docs/ONDEVICE-BENCH.md).

### Phát hành bản build lên GitHub Releases

```bash
scripts/release_android.sh              # build lại rồi phát hành
scripts/release_android.sh --no-build   # dùng APK đã build sẵn
```

Mỗi lần chạy tạo một tag `v<versionName>-b<N>` trên nhánh `voice-plugin-v2`, một
release **prerelease** kèm `livevoice-<version>-b<N>-debug.apk`, và ghi commit +
SHA-256 vào mô tả release. Script tự chặn khi working tree bẩn, khi HEAD chưa
push, hoặc khi tag đã tồn tại.

## Hiệu năng đã đo

| Môi trường | Cấu hình | Kết quả | Nguồn |
|---|---|---|---|
| PC, engine LAN | whisper `small`, provider lạnh | RTF **3,4964** | [`docs/USER-GUIDE.md`](docs/USER-GUIDE.md) |
| PC, engine LAN | `LV_SPEED_PROFILE=fast` + `LV_WARMUP=1` (`base`) | RTF **1,5176** | [`docs/USER-GUIDE.md`](docs/USER-GUIDE.md) |
| Điện thoại `23113RKC6C`, on-device | whisper `base`, câu ngắn | RTF **0,587** | [`docs/ONDEVICE-BENCH.md`](docs/ONDEVICE-BENCH.md) |
| Điện thoại `23113RKC6C`, on-device | whisper `small`, câu ngắn | RTF **2,44** — không dùng được cho streaming | [`docs/ONDEVICE-BENCH.md`](docs/ONDEVICE-BENCH.md) |

Con số RTF ở bảng trên thuộc **từng cấu hình cụ thể**, không phải đặc tính chung của
ứng dụng. Chưa có phép đo A/B trên âm thanh micro thật, dài và ồn cho hai chế độ.

## Tài liệu

| File | Nội dung |
|---|---|
| [`docs/ARCHITECTURE.md`](docs/ARCHITECTURE.md) | Sơ đồ dự án, sơ đồ luồng, use-case, state machine |
| [`docs/CONTRACT.md`](docs/CONTRACT.md) | Giao thức WebSocket (hợp đồng chung giữa app và engine) |
| [`docs/LANGUAGES.md`](docs/LANGUAGES.md) | 6 ngôn ngữ hỗ trợ, định tuyến dịch qua tiếng Anh, giới hạn |
| [`docs/ONDEVICE-BENCH.md`](docs/ONDEVICE-BENCH.md) | Cách đo và số đo hiệu năng trên thiết bị thật |
| [`docs/PLAN-ONDEVICE.md`](docs/PLAN-ONDEVICE.md) | Kế hoạch và hạng mục chế độ trên máy |
| [`docs/USER-GUIDE.md`](docs/USER-GUIDE.md) | Hướng dẫn cài đặt, chạy và cấu hình |
| [`docs/QUALITY-REPORT.md`](docs/QUALITY-REPORT.md) | Bộ tiêu chí chất lượng và số đo hiện tại |
| [`docs/QUALITY-UPGRADE-PLAN.md`](docs/QUALITY-UPGRADE-PLAN.md) | Kế hoạch nâng chất lượng |
| [`docs/GLOSSARY.md`](docs/GLOSSARY.md) | Bảng thuật ngữ và từ điển sửa lỗi phát âm |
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
2. **Độ trễ < 1 s** là mục tiêu, không phải mặc định. Trên thiết bị đo được, chỉ
   whisper `base` đạt RTF < 1 khi chạy streaming; `small` cần máy mạnh hơn. Engine LAN
   trên PC cần bật `LV_SPEED_PROFILE=fast` để về khoảng 1,5 RTF.
3. **Giữ giọng** (voice cloning) là tuỳ chọn; mặc định dùng Edge TTS / TTS hệ thống
   cho giọng tự nhiên nhưng **không phải giọng gốc** của người nói.
4. **MT trên thiết bị mới có `en ↔ vi`.** Các cặp còn lại đi qua engine LAN, nơi dịch
   pivot qua tiếng Anh và mất chất lượng ở hai lần chuyển.
5. **Chất lượng chưa đạt mốc 80%.** Số đo hiện tại lấy từ bộ fixture sạch, chưa đại
   diện cho micro thật, tiếng ồn và hội thoại dài liên tục.

Chi tiết và bằng chứng: [`docs/ARCHITECTURE.md#giới-hạn`](docs/ARCHITECTURE.md),
[`docs/QUALITY-REPORT.md`](docs/QUALITY-REPORT.md).
