# ADR-001 — Engine chạy trên máy của A, không on-device cho P1–P2

Ngày: 2026-11-25 · Trạng thái: Accepted

## Bối cảnh
Mục tiêu đặt toàn bộ xử lý "nằm hết ở bên A". Có hai cách đặt:
(1) on-device trên chính điện thoại A; (2) engine Python trên máy của A (LAN).

## Quyết định
P1–P2 dùng **engine trên máy của A**. Android chỉ capture/playback + Silero VAD on-device.
On-device ASR/NMT là hướng P2+ (kiến trúc đã chừa `mode=local` trong `session.start`).

## Lý do
- Máy CPU không GPU chạy Faster-Whisper + NLLB chậm (RTF > 1) — không đạt ngân sách.
- Engine trên máy A vẫn thỏa "B không cài gì, mọi xử lý phía A".
- Cho phép đo và tối ưu pipeline độc lập với Android, sau đó port xuống on-device.

## Hệ quả
- Cần chạy `python -m livevoice_engine` trước khi dùng app (hướng dẫn trong README).
- Độ trễ mạng LAN thêm ~5–15 ms, không đáng kể so với RTF model.
