# Kế hoạch nâng độ chính xác — chuẩn hoá các phương án tối ưu `[LV-Q1]`

Tài liệu này chốt lại **toàn bộ phương án nâng tỉ lệ** của LiveVoice 2.0 sau khi khảo sát
repo tham chiếu `wquguru/cicada`, xếp theo ROI và gắn nhãn rõ **đã đo** hay **chưa kiểm chứng**.
Mọi số liệu dưới đây lấy từ máy thật, có artifact kèm theo.

---

## TL;DR

1. **Đột phá không nằm ở kiến trúc, mà ở việc chọn sai model ASR tiếng Việt.**
   Trên giọng người thật (VIVOS test, 40 câu / 492 âm tiết), `whisper-base` đa ngữ sai **30,28 %**;
   `PhoWhisper-base` — bản fine-tune 844 giờ tiếng Việt, **cùng 59,7 MB, cùng runtime whisper.cpp** —
   sai **9,96 %**. Đổi file model, không đổi một dòng code.
2. **Thang đo cũ của chúng ta bị nhiễm độc**: fixture trong `test/fixtures` là audio **tổng hợp (TTS)**.
   Trên đó PhoWhisper còn *tệ hơn* whisper-base, tức bộ fixture đang che mất cải thiện 3 lần.
   Từ nay fixture TTS chỉ dùng smoke test, **không dùng để công bố %**.
3. Các ý tưởng lấy từ cicada (playback capture, tách người nói, sửa lỗi từ đồng âm) đều **hợp lệ và
   đáng làm**, nhưng chúng nâng *trải nghiệm*, không nâng *tỉ lệ nhận dạng*. Riêng phần ASR,
   cicada chạy trên cloud nên **không có gì để học** — README Android của họ ghi rõ bản đầu
   *không* làm nhận dạng offline.

---

## 1. Bằng chứng: đổi model tiếng Việt (đã đo, nguồn desktop)

Bộ đo: VIVOS `test`, 40 câu đọc thật, transcript tham chiếu lấy từ dataset.
WER mức âm tiết (tiếng Việt tách âm tiết bằng dấu cách nên trùng WER chuẩn của VIVOS).

| Model | Dung lượng | Lỗi / tham chiếu | **WER** |
|---|---|---|---|
| `ggml-base-q5_1.bin` (whisper đa ngữ) | 59,7 MB | 149 / 492 | **30,28 %** |
| `ggml-PhoWhisper-base-q5_1.bin` (fine-tune VI) | 59,7 MB | 49 / 492 | **9,96 %** |

Ví dụ điển hình (cùng một file):

| File | Tham chiếu | whisper-base | PhoWhisper-base |
|---|---|---|---|
| `v028` | Quản lý nhà nước về giao thông vận tải đô thị | "Còn lấy nhận nước về do thông bận tại đô thị." (54,5 %) | đúng |
| `v039` | Những sản phẩm giúp nở ngực và tan mỡ cấp tốc. Ảnh Yến Trinh | "…nở ngược và tan mở cấp tâm anh hền đến i" (57,1 %) | "…tan mở cấp tấp ảnh hưởng đến" (28,6 %) |
| `v017` | Hoa phượng vẫn nở đỏ trời trong tiếng ve xao xác khôn nguôi | – | "hoa vượng vẫn nở trời … sào sát" (30,8 %) |

Lỗi còn lại của PhoWhisper là **lỗi đồng âm gần** ("hài dung tục" → "hại dùng tục",
"xao xác" → "sào sát"), đúng loại lỗi mà bước sửa hậu kỳ (P4) nhắm tới — không phải lỗi mất chữ.

Tái lập: `python scripts/vivos_ab.py --model-a …/ggml-base-q5_1.bin --model-b …/ggml-PhoWhisper-base-q5_1.bin`
→ `test/quality/asr_vivos_ab.json`.

## 2. Tốc độ sau khi đổi (đã đo, nguồn device)

