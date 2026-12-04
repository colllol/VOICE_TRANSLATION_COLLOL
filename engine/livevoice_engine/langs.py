"""Danh mục ngôn ngữ dự án hỗ trợ — **một nguồn duy nhất** cho phía engine.

Trước khi có file này, danh sách ngôn ngữ nằm rải rác ở 5 chỗ (LANGS trong
`MainActivity.kt`, `DEFAULT_VOICES` của edge-tts, `_KNOWN_PAIRS` của OPUS-MT,
`LANG_TO_NLLB` của NLLB, `CASES` của harness chất lượng). Thêm một ngôn ngữ
phải sửa đủ 5 chỗ và rất dễ lệch nhau — ví dụ UI cho chọn tiếng Pháp nhưng
engine lại không có model. Từ nay:

- Engine đọc `SUPPORTED_LANGS`/`LANG_NAMES` từ đây.
- `/health` báo lại đúng danh sách này để app và người vận hành đối chiếu.
- `test/quality/lang_cases.json` phải có đúng bộ ngôn ngữ này (có test chặn).

Bộ 6 ngôn ngữ: Việt, Anh, Trung, Nhật, Hàn, Đức.

Vì sao cần "định tuyến qua tiếng Anh": OPUS-MT chỉ phát hành model
**một cặp** cho mỗi cặp ngôn ngữ, và các model dự án dùng đều là `X-en`.
Cặp không phải tiếng Anh (ví dụ `vi -> de`) không có model trực tiếp, nên phải
dịch hai chặng `vi -> en -> de`. `plan_route()` mô tả đúng việc đó; provider
chịu trách nhiệm thực thi. Định tuyến qua pivot **mất chất lượng** (hai lần
dịch), nên nó là hành vi có chủ ý cần ghi nhận, không phải tối ưu.
"""

from __future__ import annotations

from collections.abc import Iterable

#: Mã ISO 639-1 của 6 ngôn ngữ dự án cam kết hỗ trợ. Thứ tự giữ nguyên để UI
#: và tài liệu hiển thị ổn định.
SUPPORTED_LANGS: tuple[str, ...] = ("vi", "en", "zh", "ja", "ko", "de")

#: Tên hiển thị: tên bản ngữ trước, tiếng Việt sau (dùng cho UI/log tiếng Việt).
LANG_NAMES: dict[str, str] = {
    "vi": "Tiếng Việt",
    "en": "English (tiếng Anh)",
    "zh": "中文 (tiếng Trung)",
    "ja": "日本語 (tiếng Nhật)",
    "ko": "한국어 (tiếng Hàn)",
    "de": "Deutsch (tiếng Đức)",
}

#: Ngôn ngữ trung gian khi không có model trực tiếp.
PIVOT_LANG = "en"


def normalize(lang: str | None) -> str:
    """Chuẩn hoá mã ngôn ngữ: ``"vi-VN"``/``"vi_VN"``/``" VI "`` -> ``"vi"``.

    ``None``, chuỗi rỗng và ``"auto"`` trả về ``""`` — nghĩa là **chưa biết**
    ngôn ngữ (ASR tự nhận diện), khác hẳn với "không hỗ trợ".
    """
    if not lang:
        return ""
    base = lang.strip().lower().replace("_", "-").split("-")[0]
    return "" if base in {"", "auto"} else base


def is_supported(lang: str | None) -> bool:
    """True nếu mã ngôn ngữ thuộc bộ 6 ngôn ngữ của dự án."""
    return normalize(lang) in SUPPORTED_LANGS


def label(lang: str | None) -> str:
    """Tên hiển thị cho mã ngôn ngữ; mã lạ trả lại chính nó (không nuốt thông tin)."""
    code = normalize(lang)
    return LANG_NAMES.get(code, lang or "auto")


def plan_route(
    src_lang: str | None,
    tgt_lang: str | None,
    direct_pairs: Iterable[tuple[str, str]],
    pivot: str = PIVOT_LANG,
) -> tuple[str, tuple[tuple[str, str], ...]] | None:
    """Quyết định dịch thẳng hay dịch qua ngôn ngữ trung gian.

    Trả ``(kind, hops)`` với ``kind`` là:

    - ``"same"``  — hai ngôn ngữ trùng nhau, không cần dịch (``hops`` rỗng);
    - ``"direct"`` — có model trực tiếp, ``hops = ((src, tgt),)``;
    - ``"pivot"``  — không có model trực tiếp nhưng có đủ hai chặng qua ``pivot``;
    - ``None``     — không hỗ trợ (ngôn ngữ ngoài bộ 6, hoặc thiếu một chặng).

    Chỉ định tuyến trong phạm vi ``SUPPORTED_LANGS``: hai ngôn ngữ lạ không được
    coi là "hỗ trợ" chỉ vì tình cờ có model ở đâu đó.
    """
    src, tgt = normalize(src_lang), normalize(tgt_lang)
    if not src or not tgt:
        return None  # chưa biết ngôn ngữ thì không đoán
    if src not in SUPPORTED_LANGS or tgt not in SUPPORTED_LANGS:
        return None
    if src == tgt:
        return "same", ()

    pairs = {(a, b) for a, b in direct_pairs}
    if (src, tgt) in pairs:
        return "direct", ((src, tgt),)
    first, second = (src, pivot), (pivot, tgt)
    if first in pairs and second in pairs:
        return "pivot", (first, second)
    return None


def all_ordered_pairs(langs: Iterable[str] = SUPPORTED_LANGS) -> list[tuple[str, str]]:
    """Mọi cặp có thứ tự giữa các ngôn ngữ, bỏ cặp trùng (dùng cho ma trận test)."""
    codes = list(langs)
    return [(a, b) for a in codes for b in codes if a != b]


def validate_session_langs(
    src_lang: str | None, tgt_lang: str | None, direction: str = "in"
) -> str | None:
    """Kiểm tra cặp ngôn ngữ lúc `session.start`.

    Trả ``None`` nếu hợp lệ, hoặc câu giải thích bằng tiếng Việt nếu không.
    ``sourceLang="auto"`` được phép vì ASR sẽ tự nhận diện; ``targetLang`` thì
    bắt buộc thuộc bộ 6 ngôn ngữ — không thể đọc bản dịch ra ngôn ngữ chưa hỗ trợ.

    Riêng ``direction="both"`` cần **nguồn cụ thể**: lane chiều về dùng chính
    ``sourceLang`` làm đích, nên ``auto`` ở đó sẽ sinh một lane có đích không xác
    định và mọi câu đều báo `UNSUPPORTED_LANG`. Từ chối ngay lúc mở phiên rõ hơn
    nhiều so với việc để người dùng nghe im lặng rồi thấy lỗi từng cụm.
    """
    src = normalize(src_lang)
    raw_src = (src_lang or "").strip().lower()
    if src and src not in SUPPORTED_LANGS:
        return f"ngôn ngữ nguồn '{src_lang}' không hỗ trợ (dùng: {', '.join(SUPPORTED_LANGS)} hoặc 'auto')"
    if not src and raw_src not in {"", "auto"}:
        return f"ngôn ngữ nguồn '{src_lang}' không hợp lệ"
    if not src and direction == "both":
        return "chế độ hai chiều cần chọn ngôn ngữ nguồn cụ thể, không dùng 'auto'"
    tgt = normalize(tgt_lang)
    if not tgt or tgt not in SUPPORTED_LANGS:
        return f"ngôn ngữ đích '{tgt_lang}' không hỗ trợ (dùng: {', '.join(SUPPORTED_LANGS)})"
    return None
