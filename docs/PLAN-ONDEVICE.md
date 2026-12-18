# Kế hoạch triển khai — Runtime on-device (OD)

> Trạng thái: **Proposed** — chưa có dòng code on-device nào, chưa qua Gate 0.
> Ngày: 2026-11-26 · Nhánh: `voice-plugin-v2`
> Liên quan: `docs/adr/ADR-006-device-tiering.md`, `docs/adr/ADR-007-on-device-runtime.md` (tạo ở OD-0), `docs/CONTRACT.md`

## 0. Nguồn gốc phương án — nói thẳng

Phương án "GPT-6.2-ASTRA" trong tin nhắn **trùng nguyên văn** với phương án tôi đề xuất ở lượt trước.
Nên "thấy ổn" ở đây là tôi tự đánh giá lại chính mình, không phải một nguồn độc lập xác nhận.

Giá trị thật của lượt này là phần kiểm chứng: ba giả định lớn (license, artifact ONNX int8, tokenizer)
giờ đã có bằng chứng cụ thể. Phần còn lại vẫn là giả thuyết và được dồn vào Gate 0 bên dưới.

## 1. Đã xác minh (có nguồn)

| Hạng mục | Kết quả | Nguồn |
|---|---|---|
| `Helsinki-NLP/opus-mt-vi-en` | **apache-2.0** | HF model API |
| `Helsinki-NLP/opus-mt-en-vi` | **apache-2.0** | HF model API |
| `Xenova/opus-mt-vi-en` (ONNX) | có `encoder_model_quantized.onnx` **47,1 MB**, `decoder_model_merged_quantized.onnx` **54,4 MB**, kèm `tokenizer.json`, `source.spm`, `target.spm`, `vocab.json` | HF file list |
| `Xenova/opus-mt-en-vi` (ONNX) | cùng bộ file, cùng kích thước | HF file list |
| `openai/whisper-base`, `whisper-tiny` | **apache-2.0**, đa ngôn ngữ (có `vi`) | HF model API |
| whisper.cpp | **MIT**, hỗ trợ Android + lượng tử hoá integer | repo ggml-org/whisper.cpp |
| `ggerganov/whisper.cpp` ggml (multilingual) | tiny-q5_1 **32,2 MB** · base-q5_1 **59,7 MB** · base-q8_0 **81,8 MB** · small-q5_1 **190,1 MB** | HF file list |
| `vinai/PhoWhisper-small` | **bsd-3-clause** | HF model API |
| `VietAI/envit5-translation` | **openrail** (có điều kiện) | HF model API |
| `facebook/nllb-200-distilled-600M` | **cc-by-nc-4.0** — cấm dùng thương mại → **không** làm mặc định | HF model API |
| Engine hiện tại | MT mặc định là `Helsinki-NLP/opus-mt-*` → bản on-device **so sánh parity được** với bản server | `engine/livevoice_engine/providers/opus_mt.py` |
| Toolchain máy dev | Java 21 (Temurin), CMake **3.22.1**, `sdk.dir` đã trỏ đúng | `android/local.properties` |
| NDK | **CHƯA CÀI** — thư mục `.../Android/Sdk/ndk/` rỗng, không có `ndk-bundle` | `ls` |

Kết luận từ mục này: **license không còn là rào cản** cho đường mặc định (OPUS-MT Apache-2.0, Whisper Apache-2.0/MIT).
Chỉ NLLB bị hạn chế thương mại, và nó vốn đã bị loại khỏi profile phổ thông vì quá chậm.

## 2. Đính chính số liệu ADR-006

ADR-006 §2 ước lượng model **lớn hơn thực tế** đáng kể. Số thật từ artifact đã phát hành:

| Profile | ADR-006 ước lượng | Thực tế (đã kiểm) | Sai lệch |
|---|---|---|---|
| ASR `tiny` | ~75 MB | **32,2 MB** (q5_1) | ước lượng cao ~2,3× |
| ASR `base` | ~145 MB | **59,7 MB** (q5_1) | ước lượng cao ~2,4× |
| ASR `small` | ~250 MB | **190,1 MB** (q5_1) | ước lượng cao ~1,3× |
| MT OPUS 2 chiều | ~170 MB | **203 MB** (101,5 × 2) | ước lượng thấp ~1,2× |

