# Nghiên cứu lọc tạp âm cho LiveVoice (Windows + Android)

Ngày 2026-12-31. Ghi lại từ agent nghiên cứu (thư mục `.hermes/` bị gitignore và chặn ghi). Prototype + số đo gốc nằm ở `.hermes/noise-proto/`.

## 1. Pipeline hiện tại và điểm chèn

- **Hợp đồng chung**: PCM16 little-endian, mono **16 kHz**, frame **20 ms = 640 B = 320 mẫu** (`docs/CONTRACT.md`, `protocol.py`, `Protocol.kt`). Trường `noiseSuppression` đã có trong `session.start` (`protocol.py:53`, `Protocol.kt:126`) nhưng **chưa nơi nào dùng để bật DSP thật**.
- **Windows**: mic qua `sounddevice.RawInputStream(blocksize=320, 16 kHz/mono/int16)`; app-audio qua WASAPI loopback (`wasapi_loopback.py: mixdown_int16` gộp kênh + hạ mẫu nearest-neighbor về 16 kHz, GUI gom thành khung 640 B). Engine: WS → `Session.feed` queue → `LaneWorker._consume`: `pcm_bytes()` → `_feed_partial()` → `segmenter.feed()` (Silero VAD) → ASR/MT/TTS. **Không có lọc tạp âm**; `_EchoGuardedLane` chỉ chống vọng TTS.
- **Android**: mic thường `AudioRecord` với `micSource = VOICE_RECOGNITION` mặc định (hoặc `MIC` nếu `EXTRA_DEVICE_MIC`), 16 kHz mono PCM16, chưa dùng `AudioRecordingConfiguration`, chưa bật `NoiseSuppressor` hệ thống. Nhánh gọi WebRTC đã có `VOICE_COMMUNICATION` + AEC/NS phần cứng qua `JavaAudioDeviceModule`. Nhánh playback (MediaProjection, thường 48 kHz) qua `CaptureResampler` → `UtteranceSegmenter`/`WsFrames`.
- **Điểm chèn Windows**: `LaneWorker._consume()` ngay sau `pcm = frame.pcm_bytes()`, trước `_feed_partial()` và `segmenter.feed()` — một chỗ cho mọi client, không đổi wire format. Không chèn sau Segmenter; không áp mặc định cho WASAPI loopback (tiếng app).
- **Điểm chèn Android**: (0) bật system NS/AEC ngay sau `openRecord()`; (1) nếu dùng ONNX thì sau `WsFrames.feed` tạo khung 640 B và trước `PcmFrames.hasSpeech`/`ws.sendFrame` trong `captureLoopWs` (`TranslationService.kt:906-918`), chỉ nhánh mic, không nhánh playback.

## 2. Số đo thật (Windows, `vi_01.wav` 3,432 s, nhiễu tổng hợp SNR 0/10 dB, SI-SDR ước lượng)

Nguồn: `.hermes/noise-proto/out/bench_vi_01.json`, `bench_dpdfnet4_vi_01.json`, `asr_bench.json`.

| Nhiễu/SNR | Noisy | GTCRN | NSNet2 | DPDFNet4-16k | DFN3 probe 48k |
|---|---:|---:|---:|---:|---:|
| white 0 dB | 0.02 | 12.72 | 10.60 | **14.50** | 6.06 |
| white 10 dB | 10.01 | 19.73 | 17.57 | **20.60** | 9.78 |
| pinkish 0 dB | −0.08 | 12.55 | 10.78 | **14.77** | 4.33 |
| pinkish 10 dB | 9.97 | 20.59 | 18.49 | **22.11** | 7.20 |
| babble 0 dB | 0.08 | 0.82 | 0.95 | **−3.74** | −0.71 |
| babble 10 dB | 10.02 | **11.29** | 11.09 | 8.29 | 7.44 |

- **Độ trễ đo thật (ORT CPU 1 luồng)**: GTCRN frame 20 ms median 1,24–1,52 ms, p95 1,33–2,51 ms; DPDFNet4 hop 10 ms median 2,81–3,45 ms, p95 3,33–4,98 ms; NSNet2 one-shot cả file 35–37 ms.
- **Làm méo tín hiệu sạch**: DPDFNet4 lọc trên tín hiệu sạch cho SI-SDR chỉ **8,33 dB**, RMS giảm −19,10 → −20,04 dBFS ⇒ có méo/ngụm từ ngay cả khi không có nhiễu.
- **ASR tương đối** (6 fixture × 6 điều kiện = 36 ca, faster-whisper, pseudo-reference từ bản sạch — không phải ground truth): trung bình WER_rel noisy **0.574**, GTCRN **0.657** (tốt hơn 4 / xấu hơn 12 / bằng 20), NSNet2 **0.574** (9/11/16). ⇒ **SI-SDR tăng không đồng nghĩa WER giảm**; enhancer có thể gây ảo giác ASR. Không nên bật mặc định.
- **VAD**: Silero VAD gần như không đổi trên tín hiệu đã lọc (speech-rate, max_prob > 0.9998); NSNet2 tăng số `onsets` nhẹ.
- DFN3 probe dùng upsample 16k→48k nội suy tuyến tính nên số thấp bất thường — **không kết luận chất lượng thật của DFN3 48 kHz**, chỉ là probe wrapper tự dựng.

