"""Chữ tạm trong lúc người kia còn nói (commit theo ngữ cảnh bên phải).

Pipeline batch chỉ bắt đầu ASR **sau khi** câu kết thúc, nên độ trễ tới bản dịch
luôn xấp xỉ ``hangover + RTF × độ dài câu`` — đo trên PC là 1,5 s, không thể xuống
dưới 1 s bằng cách tinh chỉnh tham số. Chữ tạm giải mã liên tục trong lúc người
kia còn nói, nên khi họ dứt câu phần lớn bản dịch đã hiện sẵn.

Bài toán khó không phải là "gọi ASR sớm", mà là **không được sửa chữ đã hiện**.
Thử nghiệm trên fixtures cho thấy so sánh tiền tố giữa các lần giải mã của cửa sổ
audio ngày một dài (LocalAgreement-2) thất bại với whisper tiếng Việt: chuyển từ
đoạn 0,8 s sang 1,9 s đổi gần như toàn bộ chữ. Dùng ``initial_prompt`` để dập sự
không ổn định thì sinh ra vòng lặp ("do do do do...").

Cách làm ở đây là **cam kết theo ngữ cảnh bên phải**: mỗi lần giải mã lấy mốc thời
gian kết thúc của từng từ, nhưng chỉ chốt những từ có ``end <= audio_ms - lag_ms``.
Các từ đó đã có ít nhất ``lag_ms`` audio phía sau làm ngữ cảnh, nên lần giải mã
sau không còn đổi chúng nữa (đã kiểm chứng trên 3 fixture: chuỗi từ chốt tăng
đều, không đảo ngược). Chữ chỉ được nối thêm, không bao giờ rút lại.
"""

from __future__ import annotations

import numpy as np

#: Biên độ hiệu dụng tối thiểu để coi đoạn đang xét có tiếng nói. Tránh gọi ASR
#: trên khoảng lặng: whisper rất dễ bịa chữ trên audio im lặng dài.
ENERGY_FLOOR = 0.008


def has_energy(pcm: bytes, floor: float = ENERGY_FLOOR) -> bool:
    """True nếu PCM s16le mono có năng lượng vượt ngưỡng."""
    if not pcm:
        return False
    audio = np.frombuffer(pcm, dtype="<i2").astype(np.float32) / 32768.0
    if audio.size == 0:
        return False
    return float(np.sqrt(np.mean(np.square(audio)))) >= floor


def committed_text(
    words: list[tuple[float, str]], audio_ms: int, lag_ms: int, previous: str
) -> str:
    """Chuỗi các từ đã chốt, nối dài ``previous`` nếu có thể.

    ``words`` là ``[(end_seconds, word), ...]`` trả về bởi ASR có word timestamps.
    Một từ chỉ chốt khi có ít nhất ``lag_ms`` audio sau nó. Kết quả mới phải bắt
    đầu bằng ``previous``; nếu không (hiếm, khi ASR vẫn sửa cả từ cũ) thì giữ
    nguyên ``previous`` và đợi bản cuối — chữ trên màn hình không được nhảy lại.
    """
    if not words:
        return previous
    limit = max(0.0, (audio_ms - max(0, lag_ms)) / 1000.0)
    chosen = "".join(word for end, word in words if end <= limit).strip()
    if not chosen:
        return previous
    if previous and not chosen.startswith(previous):
        return previous
    return chosen if chosen != previous else previous


def appended_text(previous: str, candidate: str) -> str:
    """Phần chữ mới cần hiện thêm (rỗng nếu không có gì mới hoặc bị sửa lại)."""
    if not candidate:
        return ""
    if not previous:
        return candidate
    if candidate.startswith(previous) and len(candidate) > len(previous):
        return candidate[len(previous) :]
    return ""
