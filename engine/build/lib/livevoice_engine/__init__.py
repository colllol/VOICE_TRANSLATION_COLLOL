"""LiveVoice engine — dịch giọng nói thời gian thực trên WebSocket.

Kiến trúc: VAD -> ASR -> MT -> TTS, mỗi lane (`in`/`out`) có pipeline riêng.
Xem `docs/CONTRACT.md` cho giao thức và `docs/ARCHITECTURE.md` cho sơ đồ.
"""

__version__ = "3.0.0-dev1"
CLIENT_VERSION = "3.0.0-dev1"
