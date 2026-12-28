# LiveVoice V3 trên Windows — cài một lệnh và số đo vòng 1, 2, 3

## 1. Cài và chạy

Yêu cầu: Windows 10/11 64-bit, Python 3.12+ (bản cài từ python.org có `pip`/`ensurepip`), mạng ở lần đầu để tạo venv và tải model. Từ thư mục gốc repo (hoặc thư mục đã giải nén gói phát hành):

```powershell
py -3.14 scripts/install_windows.py
```

Script tạo venv `.venv-windows`, cài các gói engine cần trên CPU, tải 26 tệp model (~740 MB — vòng 3 thay `PhoWhisper-base` 290 MB bằng `pho-tiny` 151 MB; vòng 4 thêm `vad/silero_vad.onnx` 2,2 MB) vào `models/windows-v3/`, đối chiếu SHA-256 với `scripts/windows-models.json` rồi chạy `engine/run_v3.py` ở `127.0.0.1:8767`.

- Chỉ cài, không chạy server: `py -3.14 scripts/install_windows.py --setup`
- Dùng model đã có, không tải (báo lỗi nếu thiếu/sai digest): thêm `--offline`
- Đổi cổng: `--port 8771`
- Kiểm tra sau khi server lên: `curl http://127.0.0.1:8767/health` — xem `providers` và `fallbacks`. `/health` trả lời không có nghĩa mọi model đã chạy câu đầu.

Model đã pin (đúng bản đã đo trên máy Windows 8 lõi):

| Thư mục | Nội dung | Dùng cho |
|---|---|---|
| `asr-base/` | `Systran/faster-whisper-base` | ASR đa ngôn ngữ (dự phòng) |
| `asr-pho-tiny/` | `diepho/PhoWhisper-tiny-ct2` | ASR nguồn tiếng Việt |
| `asr-tiny.en/` | `Systran/faster-whisper-tiny.en` | ASR nguồn tiếng Anh (chỉ bật khi đặt `LV_ASR_MODEL_EN`; script đặt sẵn) |
| `opus-ct2/vi-en`, `opus-ct2/en-vi` | `dekthedev/opus-mt-*-ct2-int8` | MT OPUS-MT int8 hai chiều |
| `piper/` | `en_US-ljspeech-medium`, `vi_VN-vais1000-medium` | TTS Piper |

Không có `LV_ASR_MODEL_EN` thì route tiếng Anh không tự bật — tiếng Anh đi model đa ngôn ngữ như trước. Model tiếng Việt/tiếng Anh lỗi khi nạp hoặc lúc chạy thì tự lùi về model đa ngôn ngữ và ghi `fallback_reason` một lần.

## 2. Vòng tối ưu 1 — route ASR tiếng Anh bằng `tiny.en`

Nguồn thay đổi: `engine/livevoice_engine/config.py` (`LV_ASR_MODEL_EN`), `providers/whisper.py` (`LanguageRoutedAsr` chọn `vi`/`en`/chung, lùi model khi lỗi), `providers/registry.py`, `pc_bridge.py` (regex chấp nhận `|en:`), test `tests/test_asr_routing.py`, `tests/test_pc_bridge.py`. Ngoài ra `providers/silero.py` thêm fallback ONNX khi `torch.jit.load` không còn (torch 2.16 trên Python 3.14), có `tests/test_providers_vad.py`.

Đo trực tiếp provider (beam=1, lặp 3 lần, fixture TTS `test/fixtures/wav/en_01..03`):

| Fixture | `tiny.en` median | `base` đa ngôn ngữ median |
|---|---|---|
| `en_01` | 840,4 ms | 1971,0 ms |
| `en_02` | 819,0 ms | 1060,5 ms |
| `en_03` | 872,7 ms | 1173,3 ms |

Một lượt đo sau đó trên cùng máy cho `tiny.en` 492–617 ms so với `base` 1059–1211 ms; text ba câu đúng nghĩa ở cả hai. Số dao động giữa các lượt là bình thường trên CPU dùng chung.

Đo qua WebSocket server thật (`LV_ASR_MODEL=.../asr-base`, `LV_ASR_MODEL_VI=.../asr-pho` lúc đó, `LV_ASR_MODEL_EN=.../asr-tiny.en`, profile `fast`), baseline là `base` không có route tiếng Anh, 3 lượt × 6 fixture, `errors=[]`:

| Nhóm | `asrMs` baseline (median) | `asrMs` có `tiny.en` (median) |
|---|---|---|
| Tiếng Anh (`en_01..03`) | 1252–1379 ms | 553–622 ms |
| Tiếng Việt (`vi_01..03`) | 1241–1383 ms | 1137–1813 ms (không đổi model) |

