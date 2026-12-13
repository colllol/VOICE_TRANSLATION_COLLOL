# Kiểm chứng trên thiết bị + độ trễ end-to-end (2026-12-13)

Mọi con số dưới đây là **[ĐO]** trên máy thật trong phiên này, trừ chỗ ghi rõ là **[ĐỌC CODE]**.
Không có số nào lấy lại từ tài liệu cũ mà không đo lại.

## Môi trường đo

| Thành phần | Giá trị |
|---|---|
| Điện thoại | Redmi K70 `23113RKC6C`, Android 16 (sdk 36), ADB wireless, APK debug của nhánh `voice-plugin-v2` |
| PC chạy engine | Intel i5-9400H (4 core / 8 luồng), IP LAN `192.168.0.53`, điện thoại `192.168.0.54` |
| Engine | `LV_SPEED_PROFILE=fast LV_WARMUP=1 LV_VAD_HANGOVER_MS=250 LV_VAD_PRE_ROLL_MS=200`, cổng 8765 |
| `/health` xác nhận | `asr=faster-whisper:base\|vi:diepho/PhoWhisper-base-ct2`, `nmt=opus-mt`, `tts=edge-tts`, `vad=silero-vad`, `budgetMs=900` |

## 1. `pipeline.load()` ra khỏi main thread — ĐẠT

Bắt đầu phiên on-device (chế độ "Trên máy này"), logcat:

```
I/LiveVoice/Svc: pipeline.load 599 ms trên lv-pipeline-load (main? false)
I/LiveVoice/Svc: bắt đầu thu local: 16000Hz mono, model cho 'en'
```

599 ms nằm ngoài main thread, AudioRecord mở sau đó ~76 ms, không có ANR, không có
`Choreographer: Skipped frames` nào trong cửa sổ đó.

Bấm Dừng trong lúc model còn đang nạp (hai lần `input tap` cách nhau 120 ms):

```
I/LiveVoice/Svc: nạp xong nhưng phiên đã dừng — đóng pipeline, không mở micro
```

Không có dòng `bắt đầu thu local` nào sau đó ⇒ pipeline được đóng và AudioRecord **không**
được mở. Đây chính là đường `sessionGen` mà T4 thêm vào `stopSession()`.

## 2. Đếm frame WS (T1) — ĐẠT

Chế độ "Qua server LAN" trỏ `192.168.0.53:8765`, nguồn `Tiếng Việt` → đích `English`:

```
I/LiveVoice/Ws: ws sent=500 dropped=0
```

500 frame × 20 ms = 10,0 s ⇒ đúng nhịp thời gian thực, 0 frame rơi. Trước đó
`GET /health` từ `192.168.0.54` trả `200` nên đường LAN PC ↔ điện thoại thông.

## 3. Pipeline on-device trên 3 fixture — ĐẠT nội dung, KHÔNG ĐẠT độ trễ

Chạy `LocalBenchActivity` (harness debug trong `android/app/src/debug`) với cả 3 file
trong `test/fixtures/wav`, model `phowhisper-base-q5_1`, `asr_fallback=false`:

| File | Utterance | ASR (ms) | MT (ms) | Nghe được | Dịch |
|---|---|---|---|---|---|
| `vi_01` | 3280 | 1766 | 1093 (nguội) | `xin chào bạn có nghe rõ tôi nói không.` | `Hello, do you hear me?` |
| `vi_02` | 3120 | 1862 | 154 | `cuộc họp đã được dời sang ba giờ chiều mai.` | `The meeting is scheduled for three o'clock tomorrow afternoon.` |
| `vi_03` | 3320 | 2061 | 121 | `vui lòng gửi cho tôi hoá đơn trước cuối tuần này.` | `Please send me a bill before the weekend.` |

Ba điểm đáng chú ý:

1. **Trên máy, `vi_01` đúng.** Bộ cắt câu on-device giữ cả câu thành **một** utterance
   3280 ms, nên không có chuyện cụm đầu bị cắt còn 1,00 s như trên engine PC. Lỗi
   `vi_01` là của `Segmenter` + Silero phía engine, không phải của model.
