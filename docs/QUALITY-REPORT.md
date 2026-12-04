# BÁO CÁO CHẤT LƯỢNG — LiveVoice v2

Cập nhật: 2026-11-26 · Branch: `voice-plugin-v2` · Harness: `test/quality/eval_quality.py`

> **Mọi số dưới đây do chạy thật** `eval_quality.py` trên 6 fixture WAV
> (`test/fixtures/wav/`), CPU 8 core không GPU, Python 3.14, RAM 8 GB.
> Không có số nào được suy diễn từ việc build xanh.

Lệnh tái lập (cấu hình engine mặc định):

    python test/quality/eval_quality.py --asr-model small --asr-beam 1 --mt both

Kết quả JSON thô: `test/quality/eval_quality.json` (không commit — cục bộ mỗi lần chạy).

## 0. Cấu hình đo

| Thành phần | Cấu hình | Ghi chú |
|---|---|---|
| ASR | faster-whisper `small`, int8, `beam_size=1` | **khớp mặc định engine** (`LV_ASR_MODEL=small`) |
| MT | OPUS-MT `Helsinki-NLP/opus-mt-{en-vi,vi-en}`, greedy | mặc định engine (`LV_MT=auto`) |
| MT (so sánh) | NLLB-200 distilled-600M, greedy | bật bằng `LV_MT=nllb` |
| TTS | không đo ở đây | — |

> **Sửa lỗi phương pháp:** bản báo cáo trước đo ASR tier `base` trong khi engine mặc định
> `small` — harness đang chấm một cấu hình sản phẩm không dùng. Đã sửa mặc định harness
> thành `small` và thêm cờ `--asr-model/--asr-beam/--mt/--out`.

---

## 1. ASR — WER (ngưỡng ≤ 0,20)

| Câu | Ngôn ngữ | WER | S/D/I | KQ | Độ trễ |
|---|---|---|---|---|---|
| en_01 | en | **0,000** | 0/0/0 | ✅ | 3133 ms |
| en_02 | en | **0,091** | 1/0/0 | ✅ | 2864 ms |
| en_03 | en | **0,000** | 0/0/0 | ✅ | 2781 ms |
| vi_01 | vi | **0,000** | 0/0/0 | ✅ | 3888 ms |
| vi_02 | vi | **0,300** | 3/0/0 | ❌ | 3029 ms |
| vi_03 | vi | **0,091** | 1/0/0 | ✅ | 3735 ms |

- **WER trung bình 0,080 · đạt 5/6 (83 %)** — vượt ngưỡng 80 % *trên tập hiện có*.
- So với `base` (báo cáo trước): trung bình **0,150 → 0,080**, câu tệ nhất
  **vi_02 0,70 → 0,30**. Tiếng Việt `vi_01` cũng sạch lỗi ("tui"→"tôi" đã hết).
- `vi_02` vẫn sai: hyp "Cuộc **hợp** đã được **giờ** sang 3 giờ chiều mai" — nhầm
  "họp"→"hợp", mất động từ "dời". Giới hạn của model `small` với câu tiếng Việt có số +
  thời gian, không phải lỗi tiền xử lý.
- en_02 xuất hiện 1 lỗi nhỏ ("three"→"3") do `small` chuẩn hoá số còn `base` thì không —
  **đánh đổi**, không phải cải thiện thuần.

## 2. MT — OPUS-MT (mặc định engine)

Hai thước đo bổ sung nhau: **chrF++ (tham chiếu)** đo bề mặt, **adequacy (round-trip)**
đo bảo toàn ý nghĩa.

| Câu | Hướng | chrF++ | Adequacy | Bản dịch máy | Độ trễ |
|---|---|---|---|---|---|
| en_01 | en→vi | 0,377 ❌ | 0,231 ❌ | "Xin chào, anh nghe rõ chưa?" | 3809 ms¹ |
| en_02 | en→vi | 0,410 ❌ | 0,245 ❌ | "Cuộc họp đã được chuyển đến 3 giờ trưa." | 416 ms |
| en_03 | en→vi | 0,401 ❌ | **0,489** ✅ | "Làm ơn gửi hóa đơn cho tôi trước khi kết thúc tuần này." | 471 ms |
| vi_01 | vi→en | **0,662** ✅ | **0,519** ✅ | "Hello, can you hear me?" | 285 ms |
| vi_02 | vi→en | **0,670** ✅ | 0,395 ❌ | "The meeting is scheduled for three o'clock tomorrow afternoon." | 353 ms |
| vi_03 | vi→en | 0,369 ❌ | **0,570** ✅ | "Send me a bill by the end of the week, please." | 348 ms |

¹ gồm nạp model lần đầu; trạng thái ổn định ~350 ms/câu.

- **chrF++ trung bình 0,482 · đạt 2/6 (33 %).**
- **Adequacy trung bình 0,408 · đạt 3/6 (50 %).**

### Vì sao cần hai thước đo