Text tiếng Anh sau ASR đúng cả 3 câu; bản dịch giữ nghĩa. Riêng `vi_01` vẫn mất từ đầu (“Xin chào” → “thân trào”) do decode của PhoWhisper-base chứ không phải VAD cắt tiếng — đã xử lý ở vòng 2, xem mục 3.

## 3. Vòng tối ưu 2 — tắt timestamp token ở bản cuối (`without_timestamps=True`)

Nguồn thay đổi: `engine/livevoice_engine/providers/whisper.py`, `FasterWhisperAsr.transcribe` truyền thêm `without_timestamps=True` (bản cuối không cần mốc thời gian từng token). `transcribe_words` cho chữ tạm giữ nguyên `word_timestamps=True`. Test mới: `tests/test_asr_final_decode.py`.

Vì sao: rà lỗi `vi_01` cho thấy cụm Segmenter bắt đầu ở 40 ms, gần như trọn câu — nguyên nhân là decode của PhoWhisper-base chứ không phải VAD cắt mất tiếng. Thử các hướng khác trước khi chọn:

- **Im lặng dẫn vào trước ASR** (200/400/600/800 ms): không tổng quát — `vi_01` chỉ đúng ở 600/800 ms còn các câu khác hỏng (WER tăng; 600 ms làm `vi_01` còn sai nặng hơn). `bench_leadpad.py`.
- **`cpu_threads` cố định** (0/4/6/8, 5 lượt/fixture, `bench_threads.py`): mặc định hoặc 4 tương đương (median vi 1027–1222 ms; 6/8 chậm hơn 30–80 ms), text không đổi → không sửa.
- **`without_timestamps=True`**: toàn bộ đúng hoặc không đổi, không chậm thêm.

Đo trực tiếp `WhisperModel` (5 lượt/fixture, median, int8; `bench_without_timestamps.json`):

| Fixture | `without_timestamps=False` | `without_timestamps=True` | Text lệch |
|---|---|---|---|
| `vi_01` | 1061 ms | 1033 ms | `thân trào…` → `xin chào bạn có nghe rõ tôi nói không.` |
| `vi_02` | 998 ms | 1020 ms | không đổi (vẫn thiếu “dời”: `đã được giờ`) |
| `vi_03` | 1131 ms | 1150 ms | không đổi |
| `en_01` | 536 ms | 503 ms | không đổi |
| `en_02` | 514 ms | 528 ms | không đổi (`3 o'clock`) |
| `en_03` | 524 ms | 535 ms | không đổi |

Qua WebSocket server thật (code mới, cùng layout model, profile `fast`, cổng 8773), 3 lượt × 6 fixture, `errors=[]`, text ASR giống nhau cả 3 lượt:

| Fixture | `asrMs` median | `mtMs` | `firstPcmMs` | Text ASR |
|---|---|---|---|---|
| `vi_01` | 1118 ms | 61 | 1223 | `xin chào bạn có nghe rõ tôi nói không.` |
| `vi_02` | 1068 ms | 75 | 1346 | `cuộc họp đã được giờ sang ba giờ chiều mai.` |
| `vi_03` | 1133 ms | 91 | 1390 | `vui lòng gửi cho tôi hoá đơn trước cuối tuần này.` |
| `en_01` | 485 ms | 58 | 595 | `Hello, can you hear me clearly now?` |
| `en_02` | 503 ms | 76 | 728 | `The meeting has been moved to 3 o'clock tomorrow afternoon.` |
| `en_03` | 521 ms | 106 | 836 | `Please send me the invoice before the end of this week.` |

`vi_01` trước đây ra thành “thân trào”/“thinh chào” (và bản dịch thành “Shut up.”); giờ ra đúng “xin chào” ở cả 3 lượt, bản dịch “Hello, do you hear me?”. `vi_02` vẫn mất “dời” — nằm ngoài phạm vi thay đổi này. Test: `199 passed, 8 skipped` (thêm 2 test mới; trước là 197/8).

## 4. Đo lại từ gói đã giải nén

Giải nén gói phát hành ra thư mục riêng, trỏ model vào bản đã tải, chạy `engine/run_v3.py` trong gói ở cổng 8772. `/health` báo `asr=faster-whisper:...|vi:...|en:...`, `nmt=opus-ct2-int8`, `tts=piper-local`, `vad=silero-vad`, `fallbacks=[]`. Chạy `e2e_ws` 6 fixture: 6/6 có metrics, `errors=[]`; `en_01..03` `asrMs` 527 / 491 / 504 ms, `firstPcmMs` 973 / 726 / 801 ms.

