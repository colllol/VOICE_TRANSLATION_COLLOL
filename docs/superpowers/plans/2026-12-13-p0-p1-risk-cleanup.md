# P0/P1 Risk Cleanup Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Đóng bốn lỗi đang chạy trong sản phẩm (mất timestamp WS, dead capture path, NLLB `cc-by-nc` trong chuỗi mặc định, baseline ASR tiếng Việt trái với tài liệu) và đưa `pipeline.load()` ra khỏi main thread — trước khi mở bất kỳ track tính năng nào.

**Architecture:** Không thêm tính năng. Mỗi task sửa một vùng mã đã được đo, có test hoặc phép kiểm thay thế, và để lại một dòng bằng chứng trong docs. Task 1–2 chạy song song (file rời nhau); Task 3–4 chạy sau (dùng chung `config.py` / `TranslationService.kt` với task trước).

**Tech Stack:** Kotlin/Android (Gradle, JUnit4, `org.json` có sẵn trên test classpath), Python 3.14 + pytest + faster-whisper (`engine/`).

**Spec:** `docs/REVIEW-IMPROVEMENT-PLAN.md` (bản rà §2, §3, §5) — plan này chỉ thực thi các mục P0/P1 ở đó.

## Trạng thái

| Task | Trạng thái | Commit |
|---|---|---|
| T1 android — timestamp Long, đếm frame rơi, xóa dead path | ✅ xong, 154 test android xanh; **đã đo trên máy**: `ws sent=500 dropped=0` / 10 s | `f2fc970` |
| T2 engine — NLLB ra khỏi chain `auto`, THIRD-PARTY-NOTICES | ✅ xong, pytest xanh | `38d940f` |
| T3 engine — chốt baseline ASR tiếng Việt | ✅ xong, **giữ** auto-route sau khi đo thêm whisper `base` đa ngữ (0,7000 vs 0,1000 ở `vi_02`); đã đính kèm điều kiện đo vì `asrMs` thay đổi theo tải CPU | `17cfcc4` |
| T4 android — `pipeline.load()` ra khỏi main thread | ✅ xong, 154 test android xanh; **đã kiểm trên máy**: `pipeline.load 599 ms trên lv-pipeline-load (main? false)`, dừng lúc nạp thì `nạp xong nhưng phiên đã dừng — đóng pipeline, không mở micro`, 0 ANR | `3d528e0` |
| T5 probe Shizuku `REMOTE_SUBMIX` | ⬜ chưa làm — cần người dùng gọi thật + quyền shell | — |

Bằng chứng đầy đủ: `.agent-teams/reports/ondevice-and-latency-verification-2026-12-13.md`.
Độ trễ end-to-end đã đo qua WS: `asr.final` 2207–2266 ms, `mt.final` 2775–2875 ms sau
khi hết tiếng ⇒ mục tiêu ≤ 1000 ms **chưa đạt**, và không đạt được bằng faster-whisper
trên CPU 4 core này (sàn giải mã ~1,1 s cho câu 2,74 s).

Việc còn lại sau plan này, theo `docs/REVIEW-IMPROVEMENT-PLAN.md`: T5, rồi ngưỡng
`LV_VAD_HANGOVER_MS`/`LV_VAD_MIN_SPEECH_MS` và bộ lọc hallucination trên cụm ngắn
(`vi_01` sai ở engine PC vì VAD cắt còn 1,00 s — trên máy, phép đo LocalBench giữ cả
câu 3280 ms và trả đúng).

## Global Constraints