Cùng thiết bị `23113RKC6C` (8 luồng, `threads=4`), cùng 7 wav:

| Model | Load | RTF ngắn TB | RTF câu 27,8 s |
|---|---|---|---|
| `ggml-base-q5_1.bin` | 145 ms | 0,697 (có 1 outlier 1,154) | **0,072** |
| `ggml-PhoWhisper-base-q5_1.bin` | 147 ms | **0,614** | 0,224 |

Câu ngắn: PhoWhisper **không chậm hơn**, thậm chí nhỉnh hơn. Câu dài 27,8 s thì chậm gấp 3 —
nhưng file đó là **một câu TTS lặp 8 lần**, PhoWhisper rơi vào vòng lặp giải mã
("lúc đầu tiên" × 8) nên sinh token nhiều hơn hẳn. Đây là hành vi giải mã trên audio dị dạng,
**chưa kết luận** là chi phí kiến trúc; cần đo lại trên audio nói liên tục thật.

Artifact: `test/quality/asr_phowhisper_vs_base_vi.json`.

## 3. Vì sao fixture TTS không dùng để công bố (đã đo)

Chạy đúng 7 fixture cũ với PhoWhisper (f16, `language=vi`), chấm trên REF trong `make_fixtures.py`:

| Model | Lỗi / tham chiếu (chỉ 3 câu VI) | **WER VI** |
|---|---|---|
| `ggml-small-q5_1.bin` | 4 / 30 | **13,33 %** |
| `ggml-base-q5_1.bin` | 10 / 30 | **33,33 %** |
| `ggml-PhoWhisper-base.bin` (f16) | 23 / 30 | **76,67 %** |

Từng câu:

| File | whisper-base | PhoWhisper |
|---|---|---|
| `vi_01` | 0,111 — "…nghe rõ **tui** nói không?" | 0,222 — "**óng** thân chào bạn…" |
| `vi_02` | 0,700 — "Cục học đã được dựa săng 3 giờ chụm ai." | **1,000** — "blue moon ngồi thôi." |
| `vi_03` | 0,182 — "…trước cuối **tượng** này." | **1,000** — "blue thảm tải từ trên sân khấu trước khi tới trận đấu." |

Kết luận: audio TTS đẩy model fine-tune giọng thật ra khỏi miền phân bố, sinh ảo giác
("blue moon"). **Fixture TTS không đại diện cho người dùng thật** và không được là cổng chất lượng.
Giữ lại làm smoke test (model load được, không crash), đúng vai.

> Đính chính số cũ: con số OD-5 "WER corpus 0,169 (10/59)" là **gộp cả câu tiếng Anh** (base đúng
> tuyệt đối 3/3 câu EN, 0 lỗi) với 3 câu VI. Tách riêng tiếng Việt, `base` là **33,33 %** — đúng
> như bảng trên. Số gộp che mất việc tiếng Việt yếu hơn nhiều so với cảm nhận ban đầu.

## 4. Danh sách phương án, xếp theo ROI

| Mã | Phương án | Nâng cái gì | Chi phí | Trạng thái |
|---|---|---|---|---|
| **P0** | Đổi model VI sang `PhoWhisper-base q5_1` | WER 30,3 % → **10,0 %** | 1 file model, 0 dòng code | **đã làm** — device **10,16 %** |
| **P1** | Định tuyến ngôn ngữ: EN dùng `whisper-base`, VI dùng PhoWhisper | giữ chất lượng EN, không mất gì | ~30 dòng + LID | **đã làm** — `AsrModels` + bench device |
| **P2** | Bộ test chuẩn hoá (VIVOS + bộ nói tự nhiên) | biết mình đang ở đâu | script đã có | **đã có** |
| **P3** | Hai đường: `base` live + `small`/PhoWhisper-small chốt câu nền | WER cuối thấp hơn nữa | RTF ~2,4 pass 2 | đã đo tốc độ |
| **P4** | Sửa hậu kỳ: word-list + đồng âm + sửa cả phiên | dứt điểm lỗi "hài dung tục" | thấp | lấy từ cicada |
| **P5** | `AudioPlaybackCapture` (Android 10+) | dịch được audio app khác, không chỉ micro | trung bình | lấy từ cicada |
| **P6** | Tách người nói on-device (voiceprint) | nhãn người nói trong bản ghi | trung bình | lấy từ cicada |

