# t3 — Khảo sát thư viện / repo mã nguồn mở / thuật toán cho LiveVoice

**Người làm:** ecosystem-scout · **Ngày:** 2026-12-09 · **Trạng thái:** hoàn tất
**Phạm vi:** chỉ những mục **đã kiểm chứng tồn tại** bằng GitHub API / `raw.githubusercontent.com` và Hugging Face API.
Không có mục nào trong tài liệu này được liệt kê từ trí nhớ mà không có phản hồi HTTP 200 và/hoặc trường `license` đọc từ chính file LICENSE.

---

## 0. Phương pháp và mức tin cậy

| Bước | Cách làm | Bằng chứng lưu ở |
|---|---|---|
| Tồn tại + license repo | `GET api.github.com/repos/<owner>/<repo>` (trường `license.spdx_id`, `archived`, `pushed_at`) | `repo_github_audit.json` |
| License khi API trả `null`/`NOASSERTION` hoặc bị 403 | tải thẳng `raw.githubusercontent.com/<repo>/<branch>/LICENSE*` và đọc nguyên văn | `repo_second_pass.json`, `license_details.json`, `license_details_2.json` |
| Model | `GET huggingface.co/api/models/<id>` → `cardData.license`, `downloads`, `gated` | `hf_models.json`, `gap_fill.json`, `final_checks.json` |
| Ngôn ngữ / voice tiếng Việt | HF search + tree API + trang chính thức của dự án | `vosk_piper_sherpa.json`, `vi_models.json`, `lang_coverage.json` |
| Đối chiếu với code hiện có của LiveVoice | đọc `engine/pyproject.toml`, `engine/livevoice_engine/providers/*`, `android/app/build.gradle.kts`, `android/app/src/main/java/com/livevoice/app/asr/AsrModels.kt`, `docs/ONDEVICE-BENCH.md`, `docs/ARCHITECTURE.md` | (đọc trực tiếp) |

**Giới hạn đã gặp và cách xử lý:**

- GitHub API ẩn danh giới hạn 60 request/giờ → hết quota ở nhóm cuối. Không đoán: các repo đó được kiểm lại bằng `raw.githubusercontent.com` với **nhánh chỉ định** (`main`/`master`) và bằng đường dẫn file cụ thể; tất cả đều trả 200.
- Một số repo tôi *tưởng* tồn tại nhưng **không** tồn tại → đã loại khỏi báo cáo và ghi ở §10 (đúng yêu cầu "không liệt kê repo không kiểm chứng được tồn tại").
- Một số repo kiểm chứng được tồn tại nhưng **không có file LICENSE** → ghi rõ "code: không có LICENSE" thay vì suy ra giấy phép. Đây là rủi ro thật, không phải lỗi trình bày.

### Thang "mức phù hợp với LiveVoice"

| Mức | Nghĩa |
|---|---|
| **A** | Dùng được ngay: license permissive (MIT/Apache-2.0/BSD), có đường chạy on-device hoặc đã có trong LiveVoice, có bằng chứng số đo |
| **B** | Dùng được nhưng có điều kiện: license hạn chế nhẹ / cần GPU / cần build native / chất lượng chưa đo trên máy Việt Nam |
| **C** | Chỉ để tham khảo kiến trúc hoặc là công cụ huấn luyện; không nhúng trực tiếp |
| **D** | Loại: license cấm dùng thương mại, hoặc trùng chức năng đã có thứ tốt hơn nhiều |

---

## 1. ASR on-device — trọng tâm số 1