## 5. Vòng tối ưu 3 — model tiếng Việt `PhoWhisper-tiny`

Ứng viên đã đo trực tiếp trước khi chọn: `diepho/PhoWhisper-tiny-ct2` (cùng tác giả
repo `diepho/PhoWhisper-base-ct2`, revision `02117b5c…`, `model.bin` 151.068.880 bytes,
SHA-256 `3daa4af0…`). `int8_float32` và `float32` cho PhoWhisper-base không đổi chữ
nhưng chậm gấp ~3 lần trên CPU này, nên vòng này không đổi `compute_type`.

Đo trực tiếp qua đúng đường `SileroVad + Segmenter` (hangover 400 ms, pre-roll
10 frame), beam=2, int8, median 5 lần; WER chuẩn hoá `hoá/hóa` (chỉ so fixture với nhau):

| Fixture | `pho-base` median | `pho-tiny` beam 1 | `pho-tiny` beam 2 | Ghi chú |
|---|---|---|---|---|
| `vi_01` | 853 ms | 424 ms | 421 ms | đều đúng |
| `vi_02` | 833 ms | 409 ms | 424 ms | `pho-base` thiếu “dời”, `pho-tiny` đủ cả hai beam |
| `vi_03` | 934 ms | 460 ms | 521 ms | đều đúng sau chuẩn hoá `hoá/hóa` |

Beam 1 nhanh hơn ít (vi_03 460 so với 521 ms) nhưng thua trên VIVOS (xem dưới),
nên giữ beam=2.

Kiểm trên giọng người thật VIVOS 40 câu (`D:/Android/models/vi-real/vivosb`, cùng
đường Segmenter + decode):

| Model | WER | Thời gian wall cho 40 câu |
|---|---|---|
| `pho-base` beam=2 | 49/492 = 0,0996 | 41 s |
| `pho-tiny` beam=1 | 50/492 = 0,1016 | 22,1 s |
| `pho-tiny` beam=2 | 46/492 = 0,0935 | 20,7 s |

`0/40` câu bị tách cụm ở cả hai model. Đã đổi đường cài Windows: lock thay 3 tệp
`asr-pho` bằng 3 tệp `asr-pho-tiny`, `install_windows.py` trỏ `LV_ASR_MODEL_VI`
tới `asr-pho-tiny`. Engine vẫn tôn trọng `LV_ASR_MODEL_VI` tường minh / auto-route
`fast` tới `diepho/PhoWhisper-base-ct2` khi không đặt biến — xem `config.py`.

Đo qua WebSocket server thật (cổng 8773, 3 lượt × 6 fixture, `errors=[]`):

| Fixture | `asrMs` median vòng 2 | `asrMs` median vòng 3 (`pho-tiny`) | Text ASR vòng 3 |
|---|---|---|---|
| `vi_01` | 1118 ms | 477 ms | `xin chào bạn có nghe rõ tôi nói không.` |
| `vi_02` | 1068 ms | 462 ms | `cuộc họp đã được dời sang ba giờ chiều mai.` |
| `vi_03` | 1133 ms | 511 ms | `vui lòng gửi cho tôi hóa đơn trước cuối tuần này.` |
| `en_01` | 485 ms | 446 ms | `Hello, can you hear me clearly now?` |
| `en_02` | 503 ms | 444 ms | `The meeting has been moved to 3 o'clock tomorrow afternoon.` |
| `en_03` | 521 ms | 450 ms | `Please send me the invoice before the end of this week.` |

