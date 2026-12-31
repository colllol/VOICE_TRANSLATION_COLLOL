"""Bản nháp theo cụm ổn định; chỉ tái sử dụng khi bản chốt khớp nguyên văn."""
from __future__ import annotations

import asyncio
import logging
import re
from pathlib import Path

from ..protocol import asr_partial, mt_partial

log = logging.getLogger(__name__)


def _phrase(term):
    return re.compile(r'(?<!\w)' + re.escape(term) + r'(?!\w)', re.IGNORECASE)


class Glossary:
    """TSV: mã nguồn, mã đích, cụm nguồn, cách dịch cần thay, cách dịch mong muốn."""
    def __init__(self, path: str):
        self.rules = []
        if path:
            for line_no, line in enumerate(Path(path).read_text(encoding='utf-8-sig').splitlines(), 1):
                if not line.strip() or line.lstrip().startswith('#'):
                    continue
                fields = [s.strip() for s in line.split('\t')]
                if len(fields) != 5 or not all(fields):
                    raise ValueError(f'Từ điển: sai định dạng dòng {line_no}')
                src, tgt, source, old, new = fields
                self.rules.append((src, tgt, _phrase(source), _phrase(old), new))

    def apply(self, source: str, out: str, src: str, tgt: str) -> str:
        for a, b, term, old, new in self.rules:
            if (a, b) == (src, tgt) and term.search(source):
                out = old.sub(lambda _, replacement=new: replacement, out)
        return out


def _negated(text: str, lang: str) -> bool:
    if lang == 'vi':
        # “nghe rõ không?” là câu hỏi, không mặc định là phủ định.
        text = re.sub(r'(?<=\w)\s+(không|chưa)\s*[?？]\s*$', '', text, flags=re.IGNORECASE)
        # Moonshine tiếng Việt thường bỏ dấu hỏi. Chỉ bỏ từ cuối trong
        # cấu trúc “có … không”; mọi phủ định ở giữa câu vẫn được giữ.
        if re.search(r'\bcó\s+(?:\w+\s+){1,16}không[.。]?\s*$', text, re.IGNORECASE):
            text = re.sub(r'\s+không[.。]?\s*$', '', text, flags=re.IGNORECASE)
        return bool(re.search(r'\b(không|chẳng|chưa|đừng)\b', text, re.IGNORECASE))
    return bool(re.search(r"\b(no|not|never|cannot|without)\b|n['’]t\b", text, re.IGNORECASE))


_HOURS = {
    'en': ['one', 'two', 'three', 'four', 'five', 'six', 'seven', 'eight', 'nine', 'ten', 'eleven', 'twelve'],
    'vi': ['một', 'hai', 'ba', 'bốn', 'năm', 'sáu', 'bảy', 'tám', 'chín', 'mười', 'mười một', 'mười hai'],
}


def _numbers(text: str, lang: str) -> list[str]:
    # Chuẩn hóa riêng giờ tròn, không đồng nhất số lượng với thời điểm.
    marker = r"o['’]?clock" if lang == 'en' else 'giờ'
    for hour, word in reversed(list(enumerate(_HOURS[lang], 1))):
        text = re.sub(rf'\b{word}\s+{marker}\b', str(hour), text, flags=re.IGNORECASE)
    return re.findall(r'\d+', text)


def mt_input(text: str, lang: str) -> str:
    # ASR có thể dùng chính tả cũ; giữ nguyên phụ đề gốc để đối chiếu.
    if lang == 'en':
        return re.sub(r'\bto[-‐‑]morrow\b', 'tomorrow', text, flags=re.IGNORECASE)
    return text


