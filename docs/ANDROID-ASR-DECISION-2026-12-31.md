# Báo cáo Android ASR + "Dịch từ app" — chẩn đoán và sửa

Repo `D:/Documents/GitHub/VOICE_TRANSLATION_PLUGIN`, nhánh `voice-plugin-v2`, HEAD `6ffe6ce`. Ngày 2026-12-31.
Báo cáo này là bản ghi lại từ agent điều tra (ghi vào `docs/` vì thư mục `.hermes/` bị gitignore và guard bảo vệ file agent-instruction chặn ghi).

## 1. Nguyên nhân gốc

### 1a. Thu âm/dịch sai (micro on-device)
- `TranslationService.kt:575` (bản cũ) đặt riêng `captureLoopLocal`: `UtteranceSegmenter(silenceHangoverMs = 480, maxUtteranceMs = 6500)`,
  trong khi playback (`:1000`) và remote (`:1113`) dùng mặc định `UtteranceSegmenter.kt:37-38` = 700 ms / 24 s.
- `UtteranceSegmenter.kt:23-27`: ngập ngừng tự nhiên đo 500–650 ms → 480 ms tách câu thành mảnh vụn, MT dịch rác; 6500 ms cắt cưỡng bức giữa từ.
- Git: `35534c6` (2026-12-05) đặt mặc định 700/24_000; `066fdc8` (2026-12-15) ghi đè 480/6500 ở captureLoopLocal, không comment lý do; blame `:571-572` = `39760bf` (2026-11-29).
- Phần còn lại của đường micro đúng, không sửa: hysteresis `PcmFrames.hasSpeech`/SOFT_THRESHOLD, `pcm16ToFloat`, `flushSegmenter` bọc runCatching, `protectMic` flush+reset.

### 1b. Ổn định "Dịch từ app" (AudioPlaybackCapture/MediaProjection)
- Cơ chế: MainActivity `createScreenCaptureIntent()` consent → `EXTRA_PROJ_CODE/DATA` → `captureLoopPlayback(projection, sourceLang)`
  → `openPlaybackRecord`: `AudioPlaybackCaptureConfiguration(USAGE_MEDIA + USAGE_UNKNOWN + USAGE_GAME, excludeUid(selfUid))`, thử 16k/48k/44.1k
  → `CaptureResampler(rate, 16k)` có carry → `UtteranceSegmenter()` → `flushSegmenter`; `MediaProjection.Callback.onStop()` → `stopSession()` + `stopSelfUnlessInCall("đã dừng chia sẻ")`.
- Lỗi code: vòng playback cũ khi `read()` lỗi chỉ `Log.w` + `Thread.sleep(20)` + `continue` vô hạn (trừ `ERROR_INVALID_OPERATION`); không có latch/dừng phiên như đường WS
  (`check(read >= 0)` + finally `SessionBus.setError` + `stopSelfUnlessInCall("lỗi nguồn âm thanh")`). Log thật `.agent-teams/reports/telegram-live-call.md`: playback frames=800 silent=800, cảnh báo sau 15 s.
- Giới hạn nền tảng: AOSP chỉ nhận MEDIA/GAME/UNKNOWN; `USAGE_VOICE_COMMUNICATION` (Telegram/Zalo/Messenger) bị loại → im lặng. Ma trận quyết định ở `.agent-teams/reports/telegram-capture.md` §4.

## 2. So sánh ASR cho Redmi K70 (SM8550)

| Lựa chọn | Độ chính xác tiếng Việt | Tốc độ | Size | License | Nguồn |
|---|---|---|---|---|---|
| PhoWhisper-base q5_1 (mặc định) | strict 10,37 % (51/492); held-out 9,50 % (23/242) | RTF 0,66; ASR median 2 071 ms | 59 707 642 B | bsd-3-clause (model gốc) | `docs/ONDEVICE-BENCH.md` §12, device `23113RKC6C` |
| PhoWhisper-small f16 | 7,11 % (35/492); held-out 4,96 % (12/242) | RTF 3,07 (max 4,23); ASR 9 646 ms | 487 601 984 B | bsd-3-clause | cùng §12 |
| tinyasr INT4 vi | strict **6,30 % (31/492)**; held-out **5,79 % (14/242)** | ASR median 180 ms; RTF nội bộ 0,055 — **PC dev, whole-file, không phải K70** | `vi.tzf` 40 MB (README: 30–38 MiB gz) | **Apache-2.0** (đã đọc `LICENSE`) | **đo thật lượt này** trên 40 câu VIVOS với DLL tinyasr; tự chấm lại `norm_strict` để tách held-out. FLEURS chính thức 6,78 % WER / 4,03 % CER (n=400), README/benchmark.html upstream |
| Moonshine | không có số | `import moonshine_voice` → `ModuleNotFoundError` | — | — | không kết luận |
| sherpa-onnx Zipformer vi | chưa có WER đo được | chưa đo trên K70 | — | apache-2.0 theo hồ sơ `[API]` | `docs/REVIEW-IMPROVEMENT-PLAN.md:27,42`; `docs/VI-ASR-AND-LATENCY.md:113` |