| Repo / model | URL | License (nguồn) | Ngôn ngữ | Sao / tải | Phù hợp | Lý do gắn với LiveVoice |
|---|---|---|---|---|---|---|
| **whisper.cpp** | https://github.com/ggml-org/whisper.cpp | **MIT** (LICENSE) | C++ | 56.040 ★ | **A** | Đang là runtime on-device thật của LiveVoice: `third_party/whisper.cpp` (whisper.cpp 1.9.6 theo `docs/ONDEVICE-BENCH.md`), bindings JNI riêng. Tiếp tục dùng làm đường lùi; có `examples/whisper.android/README.md` (đã kiểm 200) làm tham chiếu build NDK. |
| **sherpa-onnx** | https://github.com/k2-fsa/sherpa-onnx | **Apache-2.0** (LICENSE) | C++ | 16.525 ★ | **A** | Ứng viên thay thế *một runtime cho tất cả*: ASR streaming + TTS + VAD + **speaker diarization** + KWS + TTS engine, đều có demo Android (`android/README.md` liệt kê `SherpaOnnx`, `SherpaOnnx2Pass`, `SherpaOnnxVad`, `SherpaOnnxTts`, `SherpaOnnxTtsEngine`, `SherpaOnnxSpeakerDiarization`, `SherpaOnnxKws`, `SherpaOnnxSpeakerIdentification`), API Java/Kotlin, chạy arm64. Đây là mảnh ghép trực tiếp cho `asr.partial` trong `docs/CONTRACT.md` — whisper.cpp **không** cho partial thật. |
| **Vosk** | https://github.com/alphacep/vosk-api | **Apache-2.0** (COPYING) | C/Python/Java | 15.312 ★ | **B** | Nhẹ, streaming, chạy được trên máy yếu — nhưng chất lượng thấp hơn whisper rõ rệt. Có **model tiếng Việt thật**: `vosk-model-small-vn-0.4` và `vosk-model-vn-0.4` (xác nhận trên trang https://alphacephei.com/vosk/models, 155 model được liệt kê). Demo Android: https://github.com/alphacep/vosk-android-demo (200). Dùng cho chế độ "luôn nghe" tiết kiệm pin, không dùng cho câu cần độ chính xác. |
| **PhoWhisper** | https://github.com/VinAIResearch/PhoWhisper | **BSD-3-Clause** (LICENSE); model HF `vinai/PhoWhisper-{tiny,base,small,medium,large}` cũng `bsd-3-clause` | Python | 276 ★; 13.553 tải (large) | **A** | Đã dùng trong sản phẩm: `AsrModels.PHOWHISPER_BASE_Q5_1`, ggml q5_1 59,7 MB, và số đo nội bộ **WER 9,96 % vs 30,28 %** của `whisper-base` trên VIVOS (ghi trong `AsrModels.kt` + `docs/QUALITY-UPGRADE-PLAN.md`); RTF ngắn 0,614 vs 0,697. Đây là *quyết định đã có bằng chứng*, không phải đề xuất mới. |
| **faster-whisper** | https://github.com/SYSTRAN/faster-whisper | **MIT** (LICENSE) | Python | 27.354 ★ | **A** | Đang là ASR của engine LAN (`engine/.../providers/whisper.py`, extra `asr`). Model `Systran/faster-whisper-{small,base,large-v3}` MIT. |
| **openai/whisper** | https://github.com/openai/whisper | **MIT** | Python | 114.460 ★ | **C** | Bản tham chiếu. Model `whisper-small`/`whisper-base` **apache-2.0**, `whisper-large-v3-turbo` **mit**. Không dùng trực tiếp (chậm), nhưng là nguồn ggml cho whisper.cpp. |
| **Moonshine** | https://github.com/moonshine-ai/moonshine (tên cũ `usefulsensors/moonshine` vẫn phân giải 200) | **MIT** cho code **và** model streaming (LICENSE nêu rõ); **trừ** model non-streaming không-phải-English cũ (giấy phép cộng đồng, **phi thương mại**) | C++ | 11.694 ★ | **B** | Streaming thật, nhẹ, độ trễ thấp — nhưng trục chính là tiếng Anh. Có `usefulsensors/moonshine-base`/`-tiny` MIT trên HF, và một bản Việt cộng đồng `csukuangfj2/sherpa-onnx-moonshine-base-vi-quantized-2026-02-27` (**không có trường license** → phải kiểm trước khi phát hành). |
| **whisperX** | https://github.com/m-bain/whisperX | **BSD-2-Clause** (LICENSE) | Python | 26.598 ★ | **C** | Batch + alignment + diarization; không realtime. Chỉ dùng để *đo* chất lượng offline (làm ground truth cho WER). |
| **icefall** | https://github.com/k2-fsa/icefall | **Apache-2.0** | Python | 1.536 ★ | **C** | Recipe huấn luyện (nơi sinh ra zipformer). Không nhúng; dùng khi cần fine-tune tiếng Việt. |
| **NeMo** | https://github.com/NVIDIA/NeMo | **Apache-2.0** | Python | 18.825 ★ | **C** | Server/GPU, nặng. Model `nvidia/parakeet-tdt-0.6b-v2` **cc-by-4.0** nhưng tiếng Anh; `nvidia/canary-1b` **cc-by-nc-4.0** → loại cho sản phẩm thương mại. |

### Phát hiện quan trọng nhất của mục này (bằng chứng mạnh)

Có **model ASR streaming đa ngữ 8 thứ tiếng, bao gồm tiếng Việt**, và nó **đánh bại Whisper-Large-v3 trên tiếng Việt**:

- Repo: https://github.com/yangb05/PengChengStarling (200 OK). Trích README (nguyên văn):
  > "a multilingual **streaming** ASR model supporting **eight** languages: Chinese, English, Russian, **Vietnamese**, Japanese, Thai, Indonesian, and Arabic … only **20%** of its size … **7x** speed improvement in inference compared to Whisper-Large v3"
- Bảng trong README: **Vietnamese / gigaspeech2-vi test: Whisper-Large v3 = 17,94 → Ours = 7,09**.
- Bản ONNX đóng gói sẵn cho sherpa-onnx: `csukuangfj/sherpa-onnx-streaming-zipformer-ar_en_id_ja_ru_th_vi_zh-2025-02-10` (HF, 10 file).
- Bản riêng tiếng Việt: `csukuangfj/sherpa-onnx-zipformer-vi-2025-04-20`, `…-vi-int8-…`, và bản 30M `csukuangfj2/sherpa-onnx-zipformer-vi-30M-int8-2026-02-09`.

