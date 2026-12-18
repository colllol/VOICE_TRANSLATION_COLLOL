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
`/ws/session`, rồi tách độ trễ thành ba phần đọc từ chính message của engine). Đo lại sau
khi dừng hẳn engine cũ đang chiếm cổng 8765 — **chỉ đúng một process** nghe cổng, cấu hình
mặc định (`hangover 400`, `pre-roll 200`), profile `fast`:

| File | `asr.final` sau hết tiếng | `asrMs` | `mt.final` sau hết tiếng | `mtMs` |
|---|---|---|---|---|
| `vi_01` | 1371 ms | 873 ms | 1624 ms | 244 ms |
| `vi_02` | 1389 ms | 878 ms | 1641 ms | 241 ms |
| `vi_03` | 1449 ms | 931 ms | 1805 ms | 354 ms |

Bản đo đầu tiên của phiên (`hangover 250`, `asrMs` 1630–1895, `mt.final` 2775–2875) là
**số sai do cách đo**: một engine cũ từ trước vẫn giữ cổng 8765, nên hai process torch
cùng tranh 4 core. Ngoài ra hangover 250 cũng là nguyên nhân khiến `vi_01` bị chặt thành
hai cụm và whisper bịa `tranh chào và hẹn gặp lại.` — ở mặc định 400, câu đó thành **một**
cụm và hết bịa đuôi (xem §5).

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

## 5. VAD — nguyên nhân `vi_01` sai, đã xác định bằng quét tham số

Quét offline bằng `test/quality/vad_sweep.py` (cùng 3 fixture, `LV_SPEED_PROFILE=fast`,
chỉ đổi tham số VAD):

| Hangover | Số cụm `vi_01` | Chữ đầu tiên |
|---|---|---|
| 250 ms | **2** (`[40,1040]` + `[1040,2900]`) | `tranh chào và hẹn gặp lại.` (bịa đuôi) |
| 400 ms (mặc định) | **1** (`[40,3060]`) | `thinh chào bạn có nghe rõ tôi nói không.` |
| 500 / 600 ms | 1, chữ không đổi so với 400 | chỉ tốn thêm độ trễ |

⇒ Lỗi `vi_01` là do **tôi đặt `LV_VAD_HANGOVER_MS=250` khi đo**, không phải do model và
không cần sửa VAD: mặc định 400 ms đã gộp cụm và hết bịa. Kiểm chứng lại qua WS ở mặc
định (§4): đúng một cụm.

Kiểm chứng trên giọng người thật (`test/quality/vad_preroll_vivos.py`, 40 câu VIVOS có
ref, hangover 400, pre-roll 200): **WER 0,1362 (67/492 từ), 0/40 câu bị tách**. VAD không
cắt câu thật.

Thử đổi pre-roll trên 8 câu VIVOS: 100 / 200 / 300 ms đều WER 0,1020, riêng 140 ms là
0,1122. `vi_01` (TTS) thì 100–140 ms ra đúng `xin chào`, 200 ms ra `thinh chào` — nhưng đó
là artifact của giọng TTS, không tái lập trên giọng thật ⇒ **giữ pre-roll 200 ms**, không
đổi mặc định theo 3 câu TTS.

Đã thêm knob `LV_VAD_SHORT_BOOST_MS` (mặc định **0**) trong `Segmenter` để chờ lâu hơn ở
cụm ngắn khi người nói ngắt hơi giữa câu. Bật 600 ms làm 3 câu của WAV demo gộp thành 1
cụm (`test_e2e_loopback::test_multiple_utterances` không còn đủ 2 cụm) — giá phải trả là
độ trễ bản dịch, nên để tắt và chỉ bật khi có bằng chứng người nói ngắt hơi dài.

## 6. Việc còn lại

1. **Mục tiêu ≤1000 ms chưa đạt và không đạt được bằng cấu hình hiện tại.** Muốn đạt phải
   đổi đường: giải mã streaming (chốt câu sớm, decode theo cửa sổ trượt), hoặc model nhỏ
   hơn nhiều, hoặc tăng tốc phần cứng. Không phải chỉnh tham số.
2. **Chất lượng 3 câu**: PC engine ở mặc định ra đúng nội dung cả 3 (`vi_01` còn sai một
   chữ đầu: `thinh` thay vì `xin` — artifact giọng TTS, xem §5). Trên máy cũng cả 3 đúng.
3. **MT từ chuyên ngành** (`hoá đơn` → `invoice`): app Android đã có `Glossary.kt` /
   `GlossaryStore.kt`, engine Python thì **chưa** có glossary ⇒ cần thêm lớp thay thế
   trước khi dịch nếu muốn cố định thuật ngữ.
4. **`thinh chào` → `Shut up.`**: một chữ ASR sai đầu câu làm MT đổi hẳn nghĩa. Không có
   cách chặn rẻ bằng từ điển; hướng đúng là lọc theo `avg_logprob` của whisper (chưa làm)
   hoặc chấp nhận và ghi rõ giới hạn.
5. **T5 (Shizuku `REMOTE_SUBMIX`)** vẫn trống.