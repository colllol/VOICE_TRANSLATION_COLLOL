# LiveVoice 2.0 — Bằng chứng kiểm chứng

Gói này đóng từ nhánh `voice-plugin-v2`, commit **`cc29b75`**, ngày 2026-11-26.

Mọi con số dưới đây lấy từ lần chạy thật trên máy đóng gói, không phải ước lượng.

---

## 1. Kiểm thử engine

```
$ cd engine && python -m pytest tests -q
44 passed, 4 skipped
```

4 test skip là các test cần GPU hoặc cần Google credential — chúng tự bỏ qua khi thiếu tài nguyên, không phải test hỏng.

## 2. Build Android

```
$ cd android && ./gradlew :app:assembleDebug --offline
BUILD SUCCESSFUL in 4s
35 actionable tasks: 35 up-to-date
```

APK: `app/build/outputs/apk/debug/app-debug.apk`, 10 079 487 byte.

## 3. Engine chạy thật — 6/6 fixture, cả hai chiều

Engine: `faster-whisper:small` + `opus-mt` + `edge-tts` + `silero-vad`, `budgetMs=900`.

| Fixture | ASR | MT | TTS | e2e | RTF |
|---|---|---|---|---|---|
| `en_01` | Hello, can you hear me clearly now? | Xin chào, anh nghe rõ chưa? | 133 632 B | 9 846 ms | 3,54 |
| `en_02` | The meeting has been moved to 3 o'clock tomorrow afternoon. | Cuộc họp đã được chuyển đến lúc 3 giờ chiều. | 155 520 B | 11 263 ms | 3,48 |
| `en_03` | Please send me the invoice before the end of this week. | Làm ơn gửi hóa đơn cho tôi trước khi kết thúc tuần này. | 183 168 B | 7 163 ms | 1,88 |
| `vi_01` | Xin chào, bạn có nghe rõ tôi nói không? | Hello, can you hear me? | 112 896 B | 10 351 ms | 4,40 |
| `vi_02` | cuộc họp đã được dời sang 3 giờ chiều mai. | The meeting is scheduled for 3:00 p.m. tomorrow. | 170 496 B | 7 676 ms | 2,16 |
| `vi_03` | Vui lòng gửi cho tôi hóa đơn trước cuối tuần này. | Send me a bill by the end of the week, please. | 168 192 B | 7 808 ms | 2,23 |

**6/6 câu ra được bản dịch và ra được audio.** Không có lỗi nào trong phiên.

Kiểm tra WAV đầu ra không rỗng (đọc mẫu, tính peak/RMS):

```
demo_en01: 24000Hz 2.78s peak=21085 rms=3582  -> có tiếng
demo_en02b: 24000Hz 3.24s peak=22219 rms=3867 -> có tiếng
demo_vi01: 24000Hz 2.35s peak=16431 rms=2857  -> có tiếng
```

## 4. Chất lượng (từ `docs/QUALITY-REPORT.md`)

| Thước đo | `small` + OPUS | `small` + NLLB | Ngưỡng |
|---|---|---|---|
| WER ASR | 0,080 (5/6) | 0,080 (5/6) | 0,20 |
| chrF++ MT | 0,482 (2/6) | 0,569 (4/6) | 0,45 |
| Adequacy | 0,408 (3/6) | 0,485 (4/6) | 0,45 |

## 5. Những gì **chưa** đạt

Nói thẳng để người nhận gói không kỳ vọng sai:

| Mục tiêu | Trạng thái | Bằng chứng |
|---|---|---|
| D4: chất lượng ≥ 80 %, 6 ngôn ngữ | **CHƯA ĐẠT** | Tốt nhất 4/6 câu, chỉ có fixture en + vi |
| D5: độ trễ e2e < 1 s | **CHƯA ĐẠT** | Nhanh nhất 7 163 ms, RTF > 1 trên mọi câu |
| D3: unit test Android | **KHÔNG THỰC HIỆN ĐƯỢC** | Không có thư mục `android/app/src/test/` |
| D6: VAD cắt sai < 5 % | **CHƯA ĐO** | VAD trên máy là ngưỡng biên độ, không phải Silero |
| APK cài trên thiết bị thật | **CHƯA KIỂM CHỨNG** | Không có thiết bị kết nối lúc đóng gói (`adb devices` rỗng) |

## 6. Cách tái lập

```bash
cd engine && python -m livevoice_engine --host 127.0.0.1 --port 8765
# cửa sổ khác:
python -m tools.loopback_demo --source en --target vi \
  --wav-in test/fixtures/wav/en_01.wav --wav-out /tmp/out.wav --no-play
```

Số đo sẽ khác gói này nếu máy có nhiều RAM hơn hoặc có GPU — bản ghi ở đây là máy CPU, RAM trống ~1,3 GB.

## 7. Gói phát hành

Sinh bằng `python tools/package_demo.py` (script đọc file thật trên đĩa để tính kích thước và SHA-256, không chép tay):

```
dist/livevoice-demo-2.0.0.zip          10 190 026 B
dist/livevoice-demo-2.0.0/
├── LiveVoice-2.0.0-debug.apk          10 079 487 B   (debug, chưa ký phát hành)
├── livevoice-src-2.0.0.zip                60 file     (engine/ + tools/ + test/, kèm fixture WAV)
├── docs/                               USER-GUIDE, ARCHITECTURE, CONTRACT, QUALITY-REPORT, EVIDENCE
├── README.md
├── run-engine.bat / run-engine.sh      chạy engine, mặc định cổng 8765
└── SHA256SUMS.txt                      10 mục
```

Gói **không** chứa model/trọng số/cache — người nhận tự tải khi chạy lần đầu.

**Kiểm chứng gói (chạy trên chính file zip đã phát hành, không phải trên repo):**

```
$ sha256sum -c SHA256SUMS.txt
10/10 OK

$ unzip -q livevoice-src-2.0.0.zip && cd engine && python -m pytest tests -q
44 passed, 4 skipped
```

Lần đóng gói đầu tiên gói ra zip **không tự chạy được**: `engine/tests/test_e2e_loopback.py` import `tools.loopback_demo`, mà `tools/` không nằm trong gói nên pytest chết lúc collect. Đã sửa bằng cách đóng cả `tools/` và `test/` giữ nguyên đường dẫn repo. Lần thứ hai cũng lộ lỗi `write_text` trên Windows đổi `\n` thành `\r\n`, làm `sha256sum -c` trượt và `run-engine.sh` hỏng shebang — đã sửa bằng `newline=""`.