- Nhánh làm việc: `voice-plugin-v2`, worktree `D:\Documents\GitHub\VOICE_TRANSLATION_PLUGIN`. Không tạo nhánh mới.
- **Parent commit, con không commit.** Mỗi task kết thúc bằng báo cáo `file:line đã đổi` + output test; parent chạy `git add`/`git commit` sau khi tự kiểm lại.
- **Không hai writer trên cùng một file.** Sở hữu file theo bảng ở §Wave; agent nào thấy mình cần sửa file ngoài danh sách của task thì dừng và báo.
- Không đổi schema DB, không đổi protocol field name, không đổi default của `speed_profile`, không đụng `.env`, không chạm `shared_prefs`.
- Comment trong code viết tiếng Việt như phần còn lại của repo; số đo phải ghi ngày đo.
- Test bắt buộc xanh trước khi báo xong: `engine` → `py -3.14 -m pytest tests -q`; `android` → `./gradlew :app:testDebugUnitTest :app:compileDebugKotlin --offline -q`.
- Con **không** chạy `adb`, không cài APK, không restart engine trên cổng 8765 (cổng mặc định của app). Đo trên máy thật là việc của parent.

## Review Focus

1. **`tMs` sau 24,8 ngày uptime** — điện thoại không reboot trong nhiều tuần là bình thường; nếu timestamp tràn Int thì mọi số latency trong log thành vô nghĩa mà không ai thấy lỗi.
2. **Frame rơi khi buffer WS đầy** — mất im lặng; người dùng chỉ thấy "dịch thiếu chữ" và không có số nào để truy.
3. **Bấm Bắt đầu khi model chưa nạp xong rồi bấm Dừng** — nếu `pipeline.load()` chạy nền, phải đóng pipeline và không mở `AudioRecord` sau khi phiên đã bị huỷ.
4. **`LV_MT=auto` trên máy thiếu opus** — sau khi bỏ NLLB, đường hạ cấp phải còn một provider chạy được (fake) thay vì crash hoặc im lặng không dịch.
5. **Auto-route ASR tiếng Việt** — nếu bỏ `PhoWhisper` thì người dùng đang chạy profile `fast` sẽ đổi model sau khi cập nhật; quyết định phải nằm trong docs, không chỉ trong commit message.

---

## Wave & quyền sở hữu file

| Wave | Task | Agent | File sở hữu |
|---|---|---|---|
| 1 (song song) | T1 | android-correctness | `Protocol.kt`, `WsClient.kt`, `FrameStats.kt` (mới), `ProtocolTest.kt` (mới), `FrameStatsTest.kt` (mới), `TranslationService.kt` (chỉ 2 vùng: ~733-736 và ~1050-1090) |
| 1 (song song) | T2 | engine-license | `engine/livevoice_engine/config.py` (chỉ `mt_model`), `providers/registry.py` (`_mt`), `engine/tests/test_mt_routing.py`, `THIRD-PARTY-NOTICES.md` (mới), `docs/adr/ADR-007-on-device-runtime.md` |
| 2 (song song) | T3 | engine-baseline | `engine/livevoice_engine/config.py` (chỉ `effective_asr_model_vi`), `engine/tests/test_asr_routing.py`, `test/quality/asr_phowhisper_small_vs_base.json` (mới), `docs/LANGUAGES.md`, `docs/USER-GUIDE.md`, `docs/VI-ASR-AND-LATENCY.md` |
| 2 (song song) | T4 | android-threading | `TranslationService.kt` (chỉ 248-355 + field `mainHandler`) |
| 3 (parent) | T5 | — | `.agent-teams/reports/shizuku-probe.md` (mới) |

T2 và T3 cùng chạm `config.py` nhưng khác vùng **và khác wave** — không được chạy cùng lúc.

---

### Task 1: Android — timestamp không tràn, đếm frame rơi, xóa dead path

**Files:**
- Modify: `android/app/src/main/java/com/livevoice/app/Protocol.kt:88` và `:99`
- Modify: `android/app/src/main/java/com/livevoice/app/WsClient.kt:61-65`
- Create: `android/app/src/main/java/com/livevoice/app/FrameStats.kt`
- Create: `android/app/src/test/java/com/livevoice/app/ProtocolTest.kt`
- Create: `android/app/src/test/java/com/livevoice/app/FrameStatsTest.kt`
- Modify: `android/app/src/main/java/com/livevoice/app/TranslationService.kt:733-736` (đếm) và `:1050-1090` (xóa `makers[1]`)

