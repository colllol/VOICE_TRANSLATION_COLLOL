# LiveVoice dev6 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans. Steps use checkbox syntax.

**Goal:** Dùng mẫu giọng người dùng tự thu để đọc bản dịch tiếng Anh mới trên K70.

**Architecture:** Chạy Pocket TTS INT8 qua sherpa-onnx (ORT liên kết tĩnh, độc lập với MT). Mẫu 6 giây trong vùng riêng không sao lưu; một worker cho mỗi lượt phát, kiểm soát dừng và chống vọng. Không gửi mẫu cho PC hay dịch vụ mạng.

**Tech Stack:** Android arm64, Kotlin, Jetpack Compose, JUnit, Python 3.

**Spec:** Yêu cầu Giọng cá nhân và checklist 6a–6c trong phiên. Chọn chạy cục bộ thay vì máy chủ (không chuyển mẫu), không dùng chỉnh cao độ thay cho tổng hợp. Chỉ chế độ Điện thoại, micro → tiếng Anh; không đưa giọng vào cuộc gọi.

## Global Constraints
- Không tự cấp quyền, thu micro, phát loa hay dùng mẫu người thật khi thử tự động. Tách giọng hệ thống, giữ mặc định cũ. Không commit APK, giọng, model hay thay đổi có trước.

## Review Focus
- Không đồng ý, thiếu quyền hoặc rời màn hình → không lưu; im lặng/méo → từ chối.
- Thay/xóa → không dùng mẫu cũ; không kích hoạt âm thầm.
- Ngôn ngữ khác, cuộc gọi → vẫn đi theo đường cũ.
- Dừng phiên → bỏ câu đang đợi, không phát chéo; không khóa mic lúc chỉ suy luận.
- Test debug tạo PCM thật từ mẫu tổng hợp riêng, không đọc hồ sơ của người dùng.

### Task 1: Engine + tích hợp
**Files:** `scripts/fetch_personal_voice.py`, `android/app/build.gradle.kts`, `android/app/src/main/java/com/livevoice/app/{local/PersonalVoice.kt,local/PocketSpeech.kt,ui/PersonalVoiceSettings.kt,ui/TranslationSettings.kt,TranslationService.kt}` và `android/app/src/test/java/com/livevoice/app/local/PersonalVoiceTest.kt`.
**Interfaces:** `PersonalVoice` kiểm tra và lưu mẫu. `PocketSpeech` tổng hợp; `PersonalSpeechSession` xếp hàng, `VoiceAudio` thu/phát và giải phóng thiết bị.
- [x] Kiểm tra gói ARM64, giấy phép và checksum. Test mẫu im lặng, ngắn, méo, thay/xóa, đồng ý, mã hóa và định tuyến.
- [x] Nối mẫu cục bộ với UI và đường đọc bản dịch. Chạy `:app:testDebugUnitTest` bao gồm cả 6 test `PersonalVoiceTest`.
- [x] Chia bản dịch dài thành các phần tối đa 300 đơn vị UTF-16 mỗi lần gọi native, ưu tiên biên từ, không cắt đôi cặp surrogate. Test thứ tự và đủ nội dung ở mức chia văn bản; chưa xác nhận bằng tai toàn bộ câu dài.

### Task 2: Kiểm chứng trên K70
**Files:** `android/app/src/debug/AndroidManifest.xml`, `android/app/src/debug/java/com/livevoice/app/bench/PersonalVoiceBenchActivity.kt`.
**Interfaces:** dùng lại hàm tạo PCM production với dữ liệu tổng hợp riêng.
- [x] **6c — build và tự review:** `:app:testDebugUnitTest :mtcore:test :app:lintDebug :app:assembleDebug`. Kiểm gói, so sánh đầu ra tổng hợp, tự rà diff trong phạm vi dev6.
- [x] **6d — thử tự động:** đối chiếu APK đã cài, tổng hợp trên K70 ở chế độ không thu micro, không phát loa; kiểm tra dữ liệu thử đã được dọn.
- [ ] **Tiếp theo — chủ máy nghiệm thu:** kiểm tra nghe, độ giống, độ trễ và xóa mẫu theo hướng dẫn bên dưới. Bản thử trên GitHub không thay thế bước nghiệm thu này.
- [ ] **6-review — trước bản ổn định:** review độc lập bằng đúng model đã được cho phép.

## Bản thử ngày 15/12/2026

