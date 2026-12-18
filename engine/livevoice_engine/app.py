"""FastAPI app: `/health`, `/metrics`, `/ws/session`."""

from __future__ import annotations

import logging
import tempfile
from pathlib import Path

from fastapi import FastAPI, WebSocket

from . import CLIENT_VERSION, __version__
from .config import Settings, load_settings
from .langs import LANG_NAMES, SUPPORTED_LANGS
from .providers.registry import ProviderRegistry
from .store.db import MetricsStore
from .ws import handle_session

log = logging.getLogger(__name__)


def create_app(settings: Settings | None = None) -> FastAPI:
    cfg = settings or load_settings()

    db_path = cfg.db_path
    if not db_path:
        db_path = str(Path(tempfile.gettempdir()) / "livevoice" / "metrics.db")

    app = FastAPI(title="LiveVoice Engine", version=__version__)
    registry = ProviderRegistry(cfg)
    store = MetricsStore(db_path)
    # Warm heavy providers before accepting a session so first-utterance RTF
    # does not include model loading. Errors are logged and normal fallback stays.
    if cfg.warmup:
        registry.warmup()

    app.state.settings = cfg
    app.state.registry = registry
    app.state.store = store

    @app.get("/health")
    def health() -> dict:
        providers = registry.get()
        return {
            "status": "ok",
            "version": __version__,
            "clientVersion": CLIENT_VERSION,
            "providers": providers.describe(),
            "fallbacks": registry.fallbacks + registry.runtime_fallbacks(),
            "budgetMs": cfg.budget_ms,
            "config": cfg.describe(),
            # Danh sách ngôn ngữ engine thực sự cam kết, cùng nguồn với
            # `langs.SUPPORTED_LANGS` — app đối chiếu để không cho chọn ngoài danh mục.
            "languages": [
                {"code": code, "name": LANG_NAMES.get(code, code)} for code in SUPPORTED_LANGS
            ],
        }

    @app.get("/metrics")
    def metrics_summary() -> dict:
        return store.summary()

    @app.websocket("/ws/session")
    async def ws_session(ws: WebSocket) -> None:
        await handle_session(ws, cfg, registry, store)

    @app.on_event("shutdown")
    def _shutdown() -> None:
        store.close()

    return app


def __getattr__(name: str):
    # Chỉ tạo app mặc định khi chạy dạng uvicorn livevoice_engine.app:app.
    # CLI đã tạo app theo settings riêng; không nạp model và mở DB hai lần.
    if name != 'app':
        raise AttributeError(name)
    app = create_app()
    globals()['app'] = app
    return app