**Interfaces:**
- Produces: `fun sendFrame(pcm: ByteArray, lane: String, seq: Int, tMs: Long, vad: Boolean): Boolean` — `false` = socket chưa mở hoặc gửi hỏng.
- Produces: `class FrameStats { fun onSend(ok: Boolean); val sent: Long; val dropped: Long; fun summary(): String }`, `summary()` trả `"sent=<n> dropped=<n>"`.
- Consumes: không.

- [ ] **Step 1: Viết test hợp đồng JSON (đỏ trước)**

```kotlin
// ProtocolTest.kt
@Test fun audioFrameKeepsMillisecondTimestampBeyondIntRange() {
    val json = JSONObject(jsonAudioFrame("s1", "mic", 7, 7_000_000_000L, true, ByteArray(640)))
    assertEquals(7_000_000_000L, json.getLong("tMs"))
    assertTrue(json.get("tMs") is java.lang.Long)
}
@Test fun pingKeepsMillisecondTimestampBeyondIntRange() {
    assertEquals(7_000_000_000L, JSONObject(jsonPing(7_000_000_000L)).getLong("t"))
}
```

- [ ] **Step 2: Chạy, xác nhận đỏ**

Run: `cd android && ./gradlew :app:testDebugUnitTest --tests '*ProtocolTest' --offline -q`
Expected: FAIL — `expected:<7000000000> but was:<-1294967296>` (hoặc `Integer cannot be cast`).

- [ ] **Step 3: Sửa `Protocol.kt`** — `put("tMs", tMs)` và `put("t", tMs)`, bỏ `.toInt()`. Thêm comment: `elapsedRealtime()` là Long; tràn Int sau ~24,8 ngày uptime.

- [ ] **Step 4: Chạy lại, xác nhận xanh**

- [ ] **Step 5: Viết test `FrameStats`**

```kotlin
@Test fun countsDroppedFrames() {
    val s = FrameStats(); repeat(3) { s.onSend(true) }; s.onSend(false)
    assertEquals(3L, s.sent); assertEquals(1L, s.dropped)
}
@Test fun summaryHasBothCounters() { /* sent=3 dropped=1 */ }
```

- [ ] **Step 6: Chạy, xác nhận đỏ** (class chưa tồn tại) → **Step 7: tạo `FrameStats.kt`** (hai `AtomicLong`) → **Step 8: chạy, xác nhận xanh**

- [ ] **Step 9: Nối vào vòng thu** — `TranslationService.kt:735`: `val ok = ws.sendFrame(pcm, lane, seq, tMs, vad); frameStats.onSend(ok)`; mỗi 500 frame (≈10 s) `Log.i(TAG, "ws ${frameStats.summary()}")`. Field `private val frameStats = FrameStats()`, reset khi bắt đầu phiên.

- [ ] **Step 10: Xóa dead path** — bỏ hẳn phần tử `makers[1]` (`USAGE_VOICE_COMMUNICATION`, dòng 1065-1072) và nhãn `"voice_comm+media+unknown"`; `makers` còn một phần tử. Trên khối `openPlaybackRecord` thêm comment:

```kotlin
// Đã bỏ nhánh USAGE_VOICE_COMMUNICATION (2026-12-12): AOSP chỉ chấp nhận
// MEDIA/GAME/UNKNOWN trong AudioPlaybackCaptureConfiguration, mọi usage khác ném
// IllegalArgumentException ngay khi build. Đo thật lúc Telegram đang gọi:
// frames=1000 silent=1000 — xem .agent-teams/reports/telegram-live-call.md.
```

- [ ] **Step 11: Kiểm toàn bộ**

Run: `cd android && ./gradlew :app:testDebugUnitTest :app:compileDebugKotlin --offline -q`
Expected: exit 0, tổng test ≥ 153 (149 hiện có + 4 mới).

- [ ] **Step 12: Báo cáo** — danh sách `file:line`, output 2 lần chạy test, và `grep -c "USAGE_VOICE_COMMUNICATION" TranslationService.kt` = **0**.