Tổng gói `Standard` (whisper base q5_1 + OPUS 2 chiều) ≈ **263 MB**, không phải 380 MB.
Đây là tin tốt: ngưỡng dung lượng dễ thở hơn, nhưng **chưa đo** trên thiết bị nào.

## 3. Chưa xác minh — Gate 0 (go / no-go)

Toàn bộ kế hoạch đứng trên 6 giả thuyết. Phải đóng trước khi viết pipeline thật:

| # | Giả thuyết | Cách kiểm | Nếu sai |
|---|---|---|---|
| G1 | whisper.cpp build được cho Android bằng NDK, chạy `ggml-base-q5_1` trên máy thật | Build + chạy fixture WAV, đo RTF | Đổi sang Whisper ONNX (encoder/decoder) trên ORT — thêm việc decode loop + tokenizer |
| G2 | Tokenize OPUS-MT trên Android khả thi (`tokenizer.json` / SentencePiece) | Prototype tokenizer, so token với `transformers` trên PC | Phải bundle SentencePiece C++ (JNI) — tăng độ phức tạp native |
| G3 | Giải mã autoregressive OPUS-MT trong ORT Android đạt độ trễ chấp nhận | Đo p50/p95 trên 20 câu | Hạ xuống chế độ dịch câu ngắn / bỏ streaming MT |
| G4 | Android system TTS có giọng **vi + en offline** đủ dùng | Liệt kê voice trên máy, test `isNetworkConnectionRequired` | Thêm Piper (tăng gói tải ~20–60 MB) |
| G5 | Whisper base multilingual đủ chất lượng tiếng Việt | WER trên bộ fixture `test/quality/` | Nâng `small`, hoặc dùng PhoWhisper cho chiều vi |
| G6 | Máy 3 GB chạy được ASR + MT đồng thời (không bị LMK giết) | Đo peak RSS trên thiết bị RAM thấp | Tách profile Lite: ASR-only hoặc MT-only |

Gate 0 nộp bằng chứng vào `docs/ONDEVICE-BENCH.md` (số thật, không ước lượng). **Không có Gate 0 thì không mở OD-3.**

## 4. Kiến trúc chốt (OD-0 → ADR-007)

Phương án yêu cầu **hai** runtime native, và điều đó hợp lý vì mỗi cái gánh một việc khác nhau:

```
AudioRecord (đã có)
   ↓ VAD Silero (ONNX, ORT Mobile)   ← dùng lại model của engine
   ↓ ASR whisper.cpp (JNI)           ← 1 lib native
   ↓ MT OPUS-MT int8 (ORT Mobile)    ← lib native thứ 2, dùng chung với VAD
   ↓ TTS Android system (Java API)   ← 0 lib native
   ↓ AudioTrack (đã có)
```

Điểm quan trọng: **ORT Mobile phục vụ cả VAD và MT**, nên tổng cộng chỉ 2 thư viện native.
Chọn whisper.cpp cho ASR (thay vì Whisper-ONNX) vì nó đã gói sẵn mel + encode + decode + tokenizer + beam search;
làm Whisper bằng ONNX nghĩa là tự viết decode loop và tokenizer trong Kotlin — nhiều việc hơn.

Việc này **mâu thuẫn với ADR-006 §1** ("ONNX Runtime Mobile là nền chung"). Cách xử lý: ADR-007 ghi rõ
runtime baseline mới là `whisper.cpp + ORT Mobile`, ADR-006 giữ nguyên phần phân tầng thiết bị và chỉ
sửa §1 + §2 cho khớp. Không sửa lịch sử quyết định, chỉ ghi đè có kiểm soát.

### Thay đổi code bắt buộc trong app hiện tại

`TranslationService.kt` đang gọi thẳng `WsClient`. Cần tách một interface:

```kotlin
interface Transport {                 // OD-5
    fun start(); fun sendFrame(...); fun stop()
}
class WsTransport(...) : Transport    // bọc WsClient hiện có
class LocalTransport(...) : Transport // gọi pipeline on-device
```

AudioRecord / AudioPlayer / SessionBus / Protocol.kt giữ nguyên — tái sử dụng tối đa.

## 5. Các giai đoạn

Quy ước: `[x]` xong · `[~]` đang làm · `[ ]` chưa · `[!]` blocked.
Mỗi giai đoạn = **một commit riêng**, có bằng chứng trong message.

