"""Windows 桌面真透明镂空 + 抗锯齿描边 + 点穿透悬浮字幕窗口（PyQt6）。"""
from __future__ import annotations

import ctypes
from typing import Callable, List, Optional

from PyQt6.QtCore import Qt, QTimer, QPoint, QRectF
from PyQt6.QtGui import (
    QColor,
    QFont,
    QFontMetrics,
    QPainter,
    QPainterPath,
    QPen,
    QGuiApplication,
)
from PyQt6.QtWidgets import QWidget

# Win32 扩展窗口样式常量，用于运行时实时切换点穿透而不闪屏
GWL_EXSTYLE = -20
WS_EX_LAYERED = 0x00080000
WS_EX_TRANSPARENT = 0x00000020


def _wrap_text(text: str, fm: QFontMetrics, max_width: int) -> List[str]:
    if not text:
        return []
    lines: List[str] = []
    for paragraph in text.splitlines():
        if not paragraph:
            continue
        cur = ""
        for ch in paragraph:
            if cur and fm.horizontalAdvance(cur + ch) > max_width:
                lines.append(cur)
                cur = ch
            else:
                cur += ch
        if cur:
            lines.append(cur)
    return lines[:3]


class TransparentSubtitleWindow(QWidget):
    """除带黑边描边文字外 100% 透明镂空；锁定态完全点穿透，解锁态可拖动位置。"""

    def __init__(
        self,
        mode: str = "bilingual",
        zh_size_pt: int = 28,
        ja_size_pt: int = 20,
        stroke_px: float = 5.0,
        bottom_margin_px: int = 72,
        on_position_saved: Optional[Callable[[int], None]] = None,
        on_request_lock: Optional[Callable[[], None]] = None,
    ) -> None:
        super().__init__()
        self._mode = mode
        self._zh_size_pt = zh_size_pt
        self._ja_size_pt = ja_size_pt
        self._stroke_px = stroke_px
        self._bottom_margin_px = bottom_margin_px
        self._on_position_saved = on_position_saved
        self._on_request_lock = on_request_lock

        self._unlocked = False
        self._dragging = False
        self._drag_offset = QPoint()

        self._last_seq_id = -1
        self._zh_text = "AirSub 浮影字幕已就绪（点穿透中）"
        self._ja_text = "右键右下角托盘图标可切换双语 / 解锁拖动位置"
        self._is_partial = False
        self._opacity = 1.0

        self.setWindowTitle("AirSub 浮影字幕")
        self.setAttribute(Qt.WidgetAttribute.WA_TranslucentBackground, True)
        self.setAttribute(Qt.WidgetAttribute.WA_ShowWithoutActivating, True)
        self.setWindowFlags(
            Qt.WindowType.FramelessWindowHint
            | Qt.WindowType.WindowStaysOnTopHint
            | Qt.WindowType.Tool
            | Qt.WindowType.WindowTransparentForInput
        )

        self._hide_timer = QTimer(self)
        self._hide_timer.setSingleShot(True)
        self._hide_timer.timeout.connect(self._fade_out)

        self._place_on_primary_screen()
        self._hide_timer.start(4500)

    def _place_on_primary_screen(self) -> None:
        screen = QGuiApplication.primaryScreen()
        if not screen:
            self.setGeometry(100, 700, 1400, 240)
            return
        geo = screen.geometry()
        width = int(geo.width() * 0.86)
        height = 240
        x = geo.x() + (geo.width() - width) // 2
        y = geo.y() + geo.height() - height - self._bottom_margin_px
        y = max(geo.y() + 20, min(y, geo.y() + geo.height() - 100))
        self.setGeometry(x, y, width, height)

    def _apply_win32_click_through(self, click_through: bool) -> None:
        try:
            hwnd = int(self.winId())
            user32 = ctypes.windll.user32
            style = user32.GetWindowLongW(hwnd, GWL_EXSTYLE)
            style |= WS_EX_LAYERED
            if click_through:
                style |= WS_EX_TRANSPARENT
            else:
                style &= ~WS_EX_TRANSPARENT
            user32.SetWindowLongW(hwnd, GWL_EXSTYLE, style)
        except Exception:
            pass

    def showEvent(self, event) -> None:
        super().showEvent(event)
        self._apply_win32_click_through(not self._unlocked)

    def set_unlocked(self, unlocked: bool) -> None:
        self._unlocked = unlocked
        self._apply_win32_click_through(not unlocked)
        if unlocked:
            self._hide_timer.stop()
            self._opacity = 1.0
            if not self._zh_text and not self._ja_text:
                self._zh_text = "拖动调整字幕高度（双击此处或点托盘锁定穿透）"
                self._ja_text = "ここに日本語字幕が表示されます"
        else:
            self._hide_timer.start(4000)
        self.update()

    def set_mode(self, mode: str) -> None:
        self._mode = mode
        self.update()

    def adjust_font_size(self, delta_pt: int) -> tuple[int, int]:
        self._zh_size_pt = max(16, min(52, self._zh_size_pt + delta_pt))
        self._ja_size_pt = max(12, min(40, int(round(self._zh_size_pt * 0.72))))
        self.update()
        return self._zh_size_pt, self._ja_size_pt

    def show_hint(self, zh: str, ja: str = "", hold_ms: int = 3500) -> None:
        self._zh_text = zh
        self._ja_text = ja
        self._is_partial = False
        self._opacity = 1.0
        self.update()
        if not self._unlocked:
            self._hide_timer.start(hold_ms)

    def handle_server_message(self, msg: dict) -> None:
        mtype = msg.get("type", "")
        seq = int(msg.get("seq_id", 0))
        ja = str(msg.get("ja", "")).strip()
        zh = str(msg.get("zh", "")).strip()

        if mtype == "final_ja" and ja:
            if seq < self._last_seq_id:
                return
            if self._mode == "ja_only":
                self._last_seq_id = seq
                self._ja_text = ja
                self._zh_text = ""
                self._is_partial = False
                self._opacity = 1.0
                self.update()
                if not self._unlocked:
                    self._hide_timer.start(6500)
        elif mtype == "final_zh" and zh:
            if seq < self._last_seq_id:
                return
            self._last_seq_id = seq
            if ja:
                self._ja_text = ja
            self._zh_text = zh
            self._is_partial = False
            self._opacity = 1.0
            self.update()
            if not self._unlocked:
                self._hide_timer.start(6500)

    def _fade_out(self) -> None:
        if self._unlocked:
            return
        self._opacity = 0.0
        self.update()

    def mousePressEvent(self, event) -> None:
        if self._unlocked and event.button() == Qt.MouseButton.LeftButton:
            self._dragging = True
            self._drag_offset = event.globalPosition().toPoint() - self.frameGeometry().topLeft()
            event.accept()

    def mouseMoveEvent(self, event) -> None:
        if self._unlocked and self._dragging:
            pos = event.globalPosition().toPoint() - self._drag_offset
            self.move(self.x(), pos.y())
            event.accept()

    def mouseReleaseEvent(self, event) -> None:
        if self._unlocked and self._dragging:
            self._dragging = False
            screen = QGuiApplication.primaryScreen()
            if screen:
                geo = screen.geometry()
                self._bottom_margin_px = max(10, geo.y() + geo.height() - (self.y() + self.height()))
                if self._on_position_saved:
                    self._on_position_saved(self._bottom_margin_px)
            event.accept()

    def mouseDoubleClickEvent(self, event) -> None:
        if self._unlocked and self._on_request_lock:
            self._on_request_lock()
            event.accept()

    def _draw_stroked_line(
        self,
        painter: QPainter,
        text: str,
        font: QFont,
        baseline_y: float,
        fill_color: QColor,
        stroke_width: float,
    ) -> None:
        fm = QFontMetrics(font)
        text_w = fm.horizontalAdvance(text)
        x = (self.width() - text_w) / 2.0

        path = QPainterPath()
        path.addText(x, baseline_y, font, text)

        # 轻微底部柔光投影
        shadow_path = QPainterPath()
        shadow_path.addText(x, baseline_y + 2.5, font, text)
        painter.setPen(QPen(QColor(0, 0, 0, 170), stroke_width + 2.0, Qt.PenStyle.SolidLine, Qt.PenCapStyle.RoundCap, Qt.PenJoinStyle.RoundJoin))
        painter.setBrush(Qt.BrushStyle.NoBrush)
        painter.drawPath(shadow_path)

        # 锐利黑边外描边
        pen = QPen(
            QColor(0, 0, 0, 245),
            stroke_width,
            Qt.PenStyle.SolidLine,
            Qt.PenCapStyle.RoundCap,
            Qt.PenJoinStyle.RoundJoin,
        )
        painter.setPen(pen)
        painter.setBrush(Qt.BrushStyle.NoBrush)
        painter.drawPath(path)

        # 纯色实心主体文字
        painter.setPen(Qt.PenStyle.NoPen)
        painter.setBrush(fill_color)
        painter.drawPath(path)

    def paintEvent(self, event) -> None:
        if self._opacity <= 0.01 and not self._unlocked:
            return

        painter = QPainter(self)
        painter.setRenderHint(QPainter.RenderHint.Antialiasing, True)
        painter.setRenderHint(QPainter.RenderHint.TextAntialiasing, True)
        painter.setOpacity(self._opacity)

        # 仅解锁拖动时绘制半透明虚线提示框；锁定观影态完全 0 背景色块！
        if self._unlocked:
            painter.setBrush(QColor(15, 23, 42, 120))
            painter.setPen(QPen(QColor(96, 165, 250, 210), 1.5, Qt.PenStyle.DashLine))
            painter.drawRoundedRect(QRectF(4, 4, self.width() - 8, self.height() - 8), 14, 14)

            hint_font = QFont("Microsoft YaHei UI", 10, QFont.Weight.DemiBold)
            painter.setFont(hint_font)
            painter.setPen(QColor(147, 197, 253))
            painter.drawText(
                QRectF(0, 10, self.width(), 24),
                Qt.AlignmentFlag.AlignCenter,
                "↕ 按住上下拖动调整位置 · 双击此处或右键托盘「锁定穿透」",
            )

        zh_font = QFont("Microsoft YaHei UI", self._zh_size_pt, QFont.Weight.Bold)
        ja_font = QFont("Yu Gothic UI", self._ja_size_pt, QFont.Weight.DemiBold)
        max_w = int(self.width() * 0.92)

        zh_to_draw = ""
        ja_to_draw = ""
        if self._mode == "bilingual":
            zh_to_draw = self._zh_text
            ja_to_draw = self._ja_text
        elif self._mode == "zh_only":
            zh_to_draw = self._zh_text
        elif self._mode == "ja_only":
            ja_to_draw = self._ja_text

        zh_lines = _wrap_text(zh_to_draw, QFontMetrics(zh_font), max_w)[:2]
        ja_lines = _wrap_text(ja_to_draw, QFontMetrics(ja_font), max_w)[:2]

        zh_fm = QFontMetrics(zh_font)
        ja_fm = QFontMetrics(ja_font)
        zh_lh = zh_fm.height() + 6
        ja_lh = ja_fm.height() + 4

        cursor_y = float(self.height() - 18)

        ja_color = QColor(255, 233, 133, 255)
        for line in reversed(ja_lines):
            self._draw_stroked_line(
                painter,
                line,
                ja_font,
                cursor_y - ja_fm.descent(),
                ja_color,
                max(2.5, self._stroke_px * 0.8),
            )
            cursor_y -= ja_lh

        if zh_lines and ja_lines:
            cursor_y -= 4.0

        zh_color = QColor(255, 255, 255, 255)
        for line in reversed(zh_lines):
            self._draw_stroked_line(
                painter,
                line,
                zh_font,
                cursor_y - zh_fm.descent(),
                zh_color,
                self._stroke_px,
            )
            cursor_y -= zh_lh
