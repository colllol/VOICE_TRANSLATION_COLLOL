# BÁO CÁO CHẤT LƯỢNG — LiveVoice v2

Cập nhật: 2026-11-26 · Branch: `voice-plugin-v2` · Harness: `test/quality/eval_quality.py`

> **Mọi số dưới đây do chạy thật** `eval_quality.py` trên 6 fixture WAV
> (`test/fixtures/wav/`), môi trường CPU, Python 3.14, không GPU.
> Không có số nào được suy diễn từ việc build xanh.

Lệnh tái lập::

    python test/quality/eval_quality.py

Kết quả JSON thô: `test/quality/eval_quality.json` (không commit — cục bộ mỗi lần chạy).

---

## 1. ASR — Faster-Whisper `base` int8 (WER ≤ 0,20)

| Câu | Ngôn ngữ | WER | S/D/I | Tham chiếu / Giả thuyết | KQ |
|---|---|---|---|---|---|
| en_01 | en | **0,000** | 0/0/0 | "Hello, can you hear me clearly now?" | ✅ |
| en_02 | en | **0,000** | 0/0/0 | "The meeting has been moved to three o'clock tomorrow afternoon." | ✅ |
| en_03 | en | **0,000** | 0/0/0 | "Please send me the invoice before the end of this week." | ✅ |
| vi_01 | vi | **0,111** | 1/0/0 | "…nghe rõ **tui** nói không?" (ref: "tôi") | ✅ |
| vi_02 | vi | **0,700** | 7/0/0 | hyp "Cục hợp đã được dựa săng 3 giờ chụp máy." | ❌ |
| vi_03 | vi | **0,091** | 1/0/0 | "…**hóa** đơn…" (ref: "hoá") | ✅ |

- **WER trung bình: 0,150 · đạt 5/6 (83 %)** — vượt ngưỡng 80 % của D4 *trên tập hiện có*.
- Tiếng Anh hoàn hảo (0,000). Tiếng Việt: 2/3 câu tốt, **vi_02 sai nặng** (0,70) —
  Whisper `base` không đủ cho câu dài có số + thời gian. Cần `small`/`medium` hoặc
  tinh chỉnh cho tiếng Việt.
- Thời gian ASR mỗi câu: 889–1140 ms (đã nạp model).

## 2. MT — OPUS-MT (Helsinki-NLP, Marian, CPU)

Hai thước đo bổ sung nhau:

- **chrF++ (tham chiếu)**: so bản dịch với bản dịch người của cặp câu song song — đo **bề mặt**.
- **Adequacy (round-trip)**: dịch xuôi rồi dịch ngược về ngôn ngữ nguồn, so với câu
  gốc bằng chrF++ — đo **bảo toàn ý nghĩa**, không phạt paraphrase hợp lệ.

| Câu | Hướng | chrF++ | Adequacy | Bản dịch máy | Nghĩa |
|---|---|---|---|---|---|
| en_01 | en→vi | 0,377 ❌ | 0,231 ❌ | "Xin chào, anh nghe rõ chưa?" | ⚠️ mất "clearly now" |
| en_02 | en→vi | 0,410 ❌ | 0,245 ❌ | "Cuộc họp đã được chuyển đến 3 giờ trưa." | ❌ **sai**: mất "tomorrow", "trưa" ≠ "chiều" |
| en_03 | en→vi | 0,401 ❌ | **0,489** ✅ | "Làm ơn gửi hóa đơn cho tôi trước khi kết thúc tuần này." | ✅ đúng nghĩa |
| vi_01 | vi→en | **0,662** ✅ | **0,519** ✅ | "Hello, can you hear me?" | ✅ |
| vi_02 | vi→en | **0,670** ✅ | 0,395 ❌ | "The meeting is scheduled for three o'clock tomorrow afternoon." | ⚠️ round-trip mất "mai" |
| vi_03 | vi→en | 0,369 ❌ | **0,570** ✅ | "Send me a bill by the end of the week, please." | ✅ đúng nghĩa |

- **chrF++ trung bình: 0,482 · đạt 2/6 (33 %).**
- **Adequacy trung bình: 0,408 · đạt 3/6 (50 %).**

### Vì sao cần hai thước đo

chrF++ một chiều **xếp hạng sai**: en_03 (dịch **đúng nghĩa**, chỉ khác từ vựng
"Làm ơn…khi kết thúc" vs "Vui lòng…trước cuối") chỉ được **0,401**, còn en_02
(dịch **sai nghĩa** — mất "tomorrow", "chiều"→"trưa") được **0,410** — tức câu sai
bị chấm cao hơn câu đúng.

Adequacy round-trip sửa đúng điểm này: en_02 tụt còn **0,245** (dịch ngược ra
"The meeting was delivered to 3:00."), trong khi en_03 giữ **0,489**. Thứ tự đảo
đúng với thực tế nghĩa.

## 3. Đối chiếu với DoD D4

D4 yêu cầu: *"≥ 80 % câu đạt trên bộ 6 ngôn ngữ (WER + adequacy ≥ 3/5)"*.

| Hạng mục | Kết quả thật | Ngưỡng | Trạng thái |
|---|---|---|---|
| WER (ASR) | 83 % (5/6) | ≥ 80 % | ✅ *trên tập en+vi hiện có* |
| Adequacy (MT) | 50 % (3/6) | ≥ 80 % | ❌ |
| Độ phủ ngôn ngữ | 2 (en, vi) | 6 | ❌ chưa đủ bộ |

> **D4 CHƯA ĐẠT.** Hai lý do độc lập: (a) adequacy MT chỉ 50 %, thấp hơn ngưỡng
> 80 %; (b) tập test mới có 2 ngôn ngữ, chưa phải "bộ 6 ngôn ngữ".

## 4. Khoảng trống & hướng khắc phục

1. **ASR tiếng Việt**: nâng tier lên `small`/`medium` cho câu dài; `base` sai nặng
   ở vi_02.
2. **MT en→vi**: câu en_02 sai trường thời gian (tomorrow/afternoon) — điểm yếu của
   OPUS-MT trên cụm thời gian; cân nhắc hậu xử lý hoặc model lớn hơn.
3. **Adequacy người chấm**: harness cung cấp proxy tự động (round-trip chrF++);
   D4 vẫn cần người chấm adequacy ≥ 3/5 để nghiệm thu cuối — harness không thay
   thế phán đoán người, chỉ khoanh vùng câu cần soi.
4. **Bộ 6 ngôn ngữ**: bổ sung fixture cho 4 ngôn ngữ còn lại.
5. **Nợ kỹ thuật đã xử lý**: cảnh báo `max_length`/`max_new_tokens` trong
   `opus_mt.py` đã tắt (truyền `max_length=None`).

## 5. Thước đo — phương pháp

- **WER**: `(sub + del + ins) / len(ref)`, DP Levenshtein; chuẩn hoá lowercase + bỏ
  dấu câu, giữ dấu tiếng Việt.
- **chrF++**: char n-gram 1..6 + word n-gram 1..2 (8 bậc), beta = 2; lấy trung bình
  precision & recall trên các bậc hiệu dụng rồi mới tính F; char n-gram bỏ khoảng
  trắng, word n-gram tách dấu câu. Cài bằng Python thuần, **đã đối chiếu khớp
  sacrebleu 2.6.0 tuyệt đối (gap 0,0000)** trên bộ câu thử.
- **Adequacy**: chrF++ giữa câu gốc và bản dịch ngược (round-trip) qua cùng model.
