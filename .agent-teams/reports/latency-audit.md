# Audit độ trễ end-to-end — pipeline dịch cuộc gọi on-device (LiveVoice)

> Nhánh `feat/webrtc-1on1-call` · audit chỉ đọc, không sửa code sản phẩm, không chạy trên máy.
> Máy tham chiếu cho mọi số ĐO: Redmi K70 / `23113RKC6C` (SM8550), whisper.cpp 1.9.6, `base-q5_1`, 4 thread.
> Quy ước: **ĐO** = có số trong repo kèm `file:dòng`; **SUY RA** = tính từ số ĐO, ghi rõ công thức.

## 0. Đường chạy thật của một câu nói (chế độ gọi)

| # | Chặng | Code |
|---|---|---|
| 1 | PCM track remote (sau decode + jitter buffer) → copy + xếp hàng | `call/RemoteAudioSink.kt:120-158` (queue biên 200 block ≈ 2 s, `:188`) |
| 2 | Downmix → 48k→16k → frame 20 ms/640 B | `call/PcmResampler.kt:62-80`, `:174-177` |
| 3 | VAD biên độ 2 ngưỡng (mở 1500 / giữ 800) | `asr/PcmFrames.kt:19`, `:34`, `:88-93` |
| 4 | Chốt câu theo im lặng **700 ms** | `asr/UtteranceSegmenter.kt:37`, `:153-174` |
| 5 | Đẩy câu vào worker **1 luồng**, queue 8 | `TranslationService.kt:490-510`, `:307-311` |
| 6 | ASR batch cả câu (`whisper_full`) | `local/OnDevicePipeline.kt:153-160`, `cpp/whisper_jni.cpp:96-120` |
| 7 | Gom mảnh thành câu trước MT | `local/SentenceBuffer.kt:56-67` |
| 8 | MT Marian ONNX (tuần tự, sau ASR) | `OnDevicePipeline.kt:200-213`, `mt/MtTranslator.kt:58-67` |
| 9 | Đẩy HUD + (tuỳ chọn) TTS | `TranslationService.kt:546-608`, `:600-601` |
| 10 | Overlay vẽ chữ | `OverlayService.kt:381-382` |

## 1. Bảng ngân sách độ trễ (ms) — câu 2 s và câu 4 s

| Chặng | Câu 2 s | Câu 4 s | Loại | Nguồn |
|---|---|---|---|---|
| Jitter buffer + RTP của WebRTC | **chưa đo** | **chưa đo** | — | không có số trong repo; `RemoteAudioSink.kt:14-18` chỉ nói PCM đã qua jitter buffer |
| Chờ hangover VAD để chốt câu | 700 | 700 | **ĐO** (hằng số) | `UtteranceSegmenter.kt:37` (`silenceHangoverMs = 700`), dùng mặc định ở `TranslationService.kt:900` |
| Lượng tử frame + phần dư resampler | ≤ 30 | ≤ 30 | **SUY RA** | frame 20 ms `PcmResampler.kt:177`; carry `:86-93`; `take()` trả ngay khi có block `RemoteAudioSink.kt:161` |
| ASR (batch, cả câu) | 1 200–1 700 (tâm 1 400) | 1 860–2 350 (tâm 2 100) | **ĐO + SUY RA** | ĐO: 1 858 ms cho câu 3,84 s, RTF 0,48 — `ONDEVICE-BENCH.md:505,508`; 2 070 ms cho câu 3,12 s, RTF 0,643 — `:423,426`; RTF ngắn 0,587 (0,479–0,713) — `:161`. SUY RA: `RTF × độ dài` + ~240 ms chi phí cố định cửa sổ (từ `:165`) |
| MT Marian | 157 | 157 | **ĐO** | 157 ms/câu — `ONDEVICE-BENCH.md:506`; 160 ms — `:427` |
| Chờ `IDLE_FLUSH_MS` nếu ASR không chèn dấu kết | 0…1 200 | 0…1 200 | **ĐO** (hằng số) | `TranslationService.kt:1275`; chỉ xảy ra khi `SentenceBuffer` không thấy dấu kết `SentenceBuffer.kt:65` |
| TTS bắt đầu đọc | 16–25 | 16–25 | **ĐO** | `ONDEVICE-BENCH.md:615` (engine Xiaomi, voice `en`); vào hàng đợi ở `AndroidTts.kt:281` |
| Vẽ overlay (1–2 frame) | ~16–33 | ~16–33 | **SUY RA** | `SessionBus.update` → `OverlayService.kt:381-382`; chưa có số đo render |
| **TỔNG tới lúc chữ hiện (không TTS, không idle-flush)** | **≈ 2 300** | **≈ 3 000** | SUY RA từ các dòng trên | 720 + ASR + 157 + 30 |
| **TỔNG xấu nhất (có idle-flush)** | **≈ 3 500** | **≈ 4 200** | SUY RA | cộng thêm 1 200 |
| **TỔNG tới lúc *nghe* được bản dịch** | +16–25 (bắt đầu) · +2 990–3 340 (đọc xong 6 từ) | nt | **ĐO** | `ONDEVICE-BENCH.md:615` |

