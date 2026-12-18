"""Optional engine-side audio LLM provider (one request per utterance).

Contract
--------
``LV_HEAR_BASE`` is the **full endpoint URL** (e.g.
``https://host/v1/audio/translate``); ``LV_HEAR_MODEL`` and ``LV_HEAR_KEY`` are
sent in the JSON body / ``Authorization: Bearer`` header.  A single POST gets
the utterance PCM (s16le, base64) and must answer with source text, translation
and detected language::

    {"source": "...", "translation": "...", "lang": "en"}

``text``/``translated``/``source_lang`` are accepted as aliases.  Anything else
(missing field, non-2xx, timeout, bad JSON) raises ``ProviderUnavailable`` so the
orchestrator keeps the normal ASR -> MT -> TTS path.

The provider is only constructed when all three settings are present (see
``Settings.hear_enabled``); stdlib only — no new dependency.
"""

from __future__ import annotations

import base64
import json
import time
import urllib.request

from .base import HearResult, ProviderUnavailable

__all__ = ["HearAudioLlm"]


class HearAudioLlm:
    name = "hear-audio-llm"

    def __init__(self, base_url: str, model: str, api_key: str, timeout_s: float = 15.0) -> None:
        if not base_url.strip() or not model.strip() or not api_key.strip():
            raise ProviderUnavailable(self.name, "thiếu LV_HEAR_BASE/LV_HEAR_MODEL/LV_HEAR_KEY")
        self.base_url = base_url.strip()
        self.model = model.strip()
        self.api_key = api_key.strip()
        self.timeout_s = timeout_s

    def hear(
        self,
        pcm: bytes,
        sample_rate: int,
        src_lang: str | None,
        tgt_lang: str,
    ) -> HearResult:
        started = time.perf_counter()
        body = {
            "model": self.model,
            "audio": base64.b64encode(pcm).decode("ascii"),
            "sample_rate": sample_rate,
            "source_lang": src_lang or "auto",
            "target_lang": tgt_lang,
        }
        request = urllib.request.Request(
            self.base_url,
            data=json.dumps(body).encode("utf-8"),
            headers={
                "Content-Type": "application/json",
                "Authorization": f"Bearer {self.api_key}",
            },
            method="POST",
        )
        # URLError/TimeoutError/HTTPError đều là OSError; JSON hỏng là ValueError.
        try:
            with urllib.request.urlopen(request, timeout=self.timeout_s) as response:
                payload = json.loads(response.read().decode("utf-8"))
        except (OSError, ValueError) as exc:
            raise ProviderUnavailable(self.name, f"gọi dịch vụ thất bại: {exc}") from exc

        if not isinstance(payload, dict):
            raise ProviderUnavailable(self.name, "phản hồi không phải JSON object")

        source = str(payload.get("source", payload.get("text", "")) or "").strip()
        translation = str(payload.get("translation", payload.get("translated", "")) or "").strip()
        lang = str(payload.get("lang", payload.get("source_lang", src_lang or "auto")) or "").strip()
        if not source or not translation or not lang:
            raise ProviderUnavailable(self.name, "phản hồi thiếu source/translation/lang")

        return HearResult(
            source=source,
            translation=translation,
            lang=lang,
            elapsed_ms=int((time.perf_counter() - started) * 1000),
        )
