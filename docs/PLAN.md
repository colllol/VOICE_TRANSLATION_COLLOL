# PLAN CHÍNH — LiveVoice v2

Cập nhật: 2026-11-25 · Owner: DeepSeek (quản lý dự án) · Branch: `voice-plugin-v2`

Quy ước: `[x]` xong · `[~]` đang làm · `[ ]` chưa · `[!]` blocked

---

## Phase 0 — Nền tảng, thiết kế, contract
- [x] P0.1 Tạo nhánh orphan `voice-plugin-v2` (trống, không kế thừa prototype)
- [x] P0.2 Sơ đồ kiến trúc tổng thể + deployment (`docs/ARCHITECTURE.md`)
- [x] P0.3 Sơ đồ luồng 1 chiều và 2 chiều (sequence diagram)
- [x] P0.4 Sơ đồ use-case + use-case luồng (state diagram overlay)
- [x] P0.5 Chốt hợp đồng WebSocket `WS v1` (`docs/CONTRACT.md`)
- [x] P0.6 ADR cho 3 quyết định kiến trúc (`docs/adr/`)
- [x] P0.7 Plan chính + plan phân công agent
- [x] P0.8 Cấu trúc thư mục + `.gitignore`
- [x] P0.9 Commit P0

## Phase 1 — Engine Python (khung + provider giả) — XONG
- [x] P1.1 Package `engine/`, `pyproject.toml`, entrypoint `python -m livevoice_engine`
- [x] P1.2 FastAPI + `/health` + `/ws/session` khớp CONTRACT
- [x] P1.3 Provider interface `ASR/Mt/Tts/Vad` + bản `fake` (deterministic)
- [x] P1.4 SessionManager + vòng đời phiên + `metrics`
- [x] P1.5 SQLite store (session, metrics)
- [x] P1.6 Test: unit provider + ws end-to-end với fake — **13 passed**
- [x] P1.7 Commit P1 — `9a6511e`

## Phase 2 — Engine thật (VAD/ASR/NMT/TTS) — *cập nhật 2026-11-26*
- [x] P2.1 Silero VAD (ONNX, onnxruntime) + fallback energy-VAD — engine `/health` báo `silero-vad`
- [x] P2.2 Faster-Whisper ASR (CTranslate2, int8, tier tiny/base/small) — `faster-whisper:base` int8
- [x] P2.3 NMT: **OPUS-MT làm mặc định** (396 ms/câu, nhanh ~7× NLLB) + NLLB-600M dự phòng cho
      cặp hiếm — registry `opus-mt -> nllb -> fake` (commit `aff75ba`)
- [x] P2.4 TTS: Google Cloud TTS + fallback edge-tts khi thiếu key (fallback hoạt động, ghi `/health`)
- [x] P2.5 Adaptive Controller (đo RTF, hạ/nâng tier, ngân sách < 1 s) — tier `balanced` quan sát được
- [ ] P2.6 Test: provider thật chạy trên fixture audio — *đã có `bench_real.py` + heavy tests
      (`LV_TEST_HEAVY=1`); còn thiếu chấm WER/adequacy tự động*
- [ ] P2.7 Commit P2 — *đã commit riêng từng phần (`aff75ba` cho OPUS-MT); chưa có commit gộp P2*
- [x] P2.8 **Bộ 6 ngôn ngữ (vi, en, zh, ja, ko, de)** — `langs.py` là nguồn chuẩn duy nhất;
      `/health` trả `languages`; `session.start` từ chối ngôn ngữ ngoài bộ và chuẩn hoá `en-US`→`en`;
      OPUS-MT định tuyến pivot qua tiếng Anh cho 20 cặp không có model trực tiếp; harness chấm
      `--pairs star|all`. Chi tiết + giới hạn: [`docs/LANGUAGES.md`](LANGUAGES.md).
      *Lưu ý: đây là hạ tầng — **chưa có số đo** cho zh/ja/ko/de.*