chrF++ một chiều **xếp hạng sai**: en_03 (dịch **đúng nghĩa**, chỉ khác từ vựng
"Làm ơn…khi kết thúc" vs "Vui lòng…trước cuối") chỉ được **0,401**, còn en_02
(dịch **sai nghĩa** — mất "tomorrow", "chiều"→"trưa") được **0,410** — câu sai bị chấm
cao hơn câu đúng.

Adequacy round-trip sửa đúng điểm này: en_02 tụt còn **0,245** (dịch ngược ra
"The meeting was delivered to 3:00."), trong khi en_03 giữ **0,489**.

## 3. MT — NLLB-200 600M (phương án chất lượng cao)

| Câu | Hướng | chrF++ | Adequacy | Bản dịch máy | Độ trễ |
|---|---|---|---|---|---|
| en_01 | en→vi | 0,382 ❌ | 0,334 ❌ | "Chào, anh có nghe tôi rõ không?" | 7574 ms¹ |
| en_02 | en→vi | **0,564** ✅ | **0,749** ✅ | "Cuộc họp đã được chuyển đến 3 giờ chiều ngày mai." | 2695 ms |
| en_03 | en→vi | **0,572** ✅ | **0,529** ✅ | "Xin hãy gửi hóa đơn cho tôi trước cuối tuần này." | 2952 ms |
| vi_01 | vi→en | 0,322 ❌ | 0,316 ❌ | "Hi, did you hear me?" | 2230 ms |
| vi_02 | vi→en | **0,875** ✅ | **0,459** ✅ | "The meeting has been postponed to three o'clock tomorrow afternoon." | 3581 ms |
| vi_03 | vi→en | **0,695** ✅ | **0,522** ✅ | "Please send me the bill by the end of this week." | 2794 ms |

¹ gồm nạp model lần đầu.

- **chrF++ trung bình 0,569 · đạt 4/6 (67 %)** — gấp đôi OPUS.
- **Adequacy trung bình 0,485 · đạt 4/6 (67 %).**
- en_02 chuyển từ **sai nghĩa** (OPUS: "3 giờ trưa", mất "tomorrow") sang **đúng**
  ("3 giờ chiều ngày mai"). Đây là cải thiện thật về nghĩa, không phải trùng từ.

## 4. A/B từng đòn bẩy — cái gì thật sự dịch chuyển số

### ASR

| Cấu hình | WER TB | Câu tệ nhất | Đạt (≤0,20) | Độ trễ/câu |
|---|---|---|---|---|
| `base`, beam 1 | 0,150 | vi_02 = 0,70 | 5/6 | ~1000 ms |
| `small`, beam 1 | **0,080** | vi_02 = 0,30 | 5/6 | ~3300 ms |
| `small`, beam 5 | 0,080 | vi_02 = 0,30 | 5/6 | 2900–3300 ms |

**Kết luận:** nâng tier là đòn bẩy thật (−47 % WER). `beam_size` **không thêm gì** khi đã
lên `small` — cùng 0,080 nhưng chậm hơn. **% đạt không đổi** vì ngưỡng 0,20 nằm giữa
0,30 và 0,70.

### MT

| Cấu hình | chrF++ | Adequacy | Đạt chrF/adq | Độ trễ/câu |
|---|---|---|---|---|
| OPUS greedy | 0,482 | 0,408 | 2/6 · 3/6 | ~350 ms |
| OPUS beam 4 | 0,476 | 0,403 | 2/6 · 3/6 | 380–460 ms |
| NLLB beam 4 | 0,543 | 0,501 | 4/6 · 4/6 | 3600–11300 ms |
| NLLB greedy | **0,569** | **0,485** | 4/6 · 4/6 | 1600–7300 ms |
| NLLB greedy, 8 luồng | 0,569 | 0,485 | 4/6 · 4/6 | 1600–7300 ms |

**Kết luận:**

1. **Beam search không sửa được chất lượng model.** Với OPUS, beam 4 còn *tệ hơn* greedy
   (0,476 < 0,482). Với NLLB, greedy vừa nhanh hơn vừa điểm cao hơn beam 4.
2. **Đổi model là đòn bẩy thật**: nhân đôi số câu đạt MT (2/6→4/6, 3/6→4/6).
3. **Tăng luồng torch 4→8 không cải thiện gì** trên CPU 8 core.
4. **Mọi cải thiện chất lượng đều mua bằng độ trễ** — xem mục 6.

### Model mạnh ở hai chiều ngược nhau

| Hướng | OPUS | NLLB |
|---|---|---|
| en→vi chrF++ đạt | 0/3 | **2/3** |
| en→vi adequacy đạt | 1/3 | **2/3** (3/3 với beam 4) |
| vi→en chrF++ đạt | **2/3** | 2/3 |
| vi→en adequacy đạt | **2/3** | 1/3 |

Chọn model **theo hướng** (en→vi dùng NLLB, vi→en dùng OPUS) cho 4/6 chrF++ và
**5/6 adequacy**. **Chưa đưa vào sản phẩm:** kết luận dựa trên 3+3 câu, quá ít để đặt làm
mặc định; cần bộ test lớn hơn.

## 5. Đối chiếu với DoD D4

D4: *"≥ 80 % câu đạt trên bộ 6 ngôn ngữ (WER + adequacy ≥ 3/5)"*.