**Cảnh báo license phải nói rõ:** repo GitHub `yangb05/PengChengStarling` **không có file LICENSE** (đã thử `LICENSE`, `LICENSE.md`, `LICENSE.txt`, `COPYING`, `NOTICE` trên cả `main` và `master` → không có). Quyền sử dụng chỉ suy ra được từ **model card HF `stdo/PengChengStarling` = `apache-2.0`**. Các bản chuyển sherpa-onnx do cộng đồng làm (`csukuangfj*`) **không khai license**. → Trước khi phát hành phải: (a) dùng trọng số từ `stdo/PengChengStarling` (Apache-2.0) và tự convert, hoặc (b) xin xác nhận bằng văn bản. **Không** mặc định là Apache-2.0 chỉ vì sherpa-onnx là Apache-2.0.

---

## 2. VAD

| Repo | URL | License (nguồn) | Sao | Phù hợp | Lý do |
|---|---|---|---|---|---|
| **Silero VAD** | https://github.com/snakers4/silero-vad | **MIT** (LICENSE) | 10.850 ★ | **A** | Đã dùng trong engine (`engine/livevoice_engine/providers/silero.py`, `onnxruntime`), ONNX ~2 MB, MIT. Bản ONNX trên HF: `onnx-community/silero-vad` **mit**. Đây là mặc định đúng, không cần đổi. |
| **TEN VAD** | https://github.com/TEN-framework/ten-vad | **Apache-2.0 + điều kiện bổ sung** (LICENSE, đọc nguyên văn) | 2.329 ★ | **C** | Chất lượng tốt hơn silero theo công bố của Agora, nhưng LICENSE ghi: *"You may not Deploy the ten-vad in a way that competes with Agora's offerings"* và *"solely to create and enable deployment of your Application(s) solely for your benefit and the benefit of your direct End Users"*. Với một sản phẩm plugin dịch thoại phát hành công khai, đây là **điều khoản cấm cạnh tranh** — không phải Apache-2.0 thuần. Không dùng trừ khi có ý kiến pháp lý. |
| **py-webrtcvad** | https://github.com/wiseman/py-webrtcvad | **MIT** (LICENSE; phần `cbits/webrtc/` theo giấy phép WebRTC BSD) | 2.503 ★ | **C** | Đường lùi cực nhẹ nếu không có ONNX. `energy.py` của LiveVoice đã đủ cho trường hợp xấu nhất. |
| (nội bộ) **energy VAD** | `engine/livevoice_engine/providers/energy.py` | — | — | A | Đã có, là fallback ghi trong `registry.fallbacks`. |

**Lệch tài liệu — ĐÃ ĐÍNH CHÍNH sau kiểm chứng (t6 E1):** `docs/ARCHITECTURE.md` dòng 62 ghi APK = "Kotlin + Compose + AudioRecord + **Silero VAD**". Grep của tôi chỉ tìm `Silero|vad.onnx|VoiceActivity` nên kết luận "không có VAD nào" là **SAI**. Thực tế on-device **có energy VAD thật**: `android/app/src/main/java/com/livevoice/app/asr/PcmFrames.kt` (`VAD_THRESHOLD=1500` :19, `SOFT_THRESHOLD=800` :34, `peak()` :66, `hasSpeech()` :88-92), nối vào capture tại `android/app/src/main/java/com/livevoice/app/TranslationService.kt:653-655` và dùng cặp `startsSpeech`/`keepsSpeech` ở `:406-412`, `:782-789`. Cái **không có** là **Silero/ONNX** VAD. Vậy lệch chỉ nằm ở *tên mô hình* trong tài liệu, không phải "không có VAD on-device": cắt cụm vẫn chạy offline. Câu hỏi đúng là "energy VAD có đủ tốt không", không phải "có VAD hay không".

---

## 3. MT (dịch máy)

| Repo / model | URL | License (nguồn) | Tải | Phù hợp | Lý do |
|---|---|---|---|---|---|
| **OPUS-MT** (Helsinki-NLP) | https://github.com/Helsinki-NLP/opus-mt | Repo **MIT** (LICENSE); model trên HF khai **apache-2.0** hoặc **cc-by-4.0** tuỳ cặp | 9.484 (vi-en), 5.889 (en-vi) | **A** | Đang dùng ở **cả hai** phía: engine `providers/opus_mt.py`, Android `mtcore/MarianMt.kt` (ONNX Runtime). Cặp đã kiểm: `opus-mt-vi-en` apache-2.0, `opus-mt-en-vi` apache-2.0, `en-zh` apache-2.0, `zh-en` cc-by-4.0, `en-jap` apache-2.0, `ja-en` apache-2.0, `ko-en` apache-2.0, `en-de` cc-by-4.0, `de-en` apache-2.0. **`opus-mt-en-ko` KHÔNG tồn tại** (401) — phải dùng `opus-mt-tc-big-en-ko` (**cc-by-4.0**). |
| **CTranslate2** | https://github.com/OpenNMT/CTranslate2 | **MIT** | 4.786 ★ | **A** | Runtime int8/quantize cho OPUS-MT & NLLB; nhanh hơn transformers đáng kể. Đường nâng cấp rẻ nhất cho engine LAN (giữ nguyên model, đổi runtime). |
| **Marian NMT** | https://github.com/marian-nmt/marian | **MIT** (LICENSE.md) | 1.474 ★ | **C** | Bộ huấn luyện/giải mã gốc của OPUS-MT; không nhúng vào app. |
| **M2M-100 418M** | https://huggingface.co/facebook/m2m100_418M | **MIT** | 215.713 | **B** | Thay thế hợp pháp cho NLLB (xem dưới): 100 ngôn ngữ, giấy phép MIT, chạy được qua CTranslate2. Chất lượng thấp hơn NLLB nhưng **không có rủi ro pháp lý**. |
| **NLLB-200 distilled** | `facebook/nllb-200-distilled-600M` / `-1.3B` | **cc-by-nc-4.0** | 568.849 / 209.843 | **D (cho sản phẩm thương mại)** | **Đây là rủi ro license đang tồn tại trong LiveVoice**: `providers/nllb.py` là provider dự phòng và `docs/ARCHITECTURE.md` ghi "NLLB" trong sơ đồ engine. `cc-by-nc-4.0` = **phi thương mại**. Nếu phát hành thương mại phải bỏ hoặc thay bằng M2M-100/OPUS-MT. |
| **argos-translate** | https://github.com/argosopentech/argos-translate | **MIT** | 6.720 ★ | **B** | Gói model offline tự chứa (CTranslate2 + sentencepiece). Tiện cho "cài một phát là dịch được", nhưng chất lượng và dung lượng kém hơn OPUS-MT/`tc-big`. |
| **VietAI EnViT5** | https://huggingface.co/VietAI/envit5-translation | **openrail** (không phải permissive thuần) | 3.877 | **B** | MT chuyên Việt–Anh chất lượng cao; OpenRAIL có điều khoản cấm dùng → phải đọc trước khi dùng. |
| **fairseq** | https://github.com/facebookresearch/fairseq | **MIT** | 32.206 ★ | **C** | Legacy; không còn được bảo trì tích cực. |