---

### Task 2: Engine — NLLB ra khỏi chuỗi mặc định, có THIRD-PARTY-NOTICES

**Files:**
- Modify: `engine/livevoice_engine/config.py:102-104`
- Modify: `engine/livevoice_engine/providers/registry.py:1-14` (docstring thứ tự) và `:96-140` (`_mt`)
- Modify: `engine/tests/test_mt_routing.py`
- Create: `THIRD-PARTY-NOTICES.md`
- Modify: `docs/adr/ADR-007-on-device-runtime.md:56-57`

**Interfaces:**
- Produces: `Settings().mt_model == ""` khi không đặt `LV_MT_MODEL`.
- Produces: `ProviderSet.fallbacks` khi `LV_MT=auto` không còn chứa chuỗi `nllb`; khi `LV_MT=nllb` thì có đúng một mục chứa `cc-by-nc-4.0`.
- Consumes: `Settings.mt_provider`, `Settings.mt_model`, `Settings.allow_heavy`.

- [ ] **Step 1: Viết 3 test (đỏ trước)**

```python
def test_auto_chain_never_offers_nllb():
    ps = ProviderSet(Settings(mt_provider="auto", allow_heavy=False))
    assert not any("nllb" in f for f in ps.fallbacks)

def test_explicit_nllb_is_labelled_noncommercial():
    ps = ProviderSet(Settings(mt_provider="nllb", allow_heavy=True))
    assert any("cc-by-nc-4.0" in f for f in ps.fallbacks)

def test_mt_model_default_is_empty():
    assert Settings().mt_model == ""
```

- [ ] **Step 2: Chạy, xác nhận đỏ** — `py -3.14 -m pytest engine/tests/test_mt_routing.py -q` (3 fail / 2 fail)

- [ ] **Step 3: Sửa `config.py:102-104`** — default `""`, docstring: `LV_MT_MODEL` chỉ dùng cho nhánh `nllb`; mặc định rỗng vì NLLB là `cc-by-nc-4.0`.

- [ ] **Step 4: Sửa `_mt` trong `registry.py`** — đường `auto`/`opus` hạ cấp về `FakeMt` (bỏ `NllbMt` khỏi fallback; sửa chuỗi `"opus-mt -> nllb/fake (LV_ALLOW_HEAVY=0)"` → `"opus-mt -> fake (LV_ALLOW_HEAVY=0)"`, và `"opus-mt -> nllb (...)"` → `"opus-mt -> fake (...)"`). `NllbMt` chỉ còn được dựng khi `want == "nllb"`, và trước khi trả về thì `self.fallbacks.append("nllb (cc-by-nc-4.0 — chỉ dùng phi thương mại)")` + `log.warning`. Cập nhật docstring dòng 6 thành `MT : opus-mt -> fake`.

- [ ] **Step 5: Chạy, xác nhận xanh** — 3 test mới PASS, 92 test cũ không đổi.

- [ ] **Step 6: `THIRD-PARTY-NOTICES.md`** — bảng `thành phần | license | nguồn | đã xác minh?`, chỉ ghi license đã xác minh trong phiên này: `Helsinki-NLP/opus-mt-*` apache-2.0 (HF API), `facebook/m2m100_418M` mit, `facebook/nllb-200-distilled-600M` cc-by-nc-4.0, `stdo/PengChengStarling` apache-2.0, `rhasspy/piper-voices` (MIT, ghi "theo repo Piper"), Silero VAD MIT. Mục chưa xác minh ghi đúng chữ `chưa xác minh` — không suy đoán.

- [ ] **Step 7: ADR-007** — thêm một dòng dưới §2: `Engine Python cũng đã bỏ NLLB khỏi chuỗi dự phòng mặc định (2026-12-13); chỉ còn khi LV_MT=nllb.`

- [ ] **Step 8: Kiểm toàn bộ** — `cd engine && py -3.14 -m pytest tests -q` → `95 passed, 4 skipped` (92+3).

