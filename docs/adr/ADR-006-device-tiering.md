# ADR-006 — Chọn model theo năng lực thiết bị, không theo một mẫu máy

Ngày: 2026-11-26 · Trạng thái: Proposed

> **Ghi chú (cập nhật cùng ngày):** §1 (runtime nền `ONNX Runtime Mobile`) đã được xem lại và sẽ được thay
> bằng baseline `whisper.cpp (ASR) + ORT Mobile (VAD, MT)` trong ADR-007 (tạo ở bước OD-0 của
> `docs/PLAN-ONDEVICE.md`).
> Phần phân tầng thiết bị (§2–§5) và nguyên tắc "chọn tier bằng benchmark thật" vẫn giữ nguyên.
> Số dung lượng model trong §2 là **ước lượng**; số đo từ artifact thật nằm ở `docs/PLAN-ONDEVICE.md` §2.

## Bối cảnh

Đề xuất trước (chuyển ASR/NMT/TTS xuống on-device) được xây quanh một thiết bị cụ thể:
Redmi K70 (`23113RKC6C`, SM8550 / Snapdragon 8 Gen 2, Android 16, 11,5 GB RAM,
`libQnnHtp.so` có sẵn). Thiết kế đó **không dùng được cho phần lớn thiết bị còn lại**:

| Lớp thiết bị | Thực tế phần cứng | Hệ quả nếu thiết kế chỉ cho flagship |
|---|---|---|
| Flagship Snapdragon | NPU Hexagon + QNN, ≥ 8 GB RAM | (đây là mẫu đã tối ưu) |
| Cận cao cấp (Snapdragon 7xx, Dimensity 8xxx) | NNAPI/GPU tốt, không có QNN HTP | Không có model nào chạy được nếu bundle QNN context |
| Trung cấp (Snapdragon 6xx/4xx, Helio G) | CPU 4–8 nhân A53/A55, GPU yếu | Model 750 MB không nạp nổi |
| Máy cũ / giá rẻ | Android 8–10, **armeabi-v7a 32-bit**, 2–3 GB RAM | Giới hạn địa chỉ 32-bit + OOM |
| MediaTek / Exynos / Unisoc | Không có QNN | Mọi đường Qualcomm-only vô dụng |

Đo được trên chính máy đang dùng: `dalvik.vm.heapgrowthlimit = 256m` — heap Java bị chặn
ở 256 MB **ngay cả trên flagship**; model nạp vào bộ nhớ native nên không bị giới hạn này,
nhưng tiến trình vẫn bị LMK giết khi thiếu RAM. Trên máy 3 GB, đây là ràng buộc thật.

Yêu cầu mới của sản phẩm: **cùng một APK chạy trên mọi thiết bị Android**, chất lượng và
độ trễ tự co giãn theo máy, không phụ thuộc một máy chủ.

## Quyết định

### 1. Runtime: ONNX Runtime Mobile là nền chung, tăng tốc là tuỳ chọn

| Lớp | Vai trò | Có trên |
|---|---|---|
| **CPU + XNNPACK, int8** | **Bắt buộc, luôn có** — baseline cho mọi thiết bị arm64 (và armv7 ở tier thấp) | 100 % thiết bị Android 8+ |
| NNAPI EP | Tăng tốc **cơ hội**; Android 8.1+, nhưng **đã deprecated từ Android 15** và nhiều op tự fallback CPU | phần lớn thiết bị 2018–2024 |
| QNN EP (Hexagon) | Plugin tải riêng, **chỉ bật khi phát hiện Qualcomm** | Snapdragon 8 Gen 1+ |
| LiteRT GPU delegate (OpenGL ES 3.1 / OpenCL) | Đường tăng tốc phổ quát cho MediaTek/Exynos/Unisoc | đa số thiết bị có GPU tầm trung trở lên |
| MediaTek NeuroPilot / Arm NN | Plugin theo hãng, bật khi có | tuỳ máy |

Nguyên tắc: **không bundle SDK của một hãng vào APK chung**. Mỗi accelerator là một module
tải theo nhu cầu; app dò khả năng lúc chạy, bật cái tốt nhất có, luôn giữ CPU/XNNPACK làm
đường lui. Không có đường nào "chỉ chạy được trên Snapdragon".

### 2. Thang model theo tier — chọn bằng đo, không bằng tên máy

| Tier | Điều kiện nhận diện | ASR | MT | TTS | Gói tải | e2e kỳ vọng (*) |
|---|---|---|---|---|---|---|
| **T0 — offload** | Android 8, 2 GB, chỉ 32-bit, hoặc không nạp nổi T1 | — | — | — | 0 MB | dùng LAN helper qua `WS v1` hoặc cloud opt-in |
| **T1 — lite** | arm64, 3 GB RAM, 4 nhân | whisper `tiny` int8 (~75 MB) | OPUS-MT int8 **một chiều** (~85 MB) | Piper `low` 16 kHz (~20 MB) | ~180 MB | 1,5–3 s |
| **T2 — standard** | 4–6 GB, Android 10+ | whisper `base` int8 (~145 MB) | OPUS-MT int8 hai chiều (~170 MB) | Piper `medium` (~60 MB) | ~380 MB | 0,9–1,8 s |
| **T3 — high** | 8 GB, Android 13+, GPU/NNAPI tốt | whisper `small` int8 (~250 MB) hoặc PhoWhisper-small (vi) | EnViT5 int8 (~280 MB) | Piper `high` (~110 MB) | ~650 MB | 0,5–1,0 s |
| **T4 — NPU** | QNN/NNAPI/GPU delegate chạy thật, ≥ 8 GB | whisper `large-v3-turbo` int8 (~750 MB) | NLLB-600M int8 (~600 MB) | Piper `high` | ~1,4 GB | 0,3–0,6 s |