### OD-0 — Chốt quyết định & gỡ chặn toolchain
- [ ] Viết `docs/adr/ADR-007-on-device-runtime.md`: baseline `whisper.cpp + ORT Mobile`, lý do, hệ quả lên ADR-006
- [ ] Sửa `ADR-006` §1/§2 theo số liệu mục 2 của file này
- [ ] Cài NDK qua `sdkmanager --list` → chọn bản khớp AGP 8.14.3 (hiện **chưa có NDK**)
- [ ] Xác nhận artifact ORT cho Android (AAR trên Maven Central) và kích thước mỗi ABI
- **Chặn hiện tại:** NDK chưa cài → không build native được.

### OD-1 — Khung build native
- [ ] `android/app/src/main/cpp/CMakeLists.txt` + `whisper_jni.cpp`
- [ ] Vendor whisper.cpp (`third_party/whisper.cpp`, ghim commit, ghi giấy phép MIT)
- [ ] `build.gradle.kts`: `externalNativeBuild.cmake`, `ndkVersion`, `abiFilters` (`arm64-v8a` trước, `armeabi-v7a` sau)
- **Nghiệm thu:** `:app:assembleDebug` BUILD SUCCESSFUL; `unzip -l` APK thấy `lib/*/libwhisper.so`
- **Commit:** `android: khung build native + whisper.cpp [LV-OD1]`

### OD-2 — ASR on-device
- [ ] `WhisperJni.kt` (load model từ files dir, transcribe PCM float)
- [ ] Chạy `ggml-base-q5_1.bin` trên fixture WAV của repo
- **Nghiệm thu:** ra text đúng ngôn ngữ; đo **RTF median + p95** sau warm-up; ghi peak RSS
- **Chưa được** gọi là "đã dịch" — đây mới là ASR.

### OD-3 — MT on-device
- [x] ORT Mobile AAR + `MarianMt.kt` (encoder → decoder loop có KV cache) — trong `:mtcore`,
      app nối qua `MtTranslator`
- [x] Tokenizer: `tok.txt` phẳng sinh từ `tokenizer.json` (Unigram 53.739 mảnh) — Gate 0 G2
      kết luận **SentencePiece `.spm` không dùng được** vì lệch không gian id 32.000 vs 53.739
- [ ] Ghim model + SHA-256 trong manifest nội bộ (dồn sang OD-6, cùng chỗ với tải model)
- **Nghiệm thu (một phần):** `tools/mt_parity_check.py` — 6 câu `test/quality/bench_real.json`,
  chrF++ corpus **78,55** so với provider `opus-mt` của engine cũ, 3/6 câu trùng khít,
  decode p50 **288,8 ms** · p95 **571,3 ms** · **28,9 ms/token** (desktop, ORT 1.22 CPU).
  Test `:mtcore:test` chạy ORT thật: id tokenizer khớp Rust cả hai chiều, câu dịch khớp 7/7.
- **Chưa xong:** chưa đo trên máy thật (chưa có thiết bị adb) — số on-device sẽ do
  `MtBenchActivity` ghi, xem `docs/ONDEVICE-BENCH.md`.

### OD-4 — TTS
- [ ] `AndroidTts.kt` dùng `TextToSpeech`, chọn locale `vi-VN` / `en-US`
- [ ] Kiểm `isNetworkConnectionRequired` → nếu cần mạng thì báo rõ trong UI, không im lặng
- **Nghiệm thu:** phát được 1 câu vi + 1 câu en; ghi rõ voice nào là offline
- **Chưa làm:** Piper. Chỉ thêm nếu Gate 0 G4 thất bại.

### OD-5 — Pipeline on-device
- [ ] Tách `Transport` interface, `WsTransport` bọc `WsClient` cũ (không đổi hành vi)
- [ ] `LocalTransport` nối VAD → ASR → MT → TTS
- [ ] Chế độ `execution = on_device | host | auto` (auto: có model thì local, thiếu thì WS)
- **Nghiệm thu:** nói → thấy text nguồn → thấy bản dịch → nghe tiếng, **không cần server**;
  `dumpsys media.audio_flinger` xác nhận có recorder + track của app
- Đây là mốc "feature path verified", chưa phải "product verified".

### OD-6 — Quản lý model
- [ ] Manifest model (id, phiên bản, size, sha256, URL), tải có resume, kiểm tra dung lượng trước khi tải
- [ ] Lưu ở `filesDir` (không đưa model vào APK, không đưa vào git)
- [ ] Xoá được từ UI, hiển thị dung lượng đã dùng
- **Nghiệm thu:** ngắt mạng giữa chừng → tải tiếp được; sha256 sai → từ chối nạp