- [ ] **Step 9: Báo cáo** — file:line, output pytest, và `grep -rn "nllb" engine/livevoice_engine/providers/registry.py` chỉ còn nhánh `want == "nllb"`.

---

### Task 3: Chốt baseline ASR tiếng Việt (small vs base) và đồng bộ docs

**Files:**
- Create: `test/quality/asr_phowhisper_small_vs_base.json`
- Modify: `engine/livevoice_engine/config.py:79-97` (chỉ `effective_asr_model_vi`)
- Modify: `engine/tests/test_asr_routing.py`
- Modify: `docs/LANGUAGES.md:81-85`, `docs/USER-GUIDE.md:57`, `docs/VI-ASR-AND-LATENCY.md` (thêm mục "Baseline chốt")

**Interfaces:**
- Consumes: harness `.dsh-tmp/asr_vi_compare.py` (đã có) và 3 fixture dùng trong `.dsh-tmp/probe_vi_02.py`.
- Produces: `test/quality/asr_phowhisper_small_vs_base.json` với schema:

```json
{"measuredAt":"2026-12-13","condition":"silero VAD, pre_roll 200ms, beam 2, 16kHz",
 "fixtures":["vi_01","vi_02","vi_03"],
 "rows":[{"model":"whisper-small","clip":"vi_01","text":"...","firstWordOk":false,"wer":0.42},
         {"model":"diepho/PhoWhisper-base-ct2","clip":"vi_01","text":"...","firstWordOk":true,"wer":0.0}]}
```

- [ ] **Step 1: Dựng engine đo trên cổng riêng**

Run: `LV_PORT=8801 LV_SPEED_PROFILE=fast LV_VAD_HANGOVER_MS=250 LV_WARMUP=1 py -3.14 -m livevoice_engine` (nền, log `.dsh-tmp/engine8801.log`), chờ `/health` trả `status=ok`.

- [ ] **Step 2: Đo cả hai model trên cùng 3 fixture** — dùng `LV_ASR_MODEL_VI` để ép từng model (đặt rỗng = nhánh auto), mỗi fixture 2 lần, ghi `asrEnd`, `mtEnd`, text, và cờ `firstWordOk` (so với đáp án trong fixture).

- [ ] **Step 3: Ghi `test/quality/asr_phowhisper_small_vs_base.json`** đúng schema trên, gồm cả `vi_01` (ca đang sai — phải có mặt, không được bỏ).

- [ ] **Step 4: Quyết định + sửa code** — nếu `PhoWhisper-base` thắng ở ≥2/3 fixture và không bịa: giữ auto-route, thêm docstring trích số đo. Nếu thua hoặc hoà: **đo model sẽ tiếp quản** (`effective_asr_model()` = whisper `base` đa ngữ ở profile `fast`) trước khi bỏ gì; chỉ bỏ auto-route khi model đó tốt hơn, còn nếu tệ hơn thì giữ auto-route và ghi lại phép so sánh.

- [ ] **Step 5: Viết test ghi lại quyết định** trong `test_asr_routing.py` — một test khẳng định giá trị trả về của `effective_asr_model_vi()` trong profile `fast`, kèm comment ngày đo.

- [ ] **Step 6: Đồng bộ docs** — `LANGUAGES.md` và `USER-GUIDE.md` phải nói **cùng một** kết luận với code, và `VI-ASR-AND-LATENCY.md` thêm mục "Baseline chốt (2026-12-13)" với bảng 6 dòng từ JSON. Không xóa cảnh báo cũ nếu nó vẫn đúng cho `small` — ghi rõ `small` vs `base`.

- [ ] **Step 7: Kiểm** — `cd engine && py -3.14 -m pytest tests -q` xanh; `grep -rn "PhoWhisper" docs/ | wc -l` không tăng so với trước.

- [ ] **Step 8: Tắt engine đo** — kill PID giữ 8801, xác nhận `netstat` không còn LISTENING.

- [ ] **Step 9: Báo cáo** — bảng 6 dòng, quyết định, output pytest.