Hai con số cần đọc đúng: (a) TTS **không** nằm trên đường chữ — nó chạy sau khi HUD đã cập nhật (`TranslationService.kt:574-601`); (b) 700 ms hangover là hằng số **lớn hơn** mặc định của engine Python (400 ms — `engine/livevoice_engine/config.py:92`, `engine/livevoice_engine/pipeline/segmenter.py:30`), tức bản Android đang tự cộng thêm 300 ms mà không ai đặt tường minh.

## 2. Có xuống ≤ 1 000 ms được không?

**Không, với kiến trúc hiện tại.** Thiếu **≈ 1 300 ms** (câu 2 s) và **≈ 2 000 ms** (câu 4 s).

Sàn lý thuyết của kiến trúc này, kể cả khi MT và render = 0:

```
t_min = hangover 700 ms + ASR(cả câu) ≥ 1 200 ms  ≈ 1 900 ms
```

Mất ở đâu (câu 4 s, tổng ~3 000 ms):

| Nguồn trễ | ms | % | Vì sao không cắt được bằng tinh chỉnh |
|---|---|---|---|
| Hangover VAD | 700 | 23 % | cắt được, nhưng sàn ~250 ms (rủi ro cắt giữa từ) |
| ASR batch | ~2 100 | 70 % | ASR **chỉ bắt đầu sau khi câu đã chốt**; `whisper_full` chạy trên cả câu, RTF 0,48–0,64 ⇒ luôn > 1 s cho câu ≥ 2 s |
| MT | 157 | 5 % | đã nhanh; chỉ hết tuần tự nếu có partial |
| Render | ~30 | 1 % | không đáng kể |

`docs/ONDEVICE-BENCH.md:550-552` đã ghi đúng kết luận này bằng số: “máy này chạy `base` nhanh hơn thời gian thực nhưng vẫn trễ ~2,2 s/câu vì ASR chỉ chạy **sau khi** câu kết thúc. Muốn < 1 s phải đổi kiến trúc (streaming ASR), không phải đổi model.” Audit này xác nhận bằng code: `UtteranceSegmenter.accept()` chỉ trả `FloatArray` tại điểm cắt (`UtteranceSegmenter.kt:114`, `:125`), và `OnDevicePipeline.process()` gọi đúng **một** lần `transcribe` cho toàn bộ mảng (`OnDevicePipeline.kt:159`).

## 3. Tối ưu xếp hạng theo mức giảm độ trễ kỳ vọng (đường chữ trên overlay)

| Hạng | Việc | Giảm kỳ vọng | Sửa ở đâu | Rủi ro chất lượng | Chi phí công |
|---|---|---|---|---|---|
| 1 | **Streaming/partial ASR** (decode chồng lấn + LocalAgreement) | **−1 400…−1 800** (chữ đầu hiện sau ~250 + 300×0,587 ≈ 430 ms kể từ lúc ngừng nói; sàn ~600 ms cả chuỗi) | `cpp/whisper_jni.cpp:96-120` (thêm API decode trên buffer đang lớn), `OnDevicePipeline.kt:153-187` (state máy trạng thái + stable prefix), `UtteranceSegmenter.kt:153-174` (phát frame thay vì chỉ trả câu) | Lặp từ ở mép cửa sổ, ảo giác trên audio cụt (`ONDEVICE-BENCH.md:334-341`), WER tăng nếu ghép prefix sai | **Cao**: 3–5 ngày + bộ test partial; cần đo lại WER |
| 2 | **Hangover 700 → 250 ms** | **−450** | `UtteranceSegmenter.kt:37` hoặc truyền tham số tại `TranslationService.kt:900` | Cắt giữa từ khi ngập ngừng 500–650 ms (`UtteranceSegmenter.kt:23-27`); `SentenceBuffer` đã gom 3 mảnh nên đỡ, nhưng MT mảnh vụn tăng | **Thấp**: 0,5 ngày + sửa `UtteranceSegmenterTest` (test đang khoá 700 — `UtteranceSegmenterTest.kt:197,208`) |
| 3 | **Model ASR nhanh hơn** (sherpa-onnx zipformer streaming, hoặc whisper tiny) | −700…−1 300 (tiny: RTF ~0,25 → ASR 4 s ≈ 1 000 ms); zipformer streaming trùng lợi ích với #1 | `asr/WhisperAsr.kt:47-59` + `AsrModels.kt`; zipformer cần runtime mới, không có trong `app/src/main/cpp` | WER hiện 10,37 % strict (`ONDEVICE-BENCH.md:412`); tiny thường tệ hơn `base` tiếng Việt; zipformer VN phải benchmark lại từ đầu | **Cao**: 5–10 ngày (runtime + model + baseline WER) |
| 4 | **MT song song với đuôi ASR** | **≈ 0** hôm nay; chỉ **−157** khi đã có #1 | `OnDevicePipeline.kt:186` → tách MT sang executor thứ hai; `TranslationService.kt:307-311` (pool 1 luồng phải tách) | Không có “đuôi ASR” để chồng khi ASR là batch: MT chỉ có text sau khi ASR xong. Làm sớm = thêm luồng, thêm race, không giảm gì | **Trung bình**: 1–2 ngày; **chỉ đáng làm sau #1** |
| 5 | **Bỏ TTS trong chế độ gọi** (chỉ phụ đề) | **0 ms** trên đường chữ; bỏ được độ trễ **~3 s** của kênh tiếng và tránh `QUEUE_FLUSH` cắt giữa câu (`AndroidTts.kt:281`) | `CallTranslation.kt:114` (`readAloud`) hoặc `TranslationService.kt:600-601` | Không mất chữ; mất kênh nghe. Chiều EN→VI vốn **không đọc được** trên máy tham chiếu (0 voice `vi` — `ONDEVICE-BENCH.md:614,617`) | **Rất thấp**: 0,1 ngày (mặc định `readAloud=false` khi `SOURCE_CALL_REMOTE`) |
| 6 | **Tăng thread ASR** | **0 / âm** | `WhisperAsr.kt:78-79` (`coerceIn(2,4)`) | Đã đo: 4 luồng tốt nhất; 6 luồng 0,64, 8 luồng 0,66 so với 0,587 (`ONDEVICE-BENCH.md:182-191`) | **Đừng làm** — 0 đồng, 0 lợi |

