"""Giao diện cửa sổ Windows cho LiveVoice V3 (PySide6 / Qt6, LGPL) — giao diện kính.

Cửa sổ này **điều khiển** engine FastAPI có sẵn tại 127.0.0.1:<port>:
- `/health` để đọc trạng thái engine, provider, ngôn ngữ hỗ trợ;
- `/ws/session` qua `livevoice_engine.client.LiveVoiceClient` để mở phiên thật,
  nhận `asr.final`, `mt.final`, `metrics`, `error`, `tts.chunk` và hiển thị
  phụ đề / độ trễ trực tiếp.

Hai chế độ dịch (thanh chế độ trên cùng):
1. **Dịch từ Micro**: thu PCM từ micro vật lý, gửi qua lane ``out``; bật
   **Đọc bản dịch** mới phát tiếng dịch ra tai nghe, tắt thì chỉ hiện chữ.
2. **Dịch từ App**: thu tiếng của ứng dụng khác (Zalo/Meet/Zoom…) từ một bus
   ảo (VB-CABLE, Voicemeeter…), gửi qua lane ``in``. Chiều ngược "tôi nói →
   app nghe tiếng dịch" vẫn do `pc_bridge.py` đảm nhiệm (xem docs/PC-BRIDGE.md).

Thiết bị mặc định luôn được lọc trước theo cùng quy tắc an toàn của
`pc_bridge`: thiết bị vật lý thật cho micro/tai nghe, bus ảo khác nhau cho
đường thu tiếng app; Sound Mapper và đường trộn bị loại khỏi danh sách.
Mục mặc định của Windows (sounddevice.default) được đánh dấu trong danh
sách và được ưu tiên khi bật Cài đặt "Ưu tiên thiết bị mặc định của máy".

**Kiểm tra bằng file** là đường kiểm thử phụ: phát lại một file WAV qua
engine để xem Nhận dạng / Bản dịch / Độ trễ.

Âm thanh chỉ truyền dạng PCM qua /ws/session tới engine cục bộ; ứng dụng
không ghi âm ra đĩa. Nhật ký chỉ ghi khi bật Cài đặt "Ghi nhật ký ra file";
tóm tắt cuộc trò chuyện chỉ lưu khi người dùng chủ động bấm lưu.
"""

from __future__ import annotations

import argparse
import array
import asyncio
import base64
import collections
import json
import math
import queue
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
import wave
from pathlib import Path

from PySide6.QtCore import (
    QEasingCurve,
    QEvent,
    QObject,
    Property,
    QPropertyAnimation,
    QRectF,
    QSettings,
    Qt,
    QThread,
    QTimer,
    Signal,
    Slot,
)
from PySide6.QtGui import (
    QColor,
    QFont,
    QIcon,
    QLinearGradient,
    QPainter,
    QPainterPath,
    QPalette,
    QPen,
    QRadialGradient,
    QTransform,
)
from PySide6.QtWidgets import (
    QAbstractItemView,
    QButtonGroup,
    QApplication,
    QCheckBox,
    QComboBox,
    QDialog,
    QDialogButtonBox,
    QFileDialog,
    QFormLayout,
    QFrame,
    QGridLayout,
    QGroupBox,
    QHBoxLayout,
    QInputDialog,
    QLabel,
    QLineEdit,
    QListWidget,
    QMainWindow,
    QMessageBox,
    QPlainTextEdit,
    QPushButton,
    QScrollArea,
    QSizePolicy,
    QSpinBox,
    QStatusBar,
    QStyle,
    QStyleOptionButton,
    QTableWidget,
    QTableWidgetItem,
    QVBoxLayout,
    QWidget,
)

from livevoice_engine.client import LiveVoiceClient
from livevoice_engine.pc_bridge import (
    BANNED_MIC_EARS,
    BYTES_PER_FRAME,
    FORMAT,
    LaneAudio,
    SAMPLES_PER_FRAME,
    VIRTUAL_BUS,
)

# Runtime cài (python314._pth) chỉ thêm runtime/Lib/site-packages chứ không thêm
# thư mục app — bảo đảm các module cạnh livevoice_gui.py luôn import được.
_HERE = str(Path(__file__).resolve().parent)
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

from summary_ai import (  # noqa: E402
    DEFAULT_MODEL as OPENROUTER_DEFAULT_MODEL,
    SummaryAiError,
    check_openrouter_key,
    summarize_with_openrouter,
)
import app_audio_routing  # noqa: E402
import wasapi_loopback
try:
    import model_manager
except Exception:  # pragma: no cover - thiếu module thì ẩn mục cài model
    model_manager = None  # type: ignore[assignment]  # noqa: E402
from summary_export import (  # noqa: E402
    SUMMARY_FILTER,
    ensure_suffix,
    format_for_suffix,
    save_summary,
    split_lines,
)

HERE = Path(__file__).resolve().parent
APP_VERSION = "3.0.0-win4-gui4"

# ---------------------------------------------------------------------------
# Liquid Glass sáng (Light Liquid Glass): nền gradient sáng có shimmer lướt,
# thẻ kính trắng mờ viền sáng, chữ đậm xanh-than đạt tương phản ≥ 4.5:1.
# Các màu nền (Backdrop Palette) do người dùng chọn bằng Segmented Control
# trong Cài đặt, hiệu ứng "ống nước lắc ngang" được vẽ trong LiquidBackdrop.
# Nguồn phong cách: ui-ux-pro-max (glassmorphism + bright shimmer).
# ---------------------------------------------------------------------------
C_BG_TOP = "#F6FAFF"
C_BG_BOTTOM = "#E7F0FF"
C_GLOW_A = "#BFDBFE"
C_GLOW_B = "#A5F3FC"
C_FG = "#0F2544"
C_MUTED = "#48607E"
C_ACCENT = "#0284C7"
C_ACCENT_DEEP = "#0369A1"
C_SUCCESS = "#047857"
C_DANGER = "#B91C1C"
C_GLASS = "rgba(255,255,255,0.72)"
C_GLASS_HI = "rgba(255,255,255,0.88)"
C_GLASS_BORDER = "rgba(255,255,255,0.92)"
C_FIELD = "rgba(255,255,255,0.78)"

# Màu nền Liquid Glass trong Cài đặt (Segmented Control): mỗi lựa chọn là một
# bộ 3 màu (đầu gradient, giữa, cuối) lắc ngang như chất lỏng trong ống.
LIQUID_PALETTES: dict[str, dict] = {
    "sky": {
        "label": "Bầu trời",
        "top": "#FFF7ED",
        "mid": "#DBEAFE",
        "bottom": "#FCE7F3",
        "glow_a": "#FDE68A",
        "glow_b": "#67E8F9",
        "glow_c": "#F9A8D4",
        "swatch": "#38BDF8",
    },
    "aurora": {
        "label": "Cực quang",
        "top": "#F5F3FF",
        "mid": "#DDD6FE",
        "bottom": "#CCFBF1",
        "glow_a": "#C4B5FD",
        "glow_b": "#5EEAD4",
        "glow_c": "#FBCFE8",
        "swatch": "#A78BFA",
    },
    "peach": {
        "label": "Hồng đào",
        "top": "#FFF7ED",
        "mid": "#FED7AA",
        "bottom": "#FCE7F3",
        "glow_a": "#FDBA74",
        "glow_b": "#F9A8D4",
        "glow_c": "#FDE68A",
        "swatch": "#FB923C",
    },
    "mint": {
        "label": "Bạc hà",
        "top": "#ECFDF5",
        "mid": "#A7F3D0",
        "bottom": "#CFFAFE",
        "glow_a": "#6EE7B7",
        "glow_b": "#67E8F9",
        "glow_c": "#BBF7D0",
        "swatch": "#34D399",
    },
}
PALETTE_ORDER = ("sky", "aurora", "peach", "mint")

QSS = f"""
QMainWindow, QWidget#root {{ background: transparent; color: {C_FG}; }}
QFrame#card, QGroupBox#glass {{
    background: {C_GLASS}; border: 1px solid {C_GLASS_BORDER}; border-radius: 20px;
}}
QLabel#title {{ font-size: 20px; font-weight: 700; color: {C_FG}; }}
QLabel#subtitle {{ font-size: 12px; color: {C_MUTED}; }}
QLabel#statusOk {{ color: {C_SUCCESS}; font-size: 13px; font-weight: 600; }}
QLabel#statusBad {{ color: {C_DANGER}; font-size: 13px; font-weight: 600; }}
QLabel#fieldError {{ color: {C_DANGER}; font-size: 12px; font-weight: 600; }}
QLabel#subtitleText {{ font-size: 14px; color: {C_FG}; }}
QLabel#translatedText {{ font-size: 19px; font-weight: 700; color: {C_FG}; }}
QLabel#Pill {{ background: {C_GLASS_HI}; border: 1px solid {C_GLASS_BORDER};
              border-radius: 14px; color: {C_FG}; font-weight: 600; font-size: 12px; }}
QLabel#dotOk {{ color: {C_SUCCESS}; font-size: 15px; font-weight: 700; }}
QLabel#dotBad {{ color: {C_DANGER}; font-size: 15px; font-weight: 700; }}
QGroupBox#glass {{ font-weight: 600; margin-top: 10px; }}
QGroupBox#glass::title {{ subcontrol-origin: margin; left: 16px; padding: 0 8px; color: {C_FG}; }}
QComboBox, QSpinBox, QPlainTextEdit, QLineEdit {{
    background: {C_FIELD}; color: {C_FG}; border: 1px solid rgba(148,163,184,0.42);
    border-radius: 15px; padding: 6px 12px; font-size: 13px;
}}
QComboBox {{ min-height: 34px; }}
QComboBox::drop-down {{ border: none; width: 28px; background: transparent; }}
QComboBox::down-arrow {{ image: url(:/qt-project.org/styles/commonstyle/images/arrow-down-16.png); width: 12px; height: 12px; }}
QSpinBox, QLineEdit {{ min-height: 34px; }}
QSpinBox::up-button, QSpinBox::down-button {{ width: 24px; border: none; background: transparent; }}
QSpinBox::up-arrow {{ image: url(:/qt-project.org/styles/commonstyle/images/arrow-up-16.png); width: 10px; height: 10px; }}
QSpinBox::down-arrow {{ image: url(:/qt-project.org/styles/commonstyle/images/arrow-down-16.png); width: 10px; height: 10px; }}
QComboBox:focus, QSpinBox:focus, QPlainTextEdit:focus, QLineEdit:focus {{
    border: 1px solid {C_ACCENT}; background: rgba(255,255,255,0.94);
}}
QComboBox QAbstractItemView {{
    background: #FFFFFF; color: {C_FG}; border: 1px solid rgba(148,163,184,0.42);
    border-radius: 12px; selection-background-color: #BAE6FD; selection-color: {C_FG};
}}
QCheckBox {{ font-size: 13px; font-weight: 600; spacing: 8px; color: {C_FG}; }}
QLabel {{ color: {C_FG}; }}
QCheckBox::indicator {{ width: 20px; height: 20px; border-radius: 10px;
    border: 1px solid rgba(100,116,139,0.45); background: {C_FIELD}; }}
QCheckBox::indicator:hover {{ border-color: {C_ACCENT}; }}
QCheckBox::indicator:checked {{
    background: qlineargradient(x1:0, y1:0, x2:1, y2:1, stop:0 #38BDF8, stop:1 #0284C7);
    border-color: #0284C7;
}}
QPushButton {{
    background: {C_GLASS}; color: {C_FG}; border: 1px solid rgba(148,163,184,0.45);
    border-radius: 16px; padding: 7px 14px; font-size: 13px; font-weight: 600; min-height: 36px;
}}
QPushButton:hover {{ background: {C_GLASS_HI}; border-color: rgba(2,132,199,0.6); }}
QPushButton:pressed {{
    background: rgba(125,211,252,0.45); border-color: {C_ACCENT};
    padding: 9px 14px 5px 14px;
}}
QPushButton:disabled {{ color: #94A3B8; background: rgba(255,255,255,0.45); }}
QPushButton#primary {{
    background: qlineargradient(x1:0, y1:0, x2:1, y2:0, stop:0 #0284C7, stop:1 #4F46E5);
    color: #FFFFFF; border: 1px solid rgba(56,189,248,0.7); font-size: 15px; min-height: 44px;
}}
QPushButton#primary:hover {{ background: qlineargradient(x1:0, y1:0, x2:1, y2:0, stop:0 #0EA5E9, stop:1 #6366F1); }}
QPushButton#primary:pressed {{
    background: qlineargradient(x1:0, y1:0, x2:1, y2:0, stop:0 #0369A1, stop:1 #4338CA);
    padding: 9px 14px 7px 14px;
}}
QPushButton#primary:disabled {{
    background: rgba(148,163,184,0.30); color: #64748B; border: 1px solid rgba(148,163,184,0.30);
}}
QPushButton#modeTab {{
    background: transparent; border: 1px solid transparent; border-radius: 16px;
    color: {C_MUTED}; font-size: 13px; font-weight: 700; padding: 7px 16px; min-height: 36px;
}}
QPushButton#modeTab:hover {{ color: {C_FG}; border-color: rgba(2,132,199,0.35); }}
QPushButton#modeTab:checked {{
    background: rgba(255,255,255,0.92); border: 1px solid rgba(56,189,248,0.70); color: {C_FG};
}}
QPushButton#danger {{ color: {C_DANGER}; border-color: rgba(185,28,28,0.40); }}
QPushButton#danger:hover {{ background: rgba(254,226,226,0.85); }}
QTableWidget {{
    background: rgba(255,255,255,0.65); color: {C_FG}; border: 1px solid rgba(148,163,184,0.35);
    border-radius: 14px; gridline-color: rgba(148,163,184,0.20); font-size: 12px;
}}
QTableWidget::item {{ padding: 3px 6px; }}
QHeaderView {{ background: transparent; border: none; }}
QHeaderView::section {{
    background: rgba(226,232,240,0.85); color: {C_FG}; border: none;
    border-bottom: 1px solid rgba(148,163,184,0.35);
    padding: 5px 8px; font-weight: 700; font-size: 12px;
}}
QPlainTextEdit {{
    background: rgba(255,255,255,0.65); color: {C_FG};
    border: 1px solid rgba(148,163,184,0.35); border-radius: 14px; padding: 6px;
    selection-background-color: rgba(56,189,248,0.35);
}}
QStatusBar {{ color: {C_FG}; font-size: 12px; background: rgba(255,255,255,170); border-top: 1px solid rgba(255,255,255,0.9); }}
QStatusBar::item {{ border: none; }}
QScrollBar:vertical {{ background: transparent; width: 10px; margin: 2px; }}
QScrollBar::handle:vertical {{ background: rgba(100,116,139,0.35); border-radius: 5px; min-height: 30px; }}
QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical {{ height: 0px; }}
QScrollBar:horizontal {{ background: transparent; height: 10px; margin: 2px; }}
QScrollBar::handle:horizontal {{ background: rgba(100,116,139,0.35); border-radius: 5px; min-width: 30px; }}
QScrollBar::add-line:horizontal, QScrollBar::sub-line:horizontal {{ width: 0px; }}
QDialog {{ background: transparent; color: {C_FG}; }}
QDialogButtonBox QPushButton {{ min-width: 84px; }}
"""


class LiquidBackdrop(QWidget):
    """Nền Liquid Glass sáng: gradient 3 điểm màu + quầng kính + dải Shimmer.

    ``phase`` (0..1) dịch dải sáng Shimmer/Shine lướt ngang và lắc nhẹ quầng;
    MainWindow cập nhật phase bằng QTimer khi không giảm chuyển động. Chọn
    màu nền qua :meth:`set_palette` đổi bộ 3 màu hiện hoạt.
    """

    def __init__(self, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.setObjectName("glassbg")
        self._palette_id = "sky"
        self._phase = 0.0

    @property
    def palette_id(self) -> str:
        return self._palette_id

    @staticmethod
    def _make_background(width: int, height: int, palette_id: str, phase: float = 0.0):
        """Vẽ nền tĩnh một lần vào QPixmap (gradient + 3 quầng + shimmer).

        Tránh vẽ lại 3 QRadialGradient lớn và QLinearGradient mỗi lần
        ``paintEvent``: trước đây shimmer 25 FPS bắt toàn bộ cửa sổ vẽ lại
        nền bằng CPU, là nguồn chính gây lag/đơ trên máy yếu.
        """
        from PySide6.QtGui import QPixmap

        pix = QPixmap(max(1, width), max(1, height))
        pix.fill(Qt.transparent)
        painter = QPainter(pix)
        painter.setRenderHint(QPainter.Antialiasing, True)
        w, h = max(1, width), max(1, height)
        c = LIQUID_PALETTES.get(palette_id, LIQUID_PALETTES["sky"])
        grad = QLinearGradient(0, 0, w, h)
        grad.setColorAt(0.0, QColor(c["top"]))
        grad.setColorAt(0.48, QColor(c["mid"]))
        grad.setColorAt(1.0, QColor(c["bottom"]))
        painter.fillRect(0, 0, w, h, grad)
        painter.setPen(Qt.NoPen)
        sway = math.sin(phase * math.tau) * w * 0.025
        for cx, cy, rx, ry, key, alpha in (
            (0.62, -0.18, 0.70, 0.62, "glow_a", 135),
            (-0.18, 0.62, 0.62, 0.55, "glow_b", 112),
            (0.86, 0.78, 0.58, 0.52, "glow_c", 130),
        ):
            glow = QColor(c[key])
            glow.setAlpha(alpha)
            rg = QRadialGradient(cx * w + sway, cy * h, max(rx, ry) * max(w, h) * 0.5)
            rg.setColorAt(0.0, glow)
            faded = QColor(glow)
            faded.setAlpha(0)
            rg.setColorAt(1.0, faded)
            painter.setBrush(rg)
            painter.drawEllipse(int(cx * w + sway - rx * w / 2), int(cy * h - ry * h / 2),
                                int(rx * w), int(ry * h))
        # Dải shimmer (vị trí theo phase) vẽ trực tiếp vào pixmap.
        sw = max(1.0, w * 0.34)
        x0 = -sw + phase * (w + 2 * sw)
        sgrad = QLinearGradient(x0, 0, x0 + sw, 0)
        shine = QColor(255, 255, 255, 0)
        shine_hot = QColor(255, 255, 255, 112)
        sgrad.setColorAt(0.0, shine)
        sgrad.setColorAt(0.5, shine_hot)
        sgrad.setColorAt(1.0, shine)
        painter.setBrush(sgrad)
        painter.setPen(Qt.NoPen)
        back = QTransform()
        back.translate(x0 + sw * 0.5, h * 0.5)
        back.shear(0.45, 0.0)
        painter.save()
        painter.setTransform(back * painter.transform())
        painter.drawRect(-sw * 0.5, -h * 0.5, sw, h)
        painter.restore()
        hot = QColor(c["glow_b"])
        hot.setAlpha(70)
        painter.setBrush(hot)
        painter.drawRect(int(x0 + sw * 0.42), 0, max(1, int(sw * 0.16)), h)
        painter.end()
        return pix

    def set_palette(self, palette_id: str) -> None:
        if palette_id not in LIQUID_PALETTES:
            palette_id = "sky"
        if palette_id == self._palette_id:
            return
        self._palette_id = palette_id
        self._cached_pixmap = None
        self.update()

    def set_phase(self, value: float) -> None:
        self._phase = float(value) % 1.0
        # Cache vẫn dùng được: chuyển động shimmer chỉ cần service/refresh
        # nhẹ, không bắt buộc vẽ lại gradient nền đắt đỏ mỗi khung.
        self.update()

    def _colors(self) -> dict:
        return LIQUID_PALETTES.get(self._palette_id, LIQUID_PALETTES["sky"])

    def _paint_shimmer(self, painter: QPainter, width: int, height: int) -> None:
        c = self._colors()
        w = max(1.0, width * 0.34)
        x0 = -w + self._phase * (width + 2 * w)
        grad = QLinearGradient(x0, 0, x0 + w, 0)
        shine = QColor(255, 255, 255, 0)
        shine_hot = QColor(255, 255, 255, 112)
        grad.setColorAt(0.0, shine)
        grad.setColorAt(0.5, shine_hot)
        grad.setColorAt(1.0, shine)
        painter.setBrush(grad)
        painter.setPen(Qt.NoPen)
        back = QTransform()
        back.translate(x0 + w * 0.5, height * 0.5)
        back.shear(0.45, 0.0)
        painter.save()
        painter.setTransform(back * painter.transform())
        painter.drawRect(-w * 0.5, -height * 0.5, w, height)
        painter.restore()
        # Viền nắng mỏng phía trên dải sáng.
        hot = QColor(c["glow_b"])
        hot.setAlpha(70)
        painter.setBrush(hot)
        painter.drawRect(int(x0 + w * 0.42), 0, max(1, int(w * 0.16)), height)

    def paintEvent(self, event) -> None:  # noqa positioning N802 (Qt)
        rect = self.rect()
        key = (rect.width(), rect.height(), self._palette_id)
        if getattr(self, "_cached_key", None) != key or getattr(self, "_cached_pixmap", None) is None:
            self._cached_key = key
            self._cached_pixmap = self._make_background(rect.width(), rect.height(), self._palette_id)
        painter = QPainter(self)
        painter.drawPixmap(rect, self._cached_pixmap)
        painter.end()
        super().paintEvent(event)


def clamp_to_screen(widget: QWidget, width: int, height: int, margin: int = 48) -> None:
    """Giữ cửa sổ luôn nhỏ hơn vùng làm việc của màn hình, kể cả màn 1366x768.

    Dùng ``availableGeometry`` của màn hình chứa cửa sổ (hoặc màn hình chính),
    trừ đi viền cửa sổ hệ thống ước lượng để không tràn cạnh dưới/phải.
    """
    screen = widget.screen() or QApplication.primaryScreen()
    if screen is None:
        widget.resize(width, height)
        return
    avail = screen.availableGeometry()
    max_w = max(320, avail.width() - margin)
    max_h = max(240, avail.height() - margin)
    widget.setMaximumSize(max_w, max_h)
    # Trên màn nhỏ hơn mức tối thiểu thiết kế, hạ mức tối thiểu xuống để
    # cửa sổ thực sự nhỏ hơn màn hình thay vì kẹt ở mức tối thiểu cũ.
    _min = widget.minimumSize()
    if _min.width() > max_w:
        widget.setMinimumWidth(max_w)
    if _min.height() > max_h:
        widget.setMinimumHeight(max_h)
    widget.resize(min(width, max_w), min(height, max_h))


class GlassBackground(LiquidBackdrop):
    """Alias cũ — giữ tương thích với test/khung chính hiện tại."""


class WrapCheckBox(QCheckBox):
    """QCheckBox có nhãn tự xuống dòng để không làm tràn ngang trên máy nhỏ.

    ``QCheckBox`` không có ``setWordWrap`` như ``QLabel``; thay vào đó giới
    hạn ``minimumSizeHint`` nhỏ để layout thu hẹp và nhãn hiển thị dạng
    nhiều dòng khi cửa sổ hẹp (văn bản vẫn nguyên vẹn).
    """

    def __init__(self, text: str = "", parent: QWidget | None = None) -> None:
        super().__init__(text, parent)
        self.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Minimum)

    def minimumSizeHint(self):  # noqa N802 (Qt)
        hint = super().minimumSizeHint()
        # QCheckBox không có setWordWrap; báo bề ngang tối thiểu nhỏ để layout
        # cho nhãn xuống dòng thay vì ép tràn ngang trên máy nhỏ.
        hint.setWidth(min(hint.width(), 120))
        return hint

    def paintEvent(self, event) -> None:  # noqa N802 (Qt)
        super().paintEvent(event)
        if not self.isChecked():
            return
        rect = self.style().subElementRect(
            QStyle.SubElement.SE_CheckBoxIndicator, self.styleOption(), self
        )
        painter = QPainter(self)
        painter.setRenderHint(QPainter.Antialiasing, True)
        pen = QPen(QColor(255, 255, 255), 2.4)
        pen.setCapStyle(Qt.PenCapStyle.RoundCap)
        pen.setJoinStyle(Qt.PenJoinStyle.RoundJoin)
        painter.setPen(pen)
        x1, y1 = rect.x() + rect.width() * 0.26, rect.y() + rect.height() * 0.52
        x2, y2 = rect.x() + rect.width() * 0.44, rect.y() + rect.height() * 0.70
        x3, y3 = rect.x() + rect.width() * 0.76, rect.y() + rect.height() * 0.30
        path = QPainterPath()
        path.moveTo(x1, y1)
        path.lineTo(x2, y2)
        path.lineTo(x3, y3)
        painter.drawPath(path)
        painter.end()

    def styleOption(self):  # noqa N802 — Qt helper
        opt = QStyleOptionButton()
        self.initStyleOption(opt)
        return opt