## Phase 3 — Android: Setup App + Phòng Lab
- [ ] P3.1 Gradle project + Compose + Material3 (minSdk 29, targetSdk 36)
- [ ] P3.2 Điều hướng: Setup · Lab · Plugin · Cài đặt
- [ ] P3.3 Cấu hình theo dõi ứng dụng (danh sách app + chọn)
- [ ] P3.4 Phòng Lab: test mic (mức âm, waveform)
- [ ] P3.5 Phòng Lab: test loa (tone, sweep tần số)
- [ ] P3.6 Phòng Lab: test tốc độ dịch (đo e2e qua engine)
- [ ] P3.7 Phòng Lab: test loopback (nói → dịch → phát lại chính mình)
- [ ] P3.8 SQLite cấu hình (ngôn ngữ, app, tuỳ chọn)
- [ ] P3.9 Test unit (viewmodel, store, metrics)
- [ ] P3.10 Commit P3

## Phase 4 — Android: Plugin Overlay + Service nền
- [ ] P4.1 Foreground service `microphone` + thông báo
- [ ] P4.2 Overlay tay nắm cạnh màn hình (kiểu Game Turbo) + vuốt mở/thu
- [ ] P4.3 Panel: ngôn ngữ vào/ra, Start/Stop, khử ồn, 1 chiều/2 chiều
- [ ] P4.4 WebSocket client + gửi `audio.frame` + nhận `tts.chunk`
- [ ] P4.5 AudioRecord capture + AudioTrack playback + Silero VAD on-device
- [ ] P4.6 Quyền: RECORD_AUDIO, SYSTEM_ALERT_WINDOW, FOREGROUND_SERVICE_MICROPHONE, POST_NOTIFICATIONS
- [ ] P4.7 Test unit (protocol codec, state store)
- [ ] P4.8 Commit P4

## Phase 5 — Tích hợp, đo chất lượng, hướng dẫn
- [x] P5.1 Harness đo chất lượng `test/quality/` (WER, adequacy, latency) — `eval_quality.py`
      chấm WER (ASR) + chrF++ (MT) + adequacy round-trip; đã chạy thật 6 fixture
- [ ] P5.2 Kịch bản demo loopback có số liệu thật
- [x] P5.3 Báo cáo chất lượng (`docs/QUALITY-REPORT.md`) — số thật 6 fixture; D4 chưa đạt (NLLB 67 % adequacy, OPUS 50 %, thiếu 4 ngôn ngữ)
- [x] P5.3b A/B đòn bẩy chất lượng: ASR tier (`base`→`small`, WER 0,150→0,080) và MT (`opus`→`nllb`, chrF++ 0,482→0,569). Beam search **không** giúp ở cả hai. Đánh đổi: độ trễ 1,0 s → 3,3 s (ASR) + 3,6 s (NLLB) — phá D5
- [ ] P5.4 Hướng dẫn sử dụng chi tiết (`docs/USER-GUIDE.md`)
- [ ] P5.5 Script backup + merge an toàn (`tools/`)
- [ ] P5.6 Commit P5

## Phase 6 — Nghiệm thu cuối
- [ ] P6.1 Kiểm tra chéo giữa các agent
- [ ] P6.2 Chạy toàn bộ test suite (engine + android + quality)
- [ ] P6.3 Đóng gói APK + engine, ghi bằng chứng
- [ ] P6.4 Cập nhật README/PLAN trạng thái cuối

---

## Chỉ tiêu nghiệm thu (Definition of Done)

| # | Chỉ tiêu | Cách đo | Ngưỡng |
|---|---|---|---|
| D1 | Engine chạy, `/ws/session` khớp contract | `pytest engine/tests` | 100% pass |
| D2 | App build được | `gradlew :app:assembleDebug` | BUILD SUCCESSFUL |
| D3 | Unit test Android pass | `gradlew :app:testDebugUnitTest` | 100% pass |
| D4 | Dịch đúng ngôn ngữ | bộ test 6 ngôn ngữ | ≥ 80% câu đạt |
| D5 | Độ trễ e2e | harness đo | ghi nhận thật, mục tiêu < 1 s |
| D6 | VAD không cắt sai cụm | harness | < 5% |
| D7 | Hướng dẫn sử dụng | đọc và làm theo được | có |

> D4 "80% đạt" được tính trên bộ câu test có đáp án (WER + adequacy ≥ 3/5 do người chấm),
> **không** tự suy diễn từ việc build xanh.
