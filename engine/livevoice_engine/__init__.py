"""LiveVoice engine — dịch giọng nói thời gian thực trên WebSocket.

Kiến trúc: VAD -> ASR -> MT -> TTS, mỗi lane (`in`/`out`) có pipeline riêng.
Xem `docs/CONTRACT.md` cho giao thức và `docs/ARCHITECTURE.md` cho sơ đồ.
"""

__version__ = "2.0.0"
CLIENT_VERSION = "2.0.0"