---

## 4. TTS — chỗ yếu nhất của hệ sinh thái mở cho tiếng Việt

| Repo / model | URL | License (nguồn) | Phù hợp | Lý do |
|---|---|---|---|---|
| **Piper (bản MIT)** | https://github.com/rhasspy/piper | **MIT** (LICENSE.md) | **A** | ONNX, chạy arm64, độ trễ thấp. **Có voice tiếng Việt thật**: trên `rhasspy/piper-voices` (**mit**) có thư mục `vi/vi_VN/{25hours_single, vais1000, vivos}` (kiểm bằng tree API). Bản chuyển sẵn cho sherpa-onnx: `csukuangfj/vits-piper-vi_VN-vais1000-medium`, `…-25hours_single-low`, `speaches-ai/piper-vi_VN-vivos-x_low` (các bản này **không khai license** trên card → license theo upstream `piper-voices` MIT). |
| **Piper1 (GPL)** | https://github.com/OHF-Voice/piper1-gpl | **GPL-3.0** (COPYING) | **C** | Đây là phiên bản kế nhiệm chính thức nhưng **GPL-3.0** → nhúng vào APK là lan truyền GPL. Chỉ dùng được nếu chạy như tiến trình riêng và chấp nhận nghĩa vụ GPL. `rhasspy/piper` (MIT) là bản đóng băng an toàn hơn cho sản phẩm. |
| **Coqui TTS** | https://github.com/coqui-ai/TTS · https://github.com/idiap/coqui-ai-TTS | **MPL-2.0** (LICENSE.txt — *đã sửa lại: không phải GPL*) | **B** | MPL-2.0 là copyleft mức **file**: dùng được trong sản phẩm đóng nếu không sửa file của họ. Nặng (torch) → chỉ hợp engine LAN. Lưu ý license **model** XTTS là CC-BY-NC (khác license code). |
| **espeak-ng** | https://github.com/espeak-ng/espeak-ng | **GPL-3.0** (COPYING) | **D** | GPL-3.0 + chất lượng robot. Không nhúng. |
| **edge-tts** | https://github.com/rany2/edge-tts | **LGPLv3** (LICENSE: *"MIT license is used for 'src/edge_tts/srt.py' only. All remaining files are licensed under the LGPLv3"*) — **ghi chú t6 E12:** GitHub API trả `spdx_id: NOASSERTION`, nên chỉ nhãn [ĐKC] khi trích nguyên văn LICENSE, đừng dựa vào API | **B (có điều kiện)** | LiveVoice đang dùng trong engine LAN (`providers/edge_tts.py`). Hai vấn đề: (1) LGPLv3 chứ không phải MIT như nhiều người tưởng; (2) nó gọi endpoint **không chính thức** của Microsoft Edge → rủi ro ToS và rủi ro dịch vụ đổi bất kỳ lúc nào. Cần ghi vào tài liệu phát hành. |
| **Kokoro-82M** | https://github.com/hexgrad/Kokoro | Code **Apache-2.0**; model `hexgrad/Kokoro-82M` **apache-2.0**, 13.691.867 tải | **B** | Chất lượng/dung lượng tốt nhất trong nhóm permissive — nhưng model card khai `language: ["en"]` → **không có tiếng Việt**. Dùng tốt cho chiều *Anh/Nhật/Trung → nghe*. |
| **MeloTTS** | https://github.com/myshell-ai/MeloTTS | **MIT** (LICENSE, nguyên văn MIT) | **B** | Đa ngữ zh/en/ja/ko/es/fr; không có vi. Nhẹ hơn Coqui. |
| **MMS-TTS** | `facebook/mms-tts-vie` (có tiếng Việt!) | **cc-by-nc-4.0** | **D** | Có `vie` nhưng **phi thương mại**. Là cái bẫy dễ dính nhất vì nó "miễn phí và có tiếng Việt". |
| **F5-TTS-Vietnamese** | `hynt/F5-TTS-Vietnamese-ViVoice` (131.844 tải) | **cc-by-nc-sa-4.0** | **D** | Chất lượng cao, tiếng Việt, nhưng NC+SA → không dùng thương mại. |
| (nội bộ) **TTS hệ thống Android** | `TextToSpeech` của máy | — | A | Đang là đường on-device của LiveVoice. Không phụ thuộc license, nhưng chất lượng/giọng tuỳ máy (đã ghi nhận lỗi khởi tạo trên MIUI ở bộ nhớ dài hạn của dự án). |