class JellyButton(QPushButton):
    """Nút bo tròn nhấn lún kiểu thạch: co nhẹ + lõm khi nhấn, bật lại đàn hồi.

    Dùng cho các nút chính; nút vẫn nhận click như QPushButton thường. Khi
    ``reduce_motion`` bật, không chạy animation (tránh giật trên màn yếu).
    """

    def __init__(self, text: str = "", parent: QWidget | None = None) -> None:
        super().__init__(text, parent)
        self._reduce_motion = False
        self._press = 0.0
        self.setMinimumHeight(36)

    def set_reduce_motion(self, value: bool) -> None:
        self._reduce_motion = bool(value)

    def _jelly(self) -> QPropertyAnimation:
        anim = QPropertyAnimation(self, b"jellyValue", self)
        anim.setDuration(240 if not self._reduce_motion else 0)
        anim.setEasingCurve(QEasingCurve.OutBack)
        return anim

    def mousePressEvent(self, event) -> None:  # noqa N802 — Qt override
        if self.isEnabled() and not self._reduce_motion:
            anim = self._jelly()
            anim.setStartValue(self._press)
            anim.setEndValue(1.0)
            anim.start()
            self._jelly_anim = anim
        super().mousePressEvent(event)

    def mouseReleaseEvent(self, event) -> None:  # noqa N802 — Qt override
        anim = self._jelly()
        anim.setStartValue(self._press)
        anim.setEndValue(0.0)
        anim.start()
        self._jelly_anim = anim
        super().mouseReleaseEvent(event)

    def _jelly_value(self) -> float:  # pragma: no cover - Qt property getter
        return self._press

    def _set_jelly_value(self, value: float) -> None:
        self._press = float(value)
        self.update()

    jellyValue = Property(float, _jelly_value, _set_jelly_value)

    def paintEvent(self, event) -> None:  # noqa N802 (Qt)
        if self._press <= 0.01 or self._reduce_motion:
            super().paintEvent(event)
            return
        painter = QPainter(self)
        painter.setRenderHint(QPainter.Antialiasing, True)
        w, h = max(1, self.width()), max(1, self.height())
        sx = 1.0 - self._press * 0.045
        sy = 1.0 - self._press * 0.085
        painter.translate(w / 2.0, h / 2.0 + self._press * 1.5)
        painter.scale(sx, sy)
        painter.translate(-w / 2.0, -h / 2.0)
        opt = QStyleOptionButton()
        self.initStyleOption(opt)
        self.style().drawControl(QStyle.ControlElement.CE_PushButton, opt, painter, self)
        painter.end()


