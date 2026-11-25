# ADR-003 — TTS hybrid: Google Cloud mặc định, voice-clone tuỳ chọn

Ngày: 2026-11-25 · Trạng thái: Accepted

## Bối cảnh
Yêu cầu "giữ nguyên giọng, không robot" nhưng công nghệ chỉ định là Google Cloud TTS —
vốn tạo giọng chuẩn Neural2/Chirp, không phải giọng người nói.

## Quyết định
- Mặc định: **Google Cloud TTS** (tự nhiên, ổn định, có tiếng Việt).
- Tuỳ chọn `preserveVoice=true`: dùng voice-clone (XTTS v2 hoặc tương đương) chạy ở engine.
  Khi thiếu key/GPU → tự hạ về Google TTS và ghi `capabilities` không có `voice_clone`.

## Lý do
- Voice-clone cần GPU hoặc model onnx ~2 GB — không khả thi trên máy hiện tại.
- Hybrid cho phép demo ngay và nâng cấp khi có tài nguyên, không đổi contract.

## Hệ quả
- UI phải ghi rõ "Giọng dịch: tự nhiên (không phải giọng gốc)" khi voice-clone tắt.
- Không cam kết "giữ giọng 100%" — chỉ mô tả là mục tiêu của chế độ tuỳ chọn.