---

### Task 4: Android — `pipeline.load()` ra khỏi main thread

**Files:**
- Modify: `android/app/src/main/java/com/livevoice/app/TranslationService.kt:248-355`

**Interfaces:**
- Consumes: `OnDevicePipeline(asrDir, mtRoot, sourceLang, targetLang, glossary)`, `pipeline.load(): OnDevicePipeline.LoadReport` (`asrOk`, `asrModelId`, `asrFallback`, `mtOk`, `asrMissing`, `mtMissing`).
- Produces: `private fun continueLocalSession(pipeline: OnDevicePipeline, report: OnDevicePipeline.LoadReport, sourceLang: String, targetLang: String, source: String, projection: MediaProjection?, ttsOn: Boolean)` — chứa nguyên văn thân hiện tại từ dòng 269 tới 354.

- [ ] **Step 1: Thêm field** `private val mainHandler = Handler(Looper.getMainLooper())`. `sessionGen` đã có sẵn (`TranslationService.kt:80`, `@Volatile`), không khai báo lại.

- [ ] **Step 2: Tách hàm** — cắt dòng 266-354 thành `continueLocalSession(...)`, chưa đổi hành vi; build lại.

Run: `cd android && ./gradlew :app:compileDebugKotlin --offline -q` → exit 0.

- [ ] **Step 3: Đổi `startLocalSession`** — lấy `val gen = ++sessionGen` **trước** khi nạp, rồi:

```kotlin
Thread({
    val report = runCatching { pipeline.load() }.getOrElse { e ->
        Log.e(TAG, "pipeline.load hỏng", e); null
    }
    mainHandler.post {
        if (gen != sessionGen) { pipeline.close(); return@post }  // đã Stop trong lúc nạp
        if (report == null) { SessionBus.setError("Không nạp được model."); pipeline.close(); return@post }
        continueLocalSession(pipeline, report, sourceLang, targetLang, source, projection, ttsOn)
    }
}, "lv-pipeline-load").apply { isDaemon = true; start() }
```

- [ ] **Step 4: Xử lý Stop giữa lúc nạp** — nhánh dừng phiên phải tăng `sessionGen` **trước** khi đóng pipeline, để callback trên không mở `AudioRecord` sau khi người dùng đã bấm Dừng. Nếu `pipeline` chưa được gán (`this.pipeline == null`), không được NPE — dùng `runCatching`.

- [ ] **Step 5: Test đơn vị** — không có test cho threading; chạy toàn bộ test hiện có và xác nhận không hồi quy.

Run: `cd android && ./gradlew :app:testDebugUnitTest :app:compileDebugKotlin --offline -q` → exit 0, 155+ test.

- [ ] **Step 6: Ghi log thời gian nạp** — `Log.i(TAG, "pipeline.load ${ms} ms trên ${Thread.currentThread().name}")` để parent kiểm trên máy thật.

- [ ] **Step 7: Báo cáo** — diff vùng 248-355, output gradle; nêu rõ **chưa** kiểm trên thiết bị (parent làm).

---

### Task 5 (parent, không giao agent): probe Shizuku `REMOTE_SUBMIX`

**Vì sao không giao agent:** cần người dùng thực hiện một cuộc gọi thật giữa hai máy, và cần quyền shell qua ADB — con không được chạm thiết bị, và không thể hỏi người dùng giữa việc.

- [ ] Điều kiện vào: Track A của `cải tiến.md` §4, nhưng chỉ phần liên quan Shizuku.
- [ ] Chạy 2 lần: Zalo và Telegram. Mỗi lần ghi `dumpsys media.audio_policy` (port `REMOTE_SUBMIX`) + logcat của tiến trình capture.
- [ ] Nghiệm thu: hoặc có PCM khác 0 (`nonzero > 0`, `rms > 0`) → mở Track D; hoặc `silent == frames` lần nữa → ghi `.agent-teams/reports/shizuku-probe.md` và **đóng vĩnh viễn** hướng này.