Nhánh `voice-plugin-v2`, nền `762add2`, bản thử [`v3.0.0-dev6-b1`](https://github.com/colllol/VOICE_TRANSLATION_COLLOL/releases/tag/v3.0.0-dev6-b1). Dùng SHA-256 để nhận diện đúng bản đã thử, không chỉ dựa vào tên phiên bản.

- `com.livevoice.app` · `3.0.0-dev6` (7) · debug · chỉ `arm64-v8a`.
- `android/app/build/outputs/livevoice/dev6/LiveVoice-3.0.0-dev6-debug.apk` · 265.314.221 byte.
- SHA-256: `61d084158f7bcca6ca4547892ce99323ca5e4e19ab7d7a189b59d6e7883bd15d` (trùng `base.apk` đọc lại trên Redmi K70).
- Build đầy đủ: 58 tác vụ đã chạy. Kiểm tra lại: 193 test `app` + 9 `mtcore`, không lỗi, không bỏ qua. Lint: 0 lỗi, 34 cảnh báo, 2 gợi ý. Đã kiểm tra chữ ký APK, `zipalign -c 4`, 7 thư viện ARM64 và 11 tệp Pocket trong gói.
- Pocket TTS của Kyutai (CC BY 4.0), bản chuyển đổi ONNX INT8 qua sherpa-onnx 1.13.0. Gói có giấy phép và nguồn của bản chuyển đổi. Lần đầu cần tải model khi chuẩn bị bản build. Bộ nhận dạng và bộ dịch trên điện thoại cài riêng.
- Tự review theo quy tắc OCR delegate trong phạm vi dev6, không phải review độc lập. Chưa thử TalkBack, cỡ chữ lớn và xoay ngang trên máy thật.

### Kết quả đọc câu mới

Hai mẫu tiếng Việt **tổng hợp**, mỗi mẫu 6 giây, không phải giọng người dùng. Bài thử debug gọi cùng `PocketSpeech.generate` như phần nghe thử và đọc bản dịch. Cả 3 đoạn PCM có tín hiệu và khác nhau, khác đầu vào. Bài thử kết thúc `END ok`, không có dấu hiệu crash trong lượt này. Sau đó không còn hai tệp thử trong cache, không có dịch vụ phiên chạy, audio ở `MODE_NORMAL`.

| Mẫu | Câu thử | Nạp model | Tổng hợp | Độ dài âm thanh |
|---|---|---:|---:|---:|
| A | The train leaves at nine tomorrow morning. | 971 ms | 689 ms | 1.840 ms |
| A | Please open the window. | Dùng lại | 301 ms | 780 ms |
| B | The train leaves at nine tomorrow morning. | 831 ms | 695 ms | 2.080 ms |

**Chưa xác nhận chất lượng nghe.** Whisper trên K70 nhận lại đúng trọn câu **0/3**, cả ba đều sai hoặc thiếu từ đầu. Với 18 từ tham chiếu, có 6 phép sửa khi so khớp nghiêm ngặt (WER 33,3%) hoặc 4 nếu coi `9` và `nine` như nhau (22,2%). Đây là phép đo ghép TTS → đổi tần số lấy mẫu → ASR, không tách riêng lỗi phát âm và lỗi nhận dạng; không đo sự giống giọng hoặc độ trễ từ khi nói đến khi nghe bản dịch.

Đối chứng riêng trên PC, dùng mẫu tổng hợp và `faster-whisper small` INT8, có lọc đổi tần số và đệm im lặng. Khi đổi `temperature` từ mặc định sang `0.3` (seed 42), số câu khớp tăng từ 12/30 lên 21/30, WER từ 33/180 xuống 10/180. Trên 8 lượt kiểm tra khác: 6/8 lên 7/8, WER từ 8/66 xuống 3/66. Không dùng kết quả PC thay cho kiểm chứng Android.

### Chủ máy thử bằng giọng của mình

1. Cài bộ nhận dạng và dịch Việt → Anh trên điện thoại nếu chưa có. Dừng phiên dịch và cuộc gọi. Vào **Cài đặt → Giọng cá nhân → Thu mẫu · 6 giây**. Nếu vừa cấp quyền micro, bấm **Thu mẫu** lần nữa. Chỉ chọn **Đồng ý và thu** khi sẵn sàng đọc đoạn mẫu bằng giọng của chính mình.
2. Bấm **Nghe lại bản thu**, sau đó **Nghe thử tiếng Anh**. Câu mới phải là “Can you hear me clearly?”. Kiểm tra từ đầu, độ rõ và độ giống. Nếu chưa ưng, chọn **Bỏ mẫu mới** để thu lại; chưa cần lưu.
3. Nếu ưng, chọn **Lưu mẫu giọng** rồi bật **Dùng cho bản dịch tiếng Anh**. Thay mẫu sẽ tắt công tắc để bạn tự bật lại. Mẫu được mã hóa trong vùng riêng không sao lưu của ứng dụng.
4. Chọn **Điện thoại → Micro**, Việt → Anh, bật **Đọc bản dịch**, bắt đầu phiên mới. Nói một câu khác và so tiếng đọc với bản dịch hiện trên màn hình. Thử câu dài, kiểm tra không bị mất đuôi và không đọc lại sau khi dừng. Không dùng chế độ Qua PC, Âm ứng dụng hoặc cuộc gọi để thử tính năng này.
5. Dừng phiên. Tắt công tắc để dùng giọng hệ thống ở phiên sau. Nếu muốn xóa hẳn, chọn **Xóa mẫu giọng → Xóa mẫu** và kiểm tra lại sau khi mở lại cài đặt. Chỉ cần phản hồi độ giống, từ bị thiếu và độ trễ cảm nhận; không cần gửi bản thu.