**Kết luận mục 4 (quan trọng cho hướng cải tiến):** tồn tại **đúng một** đường TTS tiếng Việt *permissive* chạy on-device: **Piper MIT + voice `vi_VN`**. Mọi lựa chọn tiếng Việt chất lượng cao hơn đều NC/NC-SA. Đây là **khoảng trống chiến lược**, không phải lựa chọn kỹ thuật.

---

## 5. Audio-LLM (một request cho cả nghe + dịch)

| Repo / model | URL | License | Tải | Phù hợp | Lý do |
|---|---|---|---|---|---|
| **Qwen2-Audio-7B-Instruct** | https://github.com/QwenLM/Qwen2-Audio (**repo không có file LICENSE**) · model `Qwen/Qwen2-Audio-7B-Instruct` **apache-2.0** | apache-2.0 (model card) | 128.007 | **B** | Khớp đúng interface mà LiveVoice đã có: `providers/hear.py` gửi 1 POST/1 cụm và nhận `{source, translation, lang}`. 7B → chỉ server/PC, không chạy điện thoại. Card khai `language: ["en"]` → chất lượng tiếng Việt **chưa có bằng chứng**. |
| **Voxtral (Mini 3B / Small 24B)** | model `mistralai/Voxtral-Mini-3B-2507` / `Voxtral-Small-24B-2507` — **repo `mistralai/Voxtral` KHÔNG tồn tại** (404) | **apache-2.0** | 641.052 / 7.263 | **B** | Lựa chọn thực tế nhất trong nhóm: 3B, **Apache-2.0**, có speech translation. Nhưng card khai ngôn ngữ `en, fr, de, es, it, pt, nl, hi` → **không có tiếng Việt**. Dùng làm chiều "nghe tiếng Anh → hiểu" cho người dùng quốc tế, không dùng cho vi. |
| **Ultravox** | https://github.com/fixie-ai/ultravox | **MIT** (LICENSE) | 4.590 ★ | **B** | Khung speech-LLM mở, dễ fine-tune cho tiếng Việt; model `fixie-ai/ultravox-v0_5-llama-3_1-8b` **mit**. Cần GPU. |
| **Kimi-Audio-7B-Instruct** | https://github.com/MoonshotAI/Kimi-Audio (**repo không có LICENSE**) · model **mit** | mit (model card) | 4.753 ★ / 8.623 tải | **B** | Mạnh về audio understanding + generation; cùng vấn đề: 7B, license code không rõ. |
| **Moshi** | https://github.com/kyutai-labs/moshi | Code **Apache-2.0** (LICENSE-APACHE) | 11.661 ★ | **B** | **Full-duplex speech-to-speech** — đúng bài toán "hai chiều, nói chồng tiếng" mà LiveVoice chưa giải. Nghiên cứu, chưa production; model tiếng Anh. |
| **Qwen3-Omni-30B-A3B** | `Qwen/Qwen3-Omni-30B-A3B-Instruct` | **"other"** (không phải Apache-2.0) | 296.060 | **C** | Mới nhất nhưng license "other" → phải đọc điều khoản. 30B MoE. |
| **Step-Audio** | https://github.com/stepfun-ai/Step-Audio | **Apache-2.0** | — | **C** | Tham khảo kiến trúc; nặng. |
| **GLM-4-Voice** | https://github.com/zai-org/GLM-4-Voice | **Apache-2.0** | 3.245 ★ | **C** | Tiếng Trung là chính. |
| **SeamlessM4T v2** | https://github.com/facebookresearch/seamless_communication · `facebook/seamless-m4t-v2-large` | **cc-by-nc-4.0** (LICENSE đọc nguyên văn: "Attribution-NonCommercial 4.0 International") | 426.080 | **D** | Rất hợp bài toán (S2ST đa ngữ) nhưng **phi thương mại**. |

---

## 6. Tách người nói (speaker diarization)