(*) **Chưa đo trên thiết bị nào** — là mục tiêu để benchmark xác nhận, không phải số liệu.

Bậc thang này giữ nguyên hình dạng pipeline; chỉ đổi model + số chunk. Nghĩa là **một
đường code**, không phải 5 bản sản phẩm.

### 3. Phân phối model: APK nhỏ, gói model tải theo nhu cầu

APK không mang model. Base APK chỉ chứa runtime + UI (~20–30 MB). Model đi theo **asset
pack on-demand** (Play Asset Delivery) hoặc zip tự phát hành có checksum + tải tiếp được.
Người dùng máy yếu tải 180 MB, máy mạnh tải 1,4 GB — cùng một app, cùng một listing.

Điều này cũng làm "miễn phí" có cơ sở: không có chi phí API theo phút, chỉ một lần tải.

### 4. Tự chỉnh lúc chạy: mở rộng `AdaptiveController` hiện có

`engine/livevoice_engine/adaptive/controller.py` đã có đúng ý tưởng nhưng còn ba giới hạn:
chạy ở phía engine PC, **chỉ đổi model ASR**, và dùng ngân sách **cố định 900 ms**.

Chuyển logic này xuống app và mở rộng:

1. **Micro-benchmark lúc khởi động lần đầu**: chạy một clip 3 s có sẵn qua từng model
   *đã tải*, đo RTF thật của **máy đó**, chọn model lớn nhất còn nằm trong ngân sách.
   Cache kết quả theo `(model, ABI, nhiệt độ)`; chạy lại khi cập nhật app hoặc khi người
   dùng báo giật.
2. **Ngân sách do người dùng chọn**: Ưu tiên độ trễ (600 ms) / Cân bằng (900 ms) /
   Ưu tiên chất lượng (1500 ms) — thay cho hằng số 900 ms.
3. **Điều tiết theo nhiệt và pin**: `PowerManager.getCurrentThermalStatus()` ≥ `MODERATE`
   hoặc battery saver → hạ một tier; hết nóng và đang sạc → nâng lại. Hội thoại dài trên
   máy tầm trung sẽ throttle 40–50 %, phải tính theo trạng thái ổn định chứ không phải burst.
4. **Thang suy giảm** (mỗi bậc vẫn dùng được, không phải báo lỗi):
   full → bỏ TTS (chỉ hiện phụ đề) → chunk dài hơn (ít lần chạy model hơn) → tier thấp hơn
   → T0 offload.

### 5. Giữ `WS v1` làm van an toàn

Contract hiện tại không bị bỏ. Nó trở thành **transport tuỳ chọn**: app chạy all-local khi
máy đủ mạnh, hoặc trỏ tới LAN helper (PC, hoặc một điện thoại mạnh hơn trong nhà) khi máy
yếu. Cùng một code path, chọn lúc chạy. Nhờ vậy T0 không phải "không hỗ trợ", chỉ là
"cần máy phụ".

## Hệ quả

- **Tốt:** một APK cho mọi thiết bị; chất lượng tự co giãn; APK nhỏ; không phụ thuộc hãng chip.
- **Xấu:** phải duy trì 4–5 bộ model và một ma trận kiểm thử thiết bị; dung lượng tải của
  người dùng máy mạnh lớn; hành vi khác nhau giữa các máy là **cố ý**, cần log để debug.
- **Không đạt được:** mục tiêu "95 % voice→text" **không thể đúng cho mọi tier**. Trên T1
  (whisper `tiny`) tiếng Việt sẽ sai nhiều; chỉ T3/T4 mới có cơ sở tiến gần ngưỡng đó.
  Phải công bố ngưỡng theo tier, không hứa một con số chung.
- **Rủi ro license:** NLLB-200 là **CC-BY-NC-4.0** (cấm thương mại) — dù chỉ dùng ở T4.
  EnViT5 là OpenRAIL (có điều kiện). PhoWhisper cần xác nhận license trước khi phát hành.
- **Rủi ro kỹ thuật chưa kiểm chứng:** NNAPI deprecated; QNN EP chỉ có trên Qualcomm;
  thiết bị 32-bit có thể không nạp nổi model > 300 MB do giới hạn địa chỉ; chưa có RTF
  đo trên bất kỳ thiết bị nào ngoài PC.

## Việc phải làm để biến quyết định thành số liệu

1. `bench_device`: harness chạy trên máy thật, xuất RTF từng model × từng thiết bị → bảng
   tier có số thật thay cho "kỳ vọng".
2. Dò khả năng thiết bị (ABI, RAM, API level, accelerator) + UI hiển thị tier đang dùng.
3. Tách `AdaptiveController` thành module dùng chung, thêm tham số per-stage và nhiệt độ.
4. Đóng gói model thành asset pack + checksum + tải tiếp.
5. Ma trận kiểm thử tối thiểu: 1 máy 3 GB, 1 máy MediaTek 6 GB, 1 flagship Qualcomm.
