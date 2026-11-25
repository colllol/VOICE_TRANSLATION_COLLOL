# PLAN PHÂN CÔNG AGENT — LiveVoice v2

Cập nhật: 2026-11-25 · Quản lý dự án: DeepSeek (deepseek-v4.1-flash)

## Vai trò

| Agent | Model | Vai trò | Scope thư mục |
|---|---|---|---|
| **Manager (tôi)** | deepseek-v4.1-flash | Quản lý dự án, contract, nghiệm thu, merge, bản backup | `docs/`, `tools/`, nghiệm thu |
| **Agent Q** | qwen-3.8-max | Backend service + API + SQLite + WS endpoint + test | `engine/` |
| **Agent D** | deepseek-v4.1-flash-1017 | Thuật toán nặng: pipeline ASR/NMT/TTS, Adaptive Controller, VAD | `engine/livevoice_engine/pipeline/`, `engine/livevoice_engine/adaptive/`, `engine/livevoice_engine/providers/` |
| **Agent K** | kimi-k3.1-pro | Giao diện UI-UX Android (Setup App + Lab + Plugin Overlay) | `android/` |

> Lưu ý phân ranh: Q sở hữu `engine/livevoice_engine/{app.py,ws.py,session.py,store/}` và `engine/tests/`.
> D sở hữu `engine/livevoice_engine/{pipeline/,adaptive/,providers/}` và test provider.
> Cả Q và D tuân thủ `docs/CONTRACT.md` làm giao diện chung — không tự ý đổi contract.
> K sở hữu toàn bộ `android/` và dùng `docs/CONTRACT.md` cho WS client.

## Quy tắc phối hợp

1. Mỗi agent nhận task → code + test trong worktree riêng (isolation) → báo cáo.
2. Manager nghiệm thu: chạy test, đối chiếu contract, kiểm tra style.
3. Không đạt → gửi phản hồi (steer) agent sửa, lặp đến đạt.
4. Đạt → Manager merge vào `voice-plugin-v2` (backup nhánh trước khi merge).
5. Mỗi chức năng xong commit, ghi mã task `LV-Px.y`.

## Lịch phân công (theo phase)

### Phase 1 — Engine khung (song song)
- **Agent Q**: P1.1, P1.2, P1.4, P1.5, P1.6 (FastAPI, WS, session, SQLite, test)
- **Agent D**: P1.3 (provider interface + fake), P2.1 (VAD) — bắt đầu sớm khi Q xong contract stub
- *Gate*: `[x] pytest engine/tests pass`

### Phase 2 — Engine thật
- **Agent D**: P2.1–P2.6 (VAD ONNX, faster-whisper, NLLB, TTS, adaptive, test real)
- **Agent Q**: hỗ trợ wire-up provider thật vào pipeline, test tích hợp
- *Gate*: `[x] provider thật chạy trên fixture`

### Phase 3 — Android Setup + Lab
- **Agent K**: P3.1–P3.9 (Gradle, Compose, nav, app config, mic/speaker/sweep/speed/loopback, SQLite, test)
- *Gate*: `[x] gradlew :app:assembleDebug + testDebugUnitTest pass`

### Phase 4 — Android Plugin Overlay + Service
- **Agent K**: P4.1–P4.7 (service, overlay, panel, WS client, AudioRecord/Track, VAD on-device, quyền, test)
- *Gate*: `[x] build pass + protocol codec test pass`

### Phase 5 — Tích hợp + hướng dẫn
- **Manager**: P5.1 harness, P5.3 báo cáo, P5.4 user guide, P5.5 backup/merge tool
- **Agent D/Q**: hỗ trợ đo, sửa bug tích hợp
- *Gate*: `[x] quality report có số liệu thật`

### Phase 6 — Nghiệm thu
- **Manager**: P6.1–P6.4 (cross-check, full test suite, packaging, final report)
- *Gate*: `[x] tất cả D1–D7 đạt`

## Trạng thái hiện tại

- [x] P0: Nhánh, docs, contract, plan, ADR — Manager
- [ ] P1: Engine khung — Giao Q + D
- [ ] P2: Engine thật — Giao D
- [ ] P3: Android Setup/Lab — Giao K
- [ ] P4: Android Plugin — Giao K
- [ ] P5: Tích hợp — Manager
- [ ] P6: Nghiệm thu — Manager