| Repo | URL | License | Sao | Phù hợp | Lý do |
|---|---|---|---|---|---|
| **sherpa-onnx diarization** | trong https://github.com/k2-fsa/sherpa-onnx (`android/SherpaOnnxSpeakerDiarization`) | **Apache-2.0** | — | **A** | Cách duy nhất chạy diarization **trên máy Android** với license permissive; có demo APK và model segmentation `csukuangfj/sherpa-onnx-pyannote-segmentation-3-0` (card **không khai license** → theo pyannote upstream). |
| **pyannote.audio** | https://github.com/pyannote/pyannote-audio | Code **MIT**; model **gated** (`pyannote/speaker-diarization-3.1` **mit**, `…-community-1` **cc-by-4.0**) | 10.886 ★ | **B** | Chất lượng tốt nhất, nhưng model phải chấp nhận điều khoản trên HF (`gated: auto`) và cần token → không nhúng vào app được, chỉ engine LAN. |
| **3D-Speaker** | https://github.com/modelscope/3D-Speaker | **Apache-2.0** | 3.237 ★ | **B** | Embedding tốt, Apache-2.0, dùng được với sherpa-onnx. |
| **speechbrain** | https://github.com/speechbrain/speechbrain | **Apache-2.0** | 11.976 ★ | **B** | `speechbrain/spkrec-ecapa-voxceleb` **apache-2.0** — embedding nhẹ, chuẩn để so khớp giọng. |
| **diart** | https://github.com/juanmc2005/diart | **MIT** | 2.049 ★ | **C** | Streaming diarization trên nền pyannote; Python, không lên được điện thoại. |

**Nhận định cho LiveVoice:** trong một cuộc gọi 2 người, **không cần** diarization — tách theo *nguồn âm thanh* (mic = A, playback = B) chính xác 100 % và rẻ hơn nhiều. Diarization chỉ cần khi mở rộng sang **họp nhóm / nhiều người trong cùng một luồng**. Đừng đầu tư vào đây trước khi giải xong vấn đề capture.

---

## 7. SDK realtime (transport / orchestration)

| Repo | URL | License | Sao | Phù hợp | Lý do |
|---|---|---|---|---|---|
| **LiveKit** (server + agents) | https://github.com/livekit/livekit · https://github.com/livekit/agents | **Apache-2.0** | 22.595 ★ / 15.526 ★ | **B** | Hạ tầng room/WebRTC tốt nhất nếu LiveVoice tiến tới "nhiều thiết bị, một phiên dịch". Nhưng nó **không** giải bài toán "nghe được âm thanh của app khác" (việc của t2/t4), và thêm một server là thêm chi phí vận hành. Chưa cần cho bản on-device. |
| **LiveKit Android SDK** | https://github.com/livekit/client-sdk-android | **Apache-2.0** (LICENSE 200) | 374 ★ | **B** | Kotlin, tích hợp Compose dễ. Cùng lý do trên. |
| **Pipecat** | https://github.com/pipecat-ai/pipecat | **BSD-2-Clause** | 17.672 ★ | **B** | Framework pipeline thoại (VAD→ASR→LLM→TTS, barge-in, interruption). Đây là thứ LiveVoice đang **tự viết tay** trong `orchestrator.py`. Rất đáng đọc để học cách xử lý *barge-in* và *turn-taking*; áp dụng thì nên chọn lọc chứ không kéo cả framework. |
| **Pipecat Android client** | https://github.com/pipecat-ai/pipecat-client-android | **BSD-2-Clause** (LICENSE 200) | — | **B** | Chuẩn RTVI cho client Android; chỉ dùng nếu chọn Pipecat phía server. |
| **aiortc** | https://github.com/aiortc/aiortc | **BSD-3-Clause** (LICENSE) | 5.133 ★ | **C** | WebRTC thuần Python; cân nhắc nếu cần WebRTC mà không muốn LiveKit. |

**Quan trọng:** LiveVoice hiện **không có** SDK realtime nào — chỉ WebSocket JSON tự định nghĩa (`docs/CONTRACT.md`, `engine/.../ws.py`). Đó là lựa chọn **đúng** cho phạm vi hiện tại (nhẹ, không phụ thuộc). Các SDK trên là *đường mở rộng*, không phải *nợ kỹ thuật*.

---

## 8. Runtime suy luận trên máy

| Repo | URL | License | Phù hợp | Lý do |
|---|---|---|---|---|
| **ONNX Runtime** | https://github.com/microsoft/onnxruntime | **MIT** (LICENSE) | **A** | Đang dùng: `com.microsoft.onnxruntime:onnxruntime-android:1.22.0` (Android) + `onnxruntime>=1.17` (engine). Giữ nguyên. |
| **llama.cpp / ggml** | https://github.com/ggml-org/llama.cpp | **MIT** | **A** | Cùng nhà với whisper.cpp; là đường chạy **audio-LLM cỡ nhỏ** (Voxtral 3B, Qwen2-Audio) ngay trên máy/PC nếu có GGUF. Không cần thêm runtime mới. |
| **MNN** | https://github.com/alibaba/MNN | **Apache-2.0** (LICENSE.txt) | **B** | Suy luận mobile nhanh, có MNN-LLM; đáng thử nếu ORT không đạt RTF mục tiêu cho MT. |
| **ExecuTorch** | https://github.com/pytorch/executorch | **BSD** (LICENSE) | **B** | Đường chính thức của PyTorch trên mobile; sinh thái còn non so với ORT. |

---

## 9. Âm thanh độ trễ thấp trên Android