## 3. Giấy phép / kích thước

- **GTCRN** (`gtcrn_simple.onnx`, 535 638 B, SHA-256 `e77603ac0c23…`): **MIT** — sạch cho thương mại, streaming (hop 256), 16 kHz.
- **NSNet2-16k** (10 752 263 B, `88429b625360…`): repo DNS-Challenge **CC-BY-4.0**, README thư mục baseline tự khai MIT — có điều kiện, cần rà soát trước phát hành; không streaming tự nhiên.
- **DPDFNet4-16k** (11 707 436 B, `71b588bc2616…`): code Apache-2.0/MIT, nhưng **weights trong release sherpa-onnx không có license văn bản riêng** — cần xác nhận provenance.
- **DeepFilterNet3 ONNX** (8 608 859 B + aux 126 976 B, 48 kHz): export không chính thức (`soniqo/DeepFilterNet3-ONNX`), weights có tranh cãi — không khuyến nghị thương mại.
- **RNNoise**: BSD-3-Clause, rất nhẹ nhưng cần build C/48 kHz, chưa có bản ONNX verified để đo.
- **Silero VAD**: MIT (đang dùng). **Silero denoiser**: **CC BY-NC-SA 4.0 — loại cho app thương mại**.
- **SpeexDSP / WebRTC NS**: BSD-3-Clause. **Android `NoiseSuppressor`/`AcousticEchoCanceler`**: hệ thống AOSP, 0 asset.

## 4. Đề xuất cuối

- **Windows — chính: GTCRN streaming** chèn tại `LaneWorker._consume()` sau `pcm_bytes()`, bật theo `noiseSuppression`, mặc định tắt, chỉ lane mic, mỗi lane một instance + cache; chạy qua executor. **Dự phòng: DPDFNet4-16k** cùng điểm chèn nếu cần chất lượng hơn trên nhiễu stationary và xác minh được license weights.
- **Android — chính (2 tầng)**: (1) bật `NoiseSuppressor` (+ AEC khi cần) hệ thống sau `openRecord()` qua `AudioRecordingConfiguration`/`create(audioSessionId)`, chỉ nhánh mic; (2) nếu chưa đủ thì dùng `OnlineSpeechDenoiser` GTCRN **đã có sẵn trong AAR `sherpa-onnx-static-link-onnxruntime-1.13.8.aar`** (đã kiểm `classes.jar`) + ORT Android 1.22 đã có — không thêm dependency. **Dự phòng: DPDFNet4** qua cùng AAR. Lưu ý `preBuild` kiểm tra danh sách asset chính xác nên thêm model phải cập nhật kiểm tra đó.
- **Rủi ro chính**: méo tiếng/ngụm từ (đã đo), thêm trễ ước tính ~20–35 ms (GTCRN/DPDFNet4 streaming; **chưa đo end-to-end/mic thật/arm64**), babble 0 dB gần như không cứu được, NS hệ thống phụ thuộc OEM.

## 5. File prototype đã tạo

- `.hermes/noise-proto/fetch_models.py`, `inspect_onnx.py`, `bench.py`, `dpdfnet_bench.py`, `asr_bench.py`
- `.hermes/noise-proto/models/` (6 file model thật + `checksum.txt`)
- `.hermes/noise-proto/out/` (`bench_vi_01.json`, `bench_dpdfnet4_vi_01.json`, `asr_bench.json`, WAV A/B)

## 6. Chưa kiểm chứng / cần làm tiếp

- Đo trên mic thật Windows/Android arm64 và latency end-to-end; đối chiếu wrapper numpy với C++ sherpa-onnx/`run_nsnet2.py` (thiếu `torch`/`sherpa_onnx`); đo PESQ/STOI trên DNS-Challenge thật; xác nhận pháp lý cuối cho `dpdfnet4.onnx` và NSNet2; đo `clean_self` cho GTCRN/NSNet2.
- Chưa có code sản phẩm nào được sửa cho lọc tạp âm (đúng phạm vi: chỉ nghiên cứu + prototype).
