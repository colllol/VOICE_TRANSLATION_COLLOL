"""Tóm tắt cuộc trò chuyện bằng AI qua OpenRouter (urllib, thư viện chuẩn).

Chỉ gọi khi người dùng chủ động bấm "Tạo tóm tắt AI". Mọi lỗi (thiếu key,
mạng, HTTP lỗi, phản hồi rỗng) được gói thành SummaryAiError để GUI hạ
xuống tóm tắt tĩnh cục bộ thay vì mất bản tóm tắt — không im lặng.
Không in key ra log.
"""
from __future__ import annotations

import json
import urllib.error
import urllib.request
from typing import Callable

OPENROUTER_BASE = "https://openrouter.ai/api/v1"
DEFAULT_MODEL = "deepseek/deepseek-chat-v3-0324:free"


class SummaryAiError(RuntimeError):
    """Lỗi tóm tắt AI có thông điệp hiển thị được cho người dùng."""


def build_prompt(turns: list[dict], mode_label: str, started_at: str, ended_at: str) -> str:
    """Dựng prompt tiếng Việt từ các lượt dịch đã thu (time + lời gốc + bản dịch)."""
    lines = [
        "Bạn là trợ lý tóm tắt cuộc trò chuyện hai chiều.",
        "Hãy trả lời bằng tiếng Việt, ngắn gọn, gồm:",
        "1) Chủ đề chính của cuộc trò chuyện;",
        "2) Các ý quan trọng đã trao đổi;",
        "3) Việc cần làm tiếp theo (nếu có).",
        f"Chế độ: {mode_label} · Bắt đầu {started_at} · Kết thúc {ended_at} · "
        f"Số lượt: {len(turns)}",
        "",
        "Nội dung cuộc trò chuyện (giờ · lời gốc → bản dịch):",
    ]
    for turn in turns:
        lines.append(
            f"- {turn.get('time', '')} · {turn.get('asr', '')} → {turn.get('mt', '')}"
        )
    return "\n".join(lines)


def _open(url: str, data: bytes | None, headers: dict, timeout: float):
    req = urllib.request.Request(url, data=data, headers=headers, method="POST" if data else "GET")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return resp.read().decode("utf-8", errors="replace")


def check_openrouter_key(api_key: str, *, timeout: float = 15.0,
                         opener: Callable | None = None) -> str:
    """GET /auth/key — trả thông báo ngắn khi key hợp lệ.

    Không bao giờ đưa key vào thông điệp lỗi/log.
    """
    key = (api_key or "").strip()
    if not key:
        raise SummaryAiError("Chưa nhập OpenRouter API key.")
    opener = opener or _open
    try:
        raw = opener(
            f"{OPENROUTER_BASE}/auth/key",
            None,
            {"Authorization": f"Bearer {key}"},
            timeout,
        )
    except urllib.error.HTTPError as exc:
        detail = ""
        try:
            detail = exc.read().decode("utf-8", errors="replace")[:300]
        except Exception:  # noqa: BLE001 - đọc body lỗi không quan trọng
            detail = ""
        raise SummaryAiError(
            f"OpenRouter từ chối key (HTTP {exc.code}). {detail}".strip()
        ) from exc
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise SummaryAiError(f"Không gọi được OpenRouter: {exc}") from exc
    try:
        data = json.loads(raw)
    except (json.JSONDecodeError, TypeError) as exc:
        raise SummaryAiError("OpenRouter trả phản hồi không đọc được.") from exc
    payload = data.get("data") if isinstance(data, dict) else None
    if isinstance(payload, dict):
        label = str(payload.get("label") or "").strip()
        usage = payload.get("usage")
        bits = []
        if label:
            bits.append(f"key “{label}”")
        if isinstance(usage, (int, float)):
            bits.append(f"usage {usage}")
        return "Key hợp lệ" + (f" ({', '.join(bits)})" if bits else "") + "."
    return "Key hợp lệ."


def summarize_with_openrouter(
    turns: list[dict],
    *,
    mode_label: str,
    started_at: str,
    ended_at: str,
    api_key: str,
    model: str = "",
    timeout: float = 60.0,
    opener: Callable | None = None,
) -> str:
    """Gọi chat/completions, trả đoạn tóm tắt. Lỗi → SummaryAiError."""
    key = (api_key or "").strip()
    if not key:
        raise SummaryAiError("Chưa nhập OpenRouter API key trong Cài đặt.")
    if not turns:
        raise SummaryAiError("Chưa có lượt dịch nào để tóm tắt.")
    use_model = (model or "").strip() or DEFAULT_MODEL
    opener = opener or _open
    payload = {
        "model": use_model,
        "temperature": 0.3,
        "messages": [
            {
                "role": "system",
                "content": (
                    "Bạn là trợ lý tóm tắt cuộc trò chuyện. Chỉ tóm tắt dựa trên "
                    "nội dung được cung cấp, không bịa thêm chi tiết."
                ),
            },
            {
                "role": "user",
                "content": build_prompt(turns, mode_label, started_at, ended_at),
            },
        ],
    }
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    headers = {
        "Authorization": f"Bearer {key}",
        "Content-Type": "application/json",
    }
    try:
        raw = opener(f"{OPENROUTER_BASE}/chat/completions", body, headers, timeout)
    except urllib.error.HTTPError as exc:
        detail = ""
        try:
            detail = exc.read().decode("utf-8", errors="replace")[:500]
        except Exception:  # noqa: BLE001
            detail = ""
        raise SummaryAiError(
            f"OpenRouter trả HTTP {exc.code}. {detail}".strip()
        ) from exc
    except (urllib.error.URLError, TimeoutError, OSError) as exc:
        raise SummaryAiError(f"Không gọi được OpenRouter: {exc}") from exc
    try:
        data = json.loads(raw)
    except (json.JSONDecodeError, TypeError) as exc:
        raise SummaryAiError("OpenRouter trả phản hồi không đọc được.") from exc
    err = data.get("error") if isinstance(data, dict) else None
    if isinstance(err, dict) and err.get("message"):
        raise SummaryAiError(f"OpenRouter lỗi: {err['message']}")
    choices = data.get("choices") if isinstance(data, dict) else None
    if choices:
        msg = choices[0].get("message") if isinstance(choices[0], dict) else None
        content = str(msg.get("content") or "").strip() if isinstance(msg, dict) else ""
        if content:
            return content
    raise SummaryAiError("OpenRouter trả về tóm tắt rỗng.")