| Repo | URL | License | Phù hợp | Lý do |
|---|---|---|---|---|
| **Oboe** | https://github.com/google/oboe | **Apache-2.0** (LICENSE 200) | **A** | Lớp AAudio/OpenSL ES của Google cho audio I/O độ trễ thấp. LiveVoice hiện dùng `AudioRecord` trần (theo `docs/ARCHITECTURE.md`); nếu độ trễ capture/playback là nút cổ chai (rất có thể, vì phải phát PCM về loa trong khi vẫn thu), Oboe là bước rẻ nhất để cải thiện. |

---

## 10. Đã kiểm và **KHÔNG** tồn tại — không đưa vào báo cáo

Ghi lại để người sau không mất công tra lại (tất cả đều trả 404/403 rồi kiểm lại bằng raw):

| Tên hay bị nhắc | Kết quả | Thay thế đúng |
|---|---|---|
| `facebookresearch/WhisperX` | 404 | **`m-bain/whisperX`** (BSD-2-Clause) |
| `mpaladino/py-webrtcvad` | 404 | **`wiseman/py-webrtcvad`** (MIT) |
| `wapsi-ai/kokoro-onnx` | 404 | `thewh1teagle/kokoro-onnx` (**MIT**, đã kiểm 200) |
| `facebookresearch/mms` | 404 | `facebookresearch/seamless_communication` (CC-BY-NC-4.0); model `facebook/mms-tts-*` (CC-BY-NC-4.0) |
| `OpenMOSS/Step-Audio` | 404 | **`stepfun-ai/Step-Audio`** (Apache-2.0) |
| `mistralai/Voxtral` (repo) | 404 | chỉ có model trên HF: `mistralai/Voxtral-Mini-3B-2507` (apache-2.0) |
| `wenet-e2x/wespeaker` | 404 | không xác định được repo chính thức → **không liệt kê** |
| `vocode-ai/vocode-python`, `vocode-ai/vocode-core` | 404 cả hai | không xác định → **không liệt kê** |
| `DeepSeek/oboe` (tôi đoán sai) | 403/không tồn tại | **`google/oboe`** |
| `Helsinki-NLP/opus-mt-en-ko` | 401/không tồn tại | **`Helsinki-NLP/opus-mt-tc-big-en-ko`** (cc-by-4.0) |
| `alphacep/vosk-model-small-vn` trên HF | 401 | model Vosk VN **không ở HF**, tải từ https://alphacephei.com/vosk/models (`vosk-model-(small-)vn-0.4`) |
| `vinai/PhoWhisper-large-ct2-int8` | 401 | không tồn tại; bản ggml do dự án tự lượng hoá (`dongxiat/ggml-PhoWhisper-base.bin`) |

---

## 11. Ma trận rủi ro license của **stack LiveVoice hiện tại**

Đây là phần có giá trị hành động cao nhất — không phải "nên dùng gì mới" mà "cái đang chạy có hợp pháp để phát hành không".

| Thành phần đang chạy | Vị trí | License thực tế | Rủi ro | Hành động |
|---|---|---|---|---|
| NLLB-200 (provider dự phòng + sơ đồ) | `engine/.../providers/nllb.py`, `docs/ARCHITECTURE.md` | **cc-by-nc-4.0** | **CAO** — phi thương mại | Thay bằng `m2m100_418M` (MIT) hoặc bỏ hẳn; ghi rõ trong README |
| edge-tts | `engine/.../providers/edge_tts.py` (extra `tts`) | **LGPLv3** + endpoint không chính thức | **TRUNG BÌNH-CAO** | Ghi rõ trong tài liệu; chỉ dùng như tuỳ chọn người dùng tự bật |
| PhoWhisper / whisper.cpp / ORT / OPUS-MT | Android + engine | MIT / BSD-3 / MIT / Apache-2.0·CC-BY | Thấp | Giữ; thêm file THIRD-PARTY-NOTICES |
| Google Cloud TTS | `providers/gcloud_tts.py` | Dịch vụ thương mại | Thấp (hợp pháp, tốn tiền) | Giữ |
| Silero VAD | engine | MIT | Thấp | Giữ |

---

## 12. Khuyến nghị xếp hạng (kèm bằng chứng)

