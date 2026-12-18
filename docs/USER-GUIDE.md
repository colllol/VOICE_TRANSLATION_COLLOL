# LiveVoice 2.0 — Hướng dẫn sử dụng

Bản demo dịch thoại gần thời gian thực giữa **điện thoại Android (B)** và **engine Python (máy A)**.
Audio đi hai chiều; đầu ra là **giọng nói**, không phải phụ đề.

> Đọc mục [Giới hạn đã biết](#6-giới-hạn-đã-biết) trước khi trình diễn cho người khác.
> Bản này **chưa đạt** mục tiêu độ trễ < 1 s và chưa đủ 6 ngôn ngữ — số đo thật ở [mục 7](#7-số-đo-thật).

---

## 1. Thành phần

| Thành phần | Đường dẫn | Ghi chú |
|---|---|---|
| Engine dịch | `engine/` | Python ≥ 3.10, chạy trên máy A |
| App Android | `android/` | Kotlin + Compose, APK debug dựng sẵn |
| Công cụ kiểm thử | `tools/loopback_demo.py` | Chạy engine không cần điện thoại |
| Hợp đồng giao thức | `docs/CONTRACT.md` | WebSocket `WS v1` |
| Báo cáo chất lượng | `docs/QUALITY-REPORT.md` | WER / chrF++ / adequacy |

## 2. Cài engine trên máy A

```bash
cd engine
python -m venv .venv
# Windows: .venv\Scripts\activate    |    Linux/macOS: source .venv/bin/activate

pip install -e ".[realtime,asr,nmt,tts]"
```

Lần chạy đầu tiên engine tự tải model từ HuggingFace (~1,5 GB cho `small` + OPUS-MT) và cache lại.
Nếu máy không có mạng, chép sẵn cache vào `%USERPROFILE%\.cache\huggingface\` (Linux: `~/.cache/huggingface/`).

Kiểm tra cài đặt:

```bash
python -m livevoice_engine --host 0.0.0.0 --port 8765
curl http://127.0.0.1:8765/health
```

`/health` trả về provider **thực tế đang dùng**, không phải provider mong muốn:

```json
{"status":"ok","version":"2.0.0",
 "providers":{"asr":"faster-whisper:small","nmt":"opus-mt","tts":"edge-tts","vad":"silero-vad"},
 "fallbacks":["google-tts -> edge (thiếu GOOGLE_APPLICATION_CREDENTIALS)"],
 "budgetMs":900}
```

Mục `fallbacks` là danh sách hạ cấp — đọc nó để biết engine có đang chạy đúng thứ mình tưởng không.

### Biến môi trường thường dùng

| Biến | Mặc định | Ý nghĩa |
|---|---|---|
| `LV_ASR_MODEL` | `small` | `tiny` / `base` / `small` / `medium` |
| `LV_ASR_MODEL_VI` | *(trống → profile `fast` tự dùng `diepho/PhoWhisper-base-ct2`)* | Model faster-whisper riêng cho tiếng Việt. Đo lại 2026-12-13 dưới đúng điều kiện engine: bản PhoWhisper-base sai chữ đầu và bịa thêm câu trên cụm VAD ngắn 1,00 s (`vi_01` WER 0,8889 vs 0,7778 của bản `small`), nhưng nếu để nhánh `vi` rơi về whisper `base` đa ngữ thì tệ hơn hẳn (`vi_02` WER 0,7000 vs 0,1000) mà không nhanh hơn — nên profile `fast` **vẫn** tự chọn PhoWhisper-base. Đặt biến này để ép model khác: bản `small` đúng hơn nhưng chậm gấp ~3 lần. Xem `test/quality/asr_phowhisper_small_vs_base.json`. Nạp lười ở câu tiếng Việt đầu tiên |
| `LV_MT` | `auto` (→ `opus`) | `opus` (chỉ cặp có model) hoặc `nllb` (đa ngôn ngữ, chậm hơn) |
| `LV_MT_VI_EN` | *(trống = tắt)* | Đặt `envit5` để dịch vi↔en bằng VietAI EnViT5 thay vì OPUS-MT. Đo cùng 3 fixture: chrF++ vi→en 0,5671 → 0,6835; en→vi 0,3961 → 0,7419. Chỉ áp dụng hai hướng Việt–Anh; giấy phép là openrail (không phải MIT/Apache) nên là lựa chọn tùy chọn |
| `LV_TTS` | `auto` | `google` → `edge` → `tone` |
| `LV_ALLOW_HEAVY` | `1` | Đặt `0` để chạy bằng provider giả (test giao thức, không cần model) |
| `LV_BUDGET_MS` | `900` | Ngân sách độ trễ engine báo cho client |
| `LV_SPEED_PROFILE` | *(trống = `off`)* | Đặt `fast` để đổi sang whisper `base` và giới hạn MT 128 token; `LV_ASR_MODEL` vẫn được ưu tiên nếu đã đặt. Profile này cũng tự dùng PhoWhisper-base cho nhánh `vi` (xem `LV_ASR_MODEL_VI`) |
| `LV_WARMUP` | `0` | Đặt `1` để nạp sẵn model lúc khởi động, tránh câu đầu tiên chậm bất thường |
| `LV_HEAR_BASE` | *(trống)* | URL đầy đủ của endpoint audio-LLM, ví dụ `http://192.168.0.52:8000/v1/audio/translate` |
| `LV_HEAR_MODEL` | *(trống)* | Tên model gửi trong body, ví dụ `Qwen2.5-Omni-7B` |
| `LV_HEAR_KEY` | *(trống)* | Bearer token của endpoint |

**Đường audio-LLM (tuỳ chọn).** Đặt **cả ba** biến `LV_HEAR_*` thì mỗi cụm nói được gửi **một**
request và trả về cùng lúc văn bản gốc + bản dịch + ngôn ngữ — thay cho chuỗi ASR → MT. Thiếu
bất kỳ biến nào thì engine giữ nguyên đường cũ, nên bản offline và bản LAN không cần key vẫn
chạy như trước. `/health` báo `providers.hear` khi bật, và tự hạ cấp về ASR → MT nếu endpoint
lỗi/timeout/thiếu trường (không hiện lỗi cho người dùng, chỉ ghi `fallbacks`).

Endpoint phải nhận `POST` JSON `{model, audio (base64 s16le), sample_rate, source_lang,
target_lang}` và trả `{"source": "...", "translation": "...", "lang": "en"}`.

### Hiệu năng đo được của engine (trên PC, không phải trên điện thoại)

Đo bằng `python -m tools.loopback_demo --source en --target vi --wav-in test/fixtures/wav/en_01.wav`,
fixture dài 2,90 s, `rtf = e2eMs / audioMs`:

| Cấu hình | asrMs | mtMs | ttsMs | e2eMs | RTF |
|---|---:|---:|---:|---:|---:|
| `small`, chưa warm-up | 3185 | 3378 | — | 9734 | **3,4964** |
| `LV_SPEED_PROFILE=fast` + `LV_WARMUP=1` (`base`) | 759 | 244 | 860 | 4225 | **1,5176** |

Con số 3378 ms của lần đo đầu gần như toàn bộ là **thời gian nạp model** của
`transformers`, không phải thời gian dịch: khi model đã ấm, cùng câu đó chỉ mất
168–244 ms. Vì vậy `LV_WARMUP=1` có tác dụng lớn nhất với câu đầu tiên.

WER trên ba fixture `en_01..03` (âm thanh sạch do Edge TTS sinh, không phải micro thật):
`small` 3,3 % / 2368 ms trung bình, `base` 0,0 % / 757 ms trung bình.

Số đo trên **thiết bị** ở chế độ "Trên máy này" nằm ở
[`docs/ONDEVICE-BENCH.md`](ONDEVICE-BENCH.md) — đó là nguồn đúng khi nói về app, vì
engine PC và app Android dùng model khác nhau.

## 3. Cài app lên điện thoại B

```bash
adb install -r dist/LiveVoice-2.0.0-debug.apk
```

Hoặc chép APK sang máy rồi mở bằng trình quản lý file (cần bật "Cài từ nguồn không xác định").

APK này ký bằng **debug key** — dùng cho demo nội bộ, không phát hành lên store.

## 4. Chạy một phiên dịch

1. Máy A: khởi động engine (mục 2). Ghi lại IP LAN, ví dụ `192.168.1.10`.
2. Điện thoại B: mở **LiveVoice**, nhập *Host / IP* và *Cổng* (mặc định `192.168.1.10:8765`).
3. Chọn **ngôn ngữ nguồn** (giọng người nói) và **ngôn ngữ đích** (giọng máy đọc ra).
4. Chọn **chiều dịch**:
   - *A nghe B* — B nói, máy đọc bản dịch sang tiếng của A.
   - *B nghe A* — A nói, máy đọc bản dịch sang tiếng của B.
   - *Hai chiều* — luân phiên.
5. Nhấn **Bắt đầu**, cấp quyền micro khi được hỏi.
6. Nói câu ngắn (3–10 giây), ngắt nghỉ rõ giữa các câu. App gửi audio lên engine, engine trả bản dịch, app phát ra loa.

Nhấn **Dừng** để kết thúc. Trạng thái và provider đang chạy hiển thị ngay trên màn hình.

### Nút nổi khi đang ở app khác

Trong LiveVoice, mục **Nút nổi** cho biết đã cấp quyền "Hiển thị trên ứng dụng khác" chưa; nếu chưa, nhấn **Cấp quyền nút nổi** để mở đúng màn hình cài đặt của hệ thống.

Khi phiên dịch chạy, một bong bóng tròn hiện ở mép trái màn hình và nằm trên các app khác:

- **Chạm** bong bóng → mở bảng *Nghe được* / *Bản dịch* / metrics, kèm hai nút **Mở app** và **Dừng**.
- **Kéo** để đổi vị trí; bong bóng bị kẹp trong màn hình nên không thể kéo mất.
- Chấm màu trong bong bóng là trạng thái phiên: xanh đang dịch, vàng đang khởi động, đỏ lỗi, xám chưa chạy.

Bong bóng sống đúng bằng vòng đời phiên dịch: bật khi phiên bắt đầu, gỡ khi phiên dừng. Chưa cấp quyền thì phiên vẫn dịch bình thường, chỉ không có bong bóng.

### Cách âm thanh đến tai người nghe

App phát bản dịch **ra loa thoại**. Trong demo, người B nghe trực tiếp tại chỗ, hoặc đặt điện thoại cạnh micro của cuộc gọi VoIP đang mở.

App **không** chèn audio vào track outbound của ứng dụng gọi khác — đây là giới hạn nền tảng, không phải lỗi cấu hình.

### Giao diện Game Space

Màn hình chính theo phong cách Game Space: nền tối sâu, chip trạng thái phiên cạnh tên app, thanh điều hướng dưới cùng gồm 4 tab — **Dịch** (chính), **Lịch sử** (nhật ký câu đã dịch, có Xoá / Chép toàn bộ / Chia sẻ), **Tóm tắt** (gọi endpoint), **Cài đặt** (chọn preset tóm tắt, nhập key, bật/tắt). Chuyển tab có fade + slide nhẹ; nút nổi khi phiên chạy có vòng pulse theo trạng thái.

### Vì sao đôi khi không nghe đọc bản dịch

Engine TTS là của hệ điều hành, không phải của app. Máy chỉ có voice cho ngôn ngữ nào thì đọc được ngôn ngữ đó — app không tải voice. Khi thiếu gói (ví dụ máy Xiaomi chỉ có voice `en`/`zh`, không có `vi-VN`), app báo rõ **"Không đọc được bản dịch: máy chưa có gói ngôn ngữ 'vi-VN' cho TTS"** thay vì im lặng. Việc khởi tạo engine chạy ở nền nên không làm chậm lúc bắt đầu thu tiếng.

### Tóm tắt hội thoại

Tab **Tóm tắt** gửi toàn bộ nhật ký đang giữ trong RAM tới endpoint bạn tự cấu hình. Có sẵn 5 preset: **Groq** (miễn phí có hạn mức), **OpenRouter** (model `:free`), **gpt-4o-mini** (trả phí theo token), **Google AI Studio** (hạn mức miễn phí) và **Ollama trong LAN** (không cần key). Preset chỉ điền sẵn Base URL / model — bạn vẫn sửa được, và có thể trỏ tới bất kỳ server nào theo schema `/chat/completions`.

App **không tự gửi gì** — chỉ khi bạn bấm nút "Tóm tắt cuộc trò chuyện" (hoặc nút "Tóm tắt" trong panel nổi). API key lưu dạng bản rõ trong bộ nhớ riêng của app (SharedPreferences `MODE_PRIVATE`), không vào repo và không ghi log. Nhật ký hội thoại chỉ nằm trong RAM, mất khi tắt app.

## 5. Kiểm thử không cần điện thoại

Chạy một file WAV qua toàn bộ pipeline, ghi kết quả ra WAV khác:

```bash
python -m tools.loopback_demo \
  --host 127.0.0.1 --port 8765 \
  --source en --target vi \
  --wav-in test/fixtures/wav/en_01.wav \
  --wav-out /tmp/out.wav \
  --no-play
```

Kết quả in ra ASR / MT / TTS và số đo:

```
[ASR en/in] Hello, can you hear me clearly now?  (asrMs=2821, conf=0.739)
[MT en->vi] Xin chào, anh nghe rõ chưa?  (mtMs=3780)
[TTS] chunk#0  133632 byte  sampleRate=24000  voice=vi-VN-HoaiMyNeural
[METRICS] e2eMs=9846  asrMs=2821  mtMs=3780  ttsMs=943  rtf=3.5366
```

Chạy toàn bộ bộ fixture:

```bash
for f in test/fixtures/wav/*.wav; do
  python -m tools.loopback_demo --source "$(basename $f | cut -d_ -f1)" \
    --target "$(basename $f | cut -d_ -f1 | sed 's/^en$/vi/;s/^vi$/en/')" \
    --wav-in "$f" --wav-out "/tmp/$(basename $f)" --no-play
done
```

## 6. Giới hạn đã biết

| # | Giới hạn | Ảnh hưởng |
|---|---|---|
| 1 | Độ trễ trung bình **7,6–11,3 s/câu**, RTF **1,9–4,4** | Không dùng được cho hội thoại tự nhiên. Mục tiêu < 1 s **chưa đạt** |
| 2 | Chỉ **en ↔ vi** được đo chất lượng | `zh`, `ja`, `ko` có model OPUS-MT nhưng **chưa có fixture kiểm chứng** |
| 3 | VAD trên máy là **ngưỡng biên độ**, không phải Silero | Nói trong môi trường ồn dễ cắt sai |
| 4 | TTS là `edge-tts` (dịch vụ trực tuyến của Microsoft) | Cần Internet; giọng không phải giọng gốc người nói |
| 5 | Không chèn được vào track cuộc gọi của app khác | Xem mục 4 |
| 6 | APK ký debug | Không phát hành được |
| 7 | `medium` ASR chưa có trong cache | Câu `vi_02` còn sai 0,30 WER với `small` |

## 7. Số đo thật

Đo trên máy A (Windows, CPU, RAM trống ~1,3 GB), engine `faster-whisper:small` + `opus-mt` + `edge-tts`:

| Fixture | Câu | ASR | MT | e2e |
|---|---|---|---|---|
| `en_01` | Hello, can you hear me clearly now? | 2 821 ms | 3 780 ms | 9 846 ms |
| `en_02` | The meeting has been moved to three o'clock… | 2 931 ms | 341 ms | 11 263 ms |
| `en_03` | Please send me the invoice… | 2 804 ms | 412 ms | 7 163 ms |
| `vi_01` | Xin chào, bạn có nghe rõ tôi nói không? | 2 921 ms | 3 006 ms | 10 351 ms |
| `vi_02` | Cuộc họp đã được dời sang ba giờ chiều mai. | 3 268 ms | 471 ms | 7 676 ms |
| `vi_03` | Vui lòng gửi cho tôi hoá đơn trước cuối tuần này. | 3 054 ms | 761 ms | 7 808 ms |

Chất lượng (chi tiết ở `docs/QUALITY-REPORT.md`):

| Thước đo | `small` + OPUS | `small` + NLLB |
|---|---|---|
| WER ASR (TB 6 câu) | 0,080 (5/6 đạt) | 0,080 (5/6 đạt) |
| chrF++ MT | 0,482 (2/6 đạt) | 0,569 (4/6 đạt) |
| Adequacy | 0,408 (3/6 đạt) | 0,485 (4/6 đạt) |

Ngưỡng đạt là 0,45. **Chưa cấu hình nào đạt 80 % như yêu cầu.**

## 8. Xử lý sự cố

| Triệu chứng | Nguyên nhân thường gặp | Cách xử lý |
|---|---|---|
| App báo "Chưa kết nối" | Sai IP/cổng, engine chưa chạy, firewall chặn | `curl http://<IP>:8765/health` từ máy khác; mở cổng 8765 |
| Không có tiếng ra loa | TTS hạ cấp về `tone` (tiếng bíp) | Xem `fallbacks` ở `/health`; kiểm tra mạng cho `edge-tts` |
| Dịch ra rỗng | Cặp ngôn ngữ không có model OPUS-MT | Đặt `LV_MT=nllb`, hoặc dùng cặp `en ↔ vi` |
| Câu bị cắt giữa | VAD ngưỡng biên độ | Nói chậm hơn, nghỉ rõ; hoặc tăng `LV_VAD_HANGOVER_MS` |
| Engine chết khi nạp model | Hết RAM (NLLB cần ~2,4 GB) | Dùng `opus-mt`, hoặc đóng ứng dụng khác |
| `pytest` báo `ModuleNotFoundError: livevoice_engine` | Chạy từ sai thư mục | `cd engine` rồi mới chạy `pytest` |

Xem log engine ngay tại terminal đang chạy. App ghi log tag `LiveVoice` (`adb logcat -s LiveVoice`).

## 9. Chạy kiểm thử

```bash
cd engine && pytest tests -q          # engine: kỳ vọng 69 passed, 4 skipped (provider audio-LLM tắt nếu thiếu biến môi trường)
cd android && ./gradlew :app:assembleDebug
```

Chấm chất lượng (cần model đã cache, tốn RAM):

```bash
python test/quality/eval_quality.py --asr-model small --mt both --out /tmp/eval.json
```

## 10. Cấu trúc thư mục

```
engine/          # VAD → ASR → MT → TTS, WebSocket server
  livevoice_engine/
    providers/   # silero, whisper, opus_mt, nllb, edge_tts, gcloud_tts
  tests/         # 44 test
android/         # app Compose + foreground service
  app/src/main/java/com/livevoice/app/
    MainActivity.kt       # UI, chọn ngôn ngữ/chiều
    TranslationService.kt # foreground service, AudioRecord 16 kHz
    WsClient.kt           # WebSocket client
    AudioPlayer.kt        # AudioTrack phát bản dịch
    Protocol.kt           # mã hoá/giải mã WS v1
    SessionBus.kt         # chia sẻ trạng thái với UI
tools/           # loopback_demo.py — kiểm thử không cần máy
test/            # fixtures WAV, harness chất lượng
docs/            # CONTRACT, ARCHITECTURE, PLAN, QUALITY-REPORT, ADR
```