| Hạng mục | Kết quả thật | Ngưỡng | Trạng thái |
|---|---|---|---|
| WER (ASR) | 83 % (5/6) | ≥ 80 % | ✅ *trên tập en+vi hiện có* |
| chrF++ (MT, OPUS) | 33 % (2/6) | ≥ 80 % | ❌ |
| Adequacy (MT, OPUS) | 50 % (3/6) | ≥ 80 % | ❌ |
| chrF++ (MT, NLLB) | 67 % (4/6) | ≥ 80 % | ❌ |
| Adequacy (MT, NLLB) | 67 % (4/6) | ≥ 80 % | ❌ |
| Độ phủ ngôn ngữ | 6 (vi, en, zh, ja, ko, de) — hạ tầng + corpus | 6 | ⚠️ chưa có số đo runtime cho 4 ngôn ngữ mới |

> **D4 CHƯA ĐẠT.** Ba lý do độc lập:
> 1. **Adequacy MT cao nhất mới 67 %** (NLLB) — dưới 80 %. OPUS mặc định chỉ 50 %.
> 2. Hạ tầng/corpus đã phủ 6 ngôn ngữ, nhưng **chưa chạy số đo runtime** cho zh/ja/ko/de
>    vì môi trường chưa có đủ extras/model; không được suy diễn từ việc có mã nguồn.
> 3. **"adequacy ≥ 3/5" trong D4 là thang điểm người chấm.** Con số adequacy trong báo
>    cáo này là **proxy tự động** (round-trip chrF++), không thay thế người chấm; chưa có
>    người chấm đối chứng nên chưa thể kết luận đạt tiêu chí này. Xem hướng dẫn tái lập ở
>    [`docs/LANGUAGES.md`](LANGUAGES.md).

## 6. Đánh đổi độ trễ — cải thiện chất lượng không miễn phí

| Cấu hình | Chất lượng (WER / chrF++) | Độ trễ/câu | D5 (< 1 s) |
|---|---|---|---|
| `base` + OPUS | 0,150 / 0,482 | ~1,0–1,3 s | ❌ (đã vượt từ trước) |
| `small` + OPUS | **0,080** / 0,482 | ~3,3 s + 0,35 s | ❌ |
| `small` + NLLB | 0,080 / **0,569** | ~3,3 s + 3,6 s | ❌ rất xa |

> Cải thiện chất lượng trong báo cáo này **được mua bằng độ trễ**, không phải miễn phí.
> Cả ba cấu hình đều vượt ngân sách 900 ms của D5. Muốn đạt đồng thời chất lượng và độ
> trễ cần một trong: GPU, ASR streaming (chunk ngắn), hoặc model MT lượng tử hoá/ONNX.

## 7. Khoảng trống & hướng khắc phục

1. **ASR tiếng Việt**: `small` vẫn sai `vi_02` (0,30). Cần `medium`/`large` hoặc model
   fine-tune tiếng Việt; `medium` **chưa có trong cache và không tải được** — máy này
   không có đường mạng tới HuggingFace (API trả `Invalid username or password`).
2. **MT en→vi**: NLLB sửa được lỗi nghĩa nặng nhất (en_02) nhưng chậm 2,2–7,6 s/câu.
   Cần lượng tử hoá int8/ONNX để dùng được.
3. **Bộ test quá nhỏ**: 6 câu, 1 tham chiếu/câu. chrF++ một tham chiếu ở n=1 rất nhiễu —
   en_01 và vi_03 bị phạt dù là bản dịch hợp lệ. Cần ≥ 20 câu/ngôn ngữ và nhiều tham chiếu.
4. **Người chấm adequacy**: D4 yêu cầu thang 3/5 do người chấm; harness chỉ khoanh vùng
   câu cần soi. Cần bảng chấm tay cho 6 câu này.
5. **Bộ 6 ngôn ngữ**: bổ sung fixture cho 4 ngôn ngữ còn lại.
6. **Nợ kỹ thuật đã xử lý**: cảnh báo `max_length` vs `max_new_tokens` đã tắt ở **cả**
   `opus_mt.py` và `nllb.py` (cùng một lớp lỗi).

## 8. Phương pháp đo

- **WER**: `(sub + del + ins) / len(ref)`, DP Levenshtein; chuẩn hoá lowercase + bỏ dấu
  câu, giữ dấu tiếng Việt.
- **chrF++**: char n-gram 1..6 + word n-gram 1..2 (8 bậc), beta = 2; lấy trung bình
  precision & recall trên các bậc hiệu dụng rồi mới tính F; char n-gram bỏ khoảng trắng,
  word n-gram tách dấu câu. Cài bằng Python thuần, **đã đối chiếu khớp sacrebleu 2.6.0
  tuyệt đối (gap 0,0000)**.
- **Adequacy**: chrF++ giữa câu gốc và bản dịch ngược (round-trip) qua cùng model. Là
  **proxy**, có âm tính giả khi model dịch ngược diễn đạt khác (ví dụ vi_02 của OPUS:
  bản dịch xuôi đúng nghĩa nhưng round-trip mất "mai").
