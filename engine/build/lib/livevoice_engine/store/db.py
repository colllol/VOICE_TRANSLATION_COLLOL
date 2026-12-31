"""SQLite lưu phiên và metrics. Không lưu audio, không lưu nội dung câu."""

from __future__ import annotations

import sqlite3
import threading
import time
from dataclasses import dataclass
from pathlib import Path

SCHEMA = """
CREATE TABLE IF NOT EXISTS session (
    id            TEXT PRIMARY KEY,
    mode          TEXT NOT NULL,
    direction     TEXT NOT NULL,
    source_lang   TEXT NOT NULL,
    target_lang   TEXT NOT NULL,
    engine_asr    TEXT,
    engine_nmt    TEXT,
    engine_tts    TEXT,
    started_at    REAL NOT NULL,
    ended_at      REAL,
    utterances    INTEGER NOT NULL DEFAULT 0
);

CREATE TABLE IF NOT EXISTS metric (
    id            INTEGER PRIMARY KEY AUTOINCREMENT,
    session_id    TEXT NOT NULL,
    utterance_id  TEXT NOT NULL,
    lane          TEXT NOT NULL,
    asr_ms        INTEGER NOT NULL,
    mt_ms         INTEGER NOT NULL,
    tts_ms        INTEGER NOT NULL,
    e2e_ms        INTEGER NOT NULL,
    rtf           REAL NOT NULL,
    tier          TEXT NOT NULL,
    created_at    REAL NOT NULL,
    FOREIGN KEY (session_id) REFERENCES session(id)
);

CREATE INDEX IF NOT EXISTS idx_metric_session ON metric(session_id);
"""


@dataclass(slots=True)
class SessionRow:
    id: str
    mode: str
    direction: str
    source_lang: str
    target_lang: str
    engine_asr: str
    engine_nmt: str
    engine_tts: str


class MetricsStore:
    """Ghi metrics tuần tự bằng một lock — đủ cho tải một người dùng."""

    def __init__(self, path: str | Path) -> None:
        self.path = str(path)
        if self.path != ":memory:":
            Path(self.path).parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.Lock()
        self._conn = sqlite3.connect(self.path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        with self._lock:
            self._conn.executescript(SCHEMA)
            self._conn.commit()

    def start_session(self, row: SessionRow) -> None:
        with self._lock:
            self._conn.execute(
                """INSERT OR REPLACE INTO session
                   (id, mode, direction, source_lang, target_lang,
                    engine_asr, engine_nmt, engine_tts, started_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    row.id,
                    row.mode,
                    row.direction,
                    row.source_lang,
                    row.target_lang,
                    row.engine_asr,
                    row.engine_nmt,
                    row.engine_tts,
                    time.time(),
                ),
            )
            self._conn.commit()

    def end_session(self, session_id: str) -> None:
        with self._lock:
            self._conn.execute(
                "UPDATE session SET ended_at = ? WHERE id = ?", (time.time(), session_id)
            )
            self._conn.commit()

    def add_metric(
        self,
        session_id: str,
        utterance_id: str,
        lane: str,
        asr_ms: int,
        mt_ms: int,
        tts_ms: int,
        e2e_ms: int,
        rtf: float,
        tier: str,
    ) -> None:
        with self._lock:
            self._conn.execute(
                """INSERT INTO metric
                   (session_id, utterance_id, lane, asr_ms, mt_ms, tts_ms, e2e_ms, rtf, tier, created_at)
                   VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    session_id,
                    utterance_id,
                    lane,
                    asr_ms,
                    mt_ms,
                    tts_ms,
                    e2e_ms,
                    rtf,
                    tier,
                    time.time(),
                ),
            )
            self._conn.execute(
                "UPDATE session SET utterances = utterances + 1 WHERE id = ?", (session_id,)
            )
            self._conn.commit()

    def summary(self) -> dict[str, float | int]:
        with self._lock:
            row = self._conn.execute(
                """SELECT COUNT(*) AS n,
                          COALESCE(AVG(e2e_ms), 0) AS mean_e2e,
                          COALESCE(MIN(e2e_ms), 0) AS min_e2e,
                          COALESCE(MAX(e2e_ms), 0) AS max_e2e,
                          COALESCE(AVG(rtf), 0) AS mean_rtf
                   FROM metric"""
            ).fetchone()
            sessions = self._conn.execute("SELECT COUNT(*) FROM session").fetchone()[0]
        return {
            "sessions": int(sessions),
            "utterances": int(row["n"]),
            "meanE2eMs": round(float(row["mean_e2e"]), 1),
            "minE2eMs": int(row["min_e2e"]),
            "maxE2eMs": int(row["max_e2e"]),
            "meanRtf": round(float(row["mean_rtf"]), 3),
        }

    def close(self) -> None:
        with self._lock:
            self._conn.close()