Ghi chú thứ tự: #1 là mục duy nhất đưa tổng xuống dưới 1 s; #2 là mục duy nhất rẻ mà có lợi thật ngay; #4 và #6 chỉ có nghĩa sau #1 (hoặc không có nghĩa).

## 4. Điểm chặn kỹ thuật thật khiến chưa thể có partial

1. **Segmenter chỉ nhả câu khi đã cắt.** `maybeCut()` trả `null` trừ khi `forced || finished` (`UtteranceSegmenter.kt:153-157`); `accept()` chỉ chuyển tiếp giá trị đó (`:114`, `:125`). Không có callback “đang nói”, chỉ có `pendingSamples` để đếm (`:67`).
2. **ASR là batch trên cả câu.** `process(pcm: FloatArray)` nhận **toàn bộ** câu rồi gọi một lần `engine.transcribe` (`OnDevicePipeline.kt:153-160`); JNI dùng `whisper_full` một phát (`whisper_jni.cpp:120`). Không có đường nào để decode khi câu chưa kết thúc.
3. **Text cũng bị gom trước khi dịch.** `SentenceBuffer.add()` trả `null` cho tới khi gặp dấu kết / 200 ký tự / 3 mảnh (`SentenceBuffer.kt:65`), nên kể cả khi có partial text, MT vẫn chờ (hoặc chờ `IDLE_FLUSH_MS = 1200` — `TranslationService.kt:1275`).
4. **Chỉ một luồng xử lý, pipeline không thread-safe.** Pool `1,1` (`TranslationService.kt:307-311`); `OnDevicePipeline` khai báo “không thread-safe” và dùng chung session ORT (`OnDevicePipeline.kt:25`, `:617-618`). Decode chồng lấn cần kiến trúc luồng mới, không phải thêm `execute`.
5. **HUD chỉ có hai mức: mảnh đã chốt hoặc câu trọn.** `publish()` ghi `hud.sourceText` từ outcome `pending` (`TranslationService.kt:549-567`) — tức chữ vẫn hiện theo **từng câu VAD**, không theo 300 ms. Không có khái niệm “partial” trong `Protocol.kt`/`SessionBus` cho đường local (`asr.partial` chỉ tồn tại ở đường WS — `Protocol.kt:129`).
6. **Harness hiện có không đo được độ trễ này.** `CallLoopbackSelfTest` chỉ đếm số lần `onData` và in định dạng PCM (`CallLoopbackSelfTest.kt:766-809`), không có mốc thời gian đầu-cuối; `TtsProbeActivity` đo TTS rời (`ONDEVICE-BENCH.md:636` nói rõ “chưa đo `ttsMs` trong một phiên dịch thật”).

## 5. Điều chưa chứng minh (không được đọc thành đã đo)

- Jitter buffer/NetEq của WebRTC: **chưa có số**; toàn bộ bảng §1 tính từ lúc PCM đã ra khỏi `onData`.
- Render overlay: 16–33 ms là giả định 1–2 frame, chưa đo.
- 2 300/3 000 ms là **suy ra**, không phải số đo end-to-end; số đo gần nhất trong repo là “≈ 2,2 s tới khi có chữ” **chưa cộng hangover** (`ONDEVICE-BENCH.md:429`).
- Chiều EN→VI trong cuộc gọi: không có voice TTS `vi` trên máy tham chiếu, nên “nghe bản dịch” chỉ đúng cho VI→EN (`ONDEVICE-BENCH.md:614-617`).