### P0 — đổi model (làm ngay)
Thay `ggml-base-q5_1.bin` bằng `ggml-PhoWhisper-base-q5_1.bin` cho nhánh tiếng Việt.
Dung lượng, RAM, thời gian load, RTF câu ngắn **không đổi**. Không ảnh hưởng contract `WS v1`
vì đây là đường on-device; nếu sau này có server LAN thì hai bên phải cùng model để kết quả khớp.

### P1 — định tuyến ngôn ngữ
PhoWhisper chỉ giỏi tiếng Việt; đưa tiếng Anh vào nó sẽ hỏng (xem `en_01..03` ở mục 3 — ra tiếng Việt
rác). Cần biết ngôn ngữ **trước** khi chọn model: dùng LID nhẹ (whisper-base encoder một lượt,
hoặc cờ `language` người dùng chọn). Với chế độ "tự động", LID sai một lần là cả câu hỏng —
phải có đường lùi: chạy cả hai, chọn theo xác suất, hoặc cho người dùng gạt tay.

#### P0+P1 đã triển khai tới đâu (2026-11-29)

Đã có trong repo:

- `android/app/src/main/java/com/livevoice/app/asr/AsrModels.kt` — danh mục model + quy tắc
  chọn theo ngôn ngữ (`primaryFor("vi") = PhoWhisper-base-q5_1`, các ngôn ngữ khác
  `whisper-base-q5_1`), thuần Kotlin nên test được trên JVM. `AsrModelsTest` **10/10**.
- `whisper_jni.cpp` đặt `no_timestamps = true` — đây là lỗi thật đã tìm ra: bật timestamp làm
  model chèn token rác vào đầu mỗi câu trên audio cắt sát tiếng nói. Bằng chứng sạch là A/B
  desktop cùng model/cùng 40 file, cùng thang chấm: **16,06 % → 9,96 %**. Trên máy, bản đã sửa
  chấm **10,16 %** (50/492, thang giữ dấu), tức parity với desktop. Xem
  `docs/ONDEVICE-BENCH.md` §9 — kể cả mục §9.3 về sự cố hai thang chấm.
- Harness debug `runAuto` + `scripts/asr_bench.sh` đo được cả đường tự chọn model trên máy:
  EN → `ggml-base-q5_1.bin`, VI → `ggml-PhoWhisper-base-q5_1.bin`, không rơi về fallback.

**Chưa làm, và đây là giới hạn thật:** pipeline chạy thật của app **vẫn stream PCM lên `WS v1`**,
chưa có đường ASR on-device trong `TranslationService`. Nối `AsrModels` vào pipeline nghĩa là
dựng `LocalTransport` (hạng mục OD-5 trong `docs/PLAN-ONDEVICE.md`), chưa tồn tại. Vì vậy P0/P1
hiện mới có tác dụng trong harness đo và trong danh mục model, **chưa** tác động bản chạy thật.

### P2 — thang đo
- **Gate A (chính)**: VIVOS test, N ≥ 100 câu, WER âm tiết. Có script, có tham chiếu, tái lập được.
- **Gate B (bổ sung)**: bộ **nói tự nhiên** (hội thoại, có ngập ngừng, ồn) — **chưa có**. Đây là
  khoảng trống lớn nhất: VIVOS là giọng đọc chuẩn, người dùng thật sẽ khó hơn nhiều.
- **Gate C (smoke)**: fixture TTS — chỉ kiểm tra không crash.