2. **ASR on-device 1,77–2,06 s** cho câu ~3,2 s — chậm hơn cả PC.
3. **MT sai từ chuyên ngành**: `hoá đơn` → `bill` thay vì `invoice`, `dời` → `scheduled for`.
   Đây là giới hạn của opus-mt/envit5, không phải lỗi đường ống.

## 4. Độ trễ end-to-end qua WS (engine PC) — KHÔNG ĐẠT 1000 ms

Đo bằng `test/quality/ws_latency_probe.py` (client gửi frame 640 B theo nhịp thật tới
`/ws/session`, rồi tách độ trễ thành ba phần đọc từ chính message của engine). `vi_02`,
ba lần chạy trên engine khởi động mới:

| Phần | Giá trị đo |
|---|---|
| VAD chốt câu (hangover 250 ms) | `tEndMs` phiên = 2760, client hết tiếng = 2870 |
| Giải mã ASR (`asrMs` trong `asr.final`) | **1630 – 1895 ms** |
| Dịch MT (`mtMs` trong `mt.final`) | **515 – 644 ms** |
| `asr.final` sau khi hết tiếng | **2207 – 2266 ms** |
| `mt.final` sau khi hết tiếng | **2775 – 2875 ms** |

### Sàn giải mã ASR trên CPU này

Ma trận trên cùng utterance `vi_02` (2,74 s), `PhoWhisper-base-ct2`, int8:

| `cpu_threads` | beam 1 | beam 2 |
|---|---|---|
| 0 (auto) | 1129 ms | 1122 ms |
| 4 | 1099 ms | 1140 ms |
| 6 | 1132 ms | 1167 ms |
| 8 | 1532 ms | 1120 ms |

Hai kết luận:

- **Beam 2 miễn phí** so với beam 1 (1122 vs 1129 ms) mà lại trả đúng `cuộc họp` thay vì
  `học` ⇒ giữ `LV_ASR_BEAM_VI=2`.
- **Sàn giải mã ~1,1 s** cho câu 2,74 s. Cộng 0,25 s hangover và ~0,5 s MT ⇒ sàn thực
  của `mt.final` là **~1,85 s**. Mục tiêu 1000 ms **không thể đạt** bằng đường
  faster-whisper trên CPU này, bất kể VAD hay transport.

### Một cái bẫy khi đo: chạy engine và benchmark cùng lúc

Cùng harness, cùng máy, cùng model:

| Điều kiện | `asrMs` đo được |
|---|---|
| Không có process torch thứ hai | 1075 – 1096 ms |
| Engine đang chạy song song (torch đã nạp) | 1777 – 1840 ms |

Hai process cùng nạp torch/ct2 tranh 4 core ⇒ chậm ~1,7 lần. Vì vậy con số 890–902 ms
ghi trong `test/quality/asr_phowhisper_small_vs_base.json` (và trong tài liệu) là **đo
trên máy nhàn rỗi, không tái lập được khi engine đang chạy** — chỉ số WER trong file đó
còn dùng được, cột `asrMs` thì không nên trích như một hằng số.

## 5. Việc còn lại

1. **Mục tiêu ≤1000 ms chưa đạt và không đạt được bằng cấu hình hiện tại.** Muốn đạt phải
   đổi đường: giải mã streaming (chốt câu sớm, decode theo cửa sổ trượt), hoặc model nhỏ
   hơn nhiều, hoặc tăng tốc phần cứng. Không phải chỉnh tham số.
2. **Chất lượng đã đạt trên bộ 3 câu**: on-device cả 3 câu đúng nội dung; PC engine đúng
   2/3, sai `vi_01` vì VAD cắt cụm 1,00 s. Sửa VAD/hallucination là việc thật, độc lập
   với độ trễ.
3. **MT từ chuyên ngành** (`hoá đơn` → `invoice`) cần glossary, đã có cơ chế `glossary`
   trong app nhưng bộ mặc định chưa phủ từ này.
4. **T5 (Shizuku `REMOTE_SUBMIX`)** vẫn trống.