def restore_time(source: str, out: str) -> str:
    """Chỉ khôi phục đuôi giờ tròn duy nhất khi cả hai phía cùng giờ."""
    match = re.search(r"\bo['’]?clock tomorrow (morning|afternoon|evening)[.!?]*\s*$", source, re.IGNORECASE)
    if not match or len(re.findall(r"\bo['’]?clock\b", source, re.IGNORECASE)) != 1:
        return out
    if re.search(r'\b(hôm|nay|mai|qua|kia|ngày)\b', out, re.IGNORECASE) or len(re.findall(r'\bgiờ\b', out, re.IGNORECASE)) != 1:
        return out
    hours = _numbers(source, 'en')
    if len(hours) != 1 or hours != _numbers(out, 'vi') or hours[0] not in [str(i) for i in range(1, 13)]:
        return out
    hour = int(hours[0])
    suffix = {'morning': 'sáng', 'afternoon': 'chiều', 'evening': 'tối'}[match[1].lower()]
    term = rf'\b(?:{hour}|{_HOURS["vi"][hour-1]}) giờ\b'
    if not re.search(rf"\b(?:{hour}|{_HOURS['en'][hour-1]})\s+$", source[:match.start()], re.IGNORECASE):
        return out
    return re.sub(rf'({term})(?: (?:sáng|trưa|chiều|tối|đêm))?(?=[.!?]*\s*$)',
                  rf'\1 {suffix} mai', out, flags=re.IGNORECASE)


def risk(source: str, out: str, src: str, tgt: str) -> str:
    """Cờ thận trọng để giữ phụ đề nhưng không đọc; không phải bộ chấm chất lượng."""
    if {src, tgt} != {'en', 'vi'}:
        return ''
    if _numbers(source, src) != _numbers(out, tgt):
        return 'khác chữ số'
    en, vi = (source, out) if src == 'en' else (out, source)
    tomorrow = re.search(r'\btomorrow\b', mt_input(en, 'en'), re.IGNORECASE)
    if tomorrow and not re.search(r'\bmai\b', vi, re.IGNORECASE):
        return 'thiếu ngày mai'
    if not tomorrow and re.search(r'\b(ngày|sáng|trưa|chiều|tối|đêm) mai\b', vi, re.IGNORECASE):
        return 'khác ngày'
    if re.search(r'\bafternoon\b', en, re.IGNORECASE) and re.search(r'\b(sáng|trưa|tối|đêm)\b', vi, re.IGNORECASE) and not re.search(r'\bchiều\b', vi, re.IGNORECASE):
        return 'khác buổi trong ngày'
    if _negated(source, src) != _negated(out, tgt):
        return 'có thể đổi nghĩa phủ định'
    if tgt == 'en' and re.search(r'\bshut up\b', out, re.IGNORECASE) and not re.search(r'\b(im|câm)\b', source, re.IGNORECASE):
        return 'câu mệnh lệnh bất thường'
    return ''


class Draft:
    """Một yêu cầu MT đang chạy tối đa trên mỗi lane. Không nói bản nháp."""
    def __init__(self, lane):
        self.lane = lane
        self.prev = []
        self.stable = ''
        self.frames = 0
        self.last_at = 0
        self.job = None
        self.result = None
        self.closed = False

    def observe(self, text: str, frames: int):
        words = text.split()
        if not words:
            self.prev = []
            return
        agreed = 0
        for x, y in zip(words, self.prev):
            if x != y:
                break
            agreed += 1
        self.prev = words
        prefix = ' '.join(words[:agreed])
        if not prefix or prefix == self.stable or agreed < 2:
            return
        lane = self.lane
        if frames < 10 or frames - self.last_at < max(4, lane.settings.partial_interval_ms // 20):
            return
        if self.job and not self.job.done():
            return
        self.last_at = frames
        self.stable = prefix
        uid = f'{lane.lane}-{lane._utterance_seq + 1}'
        lane.emit(asr_partial(lane.session_id, lane.lane, uid, prefix, lane.src_lang))
        self.job = asyncio.create_task(self._translate(prefix, uid))

    async def _translate(self, prefix, uid):
        lane = self.lane
        try:
            mt = await asyncio.to_thread(lane._translate_locked, prefix, lane.src_lang, lane.tgt_lang)
            if not self.closed and mt.text.strip():
                self.result = (prefix, mt)
                lane.emit(mt_partial(lane.session_id, lane.lane, uid, mt.text, prefix,
                                     lane.src_lang, lane.tgt_lang, mt.elapsed_ms))
        except Exception as exc:  # noqa: BLE001 - lỗi bản nháp không được làm mất bản chốt
            log.debug('Bỏ qua lỗi dịch tạm: %s', type(exc).__name__)

    async def finish(self, text: str):
        if self.job and text == self.stable:
            await self.job
        self.discard()
        if self.result and self.result[0] == text:
            return self.result[1]
        return None

    def discard(self):
        self.closed = True
        if self.job and not self.job.done():
            self.job.cancel()
