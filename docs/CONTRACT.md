# Hợp đồng giao thức — LiveVoice WS v1

Đây là **hợp đồng dùng chung** giữa Android (`net/`) và Engine (`livevoice_engine/`).
Mọi thay đổi phải được manager duyệt và cập nhật đồng thời cả hai phía.

- Transport: WebSocket, `ws://<host>:8765/ws/session`
- Encoding: JSON UTF-8, một message / một frame text
- Audio: PCM signed 16-bit little-endian, mono, 16 000 Hz, Base64
- Frame: 20 ms = 640 byte = 320 sample
- Thời gian: mili-giây, `int`, epoch hoặc monotonic (ghi rõ `t` là monotonic từ client)

## 1. Client → Server

### `session.start`
```json
{
  "type": "session.start",
  "sessionId": "uuid",
  "sourceLang": "en",
  "targetLang": "vi",
  "direction": "in|out|both",
  "mode": "sip|overlay|loopback",
  "noiseSuppression": true,
  "sampleRate": 16000,
  "clientVersion": "2.0.0"
}
```
`sourceLang`/`targetLang` dùng mã ISO 639-1 (hoặc `auto` cho ASR).

### `audio.frame`
```json
{
  "type": "audio.frame",
  "sessionId": "uuid",
  "lane": "in|out",
  "seq": 1024,
  "tMs": 123456,
  "vad": true,
  "pcm": "<base64>"
}
```
- `lane=in`  : âm thanh của B (đi vào tai A)
- `lane=out` : âm thanh của A (đi tới tai B)
- `vad` là gợi ý từ Silero VAD trên máy; engine vẫn tự kiểm tra lại.

### `session.stop`
```json
{ "type": "session.stop", "sessionId": "uuid" }
```

### `ping`
```json
{ "type": "ping", "t": 123456 }
```

## 2. Server → Client

### `session.ready`
```json
{
  "type": "session.ready",
  "sessionId": "uuid",
  "engine": { "asr": "faster-whisper:small", "nmt": "nllb-200-distilled-600M", "tts": "google" },
  "budgetMs": 900,
  "capabilities": []
}
```
`capabilities` liệt kê những message **engine thật sự phát ra**. Hiện engine trả về
mảng rỗng: `asr.partial` và `barge_in` mới chỉ là kiểu message được khai báo (và
`asr.partial` có sẵn nhánh xử lý ở client), chưa có nơi nào phát sinh, nên không
được quảng cáo. Client phải coi danh sách này là thông tin, không phải yêu cầu.

### `asr.partial` (dự trữ — chưa phát)
```json
{ "type": "asr.partial", "sessionId": "uuid", "lane": "in",
  "utteranceId": "u-1", "text": "hello wor", "lang": "en" }
```

### `asr.final`
```json
{ "type": "asr.final", "sessionId": "uuid", "lane": "in",
  "utteranceId": "u-1", "text": "hello world", "lang": "en",
  "confidence": 0.91, "tStartMs": 1200, "tEndMs": 2100, "asrMs": 240 }
```

### `mt.final`
```json
{ "type": "mt.final", "sessionId": "uuid", "lane": "in",
  "utteranceId": "u-1", "text": "xin chào thế giới",
  "srcLang": "en", "tgtLang": "vi", "mtMs": 130 }
```

### `tts.chunk`
```json
{ "type": "tts.chunk", "sessionId": "uuid", "lane": "in",
  "utteranceId": "u-1", "seq": 0, "sampleRate": 24000,
  "pcm": "<base64>", "isLast": false, "voiceId": "vi-VN-Neural2-A" }
```

### `metrics`
```json
{ "type": "metrics", "sessionId": "uuid", "utteranceId": "u-1",
  "asrMs": 240, "mtMs": 130, "ttsMs": 210, "e2eMs": 780,
  "rtf": 0.42, "tier": "balanced" }
```

### `error`
```json
{ "type": "error", "code": "PROVIDER_UNAVAILABLE",
  "message": "google tts not configured", "recoverable": true }
```

### `pong`
```json
{ "type": "pong", "t": 123456 }
```

## 3. Mã lỗi

| code | nghĩa | recoverable |
|---|---|---|
| `BAD_MESSAGE` | JSON sai/thiếu trường | false |
| `SESSION_NOT_READY` | gửi frame trước `session.start` | true |
| `UNSUPPORTED_LANG` | cặp ngôn ngữ không hỗ trợ | false |
| `PROVIDER_UNAVAILABLE` | model/API chưa cấu hình | true |
| `BUDGET_EXCEEDED` | vượt ngân sách, đã hạ tier | true |
| `INTERNAL` | lỗi không lường trước | false |

## 4. Ràng buộc hiệu năng (đo, không hứa)

| Chỉ số | Mục tiêu | Ghi chú |
|---|---|---|
| e2e (hết cụm nói → tiếng đầu ra loa) | < 1000 ms | mục tiêu đo; CPU-only thường 1.2–3 s |
| ASR RTF | < 0.5 | `small` int8 trên CPU |
| NMT RTF | < 0.3 | NLLB-600M distilled |
| TTS first-chunk | < 300 ms | streaming |
| Tỉ lệ cụm nói bị cắt sai (VAD) | < 5 % | đo trên bộ test |

## 5. Quy tắc tương thích

- Thêm trường mới: chỉ thêm, không đổi nghĩa trường cũ.
- Xoá/đổi nghĩa: tăng `v2`.
- Client phải bỏ qua message `type` lạ thay vì crash.
- Server phải trả `error` thay vì đóng socket khi có thể.