`vi_02` giờ đủ chữ “dời” và bản dịch đúng hơn (“The meeting is scheduled for
three o'clock tomorrow afternoon.”). Cả 6 câu đúng chữ mục tiêu ở cả 3 lượt.

## 6. Vòng tối ưu 4 — năm trục

### 6.1. Thu/phát và cài đặt: bỏ `torch` cho VAD (Silero ONNX trực tiếp)

Trên Windows, gói `silero-vad 6.3` kéo theo `torch` (~566 MB, `import torch` ~2,06 s)
dù VAD chỉ gọi `silero_vad.onnx`. Engine giờ gọi thẳng `onnxruntime.InferenceSession`
với cùng state `(2,1,128)` và context 64 sample của `OnnxWrapper`; đường torch
JIT/ONNX vẫn còn làm dự phòng khi thiếu onnxruntime (`allow_onnx=False` để test).

- Đối chiếu xác suất từng chunk 512 sample với `OnnxWrapper` gốc (107 chunk `vi_01`,
  90 chunk `en_01`, 200 chunk nhiễu ngẫu nhiên): **lệch tối đa 0.0**.
- Quyết định speech trên 6 fixture (cùng `hangover_ms=0`, so bản torch với bản ONNX
  trực tiếp qua `allow_onnx`): **0 lệch trên 1051 frame**; lệch 104/1051 frame ở lần
  đo đầu là do harness để mặc định `hangover_ms=240`, không phải do model.
- Thời gian xử lý VAD trên 6 fixture (median 5 lượt, một luồng): bản torch
  23,8–30,7 ms → ONNX trực tiếp 15,8–23,0 ms (nhanh hơn ~28–34%).
- Khởi động: bỏ hẳn `import torch` khỏi đường VAD; venv Windows không cần cài
  `silero-vad`/`torch` nữa. Installer tải `models/windows-v3/vad/silero_vad.onnx` theo lock JSON
  từ `snakers4/silero-vad` tag `v6.3` (MIT), pin SHA-256 `f6f4407b…9b31`, truyền
  `LV_VAD_ONNX`; `pip`/`uv` không còn gói `silero-vad`. Tổng model: 26 tệp.
- **Kiểm chứng cài đặt sạch bằng chính `scripts/install_windows.py`** (venv mới
  `.venv-windows`, model sao từ layout đã kiểm chứng rồi đối chiếu digest với
  `--offline`): **26/26 model đúng SHA-256**; venv mới **399 MB** so với venv cũ
  **984 MB** (chênh ~585 MB ≈ torch 566 MB + silero-vad 8 MB);
  `find_spec('torch')`/`find_spec('silero_vad')` đều `None`, `import onnxruntime`
  ~228 ms. Server từ venv sạch này: `/health` đủ provider, `fallbacks=[]`;
  E2E 3 lượt × 6 fixture **0 lỗi**, 6/6 text ổn định (median asr 500–613 ms,
  mt 71–117 ms, tts 108–256 ms).

### 6.2. Tốc độ và độ chính xác khi dịch: MT `beam_size=2`

`OpusCt2` trước đây dịch greedy (`beam_size=1`). Đo trực tiếp trên 6 fixture
(mỗi cấu hình 3 lượt): beam 2 sửa đúng `vi_02` (“scheduled for three o'clock” →
“has been moved to three o'clock”) và `vi_03` (“Send me a bill…” → “Please send
me a bill…”), không đổi chiều en→vi ngoài chính tả “gửi/gởi”; chậm hơn
~10–20 ms/câu (vi→en 57–96 ms, en→vi 69–113 ms). Đã đặt mặc định beam 2,
chỉnh được bằng `LV_MT_BEAM=1` để lấy tốc độ tối đa. `repetition_penalty` và
`no_repeat_ngram_size` không được áp dụng: trên các câu ngắn này chúng không
sửa được lỗi nào.

### 6.3. Nguồn âm thanh cho ứng dụng khác: cầu PC `--topology custom`

`pc_bridge.py` trước đây chỉ nhận đúng cặp `CABLE-A Input` / `CABLE-B Output`.
Thêm `--topology custom` (mặc định vẫn `cable-ab`): nhận hai **bus ảo khác
nhau cùng họ** (VB-Cable A/B, Voicemeeter VAIO/AUX, BlackHole, “Virtual
In/Out/Bus”…, so theo tên bus đã bỏ từ chung), vẫn bắt mic/tai nghe vật lý
riêng, vẫn cấm loa/Stereo Mix/loopback/ID trùng và giữ nguyên format mono
PCM16 16 kHz. Nhờ vậy cầu dùng được với Zalo, Google Meet, Zoom, Teams… bằng
cách đặt hai bus khác nhau trong app đích — không chọn thiết bị mặc định,
không tự kết nối. Kiểm tra bằng thiết bị giả trong `tests/test_pc_bridge.py`:
chấp nhận hai bus khác nhau, từ chối chung một bus, mic/tai nghe trùng bus,
Stereo Mix và loa. Chưa kiểm chứng phần cứng thật (xem `docs/PC-BRIDGE.md` §2.1).

### 6.4. Tốc độ dịch và thu âm (không đổi)

Không đổi đường ASR (PhoWhisper-tiny cho tiếng Việt, tiny.en cho tiếng Anh,
`without_timestamps=True` ở vòng 2): trên cài đặt sạch, median asr của 6
fixture vẫn ~500–613 ms; thay đổi MT ở §6.2 làm mtMs tăng ~10–20 ms nhưng sửa
được nghĩa. Resample đầu vào ASR vẫn tuyến tính (`pcm_to_float`) — cầu PC đã
đổi tần số TTS 8–48 kHz về 16 kHz bằng `av.AudioResampler`, còn đầu thu cố
định 16 kHz nên không cần resample ở đường thu. Chưa đo giọng người thật,
tiếng ồn hay câu dài.

## 7. Bộ cài Inno Setup

Từ vòng đóng gói Inno, người dùng cuối chạy một file `LiveVoiceSetup-v3.0.0-win4-b1.exe`
(~106 MB) thay vì cài Python + chạy `scripts/install_windows.py`. Cách build và
cơ chế tải model:

- `scripts/build_setup_inno.py` dựng `build-setup/app` gồm mã nguồn engine,
  Python 3.14.9 embeddable và `Lib/site-packages` từ `.venv-windows` (399 MB,
  không có torch), sinh hai file include đúng thứ tự khóa từ
  `scripts/windows-models.json`, rồi biên dịch `packaging/windows-inno/LiveVoiceSetup.iss`
  bằng Inno Setup 6 và cài thử im lặng (`/VERYSILENT`) + gỡ cài đặt.
- Script cài đặt tải 26 model (~740 MB) ở bước chuẩn bị bằng `CreateDownloadPage`
  của Inno, thử lại tối đa 5 lần mỗi file, kiểm kích thước và SHA-256, ghi vào
  cache bền `%LOCALAPPDATA%\LiveVoice V3\SetupCache` (ghi đè bằng `/CACHE=<dir>`);
  file đã đúng digest trong cache được tái dùng khi chạy lại. `[Files]` sau đó
  copy cache vào `{app}\models`. Thanh tiến độ là **tổng của phần còn thiếu**,
  không phải reset theo từng file: nhãn trên cùng hiện `Đang tải model k/26;
  còn lại X.XX GB`, nhãn dưới hiện tên file đang tải, còn thanh xanh chạy đơn
  điệu 0–100% theo byte đã tải / tổng byte cần tải (file đã có sẵn trong cache
  không tính vào tổng cần tải). Callback `OnDownloadProgress` ghi đè
  `ProgressBar.Max`/`Position` sau mỗi sự kiện nội bộ của Inno và kẹp tiến độ
  trong `[0, TotalBytes]`.
- Entry điểm là `LiveVoiceStart.bat`, gọi `runtime\python.exe` embeddable chạy
  `scripts/windows_setup_launcher.py`, launcher này đặt toàn bộ biến môi trường
  model (`LV_ASR_MODEL`, `LV_ASR_MODEL_VI`, `LV_ASR_MODEL_EN`, `LV_OPUS_CT2_DIR`,
  `LV_PIPER_EN`, `LV_PIPER_VI`, `LV_VAD_ONNX`) rồi chạy `run_v3.py` tại cổng mặc định
  8767. `LiveVoiceStart.bat --port 8771` đổi cổng; chạy thêm `--check-only` để chỉ
  kiểm tra digest mà không khởi động server.
- Đã kiểm chứng trên máy này: biên dịch lại từ đường dẫn trong repo cho exe
  106.319.288 byte, SHA-256
  `3647944da795fc2a209565f300421a7892c076dc84760081b08c14b456097425`;
  cài im lặng vào thư mục thử (tổng ~1005 MB) xong, `--check-only` báo
  `OK 26 model đúng SHA-256`; server từ bản cài cho `/health` `status=ok`,
  `fallbacks=[]`; e2e WebSocket 2 lượt × 6 fixture lỗi 0; gỡ cài đặt bằng
  `unins000.exe` xóa sạch thư mục cài đặt; `torch` không có trong runtime
  (`find_spec('torch') is None`).
- Lần cài thử đầu tiên bằng cờ `external download` trong `[Files]` đã rớt đúng
  một model (`asr-tiny.en/model.bin`) do lỗi mạng `12030` và Inno hủy toàn bộ —
  đó là lý do tải model chuyển sang `[Code]` có thử lại và cache bền như trên.

## 8. Chưa kiểm chứng

- Chưa có giọng người thật, tiếng ồn hay câu dài ngoài 3 câu TTS tổng hợp.
- Số đo trên một máy Windows 8 lõi; máy khác sẽ khác.
- Cầu âm thanh hai cáp (`pc_bridge`) chưa thử với thiết bị thật — xem `docs/PC-BRIDGE.md`.
- `scripts/install_windows.py` đã chạy trọn phần tạo venv `.venv-windows` + cài gói + kiểm digest 26/26 model trên máy này (model sao từ layout đã tải trước đó, không tải lại qua mạng) và khởi động server từ venv sạch; **chưa** chạy tải 26 model qua mạng vào `models/windows-v3` trống hoàn toàn trên một máy mới.