### P3 — hai đường
Giữ nguyên kết luận OD-5: `base` cho live (RTF < 1), model lớn chạy nền chốt câu.
Với PhoWhisper, đường nền nên là **PhoWhisper-small** (244M, WER VIVOS công bố 6,33 %),
chưa đo trên máy — cần một lượt bench như đã làm với `small`.

### P4 — sửa hậu kỳ (ý hay nhất từ cicada)
Cicada sửa tên riêng/thuật ngữ bằng: (a) danh sách từ dán trước, (b) hỏi lại một lần khi gặp tên lạ,
(c) sau buổi họp thì sửa hàng loạt một từ trên toàn phiên, có undo.
Với ta, chi phí thấp và đánh trực diện vào 10 % lỗi còn lại — vốn là lỗi đồng âm, không phải mất chữ.

### P5 — `AudioPlaybackCapture`
Cho phép dịch audio của app khác (YouTube, podcast, họp online) thay vì chỉ micro.
Android 10+ hạn chế: app nguồn phải cho phép capture, và **cuộc gọi/họp bị chặn** — cicada cũng
ghi đúng hạn chế này. Vẫn mở rộng được kịch bản "phụ đề video", và chất lượng audio sạch hơn micro.

### P6 — tách người nói
Cicada dùng voiceprint 13 MB chạy on-device. Ta chưa có. Chỉ đáng làm khi đã có bản ghi nhiều người;
không cải thiện WER.

## 5. Ngưỡng công bố theo tier (đề xuất, có điều kiện)

| Hạng mục | Ngưỡng | Cơ sở |
|---|---|---|
| voice→text, **tiếng Việt, giọng đọc sạch** | **≥ 90 %** (WER ≤ 10 %) | đo được 90,04 % trên VIVOS 40 câu |
| voice→text, **tiếng Anh** | ≥ 90 % | whisper-base trên fixture EN đúng 100 % (mẫu nhỏ) |
| voice→text, **nói tự nhiên / có ồn** | **chưa công bố** | chưa có bộ test |
| dịch VI↔EN | chrF++ **78,55** (host, OD-3) | `test/quality/mt_parity.json` |
| RTF live (câu ngắn) | **< 1** trên thiết bị tier trung bình | 0,614 trên Redmi K70 |

Ngưỡng "≥ 95 %" vẫn **không công bố**: 9,96 % WER trên 40 câu giọng đọc là 90 %, và giọng đọc
không phải giọng người dùng trong cuộc họp.

## 6. Chưa kiểm chứng / rủi ro

- VIVOS là **giọng đọc theo prompt**, không có ngập ngừng, không ồn. Số 10 % là **cận trên lạc quan**.
- Chưa đo `PhoWhisper-small` / `-medium` trên máy: có thể đẩy WER xuống 6–7 % nhưng RTF tăng.
- Chưa giải thích dứt điểm RTF 0,224 trên file lặp 8 lần (nghi vòng lặp giải mã).
- Chưa có máy thứ hai để điền bảng tier theo SoC (Qualcomm/MediaTek/Exynos).
- Bản convert ggml của PhoWhisper do cộng đồng làm (`dongxiat/ggml-PhoWhisper-base`, apache-2.0);
  model gốc `vinai/PhoWhisper-base` là **BSD-3-Clause**, cần giữ attribution khi phát hành.
- Chưa đo tổ hợp ASR+MT end-to-end (WER 10 % × chrF++ 78,55 không nhân trực tiếp được).

## 7. Thứ tự thực hiện đề xuất

1. **P0 + P1** — đổi model VI, định tuyến ngôn ngữ. Đây là 3× cải thiện gần như miễn phí.
2. **P2** — dựng Gate A ≥ 100 câu + tìm/ghi bộ nói tự nhiên. Không có bộ này thì mọi con số sau
   đều không kiểm chứng được.
3. **P3** — bench PhoWhisper-small, quyết định có bật đường nền không.
4. **P4** — sửa hậu kỳ bằng word-list.
5. **P5/P6** — mở rộng kịch bản, sau khi chất lượng lõi đã chốt.
