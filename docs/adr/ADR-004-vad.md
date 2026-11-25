# ADR-004 — Silero VAD on-device, energy-VAD làm fallback

Ngày: 2026-11-25 · Trạng thái: Accepted

## Bối cảnh
Cần phát hiện cụm nói chính xác (< 5% cắt sai) với chi phí CPU thấp trên điện thoại,
và engine cũng cần VAD gate phía server.

## Quyết định
- Android: Silero VAD qua **onnxruntime-android** (~2 MB model), chạy trên frame 32 ms.
- Engine: cùng Silero VAD qua onnxruntime Python; nếu không tải được model →
  energy-VAD (RMS + hysteresis) để pipeline vẫn chạy trong test.
- Cả hai trả cùng giao diện: `isSpeech(pcm) -> prob`, ngưỡng 0.5, hangover 240 ms.

## Lý do
- Silero nhỏ, nhanh, đa ngôn ngữ, chuẩn cho tiếng Việt.
- Fallback giữ test suite xanh trên máy CI không có model.

## Hệ quả
- App phải bundle model ONNX (asset) — không tải runtime.
- Metrics VAD (tỉ lệ cắt sai) đo ở harness P5.