### OD-7 — Benchmark & chọn tier
- [ ] Màn benchmark trong **build type `developer`** (source set riêng, không lọt vào APK sản phẩm)
- [ ] Corpus cố định, có phiên bản; warm-up tách khỏi số đo
- [ ] Xuất: `n`, số lần lỗi, min, median, mean, **p95**, peak RSS, thời gian tải model (tách riêng)
- [ ] Ghi `docs/ONDEVICE-BENCH.md`
- **Quy tắc chọn tier (đo, không đoán):**
  - `Quality` nếu ASR RTF median ≤ 0,50 **và** MT p95 ≤ 700 ms **và** peak RSS ≤ 35 % RAM khả dụng
  - `Standard` nếu ASR RTF median ≤ 0,90 **và** MT p95 ≤ 1200 ms
  - còn lại `Lite` (model nhỏ nhất chạy được, ưu tiên không OOM)

### OD-8 — Đa thiết bị & báo cáo
- [ ] Tối thiểu 3 lớp máy: Snapdragon 8 GB (máy hiện có), MediaTek 4–6 GB, một máy 3 GB
- [ ] `armeabi-v7a` nếu kiếm được máy — nếu không, **ghi rõ là chưa kiểm**
- [ ] Cập nhật `docs/QUALITY-REPORT.md` bằng số đo thật, tách rõ đã đo / chưa đo
- **Không tuyên bố "chạy mọi thiết bị"** khi chưa qua mục này.

## 6. Điều kiện tiên quyết & chặn hiện tại

| Hạng mục | Trạng thái |
|---|---|
| NDK Android | **thiếu** — chặn OD-1 |
| CMake 3.22.1 | có |
| JDK 21 | có |
| Thiết bị arm64 Snapdragon | có (`23113RKC6C`) |
| Thiết bị MediaTek / 3 GB / 32-bit | **chưa có** — chặn OD-8 |
| Model đã tải sẵn trên máy | chưa |
| Build type `developer` | chưa tồn tại trong `build.gradle.kts` — tạo ở OD-7 |

## 7. Ảnh hưởng contract (`WS v1`)

Chỉ **thêm trường**, không đổi nghĩa trường cũ (CONTRACT §5):

```json
{
  "type": "session.start",
  "execution": "on_device|host|auto",
  "clientCapabilities": {
    "asr": ["whisper-base-q5_1"],
    "mt": ["opus-vi-en-int8", "opus-en-vi-int8"],
    "tts": ["android-system"],
    "abi": "arm64-v8a",
    "measuredProfile": "standard"
  }
}
```

Quy tắc:
- `auto` + đã có model + benchmark đạt → chạy local, **không** mở socket.
- Người dùng chọn **Offline** → không fallback mạng; thiếu tài nguyên thì báo thẳng, không âm thầm gửi lên server.
- Server cũ bỏ qua trường lạ (đã đúng theo CONTRACT) → không cần sửa engine ở giai đoạn này.

## 8. Rủi ro có thể giết kế hoạch

1. **Gate 0 G3**: OPUS-MT autoregressive trên CPU tầm trung có thể 400–900 ms/câu → e2e vượt 1 s.
   Khi đó phải chọn: chấp nhận chậm hơn, hoặc dịch theo cụm ngắn hơn, hoặc giữ host cho MT.
2. **Gate 0 G6**: máy 3 GB không chạy nổi ASR + MT cùng lúc → profile Lite phải bỏ một thành phần.
   Đây là lý do ADR-006 không được hứa cùng ngưỡng chất lượng cho mọi máy.
3. **Tokenizer** là việc native/thuật toán thật, không phải chi tiết nhỏ — dễ đội thời gian nếu G2 sai.
4. Không có thiết bị MediaTek/32-bit → mọi tuyên bố "đa thiết bị" vẫn là giả thuyết.

## 9. Bằng chứng phải nộp

- APK + SHA-256, ABI thực có trong APK (`unzip -l`)
- Log benchmark: `n`, failed, min/median/mean/p95, peak RSS, model load time
- Ảnh/log màn hình HUD có text nguồn + bản dịch
- `dumpsys media.audio_flinger` khi đang chạy (recorder + track của app)
- Trạng thái offline thật: chuyển máy bay, tắt Wi-Fi, chạy lại một phiên