class SegmentedPalette(QFrame):
    """Segmented Control chọn màu nền như ảnh mẫu, nền màu trượt như ống nước.

    Track xám nhạt, pill trắng trượt; khi nhấn, màu của phương án được đổ vào
    pill và lắc qua lắc lại (dãn rồi co) trước khi yên tại vị trí — đúng hiệu
    ứng "ống nước màu nằm ngang lắc qua lắc lại".
    """

    changed = Signal(str)

    def __init__(self, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.setObjectName("SegmentedPalette")
        self.setFixedHeight(44)
        self.setMinimumWidth(220)
        self._current = "sky"
        self._group = QButtonGroup(self)
        self._group.setExclusive(True)
        self._buttons: dict[str, QPushButton] = {}
        self._pill_x = 0.0
        self._pill_w = 0.0
        self._jelly = 0.0
        self._clicks: list[QPushButton] = []
        self._suppress_toggle = False
        lay = QHBoxLayout(self)
        lay.setContentsMargins(5, 5, 5, 5)
        lay.setSpacing(3)
        for pid in PALETTE_ORDER:
            info = LIQUID_PALETTES[pid]
            btn = QPushButton(info["label"])
            btn.setObjectName("segBtn")
            btn.setCheckable(True)
            btn.setFocusPolicy(Qt.StrongFocus)
            btn.setCursor(Qt.PointingHandCursor)
            btn.setToolTip(f"Nền {info['label']}")
            btn.clicked.connect(lambda _=False, p=pid: self.set_current(p))
            btn.setStyleSheet(
                "QPushButton#segBtn{background:transparent;border:1px solid transparent;"
                "border-radius:14px;color:#48607E;font-weight:600;font-size:12px;"
                "padding:6px 6px 6px 18px;}"
                "QPushButton#segBtn:hover{color:#0F2544;}"
                "QPushButton#segBtn:checked{color:#0F2544;font-weight:700;}"
                "QPushButton#segBtn:pressed{color:#0F2544;padding:7px 6px 5px 18px;}"
            )
            # chấm tròn màu phương án ở đầu nút được vẽ trong paintEvent.
            self._group.addButton(btn)
            lay.addWidget(btn, 1)
            self._buttons[pid] = btn
        self._group.buttonToggled.connect(self._on_toggled)
        self._buttons["sky"].setChecked(True)
        QTimer.singleShot(0, self._sync_pill)

    # -- API ---------------------------------------------------------------
    def current(self) -> str:
        return self._current

    def set_current(self, pid: str, *, animate: bool = True) -> None:
        if pid not in LIQUID_PALETTES:
            pid = "sky"
        old = self._current
        self._current = pid
        changed = pid != old
        btn = self._buttons.get(pid)
        if btn is not None and not btn.isChecked():
            # Ngăn _on_toggled lặp lại: nó sẽ tự xử lý animate; bản thân
            # set_current chỉ cần đồng bộ kiểm tra rồi hiệu ứng một lần.
            self._suppress_toggle = True
            try:
                btn.setChecked(True)
            finally:
                self._suppress_toggle = False
        if changed and animate and not self._reduce_motion():
            self._run_slosh()
        self._sync_pill(instant=not animate)
        if changed:
            self.changed.emit(pid)

    def set_reduce_motion(self, value: bool) -> None:
        self.setProperty("_slReduceMotion", bool(value))

    def _reduce_motion(self) -> bool:
        return bool(self.property("_slReduceMotion"))

    def _on_toggled(self, btn: QPushButton, checked: bool) -> None:
        if not checked or getattr(self, '_suppress_toggle', False):
            return
        for pid, b in self._buttons.items():
            if b is btn and pid != self._current:
                self._current = pid
                if not self._reduce_motion():
                    self._run_slosh()
                self.changed.emit(pid)
                break
        self._sync_pill()

    # -- hiệu ứng ống nước --------------------------------------------------
    def _run_slosh(self) -> None:
        anim = QPropertyAnimation(self, b"jellyValue", self)
        anim.setDuration(420)
        anim.setEasingCurve(QEasingCurve.OutBack)
        anim.setStartValue(0.0)
        anim.setKeyValueAt(0.25, 1.0)
        anim.setKeyValueAt(0.5, -0.45)
        anim.setKeyValueAt(0.75, 0.22)
        anim.setEndValue(0.0)
        anim.start()
        self._slosh_anim = anim

    def _jelly_value(self) -> float:
        return self._jelly

    def _set_jelly_value(self, value: float) -> None:
        self._jelly = float(value)
        self.update()

    jellyValue = Property(float, _jelly_value, _set_jelly_value)

    def _sync_pill(self, instant: bool = False) -> None:
        btn = self._buttons.get(self._current)
        if btn is None:
            return
        geo = btn.geometry()
        # Pill trượt theo bấm: nếu đang có animation dãn, đích vẫn đúng ô này.
        if self._reduce_motion():
            instant = True
        if instant:
            self._pill_x = float(geo.x())
            self._pill_w = float(geo.width())
            self.update()
        else:
            anim = QPropertyAnimation(self, b"pillX", self)
            anim.setDuration(300)
            anim.setEasingCurve(QEasingCurve.OutCubic)
            anim.setStartValue(self._pill_x)
            anim.setEndValue(float(geo.x()))
            target_w = float(geo.width())
            anim2 = QPropertyAnimation(self, b"pillW", self)
            anim2.setDuration(300)
            anim2.setEasingCurve(QEasingCurve.OutCubic)
            anim2.setStartValue(self._pill_w)
            anim2.setEndValue(target_w)
            anim.start()
            anim2.start()
            self._pill_anims = (anim, anim2)

    def _pill_x_get(self) -> float:
        return self._pill_x

    def _pill_x_set(self, value: float) -> None:
        self._pill_x = float(value)
        self.update()

    pillX = Property(float, _pill_x_get, _pill_x_set)

    def _pill_w_get(self) -> float:
        return self._pill_w

    def _pill_w_set(self, value: float) -> None:
        self._pill_w = float(value)
        self.update()

    pillW = Property(float, _pill_w_get, _pill_w_set)

    def resizeEvent(self, event) -> None:  # noqa N802 (Qt)
        super().resizeEvent(event)
        QTimer.singleShot(0, lambda: self._sync_pill(instant=True))

    # -- vẽ ------------------------------------------------------------------
    def _swatch(self, pid: str, x: int, y: int) -> None:
        painter = QPainter(self)
        painter.setRenderHint(QPainter.Antialiasing, True)
        info = LIQUID_PALETTES[pid]
        painter.setPen(Qt.NoPen)
        painter.setBrush(QColor(info["swatch"]))
        painter.drawEllipse(x, y, 9, 9)
        painter.setBrush(QColor(255, 255, 255, 150))
        painter.drawEllipse(x + 2, y + 2, 3, 3)
        painter.end()

    def paintEvent(self, event) -> None:  # noqa N802 (Qt)
        super().paintEvent(event)
        painter = QPainter(self)
        painter.setRenderHint(QPainter.Antialiasing, True)
        rect = self.rect().adjusted(1, 1, -1, -1)
        # Rãnh xám nhạt như ảnh mẫu.
        track = QPainterPath()
        track.addRoundedRect(rect, 18, 18)
        painter.fillPath(track, QColor(214, 226, 240, 235))
        painter.setPen(QColor(255, 255, 255, 230))
        painter.setBrush(Qt.NoBrush)
        painter.drawPath(track)
        # Pill: trắng nổi + đổ màu phương án khi đang chọn; lắc ngang khi nhấn.
        wobble = self._jelly * 6.0
        px = int(self._pill_x + wobble)
        pw = max(8, int(self._pill_w - abs(wobble) * 0.6))
        if pw > 8 and self._pill_w > 0:
            pill_rect = QRectF(px, 5, pw, rect.height() - 8)
            pill = QPainterPath()
            pill.addRoundedRect(pill_rect, 14, 14)
            info = LIQUID_PALETTES.get(self._current, LIQUID_PALETTES["sky"])
            grad = QLinearGradient(pill_rect.left(), 0, pill_rect.right(), 0)
            grad.setColorAt(0.0, QColor(info["mid"]))
            grad.setColorAt(0.5, QColor(info["swatch"]))
            grad.setColorAt(1.0, QColor(info["mid"]))
            # Viền đậm nhấn trạng thái chọn so với rãnh xám nhạt.
            painter.fillPath(pill, grad)
            pen = QPen(QColor(255, 255, 255, 255), 1.5)
            painter.setPen(pen)
            painter.setBrush(Qt.NoBrush)
            painter.drawPath(pill)
        painter.end()
        # Chấm màu theo từng ô.
        for pid, btn in self._buttons.items():
            geo = btn.geometry()
            self._swatch(pid, geo.x() + 5, geo.y() + (geo.height() - 9) // 2)


def http_json(url: str, timeout: float = 3.0) -> dict:
    with urllib.request.urlopen(url, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def read_wav_pcm(path: Path) -> tuple[bytes, int, float]:
    """Đọc WAV 16-bit mono về s16le 16 kHz; trả (pcm, sample_rate, duration_s)."""
    with wave.open(str(path), "rb") as wav:
        if wav.getsampwidth() != 2 or wav.getnchannels() != 1:
            raise ValueError("Chỉ hỗ trợ WAV PCM 16-bit mono")
        sr = wav.getframerate()
        raw = wav.readframes(wav.getnframes())
    return raw, sr, len(raw) / 2 / sr


def resample_16k(raw: bytes, sr: int) -> bytes:
    """Resample WAV về 16 kHz mono s16le bằng cùng bộ chuyển của pc_bridge (libav/av)."""
    if sr == 16000:
        return raw
    return LaneAudio()._convert(raw, sr, last=True)


# ---------------------------------------------------------------------------
# Lọc thiết bị (đặt trước, cùng tinh thần pc_bridge.validate)
# ---------------------------------------------------------------------------

_MIC_RE = re.compile(r"\b(mic|microphone|headset)\b")
_EARS_RE = re.compile(r"\b(headphones?|headset|earphones?|tai nghe)\b")
# BANNED_MIC_EARS của bridge đã gồm mapper/cable/virtual/loopback/stereo mix/
# primary/monitor/voicemeeter/speaker/loa; thêm vài tên hay gặp cho rõ ý.
_BANNED_DEVICE_RE = re.compile(BANNED_MIC_EARS + r"|what u hear|sound mapper|sound capture manager")
_APP_BANNED_RE = re.compile(r"mapper|loopback|stereo mix|what u hear|sound capture manager")

MIC_MISSING_TEXT = "Chưa tìm thấy micro dùng được — cắm micro/tai nghe rồi bấm Làm mới thiết bị."
OUT_MISSING_TEXT = "Chưa tìm thấy tai nghe dùng được — cắm tai nghe rồi bấm Làm mới thiết bị (hoặc tắt Đọc bản dịch để chỉ xem chữ)."
OUT_SAME_TEXT = "Tai nghe đang trùng với micro — chọn một tai nghe vật lý khác (hoặc tắt Đọc bản dịch)."
APP_IN_MISSING_TEXT = "Chưa tìm thấy thiết bị thu tiếng app (bus ảo như VB-CABLE/Voicemeeter) — cài bus ảo rồi bấm Làm mới thiết bị."
APP_OUT_MISSING_TEXT = "Chưa tìm thấy thiết bị phát dùng được — chọn loa/tai nghe vật lý (hoặc tắt Đọc bản dịch để chỉ xem chữ)."
APP_OUT_SAME_TEXT = "Thiết bị phát đang trùng với thiết bị thu tiếng app — chọn thiết bị khác (hoặc tắt Đọc bản dịch)."


class AudioDeviceError(RuntimeError):
    """Lỗi thiết bị gắn với một trường cụ thể để hiện cạnh trường đó."""

    def __init__(self, field: str, message: str) -> None:
        super().__init__(message)
        self.field = field  # "in" hoặc "out"


def full_device_name(devices, dev_id: int) -> str:
    """Tên đầy đủ nhất cho cùng một thiết bị vật lý khi Windows lặp qua nhiều host API.

    MME (mặc định của sounddevice) cắt tên ở 31 ký tự ('Microphone Array
    (Realtek(R) Au'), trong khi WASAPI/DirectSound/WDM-KS trả tên đầy đủ của
    cùng thiết bị. Trả tên dài nhất trong các bản cùng (số kênh, 31 ký tự đầu
    tên gốc đã casefold) — so bằng tên gốc, **không** qua normalized_device_name
    vì bước gộp 'Speakers/Headphones'→'headphones' sẽ làm lệch khoá. ID giữ
    nguyên nên mọi thao tác vẫn dùng currentData() là ID thật của sounddevice.
    """
    if not 0 <= dev_id < len(devices):
        return ""

    def _key(dev) -> tuple:
        name = " ".join(str(_device_field(dev, "name", "")).casefold().split())
        return (
            int(_device_field(dev, "max_input_channels", 0) or 0),
            int(_device_field(dev, "max_output_channels", 0) or 0),
            name[:31],
        )

    cur = devices[dev_id]
    key = _key(cur)
    best_name = str(_device_field(cur, "name", ""))
    best_len = len(best_name)
    for dev in devices:
        if _key(dev) != key:
            continue
        name = str(_device_field(dev, "name", ""))
        if len(name) > best_len:
            best_name, best_len = name, len(name)
    return best_name


def normalized_device_name(name: str) -> str:
    """Chuẩn hoá tên thiết bị như bridge: gộp 'Speakers/Headphones' thành cổng tai nghe."""
    text = " ".join(str(name).casefold().split())
    text = re.sub(r"speakers?\s*/\s*headphones?", "headphones", text)
    return text


def _device_field(device, key, default=None):
    try:
        return device[key]
    except Exception:
        try:
            return device.get(key, default)  # type: ignore[attr-defined]
        except Exception:
            return default


def is_physical_mic(device) -> bool:
    """True khi device là micro vật lý dùng được (không mapper/cáp/mix/loa)."""
    if int(_device_field(device, "max_input_channels", 0) or 0) < 1:
        return False
    name = normalized_device_name(_device_field(device, "name", ""))
    return bool(_MIC_RE.search(name)) and not _BANNED_DEVICE_RE.search(name)


def is_physical_output(device) -> bool:
    """True khi device là tai nghe vật lý dùng được (không mapper/cáp/mix/loa)."""
    if int(_device_field(device, "max_output_channels", 0) or 0) < 1:
        return False
    name = normalized_device_name(_device_field(device, "name", ""))
    return bool(_EARS_RE.search(name)) and not _BANNED_DEVICE_RE.search(name)


def is_app_input(device) -> bool:
    """Bus ảo dùng để thu tiếng ứng dụng khác: tên khớp VIRTUAL_BUS, không mapper/mix."""
    if int(_device_field(device, "max_input_channels", 0) or 0) < 1:
        return False
    name = normalized_device_name(_device_field(device, "name", ""))
    return bool(VIRTUAL_BUS.search(name)) and not _APP_BANNED_RE.search(name)


def is_app_output(device) -> bool:
    """Mọi cổng phát vật lý dùng được trừ mapper/cáp/mix/loopback (loa/tai nghe đều được)."""
    if int(_device_field(device, "max_output_channels", 0) or 0) < 1:
        return False
    name = normalized_device_name(_device_field(device, "name", ""))
    if re.search(r"cable|virtual|loopback|stereo mix|monitor|mapper|primary|voicemeeter", name):
        return False
    # "PC Speaker" là loa nội bộ, không phải cổng nghe; từ chối.
    if re.search(r"pc\s*speaker|buzzer", name):
        return False
    # Tên micro thuần (không kiêm tai nghe) không dùng làm cổng phát.
    if _MIC_RE.search(name) and not _EARS_RE.search(name):
        return False
    return True


def physical_devices(devices, kind: str) -> list[tuple[int, str]]:
    """Liệt kê (id, tên đầy đủ) thiết bị vật lý hợp lệ theo chiều thu/phát."""
    check = is_physical_mic if kind == "input" else is_physical_output
    result: list[tuple[int, str]] = []
    for idx, dev in enumerate(devices):
        if check(dev):
            result.append((idx, full_device_name(devices, idx) or str(_device_field(dev, "name", f"device {idx}"))))
    return result


def app_input_devices(devices) -> list[tuple[int, str]]:
    """Thiết bị thu tiếng ứng dụng khác (bus ảo)."""
    return [
        (idx, full_device_name(devices, idx) or str(_device_field(dev, "name", f"device {idx}")))
        for idx, dev in enumerate(devices) if is_app_input(dev)
    ]


def virtual_mic_output_devices(devices) -> list[tuple[int, str]]:
    """Cổng phát của cáp ảo đã ký (VB-CABLE / Voicemeeter) để app khác nhận làm mic."""
    return [
        (idx, full_device_name(devices, idx) or str(_device_field(dev, "name", f"device {idx}")))
        for idx, dev in enumerate(devices)
        if int(_device_field(dev, "max_output_channels", 0) or 0) >= 1
        and bool(VIRTUAL_BUS.search(normalized_device_name(_device_field(dev, "name", ""))))
        and not _APP_BANNED_RE.search(normalized_device_name(_device_field(dev, "name", "")))
    ]


def wasapi_render_endpoints() -> list[dict]:
    """Endpoint render WASAPI có sẵn để thu loopback (không cần driver kernel)."""
    try:
        return wasapi_loopback.list_render_endpoints()
    except Exception:
        return []


def app_output_devices(devices) -> list[tuple[int, str]]:
    """Thiết bị phát cho chế độ Dịch từ App (loa/tai nghe vật lý)."""
    return [
        (idx, full_device_name(devices, idx) or str(_device_field(dev, "name", f"device {idx}")))
        for idx, dev in enumerate(devices) if is_app_output(dev)
    ]


def default_system_device(devices, kind: str) -> int | None:
    """ID thiết bị mặc định của Windows (sounddevice.default), đã kiểm hợp lệ.

    Trả None nếu mặc định là mapper/cáp/mix hoặc sounddevice không khả dụng.
    """
    try:
        import sounddevice as sd

        default_pair = sd.default.device
        dev_id = default_pair[0 if kind == "input" else 1]
    except Exception:  # noqa: BLE001 - môi trường không có sounddevice
        return None
    if dev_id is None or dev_id < 0 or dev_id >= len(devices):
        return None
    device = devices[dev_id]
    if kind == "input":
        ok = is_physical_mic(device) or is_app_input(device)
    else:
        ok = is_physical_output(device) or is_app_output(device)
    return int(dev_id) if ok else None


def _combo_label(dev_id: int, name: str, system_default: int | None) -> str:
    suffix = " (mặc định của máy)" if system_default is not None and dev_id == system_default else ""
    return f"{name}{suffix}"


def _fill_combo(
    combo: QComboBox,
    items: list[tuple[int, str]],
    preferred: int | None = None,
    system_default: int | None = None,
) -> None:
    """Điền combo (giữ lựa chọn cũ theo currentData nếu còn, không thì preferred/mục đầu).

    Không tiền tố số ID vào nhãn: ô select thu gọn vừa đủ nội dung, ID vẫn
    nằm trong currentData() và tooltip hiện tên đầy đủ kèm ID.
    """
    old = combo.currentData()
    combo.blockSignals(True)
    combo.clear()
    for dev_id, name in items:
        label = _combo_label(dev_id, name, system_default)
        combo.addItem(label, dev_id)
        combo.setItemData(combo.count() - 1, label, Qt.ToolTipRole)
    combo.setToolTip(
        f"{combo.currentText()} (ID {combo.currentData()})" if combo.count() else ""
    )
    chosen = None
    for candidate in (old, preferred, system_default):
        if candidate is not None and combo.findData(candidate) >= 0:
            chosen = candidate
            break
    if chosen is None and combo.count() > 0:
        chosen = combo.itemData(0)
    if chosen is not None:
        combo.setCurrentIndex(combo.findData(chosen))
        combo.setToolTip(combo.currentText() + f" (ID {chosen})")
    combo.blockSignals(False)


# ---------------------------------------------------------------------------
# Tóm tắt cuộc trò chuyện (trích xuất cục bộ từ văn bản đã dịch, không gọi LLM)
# ---------------------------------------------------------------------------

_STOPWORDS_VI = {
    "là", "và", "của", "có", "không", "được", "cho", "với", "một", "các", "trong",
    "đã", "sẽ", "thì", "mà", "này", "đó", "anh", "chị", "tôi", "bạn", "mình", "rất",
    "khi", "nếu", "nhưng", "hay", "hoặc", "vì", "nên", "để", "từ", "đến", "trên",
    "dưới", "giữa", "về", "theo", "quá", "nhiều", "ít", "nào", "gì", "ai", "đâu",
    "bây", "giờ", "cũng", "chỉ", "vẫn", "lại", "rồi", "sao", "vậy", "thế", "khi",
    "mọi", "người", "hôm", "nay", "có", "muốn", "cần", "thể", "phải", "đang",
}
_STOPWORDS_EN = {
    "the", "and", "of", "to", "a", "in", "is", "you", "that", "it", "he", "was",
    "for", "on", "are", "as", "with", "his", "they", "i", "at", "be", "this",
    "have", "from", "or", "one", "had", "by", "word", "but", "not", "what", "all",
    "were", "we", "when", "your", "can", "said", "there", "use", "an", "each",
    "which", "she", "how", "if", "will", "up", "other", "about", "out", "many",
    "then", "them", "these", "would", "make", "like", "him", "into", "time",
    "has", "look", "two", "more", "write", "go", "see", "number", "no", "way",
    "could", "people", "my", "than", "first", "water", "been", "call", "who",
    "oil", "its", "now", "find", "long", "down", "day", "did", "get", "come",
    "made", "may", "part", "is", "am", "are", "was", "were",
}


def extract_keywords(texts: list[str], limit: int = 8) -> list[str]:
    """Từ khóa chính được trích cục bộ từ các câu nhận dạng (không gọi LLM)."""
    counts: collections.Counter[str] = collections.Counter()
    for text in texts:
        tokens = re.findall(r"[A-Za-zÀ-ỹ]{3,}", text.casefold())
        for token in tokens:
            if token in _STOPWORDS_VI or token in _STOPWORDS_EN:
                continue
            counts[token] += 1
    return [word for word, _count in counts.most_common(limit)]


def build_summary(
    turns: list[dict],
    *,
    mode_label: str,
    started_at: str,
    ended_at: str,
    latency_ms: list[float],
) -> str:
    """Dựng tóm tắt văn bản từ bảng phiên đã thu (chỉ dùng số liệu đã đo thật)."""
    lines = [
        "Tóm tắt cuộc trò chuyện — LiveVoice V3",
        f"Chế độ: {mode_label} · Bắt đầu {started_at} · Kết thúc {ended_at}",
        f"Số lượt nói đã dịch: {len(turns)}",
    ]
    if latency_ms:
        avg = sum(latency_ms) / len(latency_ms)
        lines.append(f"Độ trễ dịch trung bình: {avg:.0f} ms (từ {len(latency_ms)} lượt có số đo)")
    else:
        lines.append("Độ trễ dịch: chưa có số đo.")
    keywords = extract_keywords([t.get("asr", "") for t in turns])
    lines.append("Từ khóa chính: " + (", ".join(keywords) if keywords else "—"))
    lines.append("")
    lines.append("Diễn biến:")
    if turns:
        for turn in turns:
            lines.append(
                f"- {turn.get('time', '')} · {turn.get('asr', '')} → {turn.get('mt', '')}"
            )
    else:
        lines.append("- Chưa có lượt nói nào trong phiên này.")
    return "\n".join(lines)


# Giọng đọc free (Mục 4 rev 9): Piper nội bộ (điểm bắt đầu theo stem và ngôn ngữ
# đích) + Edge TTS (theo ngôn ngữ đích, cần mạng). "" = để engine mặc định.
VOICE_CATALOG: list[tuple[str, str, str]] = [
    # (nhãn giao diện, provider, stem/giọng Edge)
    ("Piper mặc định", "piper", ""),
    ("Piper — Tiếng Việt nữ Vais 1000 (mặc định)", "piper", "vi_VN-vais1000-medium"),
    ("Piper — Tiếng Việt Vivox (mới)", "piper", "vi_VN-vivos-x_low"),
    ("Piper — Tiếng Anh LJSpeech (mặc định)", "piper", "en_US-ljspeech-medium"),
    ("Piper — Tiếng Anh Ryan (mới)", "piper", "en_US-ryan-medium"),
    ("Edge mặc định", "edge", ""),
    ("Edge — Tiếng Việt Hoài My", "edge", "vi-VN-HoaiMyNeural"),
    ("Edge — Tiếng Việt Nam Minh", "edge", "vi-VN-NamMinhNeural"),
    ("Edge — Tiếng Anh Aria", "edge", "en-US-AriaNeural"),
    ("Edge — Tiếng Anh Guy", "edge", "en-US-GuyNeural"),
]


def voice_value_for(provider: str, voice: str) -> tuple[str, str, str]:
    """(ttsProvider, ttsVoice[targetLang], ttsVoiceOut=lane out) gửi lên session.start."""
    prov = (provider or "").strip()
    v = (voice or "").strip()
    return prov, v, v


def _piper_voice_dirs() -> list[Path]:
    dirs: list[Path] = []
    for folder in (
        HERE / "models" / "piper",
        HERE.parents[1] / "models" / "piper",
        HERE.parents[1] / "build-setup" / "install-test-gui" / "models" / "piper",
    ):
        if folder.is_dir() and folder not in dirs:
            dirs.append(folder)
    return dirs


def available_piper_voices() -> set[str]:
    """Stem Piper có sẵn trên đĩa (chỉ để lọc lựa chọn; engine tự 404 khi thiếu)."""
    stems: set[str] = set()
    for folder in _piper_voice_dirs():
        try:
            for f in folder.glob("*.onnx"):
                if Path(str(f) + ".json").is_file():
                    stems.add(f.stem)
        except OSError:
            continue
    return stems


class EngineSignals(QObject):
    log = Signal(str)
    state = Signal(str)
    asr = Signal(str)
    translation = Signal(str)
    metric = Signal(str)
    error = Signal(str)
    device_error = Signal(str, str)  # (field "in"|"out", message)
    finished = Signal(bool, str)


class _HealthSignals(QObject):
    """Kết quả health-check: payload dict nếu có engine, ngược lại None."""

    result = Signal(object)


class _HealthWorker(QThread):
    """Gọi HTTP /health ở thread riêng — không chặn UI thread.

    Trước đây ``_refresh_health`` gọi ``http_json(timeout=2.0)`` đồng bộ ngay
    trên UI thread mỗi 5 giây: khi engine chưa chạy, kết nối bị từ chối vẫn
    chờ ~1 giây mới trả lỗi, khiến cửa sổ khựng/đơ định kỳ. Worker này chỉ
    chạy một lần/request rồi kết thúc; nếu request trước chưa xong thì bỏ qua.
    """

    def __init__(self, url: str, parent=None) -> None:
        super().__init__(parent)
        self._url = url
        self.signals = _HealthSignals()

    def run(self) -> None:  # noqa N802
        try:
            data = http_json(self._url, timeout=0.7)
        except Exception:  # noqa BLE001 — mọi lỗi mạng đều nghĩa là chưa có engine
            data = None
        self.signals.result.emit(data)


class _SessionMixin:
    """Callback dùng chung cho hai worker (engine + tts.chunk giữ raw seq)."""

    signals: EngineSignals
    port: int
    src_lang: str
    tgt_lang: str
    direction: str

    def _make_client(self):
        client = LiveVoiceClient(host="127.0.0.1", port=self.port)
        self._disconnect_reason: str | None = None
        asr_text: dict[str, str] = {}
        tts_count = 0
        metric_count = 0
        self._metric_e2e: list[float] = []

        def on_ready(m: dict) -> None:
            eng = m.get("engine", {})
            self.signals.state.emit("Đang lắng nghe…")
            self.signals.log.emit(
                "session.ready: ASR={} | MT={} | TTS={} | VAD={}".format(
                    eng.get("asr", "?"), eng.get("nmt", "?"),
                    eng.get("tts", "?"), eng.get("vad", "?")
                )
            )

        def on_asr_final(m: dict) -> None:
            lane = m.get("lane", self.direction)
            text = str(m.get("text", ""))
            asr_text[lane] = text
            self.signals.asr.emit(text)
            self.signals.log.emit(f"asr.final [{lane}] {m.get('lang', '')}: {text}")

        def on_mt_final(m: dict) -> None:
            text = str(m.get("text", ""))
            self.signals.translation.emit(text)
            self.signals.log.emit(
                "mt.final [{}] {}→{} ({} ms): {}".format(
                    m.get("lane", self.direction), m.get("srcLang", "?"),
                    m.get("tgtLang", "?"), m.get("mtMs", "?"), text
                )
            )

        def on_metrics(m: dict) -> None:
            nonlocal metric_count
            metric_count += 1
            try:
                self._metric_e2e.append(float(m.get("e2eMs")))
            except (TypeError, ValueError):
                pass
            self.signals.metric.emit(
                "ASR {} ms · MT {} ms · TTS {} ms · tổng {} ms · RTF {}".format(
                    m.get("asrMs", "?"), m.get("mtMs", "?"), m.get("ttsMs", "?"),
                    m.get("e2eMs", "?"), m.get("rtf", "?")
                )
            )

        def on_error(m: dict) -> None:
            self.signals.error.emit(f"{m.get('code', 'ERROR')}: {m.get('message', '')}")

        def on_disconnect(reason: str) -> None:
            # Engine đóng WS giữa phiên: vòng nhận kết thúc lặng trước đây khiến
            # worker treo như vẫn đang lắng nghe. Báo rõ và đặt cờ để vòng gửi
            # dừng phiên thay vì gửi mù lên socket đã chết.
            self._disconnect_reason = reason
            self.signals.error.emit(f"Mất kết nối engine — {reason}")
            self.signals.log.emit(f"client disconnect: {reason}")

        def on_tts(pcm: bytes, sr: int, vid: str) -> None:
            nonlocal tts_count
            tts_count += 1
            msg = getattr(client, "_last_tts_msg", None)
            if msg and msg.get("lane") == self.direction:
                self._feed_tts(msg, pcm)
            self.signals.log.emit(
                f"tts.chunk [{self.direction}]: {len(pcm)} byte @ {sr} Hz ({vid})"
            )

        client.on_ready = on_ready
        client.on_asr_final = on_asr_final
        client.on_mt_final = on_mt_final
        client.on_metrics = on_metrics
        client.on_error = on_error
        client.on_disconnect = on_disconnect
        client.on_tts_chunk = on_tts

        # Giữ nguyên gói tts.chunk thô (seq/isLast/utteranceId/lane) cho LaneAudio.
        orig_dispatch = client._dispatch

        async def dispatch_with_tts(raw) -> None:
            try:
                parsed = json.loads(raw) if isinstance(raw, (str, bytes, bytearray)) else raw
            except Exception:
                parsed = None
            if isinstance(parsed, dict) and parsed.get("type") == "tts.chunk":
                client._last_tts_msg = parsed
            await orig_dispatch(raw)

        client._dispatch = dispatch_with_tts  # type: ignore[method-assign]
        self._metric_count = lambda: metric_count
        return client

    def _feed_tts(self, msg: dict, pcm: bytes) -> None:  # pragma: no cover - ghi đè ở worker con
        return None


class EngineWorker(_SessionMixin, QThread):
    """Chạy một phiên WebSocket thật trên luồng riêng, không làm đứng UI.

    Chỉ dùng cho đường **kiểm tra bằng file WAV** (lane ``in``).
    """

    def __init__(
        self,
        port: int,
        source_lang: str,
        target_lang: str,
        direction: str,
        wav_path: Path | None,
        parent: QWidget | None = None,
        tts_provider: str = "",
        tts_voice: str = "",
    ) -> None:
        super().__init__(parent)
        self.signals = EngineSignals()
        self.port = port
        self.src_lang = source_lang
        self.tgt_lang = target_lang
        self.direction = direction
        self.wav_path = wav_path
        self.tts_provider = tts_provider
        self.tts_voice = tts_voice
        self._metric_e2e: list[float] = []

    def run(self) -> None:
        ok, msg = asyncio.run(self._session())
        self.signals.finished.emit(ok, msg)

    async def _session(self) -> tuple[bool, str]:
        client = self._make_client()
        try:
            self.signals.state.emit("Đang kết nối engine…")
            await client.connect()
            await client.start_session(
                source_lang=self.src_lang,
                target_lang=self.tgt_lang,
                direction=self.direction,
                mode="loopback",
                client_version="livevoice-gui-v3",
                tts_provider=self.tts_provider or None,
                tts_voice=self.tts_voice or None,
                tts_voice_out=self.tts_voice or None,
            )
            try:
                ready = await client.wait_ready(timeout=30)
            except asyncio.TimeoutError:
                return False, "Engine không trả session.ready trong 30 giây"
            if ready is None:
                return False, "Engine không trả session.ready"
            if any(e.get("code") == "UNSUPPORTED_LANG" for e in client.errors):
                return False, "Cặp ngôn ngữ không được engine hỗ trợ (xem nhật ký)"

            if self.wav_path is not None:
                raw, sr, dur = read_wav_pcm(self.wav_path)
                pcm = resample_16k(raw, sr)
                self.signals.state.emit(f"Đang gửi {self.wav_path.name} ({dur:.1f} s)…")
                step = 640  # 20 ms @ 16 kHz s16le
                for i in range(0, len(pcm), step):
                    if self.isInterruptionRequested():
                        return False, "Đã dừng phiên theo yêu cầu"
                    await client.send_frame("in", pcm[i : i + step])
                    await asyncio.sleep(0.02)
                # Đệm im lặng để VAD chốt câu cuối (giống e2e_ws_opt4.py)
                for _ in range(50):
                    if self.isInterruptionRequested():
                        return False, "Đã dừng phiên theo yêu cầu"
                    await client.send_frame("in", b"\x00" * step)
                    await asyncio.sleep(0.02)
                deadline = time.perf_counter() + 25
                while time.perf_counter() < deadline:
                    if self.isInterruptionRequested():
                        return False, "Đã dừng phiên theo yêu cầu"
                    if self._metric_count() > 0:
                        await asyncio.sleep(0.6)
                        break
                    await asyncio.sleep(0.15)
            else:
                return False, "Chưa chọn file WAV."

            if client.errors:
                first = client.errors[0]
                return False, f"Engine báo lỗi: {first.get('code')} — {first.get('message')}"
            return True, "Hoàn tất phiên kiểm tra"
        except Exception as exc:  # noqa: BLE001 - ranh giới luồng UI
            return False, f"{type(exc).__name__}: {exc}"
        finally:
            await client.stop()


class _EchoGuardedLane(LaneAudio):
    """Lane an toàn khỏi vọng âm học cho chế độ Dịch từ Micro + Đọc bản dịch.

    TTS phát ra loa bị chính micro thu lại; không chặn thì engine dịch lại
    tiếng TTS và sinh câu "tự bịa". Trong lúc ``playback`` còn khung và suốt
    đuôi vọng (``ECHO_HOLDOFF_S`` giây sau khung phát cuối), khung mic thu được
    thay bằng im lặng cùng độ dài nên dòng thời gian seq/tMs không đổi.
    """

    ECHO_HOLDOFF_S = 0.35

    def __init__(self) -> None:
        super().__init__()
        self._echo_until = 0.0
        self.dropped_echo_frames = 0

    def render(self, data, frames, timing, status):
        playing = not self.playback.empty()
        super().render(data, frames, timing, status)
        if playing and not status:
            self._echo_until = max(self._echo_until, time.monotonic() + self.ECHO_HOLDOFF_S)

    def capture(self, data, frames, timing, status):
        if time.monotonic() < self._echo_until or not self.playback.empty():
            if status or frames != SAMPLES_PER_FRAME or len(data) != BYTES_PER_FRAME:
                self.failed = True
                return
            self.dropped_echo_frames += 1
            try:
                self.captured.put_nowait(bytes(len(data)))
            except queue.Full:
                self.failed = True
            return
        super().capture(data, frames, timing, status)


class AudioDeviceWorker(_SessionMixin, QThread):
    """Phiên dịch trực tiếp với thiết bị thật (micro vật lý hoặc bus ảo thu tiếng app).

    - ``direction='out'`` (Dịch từ Micro): thu micro vật lý, gửi lane ``out``.
    - ``direction='in'`` (Dịch từ App): thu bus ảo tiếng app, gửi lane ``in``.
    - ``speak=True``: phát ``tts.chunk`` ra thiết bị phát đã chọn (qua
      ``lanes[direction].render``). ``speak=False``: không mở luồng phát,
      không cần tai nghe/loa; vẫn hiện ASR/MT trực tiếp.

    Validation cuối vẫn dùng đúng quy tắc cấm của ``pc_bridge``; GUI đã lọc
    thiết bị trước nên worker chỉ gặp lỗi này khi thiết bị bị rút giữa chừng.
    """

    def __init__(
        self,
        port: int,
        in_id: int | None,
        out_id: int | None,
        src_lang: str,
        tgt_lang: str,
        speak: bool = True,
        direction: str = "out",
        parent: QWidget | None = None,
        tts_provider: str = "",
        tts_voice: str = "",
        loopback_endpoint_id: str | None = None,
        loopback_mode: bool = False,
        virtual_output: bool = False,
    ) -> None:
        super().__init__(parent)
        self.signals = EngineSignals()
        self.port = port
        self.in_id = in_id        # micro vật lý (out) hoặc bus ảo thu tiếng app (in)
        self.out_id = out_id      # tai nghe/loa phát bản dịch (khi speak)
        self.loopback_endpoint_id = loopback_endpoint_id
        self.loopback_mode = bool(loopback_mode)
        self.virtual_output = bool(virtual_output)
        self.src_lang = src_lang  # ngôn ngữ người nói (A)
        self.tgt_lang = tgt_lang  # ngôn ngữ người nghe (B)
        self.speak = speak
        self.direction = direction
        self.tts_provider = tts_provider
        self.tts_voice = tts_voice
        self._metric_e2e: list[float] = []
        self._lanes: dict[str, LaneAudio] = {}
        self._loopback_reader = None

    # API cũ (tương thích test/đối chiếu vòng trước)
    @property
    def mic_id(self) -> int | None:
        return self.in_id

    @mic_id.setter
    def mic_id(self, value: int | None) -> None:
        self.in_id = value

    def _feed_tts(self, msg: dict, pcm: bytes) -> None:
        if self.speak and self.direction in self._lanes:
            try:
                self._lanes[self.direction].accept(msg)
            except Exception as exc:  # noqa: BLE001 - ranh giới luồng UI
                self.signals.error.emit(f"TTS phát tai nghe: {type(exc).__name__}: {exc}")

    def run(self) -> None:
        """Điểm vào của QThread: thiếu hàm này thì .start() không chạy phiên dịch."""
        ok, msg = asyncio.run(self._session())
        self.signals.finished.emit(ok, msg)

    def _open_loopback(self, lane: LaneAudio):
        """Thu âm thanh app bằng WASAPI Loopback (không cần driver/kernel)."""
        reader = wasapi_loopback.WasapiLoopbackReader(
            lambda pcm: self._on_loopback_pcm(lane, pcm),
            endpoint_id=self.loopback_endpoint_id or None,
        )
        reader.start()
        for _ in range(50):
            if reader.error is not None or reader.info:
                break
            time.sleep(0.01)
        if reader.error is not None:
            raise AudioDeviceError("in", "Không mở được WASAPI loopback: " + str(reader.error))
        return reader

    def _on_loopback_pcm(self, lane: LaneAudio, pcm: bytes) -> None:
        """Gộp PCM16 mono 16 kHz packet nhỏ (<=320 B) thành khung đủ 640 B rồi vào lane.

        Mỗi packet WASAPI loopback 48 kHz chỉ ~320 B sau khi hạ xuống 16 kHz, nhỏ
        hơn một khung; cắt bỏ phần dư từng packet sẽ mất sạch tiếng. Giữ lại phần
        dư giữa các packet.
        """
        buf = self._loopback_buf = getattr(self, "_loopback_buf", b"") + pcm
        usable = len(buf) - (len(buf) % BYTES_PER_FRAME)
        while usable >= BYTES_PER_FRAME:
            chunk, buf = buf[:BYTES_PER_FRAME], buf[BYTES_PER_FRAME:]
            usable -= BYTES_PER_FRAME
            try:
                lane.captured.put_nowait(chunk)
            except queue.Full:
                lane.failed = True
                break
        self._loopback_buf = buf

    def _open_streams(self, lanes: dict[str, LaneAudio]):
        import sounddevice as sd

        if self.loopback_mode:
            self._loopback_reader = self._open_loopback(lanes[self.direction])
            ears_name = ""
            if self.speak:
                if self.out_id is None or not 0 <= self.out_id < len(sd.query_devices()):
                    raise AudioDeviceError("out", "Chưa chọn thiết bị phát — " + APP_OUT_MISSING_TEXT)
                sd.check_output_settings(device=self.out_id, **FORMAT)
            return [sd.RawOutputStream(
                device=self.out_id, callback=lanes[self.direction].render,
                blocksize=SAMPLES_PER_FRAME, **FORMAT)] if self.speak else []

        devices = sd.query_devices()
        app_mode = self.direction == "in"
        if self.in_id is None or not 0 <= self.in_id < len(devices):
            raise AudioDeviceError("in", "Chưa chọn thiết bị thu — " + (APP_IN_MISSING_TEXT if app_mode else MIC_MISSING_TEXT))
        in_dev = devices[self.in_id]
        in_name = str(in_dev["name"])
        if app_mode:
            if not is_app_input(in_dev):
                raise AudioDeviceError(
                    "in",
                    f"Thiết bị thu tiếng app không dùng được (cần bus ảo như VB-CABLE/Voicemeeter): {in_name}",
                )
        elif not is_physical_mic(in_dev):
            raise AudioDeviceError(
                "in",
                f"Micro đã chọn không dùng được (cần micro vật lý, không nhận mapper/cáp/loa): {in_name}",
            )
        ears_name = ""
        if self.speak:
            if self.out_id is None or not 0 <= self.out_id < len(devices):
                raise AudioDeviceError("out", "Chưa chọn thiết bị phát — " + (APP_OUT_MISSING_TEXT if app_mode else OUT_MISSING_TEXT))
            if self.out_id == self.in_id and not self.virtual_output:
                raise AudioDeviceError("out", APP_OUT_SAME_TEXT if app_mode else OUT_SAME_TEXT)
            ears_dev = devices[self.out_id]
            ears_name = str(ears_dev["name"])
            if app_mode:
                if not is_app_output(ears_dev):
                    raise AudioDeviceError(
                        "out",
                        f"Thiết bị phát không dùng được (cần loa/tai nghe vật lý): {ears_name}",
                    )
            elif not self.virtual_output and not is_physical_output(ears_dev):
                raise AudioDeviceError(
                    "out",
                    f"Tai nghe đã chọn không dùng được (cần tai nghe vật lý, không nhận loa/cáp/mapper): {ears_name}",
                )
        # Kiểm định dạng 16 kHz mono s16le như FORMAT của bridge; lỗi hiện cạnh trường.
        try:
            sd.check_input_settings(device=self.in_id, **FORMAT)
        except Exception as exc:  # noqa: BLE001
            raise AudioDeviceError("in", f"Thiết bị thu đã chọn không mở được ở 16 kHz: {exc}") from exc
        if self.speak:
            try:
                sd.check_output_settings(device=self.out_id, **FORMAT)
            except Exception as exc:  # noqa: BLE001
                raise AudioDeviceError("out", f"Thiết bị phát đã chọn không mở được ở 16 kHz: {exc}") from exc
        streams = []
        if self.speak:
            streams.append(sd.RawOutputStream(
                device=self.out_id, callback=lanes[self.direction].render,
                blocksize=SAMPLES_PER_FRAME, **FORMAT))
        streams.append(sd.RawInputStream(
            device=self.in_id, callback=lanes[self.direction].capture,
            blocksize=SAMPLES_PER_FRAME, **FORMAT))
        return streams

    def _make_lanes(self) -> dict[str, LaneAudio]:
        """Tạo hai lane thu/phát; chế độ Micro + đọc TTS dùng lane có gác vọng."""
        lanes: dict[str, LaneAudio] = {"in": LaneAudio(), "out": LaneAudio()}
        if self.direction == "out" and self.speak:
            lanes["out"] = _EchoGuardedLane()
        return lanes

    async def _session(self) -> tuple[bool, str]:
        lanes = self._make_lanes()
        self._lanes = lanes
        streams = []
        try:
            streams = self._open_streams(lanes)
            if self.loopback_mode:
                self.signals.state.emit("Đang thu tiếng app qua WASAPI Loopback…")
        except AudioDeviceError as exc:
            self.signals.device_error.emit(exc.field, str(exc))
            return False, str(exc)
        except Exception as exc:  # noqa: BLE001
            return False, f"Không mở được thiết bị âm thanh: {type(exc).__name__}: {exc}"

        client = self._make_client()
        for s in streams:
            s.start()
        try:
            await client.connect()
            await client.start_session(
                source_lang=self.src_lang, target_lang=self.tgt_lang,
                direction=self.direction, mode="loopback",
                client_version="livevoice-gui-audio",
                tts_provider=self.tts_provider or None,
                tts_voice=self.tts_voice or None,
                tts_voice_out=self.tts_voice or None,
            )
            try:
                await client.wait_ready(timeout=30)
            except asyncio.TimeoutError:
                return False, "Engine không trả session.ready trong 30 giây"

            while not self.isInterruptionRequested():
                if self._disconnect_reason is not None:
                    return False, f"Mất kết nối engine ({self._disconnect_reason})"
                if self.loopback_mode and self._loopback_reader is not None and self._loopback_reader.error:
                    raise RuntimeError(f"Mất luồng WASAPI loopback: {self._loopback_reader.error}")
                if any(a.failed for a in lanes.values()) or not all(s.active for s in streams):
                    raise RuntimeError("Mất luồng âm thanh hoặc bộ đệm đầy")
                # Thiết bị thu là lane theo chế độ: micro vật lý = 'out' (A→B),
                # bus ảo thu tiếng app = 'in' (B→A theo quy ước bridge).
                # send_frame tự tăng seq/tMs toàn cục (FRAME_MS); không truyền seq riêng.
                lane_audio = lanes[self.direction]
                for _ in range(20):  # tối đa 20 khung (400 ms) mỗi nhịp
                    try:
                        pcm = lane_audio.captured.get_nowait()
                    except queue.Empty:
                        break
                    try:
                        await client.send_frame(self.direction, pcm, vad=False)
                    except Exception as exc:  # noqa: BLE001 - socket chết giữa phiên
                        return False, f"Mất kết nối engine ({type(exc).__name__}: {exc})"
                await asyncio.sleep(0.005)
            return True, "Đã dừng phiên âm thanh"
        except Exception as exc:  # noqa: BLE001 - ranh giới luồng UI
            if "ConnectionClosed" in type(exc).__name__:
                return False, f"Mất kết nối engine ({type(exc).__name__}: {exc})"
            return False, f"{type(exc).__name__}: {exc}"
        finally:
            if getattr(self, "_loopback_reader", None) is not None:
                self._loopback_reader.close()
                self._loopback_reader.join(timeout=2)
                self._loopback_reader = None
            await client.stop()
            for s in streams:
                try:
                    s.abort()
                    s.close()
                except Exception:
                    pass


class MicTestWorker(QThread):
    """Nghe thử micro độc lập: thu 3 giây, báo đỉnh tín hiệu; không mở phiên dịch."""

    def __init__(self, mic_id: int | None, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.signals = EngineSignals()
        self.mic_id = mic_id

    def run(self) -> None:
        ok, msg = True, ""
        try:
            import sounddevice as sd

            if self.mic_id is None:
                raise AudioDeviceError("in", "Chưa chọn micro — " + MIC_MISSING_TEXT)
            devices = sd.query_devices()
            if not 0 <= self.mic_id < len(devices) or not is_physical_mic(devices[self.mic_id]):
                raise AudioDeviceError("in", "Micro đã chọn không dùng được (cần micro vật lý).")
            collected = bytearray()

            def callback(data, frames, timing, status) -> None:
                if frames == SAMPLES_PER_FRAME:
                    collected.extend(bytes(data))

            sd.check_input_settings(device=self.mic_id, **FORMAT)
            with sd.RawInputStream(device=self.mic_id, callback=callback,
                                   blocksize=SAMPLES_PER_FRAME, **FORMAT) as stream:
                stream.start()
                deadline = time.time() + 3.0
                while time.time() < deadline and not self.isInterruptionRequested():
                    time.sleep(0.1)
            samples = array.array("h")
            samples.frombytes(bytes(collected[: len(collected) - len(collected) % 2]))
            peak = (max((abs(int(s)) for s in samples), default=0) / 32768.0)
            hint = ""
            if peak < 0.01:
                hint = " Tín hiệu gần như im lặng — kiểm tra micro đã cắm/đúng thiết bị chưa."
            msg = (
                f"Nghe thử mic xong (3 giây): đỉnh tín hiệu {peak * 100:.0f}%."
                + hint
                + " Đây chỉ là kiểm tra mic, chưa mở phiên dịch."
            )
        except AudioDeviceError as exc:
            self.signals.device_error.emit(exc.field, str(exc))
            ok, msg = False, str(exc)
        except Exception as exc:  # noqa: BLE001 - ranh giới luồng UI
            ok, msg = False, f"Nghe thử mic lỗi: {type(exc).__name__}: {exc}"
        self.signals.finished.emit(ok, msg)


class HeadphoneTestWorker(QThread):
    """Nghe thử tai nghe độc lập: phát 0,6 giây âm thử; không mở phiên dịch."""

    def __init__(self, out_id: int | None, parent: QWidget | None = None) -> None:
        super().__init__(parent)
        self.signals = EngineSignals()
        self.out_id = out_id

    def run(self) -> None:
        ok, msg = True, ""
        try:
            import sounddevice as sd

            if self.out_id is None:
                raise AudioDeviceError("out", "Chưa chọn tai nghe — " + OUT_MISSING_TEXT)
            devices = sd.query_devices()
            if not 0 <= self.out_id < len(devices) or not is_physical_output(devices[self.out_id]):
                raise AudioDeviceError("out", "Tai nghe đã chọn không dùng được (cần tai nghe vật lý).")
            name = str(devices[self.out_id]["name"])
            sd.check_output_settings(device=self.out_id, **FORMAT)
            lane = LaneAudio()
            rate_trace = 16000
            total_frames = SAMPLES_PER_FRAME * 30  # 0,6 giây
            samples = array.array("h")
            for i in range(total_frames):
                value = int(9000 * math.sin(2 * math.pi * 880 * i / rate_trace))
                samples.append(value)
            pcm = samples.tobytes()
            step = SAMPLES_PER_FRAME * 2
            for pos in range(0, len(pcm), step):
                lane.playback.put_nowait(pcm[pos : pos + step])
            with sd.RawOutputStream(device=self.out_id, callback=lane.render,
                                    blocksize=SAMPLES_PER_FRAME, **FORMAT) as stream:
                stream.start()
                deadline = time.time() + 1.2
                while time.time() < deadline and not self.isInterruptionRequested():
                    time.sleep(0.1)
            msg = f"Đã phát 0,6 giây âm thử ra “{name}”. Nếu không nghe thấy, chọn lại tai nghe rồi thử lại."
        except AudioDeviceError as exc:
            self.signals.device_error.emit(exc.field, str(exc))
            ok, msg = False, str(exc)
        except Exception as exc:  # noqa: BLE001 - ranh giới luồng UI
            ok, msg = False, f"Nghe thử tai nghe lỗi: {type(exc).__name__}: {exc}"
        self.signals.finished.emit(ok, msg)


class SummaryAiWorker(QThread):
    """Gọi OpenRouter trên luồng nền; emit (ok, text) khi xong."""

    def __init__(
        self,
        turns: list[dict],
        *,
        mode_label: str,
        started_at: str,
        ended_at: str,
        api_key: str,
        model: str = "",
        parent: QWidget | None = None,
    ) -> None:
        super().__init__(parent)
        self.turns = [dict(t) for t in turns]
        self.mode_label = mode_label
        self.started_at = started_at
        self.ended_at = ended_at
        self.api_key = api_key
        self.model = model

    def run(self) -> None:
        try:
            text = summarize_with_openrouter(
                self.turns,
                mode_label=self.mode_label,
                started_at=self.started_at,
                ended_at=self.ended_at,
                api_key=self.api_key,
                model=self.model,
            )
        except SummaryAiError as exc:
            self.signals.finished.emit(False, str(exc))
        except Exception as exc:  # noqa: BLE001 - ranh giới luồng UI
            self.signals.finished.emit(False, f"{type(exc).__name__}: {exc}")
        else:
            self.signals.finished.emit(True, text)


class SettingsDialog(QDialog):
    """Cài đặt bền (QSettings): cổng, ưu tiên mặc định máy, đọc bản dịch, giảm chuyển động, nhật ký."""

    def __init__(self, window: "MainWindow") -> None:
        super().__init__(window)
        self._window = window
        self.setWindowTitle("Cài đặt — LiveVoice V3")
        self.setStyleSheet(QSS)
        self.setMinimumSize(430, 300)
        # Nền Liquid Glass cho chính hộp Cài đặt (đồng bộ màu với cửa sổ chính):
        # trước đây dialog trong suốt nên lộ nền tối của hệ thống phía sau.
        self._dialog_bg = GlassBackground(self)
        self._dialog_bg.setGeometry(self.rect())
        _parent_bg = getattr(window, "_bg", None)
        if _parent_bg is not None:
            self._dialog_bg.set_palette(getattr(_parent_bg, "_palette_id", "sky"))
        # Luôn nhỏ hơn màn hình: nội dung dài có thanh cuộn, không tràn cạnh.
        self._scroll = QScrollArea(self)
        self._scroll.setWidgetResizable(True)
        self._scroll.setFrameShape(QFrame.Shape.NoFrame)
        self._scroll.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        self._panel = QWidget(self._scroll)
        self._panel.setObjectName("root")
        self._panel.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground)
        self._scroll.setStyleSheet("QScrollArea { background: transparent; } QWidget#root { background: transparent; }")
        outer = QVBoxLayout(self)
        outer.setContentsMargins(0, 0, 0, 0)
        self._scroll.setWidget(self._panel)
        outer.addWidget(self._scroll)
        form = QFormLayout(self._panel)
        form.setContentsMargins(18, 16, 18, 16)
        form.setSpacing(12)
        clamp_to_screen(self, 520, 640)

        self._palette_id = str(window._settings.value("palette", "sky", type=str) or "sky")
        if self._palette_id not in LIQUID_PALETTES:
            self._palette_id = "sky"
        palette_group = QGroupBox("Màu nền Liquid Glass")
        palette_group.setObjectName("glass")
        pgl = QVBoxLayout(palette_group)
        pgl.setContentsMargins(14, 12, 14, 12)
        pgl.setSpacing(8)
        self.seg_palette = SegmentedPalette()
        self.seg_palette.set_current(self._palette_id, animate=False)
        self.seg_palette.changed.connect(self._on_palette_changed)
        pgl.addWidget(self.seg_palette)
        self.lbl_palette_hint = QLabel(
            "Bấm để đổi nền ngay — màu chảy qua lại như ống nước rồi đọng ở ô chọn."
        )
        self.lbl_palette_hint.setWordWrap(True)
        self.lbl_palette_hint.setObjectName("subtitle")
        pgl.addWidget(self.lbl_palette_hint)
        form.addRow("", palette_group)

        self.spin_port = QSpinBox()
        self.spin_port.setRange(1024, 65535)
        self.spin_port.setValue(window.port)
        self.spin_port.setMinimumHeight(34)
        form.addRow("Cổng engine", self.spin_port)

        self.chk_prefer_default = WrapCheckBox("Ưu tiên thiết bị mặc định của máy")
        self.chk_prefer_default.setChecked(bool(window._settings.value("prefer_system_default", True, type=bool)))
        form.addRow("", self.chk_prefer_default)

        self.chk_speak_default = WrapCheckBox("Mặc định bật Đọc bản dịch")
        self.chk_speak_default.setChecked(bool(window._settings.value("speak_default", True, type=bool)))
        form.addRow("", self.chk_speak_default)

        self.chk_reduce_motion = WrapCheckBox("Giảm chuyển động (tắt animation)")
        self.chk_reduce_motion.setChecked(bool(window._settings.value("reduce_motion", False, type=bool)))
        form.addRow("", self.chk_reduce_motion)

        self.chk_log_file = WrapCheckBox("Ghi nhật ký ra file")
        self.chk_log_file.setChecked(bool(window._settings.value("log_to_file", False, type=bool)))
        form.addRow("", self.chk_log_file)

        # Giọng đọc (Mục 4 rev 9): Piper nội bộ (free, offline) hoặc Edge TTS (online).
        self.cmb_tts_provider = QComboBox()
        self.cmb_tts_provider.setMinimumHeight(34)
        self.cmb_tts_provider.addItem("Tự động (engine tự chọn)", "")
        self.cmb_tts_provider.addItem("Piper — nội bộ, miễn phí, không cần mạng", "piper")
        self.cmb_tts_provider.addItem("Edge TTS — giọng miễn phí, cần mạng", "edge")
        self._no_wheel(self.cmb_tts_provider)
        form.addRow("Giọng đọc", self.cmb_tts_provider)

        self.cmb_tts_voice = QComboBox()
        self.cmb_tts_voice.setMinimumHeight(34)
        self._no_wheel(self.cmb_tts_voice)
        form.addRow("Chọn giọng", self.cmb_tts_voice)

        self.lbl_tts_voice_hint = QLabel("")
        self.lbl_tts_voice_hint.setWordWrap(True)
        self.lbl_tts_voice_hint.setObjectName("subtitle")
        form.addRow("", self.lbl_tts_voice_hint)

        self._all_voices = list(VOICE_CATALOG)
        self._piper_on_disk = available_piper_voices()
        self._load_voice_settings()
        self.cmb_tts_provider.currentIndexChanged.connect(self._refresh_voices)
        self.cmb_tts_voice.currentIndexChanged.connect(self._refresh_voice_hint)
        self._refresh_voices()

        # Model ngôn ngữ (zh/ja/ko/de): tải thêm hoặc gỡ ngay trong Cài đặt.
        self._lang_rows: dict = {}
        lang_group = QGroupBox("Model ngôn ngữ (tải thêm khi cần)")
        lang_group.setObjectName("glass")
        lgl = QFormLayout(lang_group)
        lgl.setContentsMargins(14, 12, 14, 12)
        lgl.setSpacing(8)
        if model_manager is not None:
            try:
                self._build_language_rows(lgl)
            except Exception as exc:  # noqa: BLE001 - thiếu manifest thì báo, không hỏng Cài đặt
                lbl = QLabel(f"Không đọc được danh sách model: {exc}")
                lbl.setWordWrap(True)
                lgl.addRow("", lbl)
        else:
            lbl = QLabel("Bản này không kèm model ngôn ngữ tùy chọn.")
            lbl.setWordWrap(True)
            lgl.addRow("", lbl)
        form.addRow("", lang_group)

        # Tóm tắt AI (Mục 3 rev 9): OpenRouter API key + model, chỉ gửi khi bấm Tạo tóm tắt AI.
        ai_group = QGroupBox("Tóm tắt AI (OpenRouter)")
        ai_group.setObjectName("glass")
        af = QFormLayout(ai_group)
        af.setContentsMargins(14, 12, 14, 12)
        af.setSpacing(8)

        self.edit_openrouter_key = QLineEdit()
        self.edit_openrouter_key.setEchoMode(QLineEdit.EchoMode.Password)
        self.edit_openrouter_key.setMinimumHeight(34)
        self.edit_openrouter_key.setText(
            str(window._settings.value("openrouter_key", "", type=str) or "")
        )
        self.edit_openrouter_key.setPlaceholderText("sk-or-v1-… (lưu trên máy này, dạng text trong .ini)")
        af.addRow("OpenRouter API key", self.edit_openrouter_key)

        self.edit_openrouter_model = QLineEdit()
        self.edit_openrouter_model.setMinimumHeight(34)
        saved_model = str(window._settings.value("openrouter_model", "", type=str) or "")
        self.edit_openrouter_model.setText(saved_model)
        self.edit_openrouter_model.setPlaceholderText(
            f"Để trống = mặc định {OPENROUTER_DEFAULT_MODEL}"
        )
        af.addRow("Model tóm tắt", self.edit_openrouter_model)

        ai_row = QHBoxLayout()
        self.btn_check_openrouter_key = QPushButton("Kiểm tra key")
        self.btn_check_openrouter_key.clicked.connect(self._check_openrouter_key)
        ai_row.addWidget(self.btn_check_openrouter_key)
        ai_row.addStretch(1)
        af.addRow("", ai_row)

        self.lbl_openrouter_hint = QLabel("")
        self.lbl_openrouter_hint.setWordWrap(True)
        self.lbl_openrouter_hint.setObjectName("subtitle")
        af.addRow("", self.lbl_openrouter_hint)

        privacy = QLabel(
            "Quyền riêng tư: nội dung cuộc trò chuyện chỉ được gửi tới OpenRouter khi bạn bấm "
            "Tạo tóm tắt AI. Key lưu dạng text trong .ini của người dùng — không chia sẻ file .ini."
        )
        privacy.setWordWrap(True)
        privacy.setObjectName("subtitle")
        af.addRow("", privacy)
        form.addRow("", ai_group)

        # Thiết bị của trang App chuyển vào Cài đặt (rev 9): tạm gắn panel chung
        # vào dialog, trả lại holder ẩn trên MainWindow khi dialog đóng.
        app_dev_group = QGroupBox("Thiết bị cho Dịch từ App")
        app_dev_group.setObjectName("glass")
        adl = QVBoxLayout(app_dev_group)
        adl.setContentsMargins(14, 12, 14, 12)
        adl.addWidget(window._app_dev_panel)
        form.addRow("", app_dev_group)

        hint = QLabel(
            "Cổng thay đổi có hiệu lực ngay. Các tuỳ chọn còn lại lưu vào "
            "%LOCALAPPDATA%\\LiveVoice V3\\LiveVoice V3.ini và áp dụng lần mở tiếp theo "
            "(riêng cổng engine và ghi nhật ký áp dụng ngay)."
        )
        hint.setWordWrap(True)
        hint.setObjectName("subtitle")
        form.addRow("", hint)

        buttons = QDialogButtonBox(
            QDialogButtonBox.StandardButton.Ok | QDialogButtonBox.StandardButton.Cancel
        )
        buttons.button(QDialogButtonBox.StandardButton.Ok).setText("Lưu")
        buttons.button(QDialogButtonBox.StandardButton.Cancel).setText("Huỷ")
        buttons.accepted.connect(self._save)
        buttons.rejected.connect(self.reject)
        form.addRow("", buttons)

    def resizeEvent(self, event) -> None:  # noqa N802 (Qt)
        super().resizeEvent(event)
        bg = getattr(self, "_dialog_bg", None)
        if bg is not None:
            bg.setGeometry(self.rect())
            bg.lower()

    def showEvent(self, event) -> None:  # noqa N802 (Qt)
        super().showEvent(event)
        bg = getattr(self, "_dialog_bg", None)
        if bg is not None:
            bg.setGeometry(self.rect())
            bg.lower()

    def _build_language_rows(self, layout) -> None:
        """Dòng trạng thái + nút Tải thêm / Gỡ cho từng ngôn ngữ tùy chọn."""
        for group in model_manager.language_groups():
            status = model_manager.group_status(group)
            title = model_manager.LANG_TITLES.get(group, group)
            done = status["total"] > 0 and status["installed"] == status["total"]
            size_mb = status["missing_bytes"] // (1024 * 1024)
            lbl = QLabel(self._language_text(title, status))
            lbl.setWordWrap(True)
            btn = QPushButton("Gỡ" if done else "Tải thêm")
            btn.clicked.connect(lambda _=False, g=group: self._toggle_language(g))
            row = QHBoxLayout()
            row.addWidget(lbl, 1)
            row.addWidget(btn)
            holder = QWidget()
            holder.setLayout(row)
            layout.addRow("", holder)
            self._lang_rows[group] = {"label": lbl, "button": btn}

    @staticmethod
    def _language_text(title: str, status: dict) -> str:
        if status["total"] > 0 and status["installed"] == status["total"]:
            return f"{title}: đã cài — cần khởi động lại engine để dùng"
        size_mb = status["missing_bytes"] // (1024 * 1024)
        return f"{title}: {status['installed']}/{status['total']} — còn ~{size_mb} MB"

    def _toggle_language(self, group: str) -> None:
        """Tải thêm hoặc gỡ model của một ngôn ngữ; cập nhật nhãn ngay tại chỗ."""
        if model_manager is None:
            return
        row = self._lang_rows.get(group)
        if row is not None:
            row["button"].setEnabled(False)
        try:
            status = model_manager.group_status(group)
            if status["total"] > 0 and status["installed"] == status["total"]:
                model_manager.uninstall_group(group)
            else:
                model_manager.install_group(group)
            status = model_manager.group_status(group)
            title = model_manager.LANG_TITLES.get(group, group)
            if row is not None:
                row["label"].setText(self._language_text(title, status))
                done = status["total"] > 0 and status["installed"] == status["total"]
                row["button"].setText("Gỡ" if done else "Tải thêm")
        except Exception as exc:  # noqa: BLE001 - lỗi mạng/đĩa báo ngay trong Cài đặt
            self.lbl_tts_voice_hint.setText(f"Lỗi model ngôn ngữ: {exc}")
        finally:
            if row is not None:
                row["button"].setEnabled(True)

    def _on_palette_changed(self, pid: str) -> None:
        """Đổi màu nền cửa sổ chính ngay (chưa lưu cứng cho tới khi bấm Lưu)."""
        self._palette_id = pid
        bg = getattr(self._window, "_bg", None)
        if bg is not None:
            bg.set_palette(pid)
        dlg_bg = getattr(self, "_dialog_bg", None)
        if dlg_bg is not None:
            dlg_bg.set_palette(pid)
        self.lbl_palette_hint.setText(
            f"Đang dùng nền {LIQUID_PALETTES[pid]['label']} — bấm Lưu để giữ lựa chọn."
        )

    def _save(self) -> None:
        w = self._window
        w._settings.setValue("palette", self._palette_id)
        w._settings.setValue("port", int(self.spin_port.value()))
        w._settings.setValue("prefer_system_default", bool(self.chk_prefer_default.isChecked()))
        w._settings.setValue("speak_default", bool(self.chk_speak_default.isChecked()))
        w._settings.setValue("reduce_motion", bool(self.chk_reduce_motion.isChecked()))
        w._settings.setValue("log_to_file", bool(self.chk_log_file.isChecked()))
        w._settings.setValue("tts_provider", str(self.cmb_tts_provider.currentData() or ""))
        w._settings.setValue("tts_voice", str(self.cmb_tts_voice.currentData() or ""))
        w._settings.setValue("openrouter_key", str(self.edit_openrouter_key.text() or "").strip())
        w._settings.setValue("openrouter_model", str(self.edit_openrouter_model.text() or "").strip())
        w._apply_settings_live()
        self.accept()

    def _check_openrouter_key(self) -> None:
        """Kiểm tra key qua GET /auth/key ngay trong dialog (không lưu key)."""
        try:
            msg = check_openrouter_key(self.edit_openrouter_key.text())
        except SummaryAiError as exc:
            self.lbl_openrouter_hint.setText(f"Lỗi: {exc}")
        else:
            self.lbl_openrouter_hint.setText(msg)

    # -- giọng đọc (Mục 4 rev 9) ---------------------------------------------
    def _no_wheel(self, combo: QComboBox) -> QComboBox:
        """Chặn con lăn chuột đổi lựa chọn (dùng chung bộ lọc của MainWindow)."""
        combo.installEventFilter(self._window)
        return combo

    def _load_voice_settings(self) -> None:
        w = self._window
        prov = str(w._settings.value("tts_provider", "", type=str) or "")
        voice = str(w._settings.value("tts_voice", "", type=str) or "")
        idx = self.cmb_tts_provider.findData(prov)
        self.cmb_tts_provider.setCurrentIndex(idx if idx >= 0 else 0)
        self._saved_voice = voice

    def _refresh_voices(self, *_args) -> None:
        """Lọc danh sách giọng theo provider và chỉ giữ giọng Piper có trên đĩa."""
        prov = str(self.cmb_tts_provider.currentData() or "")
        self.cmb_tts_voice.blockSignals(True)
        self.cmb_tts_voice.clear()
        for label, p, v in self._all_voices:
            if prov and p != prov:
                continue
            if p == "piper" and v and v not in self._piper_on_disk:
                continue
            self.cmb_tts_voice.addItem(label, v)
        wanted = getattr(self, "_saved_voice", "") or ""
        idx = self.cmb_tts_voice.findData(wanted)
        if idx < 0 and prov == "piper" and self._piper_on_disk:
            idx = 0
        self.cmb_tts_voice.setCurrentIndex(idx if idx >= 0 else 0)
        self.cmb_tts_voice.blockSignals(False)
        self._saved_voice = ""
        self._refresh_voice_hint()

    def _refresh_voice_hint(self, *_args) -> None:
        prov = str(self.cmb_tts_provider.currentData() or "")
        voice = str(self.cmb_tts_voice.currentData() or "")
        if not prov and not voice:
            self.lbl_tts_voice_hint.setText(
                "Để Tự động: engine dùng giọng mặc định (Piper khi bật streaming)."
            )
        elif prov == "edge":
            self.lbl_tts_voice_hint.setText(
                "Edge TTS cần mạng; giọng áp theo ngôn ngữ đích. Không chọn giọng = giọng mặc định của ngôn ngữ đích."
            )
        else:
            self.lbl_tts_voice_hint.setText(
                "Piper chạy cục bộ, không cần mạng. Không chọn giọng = giọng mặc định của ngôn ngữ đích."
            )


class MainWindow(QMainWindow):
    def __init__(self, port: int, host: str = "127.0.0.1") -> None:
        super().__init__()
        self._settings = QSettings("LiveVoice V3", "LiveVoice V3")
        saved_port = self._settings.value("port", port, type=int)
        self.port = int(saved_port) if saved_port else port
        self.host = host
        self.file_worker: EngineWorker | None = None
        self.live_worker: AudioDeviceWorker | None = None
        self.mic_test_worker: MicTestWorker | None = None
        self.headphone_test_worker: HeadphoneTestWorker | None = None
        self.engine_proc: subprocess.Popen | None = None
        self.all_langs: list[dict] = []
        self.wav_path: Path | None = None
        self._live_has_mt = False
        self._file_has_asr = False
        self._file_has_mt = False
        self._sentence_count = 0
        self._turns: list[dict] = []
        self._pending_asr = ""
        self._latencies: list[float] = []
        self._session_started_at = ""
        self._session_ended_at = ""
        self._log_file_handle = None
        self._summary_ai_worker: SummaryAiWorker | None = None
        self._summary_static = ""
        # Trạng thái ép cấu hình âm thanh per-app (Mục 5 rev 9)
        self._app_targets: list[str] = []
        self._routing_state: dict | None = None  # {pid, snap, defaults}
        self._routing_module = app_audio_routing
        self._reduce_motion = bool(self._settings.value("reduce_motion", False, type=bool))
        self._prefer_system_default = bool(
            self._settings.value("prefer_system_default", True, type=bool)
        )
        self.tts_provider = str(self._settings.value("tts_provider", "", type=str) or "")
        self.tts_voice = str(self._settings.value("tts_voice", "", type=str) or "")
        self._palette_id = str(self._settings.value("palette", "sky", type=str) or "sky")
        if self._palette_id not in LIQUID_PALETTES:
            self._palette_id = "sky"
        self._shimmer_phase = 0.0
        # Mở file nhật ký ngay khi khởi động: trước đây chỉ _apply_settings_live mới
        # gọi, nên bật "Ghi nhật ký ra file" trong registry vẫn mất log tới khi mở
        # hộp Cài đặt và bấm Lưu.
        self._setup_log_file()

        self.setWindowTitle("LiveVoice V3 — Bảng điều khiển")
        self.setWindowIcon(QIcon(str(HERE / "LiveVoice.ico")))
        self.setStyleSheet(QSS)
        self.setMinimumSize(760, 560)
        clamp_to_screen(self, 1080, 920)
        self._create_app_device_widgets()
        self._build()
        self._set_reduce_motion(self._reduce_motion)
        self._refresh_health()

        self.timer = QTimer(self)
        self.timer.timeout.connect(self._refresh_health)
        self.timer.start(5000)
        # Shimmer/Shine lướt nhẹ trên nền đã cache sẵn (10 FPS thay vì 25 FPS).
        self._shimmer_timer = QTimer(self)
        self._shimmer_timer.timeout.connect(self._advance_shimmer)
        self._apply_shimmer_state()

    def _apply_shimmer_state(self) -> None:
        if self._reduce_motion:
            self._shimmer_timer.stop()
        elif not self._shimmer_timer.isActive():
            self._shimmer_timer.start(100)

    def _advance_shimmer(self) -> None:
        self._shimmer_phase = (self._shimmer_phase + 0.01) % 1.0
        bg = getattr(self, "_bg", None)
        if bg is not None:
            bg.set_phase(self._shimmer_phase)

    def _set_reduce_motion(self, value: bool) -> None:
        for widget in self.findChildren(JellyButton):
            widget.set_reduce_motion(value)
        for widget in self.findChildren(SegmentedPalette):
            widget.set_reduce_motion(value)
        if hasattr(self, "_shimmer_timer"):
            self._apply_shimmer_state()

    def resizeEvent(self, event) -> None:  # noqa N802 (Qt)
        super().resizeEvent(event)
        self._clamp_content_width()

    def _clamp_content_width(self) -> None:
        """Giữ cửa sổ chính nhỏ hơn màn hình 48px kể cả khi tên thiết bị dài.

        ``clamp_to_screen`` đặt maximum ban đầu; resize lại theo màn hình hiện
        tại (đổi màn hình/rời màn nhỏ) để layout không giãn ngang vượt màn.
        """
        try:
            screen = self.screen() or QApplication.primaryScreen()
        except Exception:
            return
        if screen is None:
            return
        max_w = max(320, screen.availableGeometry().width() - 48)
        if self.maximumWidth() > max_w:
            self.setMaximumWidth(max_w)
        if self.width() > max_w:
            self.resize(max_w, self.height())
        bg = getattr(self, "_bg", None)
        if bg is not None and bg.width() > max_w:
            bg.setMaximumWidth(max_w)

    # -- dựng giao diện ----------------------------------------------------
    def _create_app_device_widgets(self) -> None:
        """Widget thiết bị App (rev 9): tạo không parent, gắn vào Cài đặt khi mở.

        Chỉ giữ một bản widget (giữ currentData()/fillable như cũ); trang App
        và SettingsDialog dùng chung qua handle này. Nút/nhãn lỗi cũng di chuyển
        theo để _update_controls không phải đổi logic.
        """
        self.cmb_app_in = QComboBox()
        self.cmb_app_in.setMinimumHeight(34)
        self.cmb_app_in.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
        self.cmb_app_in.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToContentsOnFirstShow)
        self.cmb_app_in.setMinimumContentsLength(12)
        self.cmb_app_in.currentIndexChanged.connect(lambda _i: self._update_controls())
        self._no_wheel(self.cmb_app_in)

        self.cmb_app_out = QComboBox()
        self.cmb_app_out.setMinimumHeight(34)
        self.cmb_app_out.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
        self.cmb_app_out.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToContentsOnFirstShow)
        self.cmb_app_out.setMinimumContentsLength(12)
        self.cmb_app_out.currentIndexChanged.connect(lambda _i: self._update_controls())
        self._no_wheel(self.cmb_app_out)

        self.lbl_app_in_error = QLabel("")
        self.lbl_app_in_error.setObjectName("fieldError")
        self.lbl_app_in_error.setWordWrap(True)
        self.lbl_app_in_error.setVisible(False)

        self.lbl_app_out_error = QLabel("")
        self.lbl_app_out_error.setObjectName("fieldError")
        self.lbl_app_out_error.setWordWrap(True)
        self.lbl_app_out_error.setVisible(False)

        self.btn_app_system = QPushButton("Mặc định của máy")
        self.btn_app_system.setToolTip("Chọn thiết bị thu mặc định của Windows nếu hợp lệ cho đường thu tiếng app")
        self.btn_app_system.clicked.connect(lambda: self._use_system_default("app_in"))

        self.btn_refresh_app = QPushButton("Làm mới thiết bị")
        self.btn_refresh_app.clicked.connect(lambda: self.populate_devices(source="refresh"))

        # Thu am thanh app bang WASAPI Loopback (khong can driver/cap ao; chay voi Secure Boot).
        self.chk_app_loopback = WrapCheckBox("Thu tiếng app bằng WASAPI Loopback (khuyên dùng — không cần cáp ảo)")
        self.chk_app_loopback.setChecked(bool(self._settings.value("app_loopback", True, type=bool)))
        self.chk_app_loopback.toggled.connect(self._on_loopback_toggled)
        self.cmb_loopback = QComboBox()
        self.cmb_loopback.setMinimumHeight(34)
        self.cmb_loopback.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
        self.cmb_loopback.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToContentsOnFirstShow)
        self.cmb_loopback.setMinimumContentsLength(12)
        self.cmb_loopback.currentIndexChanged.connect(lambda _i: self._update_controls())
        self._no_wheel(self.cmb_loopback)
        self.lbl_loopback_error = QLabel("")
        self.lbl_loopback_error.setObjectName("fieldError")
        self.lbl_loopback_error.setWordWrap(True)
        self.lbl_loopback_error.setVisible(False)

        # Gói các widget thành panel chung, gắn vào SettingsDialog khi mở; khi
        # dialog đóng, panel trả về holder ẩn trên MainWindow (không bị xoá).
        self._app_dev_holder = QWidget(self)
        self._app_dev_holder.setVisible(False)
        self._app_dev_panel = QWidget()
        pg = QGridLayout(self._app_dev_panel)
        pg.setContentsMargins(0, 0, 0, 0)
        pg.setHorizontalSpacing(12)
        pg.setVerticalSpacing(6)
        pg.setColumnStretch(1, 1)
        pg.setColumnMinimumWidth(0, 0)
        pg.addWidget(self.chk_app_loopback, 0, 0, 1, 2)
        _lbl = QLabel("Thiết bị phát cần thu (loopback)")
        _lbl.setWordWrap(True)
        pg.addWidget(_lbl, 1, 0)
        pg.addWidget(self.cmb_loopback, 1, 1)
        pg.addWidget(self.lbl_loopback_error, 2, 1)
        _lbl2 = QLabel("Hoặc thu tiếng từ app (bus ảo)")
        _lbl2.setWordWrap(True)
        pg.addWidget(_lbl2, 3, 0)
        pg.addWidget(self.cmb_app_in, 3, 1)
        pg.addWidget(self.lbl_app_in_error, 4, 1)
        _lbl3 = QLabel("Loa / tai nghe phát")
        _lbl3.setWordWrap(True)
        pg.addWidget(_lbl3, 5, 0)
        pg.addWidget(self.cmb_app_out, 5, 1)
        pg.addWidget(self.lbl_app_out_error, 6, 1)
        row = QHBoxLayout()
        row.setSpacing(8)
        row.addWidget(self.btn_app_system)
        row.addWidget(self.btn_refresh_app)
        row.addStretch(1)
        pg.addLayout(row, 7, 1)
        self._app_dev_panel.setLayout(pg)
        self._app_dev_panel.setParent(self._app_dev_holder)

    def _build(self) -> None:
        palette = self.palette()
        palette.setColor(QPalette.Window, QColor(0, 0, 0, 0))
        self.setPalette(palette)

        bg = GlassBackground(self)
        bg.set_palette(self._palette_id)
        bg.set_phase(self._shimmer_phase)
        self._bg = bg
        self.setCentralWidget(bg)
        # Ép chiều rộng nội dung theo màn hình (nhỏ hơn màn 48px): các combo
        # tên thiết bị dài khiến layout tự giãn tràn ngang trên máy nhỏ.
        self._clamp_content_width()
        root = QWidget(bg)
        root.setObjectName("root")
        outer = QVBoxLayout(root)
        outer.setContentsMargins(18, 14, 18, 12)
        outer.setSpacing(10)

        # ---- Header kính ----
        head = QFrame()
        head.setObjectName("card")
        hl = QVBoxLayout(head)
        hl.setContentsMargins(16, 12, 16, 12)
        hl.setSpacing(8)
        top_row = QHBoxLayout()
        top_row.setSpacing(8)
        left = QVBoxLayout()
        left.setSpacing(2)
        title = QLabel("LiveVoice V3")
        title.setObjectName("title")
        sub = QLabel("Dịch giọng nói thời gian thực · Windows")
        sub.setObjectName("subtitle")
        sub.setWordWrap(False)
        sub.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Preferred)
        left.addWidget(title)
        left.addWidget(sub)
        top_row.addLayout(left)
        top_row.addStretch(1)
        self.lbl_dot = QLabel("●")
        self.lbl_dot.setObjectName("dotBad")
        top_row.addWidget(self.lbl_dot)
        self.lbl_engine = QLabel("Đang kiểm tra engine…")
        self.lbl_engine.setObjectName("statusBad")
        self.lbl_engine.setWordWrap(True)
        top_row.addWidget(self.lbl_engine)
        hl.addLayout(top_row)
        # Hàng nút riêng: header không ép tràn ngang trên cửa sổ tối thiểu 760px.
        btn_row = QHBoxLayout()
        btn_row.setSpacing(8)
        self.btn_refresh = JellyButton("Kiểm tra lại")
        self.btn_refresh.setToolTip("Gọi lại /health để kiểm tra engine")
        self.btn_refresh.clicked.connect(self._refresh_health)
        btn_row.addWidget(self.btn_refresh)
        self.btn_start_engine = JellyButton("Chạy Engine")
        self.btn_start_engine.setObjectName("primary")
        self.btn_start_engine.setToolTip("Khởi chạy engine qua LiveVoiceStart.bat")
        self.btn_start_engine.clicked.connect(self._start_engine)
        btn_row.addWidget(self.btn_start_engine)
        self.btn_settings = JellyButton("⚙ Cài đặt")
        self.btn_settings.setToolTip("Cài đặt LiveVoice: engine, thiết bị, giọng đọc, tóm tắt AI, nhật ký")
        self.btn_settings.clicked.connect(self._show_settings)
        btn_row.addWidget(self.btn_settings)
        btn_row.addStretch(1)
        hl.addLayout(btn_row)
        outer.addWidget(head)

        # ---- Thanh chế độ (segmented) ----
        mode_row = QHBoxLayout()
        mode_row.setSpacing(8)
        self.btn_mode_mic = JellyButton("Dịch từ Micro")
        self.btn_mode_mic.setObjectName("modeTab")
        self.btn_mode_mic.setCheckable(True)
        self.btn_mode_mic.setChecked(True)
        self.btn_mode_app = JellyButton("Dịch từ App")
        self.btn_mode_app.setObjectName("modeTab")
        self.btn_mode_app.setCheckable(True)
        self._mode_group = QButtonGroup(self)
        self._mode_group.setExclusive(True)
        self._mode_group.addButton(self.btn_mode_mic, 0)
        self._mode_group.addButton(self.btn_mode_app, 1)
        # Chỉ phản hồi khi nút được BẬT; bỏ qua sự kiện nút kia bị tắt do loại trừ.
        if hasattr(self._mode_group, "idToggled"):
            self._mode_group.idToggled.connect(
                lambda idx, checked: checked and self._on_mode_changed(int(idx))
            )
        else:  # pragma: no cover - PySide6 rất cũ
            self._mode_group.buttonToggled.connect(
                lambda btn, checked: checked and self._on_mode_changed(
                    int(self._mode_group.id(btn))
                )
            )
        mode_row.addWidget(self.btn_mode_mic)
        mode_row.addWidget(self.btn_mode_app)
        mode_row.addStretch(1)
        self.lbl_port_pill = QLabel(f"Engine · {self.host}:{self.port}")
        self.lbl_port_pill.setObjectName("Pill")
        self.lbl_port_pill.setContentsMargins(12, 5, 12, 5)
        mode_row.addWidget(self.lbl_port_pill)
        outer.addLayout(mode_row)

        # ---- Ngôn ngữ ----
        lang = QGroupBox("Ngôn ngữ")
        lang.setObjectName("glass")
        lg = QGridLayout(lang)
        lg.setHorizontalSpacing(12)
        lg.setVerticalSpacing(8)
        lg.setContentsMargins(16, 18, 16, 14)
        lg.setColumnStretch(1, 1)
        self.lbl_lang_hint = QLabel("Bạn nói → Người nghe")
        self.lbl_lang_hint.setObjectName("subtitle")
        lg.addWidget(self.lbl_lang_hint, 0, 0)
        self.cmb_src = QComboBox()
        self.cmb_tgt = QComboBox()
        for combo in (self._no_wheel(self.cmb_src), self._no_wheel(self.cmb_tgt)):
            combo.setMinimumHeight(34)
            combo.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
            combo.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)
            combo.setMinimumContentsLength(8)
        lg.addWidget(QLabel("Ngôn ngữ nguồn"), 1, 0)
        lg.addWidget(self.cmb_src, 1, 1)
        lg.addWidget(QLabel("Ngôn ngữ đích"), 2, 0)
        lg.addWidget(self.cmb_tgt, 2, 1)
        self.btn_swap = QPushButton("⇄ Đổi chiều")
        self.btn_swap.setToolTip("Đảo ngôn ngữ nguồn và đích (không tự đảo khi đang dịch)")
        self.btn_swap.clicked.connect(self._swap_langs)
        lg.addWidget(self.btn_swap, 3, 1, 1, 2)
        outer.addWidget(lang)
        self.grp_lang = lang

        # ---- Trang Micro ----
        mic = QGroupBox("Dịch từ Micro")
        mic.setObjectName("glass")
        mg = QGridLayout(mic)
        mg.setHorizontalSpacing(12)
        mg.setVerticalSpacing(8)
        mg.setContentsMargins(16, 18, 16, 14)
        mg.setColumnStretch(1, 1)
        hint_m = QLabel("Nói vào micro, xem bản dịch trực tiếp; bật Đọc bản dịch để nghe qua tai nghe.")
        hint_m.setWordWrap(True)
        hint_m.setObjectName("subtitle")
        mg.addWidget(hint_m, 0, 0, 1, 3)

        self.cmb_mic = self._device_combo(mg, 1, "Micro")
        self.lbl_mic_error = self._field_error(mg, 2)
        self.chk_speak_mic = WrapCheckBox("Đọc bản dịch (phát ra tai nghe)")
        self.chk_speak_mic.setChecked(bool(self._settings.value("speak_default", True, type=bool)))
        self.chk_speak_mic.toggled.connect(lambda _v: self._update_controls())
        mg.addWidget(self.chk_speak_mic, 3, 1)
        self.cmb_out_mic = self._device_combo(mg, 4, "Tai nghe / loa phát")
        self.lbl_out_mic_error = self._field_error(mg, 5)
        # Phat ban dich vao cap ao da ky (VB-CABLE/Voicemeeter) de app khac nhan lam mic.
        self.chk_mic_cable = WrapCheckBox("Phát bản dịch vào cáp ảo đã ký (để Zalo/Zoom/Meet nghe như micro)")
        self.chk_mic_cable.setChecked(bool(self._settings.value("mic_to_cable", False, type=bool)))
        self.chk_mic_cable.toggled.connect(self._on_mic_cable_toggled)
        mg.addWidget(self.chk_mic_cable, 9, 1, 1, 2)
        self.cmb_mic_cable = self._device_combo(mg, 10, "Cáp ảo (loa ảo nhận giọng dịch)")
        self.lbl_mic_cable_error = self._field_error(mg, 11)
        self.btn_mic_system = QPushButton("Mặc định của máy")
        self.btn_mic_system.setToolTip("Chọn thiết bị micro mặc định của Windows (sounddevice.default)")
        self.btn_mic_system.clicked.connect(lambda: self._use_system_default("in"))
        self.btn_refresh_mic = QPushButton("Làm mới thiết bị")
        self.btn_refresh_mic.clicked.connect(lambda: self.populate_devices(source="refresh"))
        self.btn_test_mic = QPushButton("Nghe thử mic")
        self.btn_test_mic.clicked.connect(self._test_mic)
        self.btn_test_out_mic = QPushButton("Nghe thử tai nghe")
        self.btn_test_out_mic.clicked.connect(self._test_headphones)
        # Bố trí 2 hàng để cụm nút không ép cửa sổ rộng hơn màn nhỏ.
        util_m1 = QGridLayout()
        util_m1.setSpacing(6)
        util_m1.addWidget(self.btn_mic_system, 0, 0)
        util_m1.addWidget(self.btn_refresh_mic, 0, 1)
        util_m1.addWidget(self.btn_test_mic, 1, 0)
        util_m1.addWidget(self.btn_test_out_mic, 1, 1)
        util_m1.setColumnStretch(0, 1)
        util_m1.setColumnStretch(1, 1)
        for w in (self.btn_mic_system, self.btn_refresh_mic, self.btn_test_mic, self.btn_test_out_mic):
            w.setMinimumWidth(0)
            w.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
        mg.addLayout(util_m1, 6, 1, 1, 2)
        self.btn_mic_start = JellyButton("Bắt đầu dịch")
        self.btn_mic_start.setObjectName("primary")
        self.btn_mic_start.clicked.connect(self._toggle_mic)
        self.btn_mic_start.setMinimumWidth(0)
        self.btn_mic_start.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
        mg.addWidget(self.btn_mic_start, 7, 1, 1, 2)
        self.lbl_mic_state = QLabel("Chưa có bản dịch.")
        self.lbl_mic_state.setObjectName("subtitle")
        self.lbl_mic_state.setWordWrap(True)
        mg.addWidget(self.lbl_mic_state, 8, 1, 1, 2)
        outer.addWidget(mic)
        self.grp_mic = mic
        # Alias giữ tương thích test/đối chiếu vòng trước
        self.cmb_out = self.cmb_out_mic
        self.chk_speak = self.chk_speak_mic
        self.btn_live = self.btn_mic_start
        self.lbl_live_state = self.lbl_mic_state
        self.btn_refresh_devices = self.btn_refresh_mic
        self.btn_test_out = self.btn_test_out_mic
        self.lbl_mic_error_alias = self.lbl_mic_error
        self.lbl_out_error = self.lbl_out_mic_error

        # ---- Trang App ----
        app_box = QGroupBox("Dịch từ App")
        app_box.setObjectName("glass")
        ag = QGridLayout(app_box)
        ag.setHorizontalSpacing(12)
        ag.setVerticalSpacing(8)
        ag.setContentsMargins(16, 18, 16, 14)
        ag.setColumnStretch(1, 1)
        hint_a = QLabel(
            "Thu tiếng của ứng dụng khác (Zalo/Meet/Zoom…) qua bus ảo VB-CABLE/Voicemeeter, "
            "dịch và hiện chữ; bật Đọc bản dịch để nghe qua loa/tai nghe bạn chọn. "
            "Chọn thiết bị và ứng dụng cần dịch trong Cài đặt (⚙ Cài đặt ở góc trên). "
            "Chiều ngược (bạn nói → app nghe tiếng dịch) dùng pc_bridge.py."
        )
        hint_a.setWordWrap(True)
        hint_a.setObjectName("subtitle")
        ag.addWidget(hint_a, 0, 0, 1, 3)

        # Hàng chọn ứng dụng để ép cấu hình (Mục 5 rev 9). Không chọn app nào
        # → không đụng routing, hành vi cũ nguyên vẹn.
        self.chk_app_auto = WrapCheckBox("Tự ép cấu hình âm thanh của app đã chọn")
        self.chk_app_auto.setChecked(bool(self._settings.value("app_auto_route", True, type=bool)))
        self.chk_app_auto.toggled.connect(lambda _v: self._update_controls())
        ag.addWidget(self.chk_app_auto, 1, 1)

        self.lst_app_targets = QListWidget()
        self.lst_app_targets.setMaximumHeight(96)
        self.lst_app_targets.setSelectionMode(QAbstractItemView.SingleSelection)
        ag.addWidget(self.lst_app_targets, 2, 1)

        app_btns = QHBoxLayout()
        app_btns.setSpacing(8)
        self.btn_add_app = QPushButton("Thêm app…")
        self.btn_add_app.setToolTip("Chọn tiến trình đang chạy (hoặc file .exe) để ép cấu hình khi bắt đầu phiên")
        self.btn_add_app.clicked.connect(self._add_app_target)
        self.btn_rm_app = QPushButton("Xoá app chọn")
        self.btn_rm_app.clicked.connect(self._remove_app_target)
        app_btns.addWidget(self.btn_add_app)
        app_btns.addWidget(self.btn_rm_app)
        app_btns.addStretch(1)
        ag.addLayout(app_btns, 3, 1, 1, 2)
        self._load_app_targets_into_list()

        self.chk_speak_app = WrapCheckBox("Đọc bản dịch (phát ra loa/tai nghe đã chọn)")
        self.chk_speak_app.setChecked(bool(self._settings.value("speak_default", True, type=bool)))
        self.chk_speak_app.toggled.connect(lambda _v: self._update_controls())
        ag.addWidget(self.chk_speak_app, 4, 1)
        self.btn_app_start = JellyButton("Bắt đầu dịch từ app")
        self.btn_app_start.setObjectName("primary")
        self.btn_app_start.clicked.connect(self._toggle_app)
        ag.addWidget(self.btn_app_start, 5, 1)
        self.lbl_app_state = QLabel("Chưa có bản dịch.")
        self.lbl_app_state.setObjectName("subtitle")
        self.lbl_app_state.setWordWrap(True)
        ag.addWidget(self.lbl_app_state, 6, 1, 1, 2)
        outer.addWidget(app_box)
        self.grp_app = app_box
        app_box.setVisible(False)

        # ---- Bản dịch trực tiếp ----
        display = QGroupBox("Bản dịch trực tiếp")
        display.setObjectName("glass")
        dl = QVBoxLayout(display)
        dl.setSpacing(6)
        dl.setContentsMargins(16, 14, 16, 14)
        self.lbl_caption_state = QLabel("Chưa có bản dịch.")
        self.lbl_caption_state.setObjectName("subtitle")
        self.lbl_caption_state.setWordWrap(True)
        self.lbl_source = QLabel("")
        self.lbl_source.setObjectName("subtitle")
        self.lbl_source.setWordWrap(True)
        self.lbl_asr_live = QLabel("Lời gốc: —")
        self.lbl_asr_live.setObjectName("subtitleText")
        self.lbl_asr_live.setWordWrap(True)
        self.lbl_mt_live = QLabel("—")
        self.lbl_mt_live.setObjectName("translatedText")
        self.lbl_mt_live.setWordWrap(True)
        self.lbl_mt_live.setMinimumHeight(48)
        for w in (self.lbl_caption_state, self.lbl_source, self.lbl_asr_live, self.lbl_mt_live):
            dl.addWidget(w)
        outer.addWidget(display)

        # ---- Bảng phiên + Tóm tắt (hai thẻ cạnh nhau) ----
        halves = QHBoxLayout()
        halves.setSpacing(10)

        table_box = QGroupBox("Bảng phiên")
        table_box.setObjectName("glass")
        tl = QVBoxLayout(table_box)
        tl.setContentsMargins(12, 12, 12, 12)
        self.tbl_turns = QTableWidget(0, 3)
        self.tbl_turns.setHorizontalHeaderLabels(["Giờ", "Lời gốc", "Bản dịch"])
        self.tbl_turns.verticalHeader().setVisible(False)
        self.tbl_turns.setEditTriggers(QTableWidget.NoEditTriggers)
        self.tbl_turns.setSelectionBehavior(QTableWidget.SelectRows)
        self.tbl_turns.setMinimumHeight(150)
        self.tbl_turns.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Expanding)
        self.tbl_turns.horizontalHeader().setStretchLastSection(True)
        self.tbl_turns.setColumnWidth(0, 64)
        self.tbl_turns.setColumnWidth(1, 200)
        tl.addWidget(self.tbl_turns)
        halves.addWidget(table_box, 3)
        self.grp_table = table_box

        summary_box = QGroupBox("Tóm tắt cuộc trò chuyện")
        summary_box.setObjectName("glass")
        sl = QVBoxLayout(summary_box)
        sl.setContentsMargins(14, 12, 14, 12)
        sl.setSpacing(8)
        self.lbl_summary_hint = QLabel("Chưa có bản dịch để tóm tắt.")
        self.lbl_summary_hint.setObjectName("subtitle")
        self.lbl_summary_hint.setWordWrap(True)
        sl.addWidget(self.lbl_summary_hint)
        self.txt_summary = QPlainTextEdit()
        self.txt_summary.setReadOnly(True)
        self.txt_summary.setPlaceholderText("Bấm Tạo tóm tắt sau khi có ít nhất một lượt dịch.")
        self.txt_summary.setMinimumHeight(150)
        sl.addWidget(self.txt_summary)
        sum_row = QHBoxLayout()
        sum_row.setSpacing(8)
        self.btn_summary_make = JellyButton("Tạo tóm tắt")
        self.btn_summary_make.setToolTip(
            "Tóm tắt phiên bằng AI (OpenRouter) nếu đã nhập key trong Cài đặt; "
            "không có key thì dùng tóm tắt tĩnh cục bộ."
        )
        self.btn_summary_make.clicked.connect(self._make_summary)
        self.btn_summary_copy = QPushButton("Sao chép")
        self.btn_summary_copy.clicked.connect(self._copy_summary)
        self.btn_summary_save = QPushButton("Lưu .txt")
        self.btn_summary_save.clicked.connect(self._save_summary)
        for w in (self.btn_summary_make, self.btn_summary_copy, self.btn_summary_save):
            sum_row.addWidget(w)
        sum_row.addStretch(1)
        sl.addLayout(sum_row)
        halves.addWidget(summary_box, 2)
        self.grp_summary = summary_box
        outer.addLayout(halves)

        # ---- Kiểm tra bằng file (đường phụ, thu gọn) ----
        file_box = QGroupBox("Kiểm tra bằng file (đường phụ)")
        file_box.setObjectName("glass")
        fg = QGridLayout(file_box)
        fg.setHorizontalSpacing(12)
        fg.setVerticalSpacing(8)
        fg.setContentsMargins(16, 18, 16, 14)
        fg.setColumnStretch(1, 1)
        self.cmb_dir = self._no_wheel(QComboBox())
        self.cmb_dir.setMinimumHeight(34)
        self.cmb_dir.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
        self.cmb_dir.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToMinimumContentsLengthWithIcon)
        self.cmb_dir.setMinimumContentsLength(8)
        for _label, _code in (("both", "both"), ("in", "in"), ("out", "out")):
            self.cmb_dir.addItem(_label, _code)
        self.cmb_dir.setCurrentIndex(self.cmb_dir.findData("in"))
        self.lbl_wav = QLabel("Chưa chọn file WAV.")
        self.lbl_wav.setObjectName("subtitle")
        self.lbl_wav.setWordWrap(True)
        self.btn_wav = QPushButton("Chọn WAV…")
        self.btn_wav.clicked.connect(self._choose_wav)
        fg.addWidget(QLabel("File WAV"), 0, 0)
        fg.addWidget(self.lbl_wav, 0, 1)
        fg.addWidget(self.btn_wav, 0, 2)
        fg.addWidget(QLabel("Chiều"), 1, 0)
        fg.addWidget(self.cmb_dir, 1, 1)
        self.btn_run_file = JellyButton("Chạy kiểm tra bằng file")
        self.btn_run_file.setObjectName("primary")
        self.btn_run_file.setEnabled(False)
        self.btn_run_file.clicked.connect(self._run_file_session)
        self.btn_stop_file = QPushButton("Dừng kiểm tra")
        self.btn_stop_file.setObjectName("danger")
        self.btn_stop_file.setEnabled(False)
        self.btn_stop_file.clicked.connect(self._stop_file_session)
        self.btn_run_file.setMinimumWidth(0)
        self.btn_run_file.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
        fg.addWidget(self.btn_run_file, 2, 1, 1, 2)
        fg.addWidget(self.btn_stop_file, 3, 1, 1, 2)
        self.lbl_file_state = QLabel("Chưa chọn file WAV.")
        self.lbl_file_state.setObjectName("subtitle")
        self.lbl_file_state.setWordWrap(True)
        fg.addWidget(self.lbl_file_state, 4, 1)
        outer.addWidget(file_box)
        self.grp_file = file_box

        # ---- Chi tiết + nhật ký ----
        details = QGroupBox("Chi tiết phiên")
        details.setObjectName("glass")
        dt = QVBoxLayout(details)
        dt.setContentsMargins(16, 14, 16, 14)
        self.lbl_metric = QLabel("Độ trễ: —")
        self.lbl_metric.setObjectName("subtitle")
        self.lbl_metric.setWordWrap(True)
        self.lbl_count = QLabel("Số câu đã dịch: 0")
        self.lbl_count.setObjectName("subtitle")
        dt.addWidget(self.lbl_metric)
        dt.addWidget(self.lbl_count)
        outer.addWidget(details)

        log_box = QGroupBox("Nhật ký engine")
        log_box.setObjectName("glass")
        ll = QVBoxLayout(log_box)
        self.log = QPlainTextEdit()
        self.log.setReadOnly(True)
        self.log.setMaximumBlockCount(500)
        self.log.setMinimumHeight(110)
        self.log.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Expanding)
        ll.addWidget(self.log)
        outer.addWidget(log_box, 1)

        scroll = QScrollArea(bg)
        scroll.setWidgetResizable(True)
        scroll.setFrameShape(QFrame.NoFrame)
        scroll.setStyleSheet("QScrollArea { background: transparent; }")
        scroll.setWidget(root)
        layout = QVBoxLayout(bg)
        layout.setContentsMargins(0, 0, 0, 0)
        layout.addWidget(scroll)
        self.scroll = scroll
        self.statusBar().showMessage(f"LiveVoice {APP_VERSION} · {self.host}:{self.port}")

        # Điền thiết bị sau khi mọi widget đã tồn tại (gồm cả log để ghi lỗi).
        self.populate_devices()
        self._update_controls()

    # -- chặn con lăn chuột đổi lựa chọn trên mọi dropdown -------------------
    def _no_wheel(self, combo: QComboBox) -> QComboBox:
        """Gắn event filter để lăn chuột qua dropdown không làm đổi lựa chọn.

        Qt mặc định đổi item của QComboBox khi nhận QEvent.Wheel dù chưa mở
        danh sách — rất dễ bấm nhầm khi kéo trang. Hành vi bấm/chọn bằng
        chuột và bàn phím không đổi.
        """
        combo.installEventFilter(self)
        return combo

    def eventFilter(self, watched: QObject, event: QEvent) -> bool:
        if isinstance(watched, QComboBox) and event.type() == QEvent.Wheel:
            return True
        return super().eventFilter(watched, event)

    def _device_combo(self, layout: QGridLayout, row: int, label: str) -> QComboBox:
        layout.addWidget(QLabel(label), row, 0)
        combo = QComboBox()
        combo.setMinimumHeight(34)
        combo.setSizePolicy(QSizePolicy.Expanding, QSizePolicy.Fixed)
        # Chiều rộng vừa đủ: dùng cả độ dài tối thiểu dài hơn để tên thiết bị
        # hiển thị trọn vẹn (không cắt ở "Au" / "Realtek(R)"). Vẫn Expanding
        # nên ở cửa sổ nhỏ nó co về minimumContentsLength, không tràn ngang.
        combo.setSizeAdjustPolicy(QComboBox.SizeAdjustPolicy.AdjustToContentsOnFirstShow)
        combo.setMinimumContentsLength(8)
        combo.currentIndexChanged.connect(lambda _i: self._update_controls())
        layout.addWidget(combo, row, 1, 1, 2)
        return self._no_wheel(combo)

    def _field_error(self, layout: QGridLayout, row: int) -> QLabel:
        label = QLabel("")
        label.setObjectName("fieldError")
        label.setWordWrap(True)
        label.setVisible(False)
        layout.addWidget(label, row, 1)
        return label

    # -- chuyển chế độ -------------------------------------------------------
    @property
    def _mode(self) -> str:
        return "app" if self.btn_mode_app.isChecked() else "mic"

    def _on_mode_changed(self, index: int) -> None:
        app_mode = index == 1
        self.btn_mode_mic.setChecked(not app_mode)
        self.btn_mode_app.setChecked(app_mode)
        self.grp_mic.setVisible(not app_mode)
        self.grp_app.setVisible(app_mode)
        self.lbl_lang_hint.setText("App nói → Tôi nghe" if app_mode else "Bạn nói → Người nghe")
        self._pulse(self.lbl_lang_hint)
        self._update_controls()

    def _pulse(self, widget: QWidget) -> None:
        """Hiệu ứng nhấn nhẹ an toàn: opacity 0,55 → 1,0, luôn kết thúc ở 1,0.

        Không dùng hiệu ứng lên cả khung (QGraphicsOpacityEffect trên khung
        lớn có lúc kẹt ở 0 khi chụp/không có vòng sự kiện), nên vẫn thấy ngay
        nội dung mới và animation chỉ là phụ trợ. Riêng bản dịch chính
        (``lbl_mt_live``) không pulse: chữ mờ giữa chừng đọc mệt và ảnh chụp
        có thể bắt trúng khung mờ.
        """
        if self._reduce_motion or widget is getattr(self, "lbl_mt_live", None):
            return
        from PySide6.QtWidgets import QGraphicsOpacityEffect

        effect = QGraphicsOpacityEffect(widget)
        effect.setOpacity(1.0)
        widget.setGraphicsEffect(effect)
        anim = QPropertyAnimation(effect, b"opacity", self)
        anim.setDuration(180)
        anim.setStartValue(0.45)
        anim.setEndValue(1.0)
        anim.setEasingCurve(QEasingCurve.OutCubic)

        def finish() -> None:
            effect.setOpacity(1.0)
            widget.setGraphicsEffect(None)

        anim.finished.connect(finish)
        anim.start()
        self._fade_anim = anim

    def _swap_langs(self) -> None:
        src = self.cmb_src.currentData()
        tgt = self.cmb_tgt.currentData()
        if src is None or tgt is None:
            return
        i_src = self.cmb_src.findData(tgt)
        i_tgt = self.cmb_tgt.findData(src)
        if i_src >= 0:
            self.cmb_src.setCurrentIndex(i_src)
        if i_tgt >= 0:
            self.cmb_tgt.setCurrentIndex(i_tgt)
        self._append(f"Đã đổi chiều ngôn ngữ: {tgt} → {src}")

    # -- thiết bị ------------------------------------------------------------
    def populate_devices(self, devices=None, source=None) -> None:
        """Điền cả bốn danh sách từ thiết bị hợp lệ; ưu tiên mặc định của máy khi bật Cài đặt.

        Khi ``source == "refresh"`` (bấm nút Làm mới thiết bị) ghi thêm đúng
        một dòng nhật ký: số thiết bị hợp lệ từng vai trò + ``currentData()``
        hiện tại — để kiểm chứng trên GUI thật có vết quan sát được. Các điểm
        gọi khởi tạo/Lưu Cài đặt giữ nguyên không log.
        """
        if devices is None:
            try:
                import sounddevice as sd

                devices = sd.query_devices()
            except Exception as exc:  # noqa: BLE001 - máy không có sounddevice
                devices = []
                self._append(f"Không liệt kê được thiết bị âm thanh: {exc}")
        preferred_in = default_system_device(devices, "input") if self._prefer_system_default else None
        preferred_out = default_system_device(devices, "output") if self._prefer_system_default else None
        _fill_combo(
            self.cmb_mic, physical_devices(devices, "input"),
            preferred=self.cmb_mic.currentData(), system_default=preferred_in,
        )
        _fill_combo(
            self.cmb_out_mic, physical_devices(devices, "output"),
            preferred=self.cmb_out_mic.currentData(), system_default=preferred_out,
        )
        _fill_combo(
            self.cmb_app_in, app_input_devices(devices),
            preferred=self.cmb_app_in.currentData(), system_default=preferred_in,
        )
        _fill_combo(
            self.cmb_app_out, app_output_devices(devices),
            preferred=self.cmb_app_out.currentData(), system_default=preferred_out,
        )
        _fill_combo(
            self.cmb_mic_cable, virtual_mic_output_devices(devices),
            preferred=self.cmb_mic_cable.currentData(),
        )
        self._populate_loopback_endpoints()
        if source == "refresh":
            self._append(
                "Làm mới thiết bị: mic={} (chọn {}), tai nghe={} (chọn {}), "
                "thu app={} (chọn {}), phát app={} (chọn {})".format(
                    self.cmb_mic.count(), self.cmb_mic.currentData(),
                    self.cmb_out_mic.count(), self.cmb_out_mic.currentData(),
                    self.cmb_app_in.count(), self.cmb_app_in.currentData(),
                    self.cmb_app_out.count(), self.cmb_app_out.currentData(),
                )
            )
        self._update_controls()

    def _populate_loopback_endpoints(self) -> None:
        """Điền thiết bị render WASAPI để thu loopback (mặc định của Windows đứng đầu)."""
        combo = self.cmb_loopback
        old = combo.currentData()
        combo.blockSignals(True)
        combo.clear()
        endpoints = wasapi_render_endpoints()
        # Ưu tiên endpoint mặc định của Windows nếu xác định được
        try:
            import sounddevice as sd

            default_out = sd.default.device[1]
            devs = sd.query_devices()
            dname = str(devs[default_out]["name"]) if 0 <= default_out < len(devs) else ""
        except Exception:
            dname = ""
        current = -1
        for idx, ep in enumerate(endpoints):
            name = ep.get("name") or ep.get("id") or f"Endpoint {idx}"
            combo.addItem(name, ep.get("id"))
            if dname and (name.casefold() in dname.casefold() or dname.casefold() in name.casefold()):
                current = idx
        if endpoints:
            combo.setCurrentIndex(current if current >= 0 else 0)
        combo.blockSignals(False)
        combo.setEnabled(bool(endpoints) and self.chk_app_loopback.isChecked())
        self.chk_app_loopback.setEnabled(bool(endpoints))
        if not endpoints:
            self.chk_app_loopback.setToolTip(
                "Máy không có endpoint render WASAPI — dùng bus ảo (VB-CABLE) thay thế."
            )
        if not endpoints:
            self.lbl_loopback_error.setText(
                "Không thấy thiết bị phát WASAPI để thu loopback — tắt tùy chọn này để dùng bus ảo."
            )
            self.lbl_loopback_error.setVisible(True)
        elif self.lbl_loopback_error.text().startswith("Không thấy thiết bị phát WASAPI"):
            self.lbl_loopback_error.setVisible(False)

    def _on_loopback_toggled(self, _checked: bool) -> None:
        self._settings.setValue("app_loopback", bool(self.chk_app_loopback.isChecked()))
        self._update_controls()

    def _on_mic_cable_toggled(self, _checked: bool) -> None:
        self._settings.setValue("mic_to_cable", bool(self.chk_mic_cable.isChecked()))
        self.cmb_mic_cable.setEnabled(bool(self.chk_mic_cable.isChecked()))
        self._update_controls()

    def _use_system_default(self, which: str) -> None:
        """Áp thiết bị mặc định của Windows đúng vai trò đang xem."""
        try:
            import sounddevice as sd

            devices = sd.query_devices()
        except Exception as exc:  # noqa: BLE001
            self._append(f"Không đọc được thiết bị mặc định của máy: {exc}")
            return
        if which == "in":
            target = default_system_device(devices, "input")
            combo, label, missing = self.cmb_mic, self.lbl_mic_error, MIC_MISSING_TEXT
        elif which == "app_in":
            target = default_system_device(devices, "input")
            combo, label, missing = self.cmb_app_in, self.lbl_app_in_error, APP_IN_MISSING_TEXT
        else:
            target = default_system_device(devices, "output")
            combo, label, missing = self.cmb_out_mic, self.lbl_out_mic_error, OUT_MISSING_TEXT
        idx = combo.findData(target) if target is not None else -1
        if idx >= 0:
            combo.setCurrentIndex(idx)
            label.setVisible(False)
            self._append(f"Đã chọn thiết bị mặc định của máy: {combo.currentText()}")
        else:
            self._append(
                "Thiết bị mặc định của Windows không dùng được cho vai trò này "
                "(đang là mapper/cáp/mix hoặc không có trong danh sách hợp lệ) — giữ lựa chọn hiện tại."
            )
            label.setText(missing)
            label.setVisible(True)
        self._update_controls()

    def _mic_id(self) -> int | None:
        data = self.cmb_mic.currentData() if hasattr(self, "cmb_mic") else None
        return int(data) if data is not None else None

    def _out_id(self) -> int | None:
        data = self.cmb_out_mic.currentData() if hasattr(self, "cmb_out_mic") else None
        return int(data) if data is not None else None

    def _app_in_id(self) -> int | None:
        data = self.cmb_app_in.currentData() if hasattr(self, "cmb_app_in") else None
        return int(data) if data is not None else None

    def _mic_cable_id(self) -> int | None:
        data = self.cmb_mic_cable.currentData() if hasattr(self, "cmb_mic_cable") else None
        return int(data) if data is not None else None

    def _app_out_id(self) -> int | None:
        data = self.cmb_app_out.currentData() if hasattr(self, "cmb_app_out") else None
        return int(data) if data is not None else None

    # -- chọn app + ép cấu hình âm thanh theo app (Mục 5 rev 9) ---------------
    def _load_app_targets_into_list(self) -> None:
        raw = self._settings.value("app_targets", "", type=str) or ""
        targets: list[str] = []
        if raw:
            try:
                parsed = json.loads(raw)
                if isinstance(parsed, list):
                    targets = [str(x).strip() for x in parsed if str(x).strip()]
            except (ValueError, TypeError):
                targets = [x.strip() for x in raw.split(";") if x.strip()]
        self._app_targets = targets
        self.lst_app_targets.clear()
        for exe in targets:
            self.lst_app_targets.addItem(exe)

    def _save_app_targets(self) -> None:
        self._settings.setValue("app_targets", json.dumps(self._app_targets, ensure_ascii=False))

    def _add_app_target(self) -> None:
        """Chọn tiến trình đang chạy (hoặc file .exe) để ép cấu hình khi chạy phiên."""
        choice = self._pick_process_exe()
        if not choice:
            return
        exe = Path(choice).name.strip()
        if not exe:
            return
        if exe.casefold() in {t.casefold() for t in self._app_targets}:
            self._append(f"App {exe} đã có trong danh sách ép cấu hình.")
            return
        self._app_targets.append(exe)
        self.lst_app_targets.addItem(exe)
        self._save_app_targets()
        self._append(f"Đã thêm app {exe} vào danh sách ép cấu hình âm thanh.")
        self._update_controls()

    def _pick_process_exe(self) -> str:
        """Hộp thoại chọn app: danh sách tiến trình đang chạy + nút duyệt file .exe."""
        procs = self._running_processes()
        items = [f"{exe}  (PID {pid})" for exe, pid in procs]
        if items:
            label = (
                "Chọn ứng dụng đang chạy để ép cấu hình âm thanh khi bắt đầu phiên.\n"
                "Chọn 'Duyệt file .exe…' nếu app chưa mở."
            )
            item, ok = QInputDialog.getItem(
                self, "Thêm ứng dụng", label, items + ["Duyệt file .exe…"], 0, False
            )
            if ok and item:
                if item != "Duyệt file .exe…":
                    return item.rsplit("  (PID", 1)[0].strip()
        path, _sel = QFileDialog.getOpenFileName(
            self, "Chọn ứng dụng (.exe)", str(Path.home()), "Ứng dụng (*.exe)"
        )
        return path or ""

    @staticmethod
    def _running_processes() -> list[tuple[str, int]]:
        """[(tên .exe, PID)] từ tasklist — rỗng nếu không đọc được (fail-soft)."""
        try:
            out = subprocess.run(
                ["tasklist", "/FO", "CSV", "/NH"],
                capture_output=True, text=True, timeout=4,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            ).stdout
        except (OSError, subprocess.SubprocessError):
            return []
        result: list[tuple[str, int]] = []
        seen: set[str] = set()
        for line in out.splitlines():
            parts = [p.strip().strip('"') for p in line.split('","')]
            if len(parts) < 2:
                continue
            exe = parts[0].strip('"')
            try:
                pid = int(parts[1])
            except ValueError:
                continue
            key = exe.casefold()
            if not exe.lower().endswith(".exe") or key in seen:
                continue
            seen.add(key)
            result.append((exe, pid))
        result.sort(key=lambda r: r[0].casefold())
        return result

    def _remove_app_target(self) -> None:
        row = self.lst_app_targets.currentRow()
        if row < 0 or row >= len(self._app_targets):
            return
        exe = self._app_targets.pop(row)
        self.lst_app_targets.takeItem(row)
        self._save_app_targets()
        self._append(f"Đã xoá app {exe} khỏi danh sách ép cấu hình âm thanh.")
        self._update_controls()

    def _apply_app_routing(self) -> str:
        """Ép output/input của các app đã chọn về bus ảo trước khi mở phiên.

        Trả chuỗi mô tả kết quả (rỗng = không có app nào được chọn). Fail-soft:
        COM không khả dụng → trả hướng dẫn Volume mixer, không raise, không đổi
        thiết bị mặc định toàn hệ thống.
        """
        if not self._app_targets or not self.chk_app_auto.isChecked():
            return ""
        if self._routing_state is not None:
            return "Đã ép cấu hình app từ trước."
        procs = dict((exe.casefold(), pid) for exe, pid in self._running_processes())
        targets = [(exe, procs.get(exe.casefold())) for exe in self._app_targets]
        targets = [(exe, pid) for exe, pid in targets if pid]
        if not targets:
            return (
                "Chưa thấy app nào trong danh sách đang chạy — mở app trước rồi bấm bắt đầu lại, "
                "hoặc cấu hình thủ công trong Volume mixer (chuột phải loa → Mở âm lượng mixer)."
            )
        out_ep = self._routing_module.find_endpoint(
            self._routing_module.FLOW_RENDER, "LiveVoice A Input", "LiveVoice", "CABLE-A", "VB-Audio", "VoiceMeeter"
        )
        in_ep = self._routing_module.find_endpoint(
            self._routing_module.FLOW_CAPTURE, "LiveVoice B", "LiveVoice", "CABLE-B", "VB-Audio", "VoiceMeeter"
        )
        notes: list[str] = []
        try:
            defaults = self._routing_module.system_default_endpoints()
            snap = self._routing_module.snapshot(targets[0][1])
            for exe, pid in targets:
                self._routing_module.force(pid, out_ep, in_ep)
                notes.append(exe)
        except self._routing_module.RoutingUnavailable as exc:
            self._append(
                "Không tự ép được cấu hình âm thanh theo app trên máy này "
                f"({exc}). Hãy đặt thủ công trong Volume mixer: "
                "chuột phải biểu tượng loa → Mở âm lượng mixer → chọn thiết bị cho từng app."
            )
            return ""
        self._routing_state = {
            "targets": [(exe, pid) for exe, pid in targets],
            "snap": snap,
            "defaults": defaults,
        }
        self._append(
            "Đã ép cấu hình âm thanh cho: " + ", ".join(notes)
            + (f" → thu {out_ep}" if out_ep else "")
            + (f", phát {in_ep}" if in_ep else "")
        )
        return "Đã ép cấu hình âm thanh cho " + ", ".join(notes)

    def _restore_app_routing(self) -> None:
        """Khôi phục endpoint của các app đã ép khi dừng phiên (fail-soft)."""
        state = self._routing_state
        if not state:
            return
        self._routing_state = None
        restored: list[str] = []
        try:
            for exe, pid in state.get("targets", []):
                self._routing_module.restore(pid, state.get("snap") or {}, system_defaults=state.get("defaults"))
                restored.append(exe)
        except self._routing_module.RoutingUnavailable as exc:
            self._append(
                "Không tự khôi phục được cấu hình âm thanh theo app "
                f"({exc}). Kiểm tra lại trong Volume mixer (chuột phải loa → Mở âm lượng mixer)."
            )
            return
        self._append("Đã khôi phục cấu hình âm thanh cho: " + ", ".join(restored))

    def _restore_app_routing_if_app(self, was_app: bool = True) -> None:
        """Chỉ khôi phục ép cấu hình khi phiên vừa kết thúc thuộc trang App."""
        if was_app and self._mode == "app":
            self._restore_app_routing()

    def _update_controls(self) -> None:
        """Bật/tắt nút và lỗi cạnh trường theo chế độ + trạng thái chạy."""
        if not hasattr(self, "btn_mic_start"):
            return
        live_running = self.live_worker is not None and self.live_worker.isRunning()
        file_running = self.file_worker is not None and self.file_worker.isRunning()
        app_mode = self._mode == "app"

        # --- Mode Micro ---
        mic_id = self._mic_id()
        out_id = self._out_id()
        speak_mic = self.chk_speak_mic.isChecked()
        cable_chk = hasattr(self, "chk_mic_cable") and self.chk_mic_cable.isChecked()
        cable_id = self._mic_cable_id() if hasattr(self, "cmb_mic_cable") else None
        mic_cable_ok = (not cable_chk) or (cable_id is not None)
        if cable_chk:
            # Phát vào cáp ảo đã ký: không cần chọn tai nghe vật lý.
            out_mic_ok = cable_id is not None
        else:
            out_mic_ok = None  # tính ở dưới theo tai nghe
        mic_ok = mic_id is not None
        same_mic = speak_mic and mic_id is not None and out_id is not None and mic_id == out_id
        if out_mic_ok is None:
            out_mic_ok = (not speak_mic) or (out_id is not None and not same_mic)
        if not mic_ok:
            self.lbl_mic_error.setText(MIC_MISSING_TEXT)
            self.lbl_mic_error.setVisible(True)
        elif self.lbl_mic_error.text() == MIC_MISSING_TEXT:
            self.lbl_mic_error.setVisible(False)
        if speak_mic and out_id is None:
            self.lbl_out_mic_error.setText(OUT_MISSING_TEXT)
            self.lbl_out_mic_error.setVisible(True)
        elif same_mic:
            self.lbl_out_mic_error.setText(OUT_SAME_TEXT)
            self.lbl_out_mic_error.setVisible(True)
        elif self.lbl_out_mic_error.text() in (OUT_MISSING_TEXT, OUT_SAME_TEXT):
            self.lbl_out_mic_error.setVisible(False)

        if live_running and not app_mode:
            self.btn_mic_start.setText("Dừng dịch")
            self.btn_mic_start.setEnabled(True)
        else:
            self.btn_mic_start.setText("Bắt đầu dịch")
            self.btn_mic_start.setEnabled(mic_ok and out_mic_ok and mic_cable_ok and not file_running)
        self.cmb_mic.setEnabled(not live_running)
        self.cmb_out_mic.setEnabled(not live_running)
        self.chk_speak_mic.setEnabled(not live_running)
        self.btn_refresh_mic.setEnabled(not live_running)
        self.btn_mic_system.setEnabled(not live_running)
        mic_testing = self.mic_test_worker is not None and self.mic_test_worker.isRunning()
        out_testing = (
            self.headphone_test_worker is not None and self.headphone_test_worker.isRunning()
        )
        self.btn_test_mic.setEnabled(mic_ok and not live_running and not mic_testing)
        self.btn_test_out_mic.setEnabled(
            out_id is not None and not live_running and not out_testing
        )

        # --- Mode Micro: hiển thị lỗi/điều khiển cáp ảo (kiểm tra ở trên) ---
        if cable_chk and cable_id is None:
            self.lbl_mic_cable_error.setText(
                "Chưa thấy cáp ảo đã ký (VB-CABLE/Voicemeeter) — cài cáp ảo rồi bấm Làm mới thiết bị, "
                "hoặc tắt tùy chọn này để nghe qua tai nghe."
            )
            self.lbl_mic_cable_error.setVisible(True)
        elif self.lbl_mic_cable_error.text().startswith("Chưa thấy cáp ảo"):
            self.lbl_mic_cable_error.setVisible(False)
        if hasattr(self, "cmb_mic_cable"):
            self.cmb_mic_cable.setEnabled(cable_chk and not live_running)
            self.chk_mic_cable.setEnabled(not live_running)
            # Khi phat vao cap ao, khong bat buoc chon tai nghe vat ly.
            self.cmb_out_mic.setEnabled(not live_running and not cable_chk)

        # --- Mode App ---
        loopback_on = hasattr(self, "chk_app_loopback") and self.chk_app_loopback.isChecked()
        loopback_id = self.cmb_loopback.currentData() if hasattr(self, "cmb_loopback") else None
        # Co loopback (checkbox bat + co endpoint) HOAC bus ao deu thoa man chieu thu.
        loopback_active = bool(loopback_on and loopback_id)
        app_in_id = self._app_in_id()
        app_out_id = self._app_out_id()
        speak_app = self.chk_speak_app.isChecked()
        app_in_ok = loopback_active or (app_in_id is not None)
        same_app = speak_app and app_in_id is not None and app_out_id is not None and app_in_id == app_out_id
        app_out_ok = (not speak_app) or (app_out_id is not None and not same_app)
        if not app_in_ok:
            self.lbl_app_in_error.setText(APP_IN_MISSING_TEXT)
            self.lbl_app_in_error.setVisible(True)
        elif self.lbl_app_in_error.text() == APP_IN_MISSING_TEXT:
            self.lbl_app_in_error.setVisible(False)
        if speak_app and app_out_id is None:
            self.lbl_app_out_error.setText(APP_OUT_MISSING_TEXT)
            self.lbl_app_out_error.setVisible(True)
        elif same_app:
            self.lbl_app_out_error.setText(APP_OUT_SAME_TEXT)
            self.lbl_app_out_error.setVisible(True)
        elif self.lbl_app_out_error.text() in (APP_OUT_MISSING_TEXT, APP_OUT_SAME_TEXT):
            self.lbl_app_out_error.setVisible(False)

        if live_running and app_mode:
            self.btn_app_start.setText("Dừng dịch từ app")
            self.btn_app_start.setEnabled(True)
        else:
            self.btn_app_start.setText("Bắt đầu dịch từ app")
            self.btn_app_start.setEnabled(app_in_ok and app_out_ok and not file_running)
        self.cmb_app_in.setEnabled(not live_running)
        self.cmb_app_out.setEnabled(not live_running)
        self.chk_speak_app.setEnabled(not live_running)
        self.btn_refresh_app.setEnabled(not live_running)
        self.btn_app_system.setEnabled(not live_running)
        self.btn_add_app.setEnabled(not live_running)
        self.btn_rm_app.setEnabled(not live_running and self.lst_app_targets.currentRow() >= 0)
        self.chk_app_auto.setEnabled(not live_running)

        self.cmb_src.setEnabled(not live_running and not file_running)
        self.cmb_tgt.setEnabled(not live_running and not file_running)
        self.btn_swap.setEnabled(not live_running and not file_running)
        self.btn_mode_mic.setEnabled(not live_running)
        self.btn_mode_app.setEnabled(not live_running)
        has_wav = self.wav_path is not None and self.wav_path.is_file()
        self.btn_run_file.setEnabled(has_wav and not file_running and not live_running)
        self.btn_stop_file.setEnabled(file_running)
        self.btn_wav.setEnabled(not file_running)
        self.cmb_dir.setEnabled(not file_running)
        self.btn_summary_make.setEnabled(
            bool(self._turns)
            and not live_running
            and not (self._summary_ai_worker is not None and self._summary_ai_worker.isRunning())
        )

    # -- cài đặt ---------------------------------------------------------------
    def _apply_settings_live(self) -> None:
        self._settings.sync()
        auto_route = self._settings.value("app_auto_route", None)
        if auto_route is not None:
            self.chk_app_auto.setChecked(bool(auto_route))
        self._reduce_motion = bool(self._settings.value("reduce_motion", False, type=bool))
        self._prefer_system_default = bool(
            self._settings.value("prefer_system_default", True, type=bool)
        )
        new_port = int(self._settings.value("port", self.port, type=int) or self.port)
        if new_port != self.port:
            self.port = new_port
            self.lbl_port_pill.setText(f"Engine · {self.host}:{self.port}")
            self.statusBar().showMessage(f"LiveVoice {APP_VERSION} · {self.host}:{self.port}")
            self._refresh_health()
            self.timer.stop()
            self.timer.start(5000)
        self.chk_speak_mic.setChecked(bool(self._settings.value("speak_default", True, type=bool)))
        self.chk_speak_app.setChecked(bool(self._settings.value("speak_default", True, type=bool)))
        self.tts_provider = str(self._settings.value("tts_provider", "", type=str) or "")
        self.tts_voice = str(self._settings.value("tts_voice", "", type=str) or "")
        self._palette_id = str(self._settings.value("palette", "sky", type=str) or "sky")
        if self._palette_id not in LIQUID_PALETTES:
            self._palette_id = "sky"
        if getattr(self, "_bg", None) is not None:
            self._bg.set_palette(self._palette_id)
        self._set_reduce_motion(self._reduce_motion)
        self._setup_log_file()
        self.populate_devices()
        self._append("Đã lưu cài đặt.")

    def _setup_log_file(self) -> None:
        if self._log_file_handle is not None:
            try:
                self._log_file_handle.close()
            except Exception:
                pass
            self._log_file_handle = None
        if bool(self._settings.value("log_to_file", False, type=bool)):
            log_dir = Path.home() / "AppData" / "Local" / "LiveVoice V3" / "logs"
            try:
                log_dir.mkdir(parents=True, exist_ok=True)
                self._log_file_handle = open(log_dir / "livevoice_gui.log", "a", encoding="utf-8")
            except OSError:
                self._log_file_handle = None

    def _show_settings(self) -> None:
        dlg = SettingsDialog(self)
        try:
            dlg.exec()
        finally:
            # Trả panel thiết bị App về holder ẩn (widget không bị xoá theo dialog).
            self._app_dev_panel.setParent(self._app_dev_holder)
            self._app_dev_holder.setVisible(False)
            self._update_controls()

    # -- engine -------------------------------------------------------------
    def _append(self, text: str) -> None:
        line = f"[{time.strftime('%H:%M:%S')}] {text}"
        self.log.appendPlainText(line)
        if self._log_file_handle is not None:
            try:
                self._log_file_handle.write(line + "\n")
                self._log_file_handle.flush()
            except Exception:
                pass

    def _set_engine_label(self, text: str, ok: bool) -> None:
        self.lbl_engine.setText(text)
        self.lbl_engine.setObjectName("statusOk" if ok else "statusBad")
        self.lbl_dot.setObjectName("dotOk" if ok else "dotBad")
        self.btn_start_engine.setVisible(not ok)
        for label in (self.lbl_engine, self.lbl_dot):
            label.style().unpolish(label)
            label.style().polish(label)

    def _refresh_health(self) -> None:
        """Bắt đầu một lượt kiểm tra /health ở thread nền (không chặn UI)."""
        if getattr(self, "_health_worker", None) is not None and self._health_worker.isRunning():
            return
        worker = _HealthWorker(f"http://{self.host}:{self.port}/health", self)
        worker.signals.result.connect(self._apply_health)
        self._health_worker = worker
        worker.start()

    def _apply_health(self, data) -> None:
        try:
            if data is None:
                self._set_engine_label("Engine chưa chạy", False)
                return
            self._handle_health_payload(data)
        finally:
            worker = getattr(self, "_health_worker", None)
            if worker is not None and not worker.isRunning():
                worker.deleteLater()
                self._health_worker = None

    def _handle_health_payload(self, data: dict) -> None:
        providers = data.get("providers", {})
        fallbacks = data.get("fallbacks", [])
        self._set_engine_label(
            "Engine sẵn sàng" if not fallbacks else f"Engine chạy · fallback: {len(fallbacks)}",
            True,
        )
        self._append(
            "health ok · ASR={} · MT={} · TTS={} · VAD={} · fallbacks={}".format(
                providers.get("asr", "?"), providers.get("nmt", "?"),
                providers.get("tts", "?"), providers.get("vad", "?"), fallbacks
            )
        )
        langs = data.get("languages", [])
        if langs:
            self.all_langs = langs
            names = {item["code"]: item["name"] for item in langs}
            old_src = self.cmb_src.currentData() or "en"
            old_tgt = self.cmb_tgt.currentData() or "vi"
            self.cmb_src.blockSignals(True)
            self.cmb_tgt.blockSignals(True)
            self.cmb_src.clear()
            self.cmb_tgt.clear()
            for item in langs:
                code = item["code"]
                label = f"{code} — {names.get(code, code)}"
                self.cmb_src.addItem(label, code)
                self.cmb_tgt.addItem(label, code)
            for combo, old, default in (
                (self.cmb_src, old_src, "en"),
                (self.cmb_tgt, old_tgt, "vi"),
            ):
                idx = combo.findData(old)
                if idx < 0:
                    idx = combo.findData(default)
                if idx >= 0:
                    combo.setCurrentIndex(idx)
            self.cmb_src.blockSignals(False)
            self.cmb_tgt.blockSignals(False)

    def _start_engine(self) -> None:
        launcher = HERE / "LiveVoiceStart.bat"
        if not launcher.is_file():
            self._append("Không tìm thấy LiveVoiceStart.bat trong thư mục cài đặt")
            return
        if self.engine_proc is not None and self.engine_proc.poll() is None:
            self._append("Engine đã đang chạy")
            return
        try:
            # STARTUPINFO + CREATE_NO_WINDOW: engine chạy ngầm hoàn toàn,
            # không hiện cửa sổ console/terminal mới (pythonw + log ra file
            # của launcher vẫn hoạt động bình thường).
            startupinfo = subprocess.STARTUPINFO()
            startupinfo.dwFlags |= subprocess.STARTF_USESHOWWINDOW
            startupinfo.wShowWindow = 0  # SW_HIDE
            self.engine_proc = subprocess.Popen(
                ["cmd.exe", "/c", str(launcher), "--engine", "--hidden", "--port", str(self.port)],
                cwd=str(HERE),
                stdin=subprocess.DEVNULL,
                stdout=subprocess.DEVNULL,
                stderr=subprocess.DEVNULL,
                startupinfo=startupinfo,
                creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
            )
            self._append(f"Đã khởi chạy engine ngầm (cổng {self.port})")
            QTimer.singleShot(4000, self._refresh_health)
        except OSError as exc:
            self._append(f"Không thể khởi chạy engine: {exc}")

    # -- dịch trực tiếp (mic) ------------------------------------------------
    def _toggle_mic(self) -> None:
        if self.live_worker is not None and self.live_worker.isRunning():
            self._stop_live()
        else:
            self._start_mic()

    def _start_mic(self) -> None:
        if self.live_worker is not None and self.live_worker.isRunning():
            return
        mic_id = self._mic_id()
        cable_chk = hasattr(self, "chk_mic_cable") and self.chk_mic_cable.isChecked()
        cable_id = self._mic_cable_id() if hasattr(self, "cmb_mic_cable") else None
        out_id = cable_id if cable_chk else self._out_id()
        speak = self.chk_speak_mic.isChecked()
        if mic_id is None:
            self.lbl_mic_error.setText(MIC_MISSING_TEXT)
            self.lbl_mic_error.setVisible(True)
            self.cmb_mic.setFocus()
            return
        if speak and cable_chk and cable_id is None:
            self.lbl_mic_cable_error.setText(
                "Chưa thấy cáp ảo đã ký (VB-CABLE/Voicemeeter) — cài cáp ảo rồi bấm Làm mới thiết bị."
            )
            self.lbl_mic_cable_error.setVisible(True)
            self.cmb_mic_cable.setFocus()
            return
        if speak and out_id is None:
            self.lbl_out_mic_error.setText(OUT_MISSING_TEXT)
            self.lbl_out_mic_error.setVisible(True)
            self.cmb_out_mic.setFocus()
            return
        if speak and out_id == mic_id:
            self.lbl_out_mic_error.setText(OUT_SAME_TEXT)
            self.lbl_out_mic_error.setVisible(True)
            self.cmb_out_mic.setFocus()
            return
        src = self.cmb_src.currentData() or "en"
        tgt = self.cmb_tgt.currentData() or "vi"
        self._live_has_mt = False
        self._begin_session_panel("Nguồn: micro")
        self.lbl_mic_state.setText("Đang chuẩn bị phiên dịch…")
        self.statusBar().showMessage(self.lbl_mic_state.text())
        self._append(
            f"Bắt đầu dịch trực tiếp {src} → {tgt} (micro {mic_id}"
            + (f", tai nghe {out_id}, đọc bản dịch)" if speak else ", chỉ hiện chữ)")
        )
        self.live_worker = AudioDeviceWorker(
            self.port, mic_id, out_id if speak else None, src, tgt,
            speak=speak, direction="out", parent=self,
            tts_provider=self.tts_provider, tts_voice=self.tts_voice,
            virtual_output=bool(cable_chk and speak),
        )
        self._wire_live_worker()
        self._update_controls()
        self.live_worker.start()

    # -- dịch từ app -----------------------------------------------------------
    def _toggle_app(self) -> None:
        if self.live_worker is not None and self.live_worker.isRunning():
            self._stop_live()
        else:
            self._start_app()

    def _start_app(self) -> None:
        if self.live_worker is not None and self.live_worker.isRunning():
            return
        loopback_on = hasattr(self, "chk_app_loopback") and self.chk_app_loopback.isChecked()
        loopback_id = self.cmb_loopback.currentData() if hasattr(self, "cmb_loopback") else None
        app_in_id = None if loopback_on else self._app_in_id()
        app_out_id = self._app_out_id()
        speak = self.chk_speak_app.isChecked()
        if loopback_on and not loopback_id:
            self.lbl_loopback_error.setText("Chưa thấy thiết bị phát WASAPI để thu loopback.")
            self.lbl_loopback_error.setVisible(True)
            self.cmb_loopback.setFocus()
            return
        if app_in_id is None and not loopback_on:
            self.lbl_app_in_error.setText(APP_IN_MISSING_TEXT)
            self.lbl_app_in_error.setVisible(True)
            self.cmb_app_in.setFocus()
            return
        if speak and app_out_id is None:
            self.lbl_app_out_error.setText(APP_OUT_MISSING_TEXT)
            self.lbl_app_out_error.setVisible(True)
            self.cmb_app_out.setFocus()
            return
        if speak and app_out_id == app_in_id:
            self.lbl_app_out_error.setText(APP_OUT_SAME_TEXT)
            self.lbl_app_out_error.setVisible(True)
            self.cmb_app_out.setFocus()
            return
        src = self.cmb_src.currentData() or "en"
        tgt = self.cmb_tgt.currentData() or "vi"
        self._live_has_mt = False
        self._begin_session_panel("Nguồn: ứng dụng khác (bus ảo)")
        self.lbl_app_state.setText("Đang chuẩn bị phiên dịch từ app…")
        self.statusBar().showMessage(self.lbl_app_state.text())
        self._append(
            f"Bắt đầu dịch từ app {src} → {tgt} (thu "
            + (f"WASAPI loopback {loopback_id}" if loopback_on else f"bus ảo {app_in_id}")
            + (f", phát {app_out_id}, đọc bản dịch)" if speak else ", chỉ hiện chữ)")
        )
        self._apply_app_routing()
        self.live_worker = AudioDeviceWorker(
            self.port, app_in_id, app_out_id if speak else None, src, tgt,
            speak=speak, direction="in", parent=self,
            tts_provider=self.tts_provider, tts_voice=self.tts_voice,
            loopback_mode=loopback_on, loopback_endpoint_id=str(loopback_id) if loopback_id else None,
        )
        self._wire_live_worker()
        self._update_controls()
        self.live_worker.start()

    def _begin_session_panel(self, source_text: str) -> None:
        self._turns = []
        self._pending_asr = ""
        self._latencies = []
        self._session_started_at = time.strftime("%H:%M:%S")
        self._session_ended_at = ""
        self.tbl_turns.setRowCount(0)
        self.txt_summary.clear()
        self.lbl_summary_hint.setText("Chưa có bản dịch để tóm tắt.")
        self.lbl_caption_state.setText("Đang chờ lời nói…")
        self.lbl_source.setText(source_text)
        self.lbl_asr_live.setText("Lời gốc: —")
        self.lbl_mt_live.setText("—")

    def _wire_live_worker(self) -> None:
        s = self.live_worker.signals
        s.log.connect(self._append)
        s.state.connect(self._handle_live_state)
        s.asr.connect(self._handle_live_asr)
        s.translation.connect(self._handle_live_translation)
        s.metric.connect(lambda t: self.lbl_metric.setText(f"Độ trễ: {t}"))
        s.error.connect(lambda t: (self._append(t), self._current_live_label().setText(t)))
        s.device_error.connect(self._handle_device_error)
        s.finished.connect(self._on_live_finished)

    def _current_live_label(self) -> QLabel:
        return self.lbl_app_state if self._mode == "app" else self.lbl_mic_state

    def _handle_live_state(self, text: str) -> None:
        self._current_live_label().setText(text)
        self.statusBar().showMessage(text)

    def _handle_live_asr(self, text: str) -> None:
        self._pending_asr = text
        self.lbl_asr_live.setText(f"Lời gốc: {text}")
        if not self._live_has_mt:
            self.lbl_caption_state.setText("Đang dịch…")
            self._current_live_label().setText("Đang dịch…")

    def _handle_live_translation(self, text: str) -> None:
        self._live_has_mt = True
        self._sentence_count += 1
        self.lbl_count.setText(f"Số câu đã dịch: {self._sentence_count}")
        self.lbl_mt_live.setText(text)
        self.lbl_caption_state.setText("Bản dịch trực tiếp")
        self._current_live_label().setText("Đang lắng nghe…")
        now = time.strftime("%H:%M:%S")
        self._turns.append({"time": now, "asr": self._pending_asr, "mt": text})
        row = self.tbl_turns.rowCount()
        self.tbl_turns.insertRow(row)
        for col, value in enumerate((now, self._pending_asr, text)):
            item = QTableWidgetItem(str(value))
            item.setToolTip(str(value))
            self.tbl_turns.setItem(row, col, item)
        self.tbl_turns.scrollToBottom()
        self.tbl_turns.resizeRowsToContents()
        if not self._reduce_motion:
            self._pulse(self.lbl_mt_live)
        self.lbl_summary_hint.setText(
            f"Đã có {len(self._turns)} lượt dịch — bấm Tạo tóm tắt để xem tổng kết phiên."
        )
        self._update_controls()

    def _handle_device_error(self, field: str, message: str) -> None:
        if self._mode == "app":
            label = self.lbl_app_in_error if field == "in" else self.lbl_app_out_error
        else:
            label = self.lbl_mic_error if field == "in" else self.lbl_out_mic_error
        label.setText(message)
        label.setVisible(True)
        self._append(message)

    def _stop_live(self) -> None:
        if self.live_worker is not None and self.live_worker.isRunning():
            self.live_worker.requestInterruption()
            self._current_live_label().setText("Đang dừng phiên…")
            self._append("Đã yêu cầu dừng phiên dịch trực tiếp…")

    def _on_live_finished(self, ok: bool, msg: str) -> None:
        was_app = self._mode == "app"
        self.live_worker = None
        self._restore_app_routing_if_app(was_app)
        self._session_ended_at = time.strftime("%H:%M:%S")
        label = self._current_live_label()
        if not ok:
            label.setText(msg)
            label.setObjectName("statusBad")
        elif self._live_has_mt:
            label.setText("Đã dừng. Bản dịch gần nhất vẫn hiển thị ở trên.")
            label.setObjectName("statusOk")
        else:
            label.setText("Đã dừng phiên. Chưa có bản dịch nào.")
            label.setObjectName("statusOk")
            self.lbl_caption_state.setText("Chưa có bản dịch.")
        label.style().unpolish(label)
        label.style().polish(label)
        self._append(("OK: " if ok else "LỖI: ") + msg)
        self.statusBar().showMessage(label.text())
        if self._turns:
            self._make_summary()
        self._update_controls()

    # -- tóm tắt ---------------------------------------------------------------
    def _openrouter_key(self) -> str:
        return str(self._settings.value("openrouter_key", "", type=str) or "").strip()

    def _openrouter_model(self) -> str:
        return str(self._settings.value("openrouter_model", "", type=str) or "").strip()

    def _static_summary(self, mode_label: str) -> str:
        ended = self._session_ended_at or time.strftime("%H:%M:%S")
        return build_summary(
            self._turns,
            mode_label=mode_label,
            started_at=self._session_started_at or "—",
            ended_at=ended,
            latency_ms=self._latencies,
        )

    def _make_summary(self) -> None:
        if not self._turns:
            self.lbl_summary_hint.setText("Chưa có bản dịch để tóm tắt.")
            return
        if self._summary_ai_worker is not None and self._summary_ai_worker.isRunning():
            self._append("Đang tạo tóm tắt AI, vui lòng chờ…")
            return
        mode_label = "Dịch từ App" if self._mode == "app" else "Dịch từ Micro"
        ended = self._session_ended_at or time.strftime("%H:%M:%S")
        self._summary_static = self._static_summary(mode_label)
        key = self._openrouter_key()
        if not key:
            self.txt_summary.setPlainText(self._summary_static)
            self.lbl_summary_hint.setText(
                f"Tóm tắt tĩnh cục bộ · {len(self._turns)} lượt dịch. "
                "Nhập OpenRouter key trong Cài đặt để tóm tắt bằng AI."
            )
            self._append(f"Đã tạo tóm tắt tĩnh ({len(self._turns)} lượt).")
            self._update_controls()
            return
        # Có key: gọi AI trên luồng nền; lỗi → giữ tóm tắt tĩnh + ghi rõ lý do.
        self._append(
            "Đang gửi cuộc trò chuyện tới OpenRouter để tóm tắt AI…"
        )
        self.lbl_summary_hint.setText("Đang tạo tóm tắt AI…")
        self.btn_summary_make.setEnabled(False)
        worker = SummaryAiWorker(
            self._turns,
            mode_label=mode_label,
            started_at=self._session_started_at or "—",
            ended_at=ended,
            api_key=key,
            model=self._openrouter_model(),
            parent=self,
        )
        worker.signals.finished.connect(self._on_summary_ai_finished)
        self._summary_ai_worker = worker
        worker.start()

    def _on_summary_ai_finished(self, ok: bool, text: str) -> None:
        self._summary_ai_worker = None
        if ok and text.strip():
            header = (
                "Tóm tắt cuộc trò chuyện — LiveVoice V3 (AI)\n"
                f"Model: {self._openrouter_model() or OPENROUTER_DEFAULT_MODEL} · "
                f"Số lượt: {len(self._turns)}\n"
            )
            self.txt_summary.setPlainText(header + text.strip())
            self.lbl_summary_hint.setText(
                f"Tóm tắt AI · {len(self._turns)} lượt dịch."
            )
            self._append("Đã tạo tóm tắt AI bằng OpenRouter.")
        else:
            reason = text or "OpenRouter trả kết quả rỗng."
            self.txt_summary.setPlainText(self._summary_static)
            self.lbl_summary_hint.setText(
                f"Tóm tắt AI thất bại ({reason}) — đang hiển thị tóm tắt tĩnh cục bộ."
            )
            self._append(f"Tóm tắt AI thất bại: {reason}")
        self._update_controls()

    def _copy_summary(self) -> None:
        text = self.txt_summary.toPlainText()
        if not text:
            self._append("Chưa có tóm tắt để sao chép — bấm Tạo tóm tắt trước.")
            return
        QApplication.clipboard().setText(text)
        self._append("Đã sao chép tóm tắt vào bộ nhớ tạm.")

    def _save_summary(self) -> None:
        text = self.txt_summary.toPlainText()
        if not text:
            self._append("Chưa có tóm tắt để lưu — bấm Tạo tóm tắt trước.")
            return
        default_name = f"tom-tat-{time.strftime('%Y%m%d-%H%M%S')}.txt"
        path, selected_filter = QFileDialog.getSaveFileName(
            self, "Lưu tóm tắt cuộc trò chuyện", str(Path.home() / default_name), SUMMARY_FILTER
        )
        if not path:
            return
        target = ensure_suffix(path, selected_filter)
        try:
            saved = save_summary(split_lines(text), target)
        except OSError as exc:
            self._append(f"Không lưu được tóm tắt: {exc}")
            return
        self.btn_summary_save.setText(f"Lưu {target.suffix.casefold()}")
        self._append(f"Đã lưu tóm tắt ({format_for_suffix(target.suffix)}): {saved}")

    # -- nghe thử từng thiết bị ---------------------------------------------
    def _test_mic(self) -> None:
        if self.mic_test_worker is not None and self.mic_test_worker.isRunning():
            return
        self.mic_test_worker = MicTestWorker(self._mic_id(), parent=self)
        s = self.mic_test_worker.signals
        s.device_error.connect(self._handle_device_error)
        s.finished.connect(self._on_device_test_finished)
        self._update_controls()
        self.mic_test_worker.start()

    def _test_headphones(self) -> None:
        if self.headphone_test_worker is not None and self.headphone_test_worker.isRunning():
            return
        self.headphone_test_worker = HeadphoneTestWorker(self._out_id(), parent=self)
        s = self.headphone_test_worker.signals
        s.device_error.connect(self._handle_device_error)
        s.finished.connect(self._on_device_test_finished)
        self._update_controls()
        self.headphone_test_worker.start()

    def _on_device_test_finished(self, ok: bool, msg: str) -> None:
        self.mic_test_worker = None
        self.headphone_test_worker = None
        self._append(("OK: " if ok else "LỖI: ") + msg)
        self.statusBar().showMessage(msg)
        self._update_controls()

    # -- kiểm tra bằng file ---------------------------------------------------
    def _choose_wav(self) -> None:
        path, _ = QFileDialog.getOpenFileName(self, "Chọn file WAV", str(HERE), "WAV (*.wav)")
        if path:
            self.wav_path = Path(path)
            self.lbl_wav.setText(self.wav_path.name)
            self.lbl_file_state.setText("Đã chọn file — bấm Chạy kiểm tra bằng file.")
            self._update_controls()

    def _run_file_session(self) -> None:
        if self.file_worker is not None and self.file_worker.isRunning():
            return
        wav = self.wav_path
        if wav is None or not wav.is_file():
            self.lbl_file_state.setText("Chưa chọn file WAV.")
            return
        src = self.cmb_src.currentData() or "en"
        tgt = self.cmb_tgt.currentData() or "vi"
        direction = self.cmb_dir.currentData() or "in"
        self._file_has_asr = False
        self._file_has_mt = False
        self.lbl_caption_state.setText("Đang dịch…")
        self.lbl_source.setText("Nguồn: file kiểm tra")
        self.lbl_file_state.setText("Đang chạy phiên kiểm tra…")
        self._append(f"Bắt đầu kiểm tra bằng file {wav.name}: {src} → {tgt} (chiều {direction})…")
        self.file_worker = EngineWorker(
            self.port, src, tgt, direction, wav, parent=self,
            tts_provider=self.tts_provider, tts_voice=self.tts_voice,
        )
        s = self.file_worker.signals
        s.log.connect(self._append)
        s.state.connect(lambda t: self.lbl_file_state.setText(t))
        s.asr.connect(self._handle_file_asr)
        s.translation.connect(self._handle_file_translation)
        s.metric.connect(lambda t: self.lbl_metric.setText(f"Độ trễ: {t}"))
        s.error.connect(lambda t: (self._append(t), self.lbl_file_state.setText(t)))
        s.finished.connect(self._on_file_finished)
        self._update_controls()
        self.file_worker.start()

    def _handle_file_asr(self, text: str) -> None:
        self._file_has_asr = True
        self.lbl_asr_live.setText(f"Lời gốc: {text}")
        if not self._file_has_mt:
            self.lbl_caption_state.setText("Đang dịch…")

    def _handle_file_translation(self, text: str) -> None:
        self._file_has_mt = True
        self._sentence_count += 1
        self.lbl_count.setText(f"Số câu đã dịch: {self._sentence_count}")
        self.lbl_mt_live.setText(text)
        self.lbl_caption_state.setText("Bản dịch trực tiếp")

    def _stop_file_session(self) -> None:
        if self.file_worker is not None and self.file_worker.isRunning():
            self.file_worker.requestInterruption()
            self.lbl_file_state.setText("Đang dừng phiên kiểm tra…")
            self._append("Đã yêu cầu dừng phiên kiểm tra bằng file…")

    def _on_file_finished(self, ok: bool, msg: str) -> None:
        self.file_worker = None
        if ok and self._file_has_mt:
            self.lbl_file_state.setText("Hoàn tất phiên kiểm tra")
            self.lbl_file_state.setObjectName("statusOk")
        elif ok:
            self.lbl_file_state.setText("Phiên kiểm tra kết thúc nhưng chưa nhận được bản dịch.")
            self.lbl_file_state.setObjectName("statusBad")
        else:
            self.lbl_file_state.setText(msg)
            self.lbl_file_state.setObjectName("statusBad")
        self.lbl_file_state.style().unpolish(self.lbl_file_state)
        self.lbl_file_state.style().polish(self.lbl_file_state)
        self._append(("OK: " if ok else "LỖI: ") + msg)
        self._update_controls()

    # -- hướng dẫn -------------------------------------------------------------
    def closeEvent(self, event) -> None:  # noqa N802 (Qt)
        if self._mode == "app" and self.live_worker is not None and self.live_worker.isRunning():
            self._restore_app_routing()
        if self._summary_ai_worker is not None and self._summary_ai_worker.isRunning():
            self._summary_ai_worker.quit()
            self._summary_ai_worker.wait(1500)
        if self._log_file_handle is not None:
            try:
                self._log_file_handle.close()
            except Exception:
                pass
            self._log_file_handle = None
        super().closeEvent(event)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description="Giao diện Windows cho LiveVoice V3")
    ap.add_argument("--port", type=int, default=8767)
    ap.add_argument("--host", default="127.0.0.1")
    args = ap.parse_args(argv)

    app = QApplication(argv or sys.argv)
    app.setFont(QFont("Segoe UI", 10))
    win = MainWindow(args.port, args.host)
    win.show()
    return app.exec()


if __name__ == "__main__":
    raise SystemExit(main())