- Không trộn máy đo: PhoWhisper là K70; tinyasr 6,30 %/180 ms là PC dev (x86_64).
- Số "CER 0,1389 / median 590 ms" ở docstring `tinyasr_vi.py:9-11` **không tìm thấy JSON đo kèm** trong repo — không dùng số đó.

## 3. Phương án chọn
1. Giữ PhoWhisper-base q5_1 mặc định (duy nhất có số trên K70 + model đóng gói + test `AsrModelsTest`).
2. Sửa segmenter micro về mặc định 700/24 s.
3. Thêm `PlaybackReadGuard` cho playback.
4. tinyasr vẫn opt-in (`config.py:100` `LV_ASR_VI_TINYASR=False`, `registry.py:89-99`). Bước tiếp: build `libtinyasr.so` arm64 → đo trên K70 bằng `LocalBenchActivity` → mới bàn đổi mặc định.

## 4. Thay đổi
- `TranslationService.kt:38` import `PlaybackReadGuard`; `:575-578` segmenter mặc định; `:1020-1044` readGuard onReadError/onReadOk + `mainHandler.post { stopSession(); SessionBus.setError(NO_CALL_AUDIO_NOTE); stopSelfUnlessInCall("lỗi nguồn âm thanh") }` + break; `:1057` onAudioHeard.
- `local/PlaybackReadGuard.kt` (mới, 56 dòng, `DEFAULT_ERROR_LIMIT = 125 ≈ 2,5 s`).
- `test/local/PlaybackReadGuardTest.kt` (mới, 4 test); `test/asr/UtteranceSegmenterTest.kt:213-232` (+2 test hồi quy).
- Không đổi ID/handle model cũ (`phowhisper-base-q5_1`, `whisper-base-q5_1`, `phowhisper-small-f16`). Không sửa `tinyasr_vi.py`.

## 5. Test đã chạy (thật, kiểm chứng lại ở parent)
```bash
export JAVA_HOME="D:/Android/livevoice-toolchain-a/jdk17" ANDROID_HOME="D:/Android/livevoice-toolchain-a/sdk" \
  ANDROID_SDK_ROOT="D:/Android/livevoice-toolchain-a/sdk" GRADLE_USER_HOME="D:/Android/livevoice-toolchain-a/gradle"
android/gradlew -p android --offline testDebugUnitTest --console=plain
# BUILD SUCCESSFUL; 26 actionable tasks; đếm XML test-results/testDebugUnitTest: TOTAL 212 fail=0 err=0 skip=0
PYTHONPATH="D:/Documents/GitHub/VOICE_TRANSLATION_PLUGIN/engine" \
  .venv-windows/Scripts/python.exe -m pytest engine/tests/test_tinyasr_vi.py -q -p no:cacheprovider
# 7 passed in 0.38s  (agent báo cáo; parent chưa chạy lại 7 test này)
```
Parent đã chạy lại Gradle ở trên: `BUILD SUCCESSFUL in 3s`, XML `TOTAL 212 fail 0 err 0 skip 0`.

Môi trường: `java` không có trên PATH; toolchain repo `D:/Android/livevoice-toolchain-a` (`openjdk 17.0.21.1 Corretto`, SDK android-36, Gradle dist cục bộ), chạy `--offline`.

## 6. Chưa kiểm chứng trên thiết bị thật
1. Chưa cài/chạy APK sau sửa trên K70 (không có bằng chứng thiết bị ADB gắn máy lượt này). Cần xác nhận hangover 700 ms ra câu đúng và độ trễ cuối câu (+220 ms tối đa) chấp nhận được.
2. Chưa tái hiện đường chết stream thật để xem guard 125 lần có kích hoạt đúng khi chia sẻ bị thu hồi (cần logcat: đồng ý → vuốt tắt chia sẻ → app dừng + hiện `NO_CALL_AUDIO_NOTE`).
3. tinyasr trên Android: chưa build `.so` arm64, chưa đo CER/RTF trên SM8550; số 180 ms là PC x86_64, không ngoại suy.
4. Moonshine: thiếu package/model, chưa có số. sherpa-onnx Zipformer vi: chưa tải ONNX, chưa đo.
5. Giới hạn nền tảng không sửa: `USAGE_VOICE_COMMUNICATION` vẫn bị AOSP chặn cho AudioPlaybackCapture; muốn thu tiếng cuộc gọi Telegram/Zalo cần phương án Shizuku/REMOTE_SUBMIX/speaker→mic (ma trận ở `.agent-teams/reports/telegram-capture.md` §4), ngoài phạm vi sửa tối thiểu này.