| # | Việc | Vì sao (bằng chứng) | Chi phí | Tác động |
|---|---|---|---|---|
| **1** | **Thay NLLB bằng M2M-100/OPUS-MT và dọn edge-tts khỏi đường mặc định** | NLLB = `cc-by-nc-4.0` (§3); edge-tts = LGPLv3 + endpoint không chính thức (§4). Đang là rủi ro phát hành, không phải rủi ro kỹ thuật | Rất thấp (đổi provider đã có sẵn interface) | Chặn rủi ro pháp lý lớn nhất |
| **2** | **Thử sherpa-onnx streaming zipformer cho `asr.partial`** | `docs/CONTRACT.md` đã có `asr.partial` nhưng whisper.cpp không sinh partial thật; model streaming 8 ngôn ngữ (có vi) đạt **WER 7,09** trên gigaspeech2-vi so với **17,94** của Whisper-Large-v3, nhỏ bằng 20 %, nhanh 7× (README PengChengStarling); sherpa-onnx Apache-2.0 + demo Android có sẵn | Trung bình (thêm AAR + JNI) | Giảm độ trễ cảm nhận — nút cổ chai lớn nhất của "dịch thời gian thực" |
| **3** | **Thay TTS hệ thống bằng Piper MIT + voice `vi_VN`** | Piper `rhasspy/piper` MIT, `piper-voices` MIT **có** `vi/vi_VN/{25hours_single,vais1000,vivos}`; mọi lựa chọn tiếng Việt chất lượng cao khác đều NC/NC-SA (§4) | Trung bình (ONNX + voice ~ vài chục MB) | Giọng đọc ổn định, không phụ thuộc máy, license sạch |
| **4** | **Đo chất lượng energy VAD trên Android, rồi mới quyết có thay bằng Silero không (hoặc sửa tài liệu)** | **Đính chính (t6 E1):** `docs/ARCHITECTURE.md:62` khẳng định có *Silero* VAD; thực tế có **energy VAD** (`PcmFrames.kt:19,34,88-92`, nối tại `TranslationService.kt:653-655`) — cái thiếu là Silero/ONNX, không phải VAD. silero-vad MIT, ONNX ~2 MB | Thấp | Làm đúng tên trong tài liệu; đo chất lượng cắt cụm offline trước khi đổi mô hình |
| **5** | **Đo thử Voxtral-Mini-3B (Apache-2.0) cho chế độ `hear`** | `providers/hear.py` đã có sẵn interface một-request-nhận-{source,translation,lang}; Voxtral 3B **apache-2.0**, 641k tải — đường nâng cấp rẻ nhất cho chất lượng dịch | Thấp (server) | Bỏ được ràng buộc ASR→MT tuần tự |
| **6** | **Oboe cho audio I/O** | `google/oboe` Apache-2.0; hiện dùng `AudioRecord` trần | Thấp-TB | Giảm click/trễ khi vừa thu vừa phát |
| **7** | (Chỉ khi mở rộng họp nhóm) sherpa-onnx speaker diarization | Apache-2.0, demo Android có sẵn; pyannote gated + nặng | TB-Cao | Không cần cho gọi 2 người |

**Điều không nên làm:** đừng đưa LiveKit/Pipecat vào bản on-device. WebSocket hiện tại nhẹ, đúng phạm vi; thêm room server là thêm hạ tầng mà không giải bài toán capture âm thanh của app khác (việc của t2/t4).

---

## 13. Tái lập

```powershell
# trong D:\Documents\GitHub\VOICE_TRANSLATION_PLUGIN
$env:PYTHONIOENCODING='utf-8'
python .dsh-tmp\research\audit_repos.py       # GitHub API: license/spdx, stars, archived
python .dsh-tmp\research\verify_licenses.py   # raw LICENSE khi API null/403
python .dsh-tmp\research\license_details.py   # đọc nguyên văn LICENSE mơ hồ
python .dsh-tmp\research\license_details2.py
python .dsh-tmp\research\hf_models.py         # HF: license/downloads/gated
python .dsh-tmp\research\gap_fill.py          # Vosk VN, en-ko, TTS vi
python .dsh-tmp\research\vosk_piper.py        # trang Vosk + piper voices + sherpa features
python .dsh-tmp\research\lang_coverage.py     # ngôn ngữ Kokoro/Voxtral; sherpa vi models
python .dsh-tmp\research\vi_models.py         # card model vi + tree piper vi_VN
python .dsh-tmp\research\upstream_vi.py       # PengChengStarling (nguồn streaming vi)
python .dsh-tmp\research\pengcheng_license.py # license của upstream streaming vi
python .dsh-tmp\research\final_checks.py      # kiểm cuối
python .dsh-tmp\research\probe_paths.py       # tồn tại đường dẫn với nhánh chỉ định
python .dsh-tmp\research\last_licenses.py     # oboe / pipecat-android
```

Dữ liệu thô: `repo_github_audit.json`, `repo_second_pass.json`, `license_details.json`, `license_details_2.json`, `hf_models.json`, `gap_fill.json`, `vosk_piper_sherpa.json`, `vi_models.json`, `lang_coverage.json` (in ra console), `final_checks.json`.

---

## 14. Câu hỏi mở (chuyển cho synthesizer / source-verifier)

1. **License của trọng số streaming tiếng Việt**: repo `yangb05/PengChengStarling` không có LICENSE; chỉ model card HF `stdo/PengChengStarling` là apache-2.0. Các bản `csukuangfj*` trên HF **không khai license**. Trước khi khuyến nghị #2 thành "nên làm", cần một câu trả lời dứt khoát.
2. **Chất lượng tiếng Việt của các audio-LLM**: Qwen2-Audio card khai `language: ["en"]`, Voxtral không có `vi`. Không có số đo nào cho thấy LLM audio hiện tại dịch vi tốt hơn chuỗi ASR→MT. Cần đo trước khi đổi kiến trúc.
3. **Energy VAD on-device có đủ tốt hay cần thay bằng Silero** (§2, đính chính theo t6 E1) — câu hỏi cũ "có tồn tại hay không" là sai: `PcmFrames.hasSpeech` đã chạy trong capture tại `TranslationService.kt:653-655`. Ảnh hưởng trực tiếp tới đánh giá "chạy được offline" trong t4/t5.
