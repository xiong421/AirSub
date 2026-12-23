"""Windows PC 桌面端日影实时透明字幕客户端入口（WASAPI 系统内录 + PyQt6 真镂空悬浮窗 + 系统托盘）。"""
from __future__ import annotations

import argparse
import json
import logging
import sys
from pathlib import Path

from PyQt6.QtGui import QAction, QColor, QIcon, QPainter, QPixmap
from PyQt6.QtWidgets import QApplication, QInputDialog, QMenu, QSystemTrayIcon

from audio_loopback import WasapiLoopbackCapture, list_loopback_devices
from overlay_window import TransparentSubtitleWindow
from ws_worker import SubtitleWsWorker

logging.basicConfig(
    level=logging.INFO,
    format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
)

CONFIG_PATH = Path(__file__).resolve().parent / "client_config.json"

DEFAULT_CFG = {
    "ws_url": "ws://127.0.0.1:8765/ws/stream",
    "mode": "zh_only",
    "zh_size_pt": 24,
    "ja_size_pt": 16,
    "stroke_px": 4.2,
    "bottom_margin_px": 72,
    "enable_partial": False,
}


def load_client_cfg() -> dict:
    cfg = dict(DEFAULT_CFG)
    if CONFIG_PATH.exists():
        try:
            cfg.update(json.loads(CONFIG_PATH.read_text(encoding="utf-8")))
        except Exception:
            pass
    return cfg


def save_client_cfg(cfg: dict) -> None:
    try:
        CONFIG_PATH.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")
    except Exception:
        pass


def make_tray_icon(connected: bool) -> QIcon:
    pix = QPixmap(64, 64)
    pix.fill(QColor(0, 0, 0, 0))
    p = QPainter(pix)
    p.setRenderHint(QPainter.RenderHint.Antialiasing, True)
    p.setBrush(QColor("#10B981") if connected else QColor("#F59E0B"))
    p.setPen(QColor("#0F172A"))
    p.drawRoundedRect(4, 4, 56, 56, 14, 14)
    p.setPen(QColor("#FFFFFF"))
    font = p.font()
    font.setBold(True)
    font.setPointSize(22)
    p.setFont(font)
    p.drawText(pix.rect(), 0x0084, "字")  # AlignCenter
    p.end()
    return QIcon(pix)


def main() -> int:
    parser = argparse.ArgumentParser(description="PC Transparent Japanese Movie Subtitle Client")
    parser.add_argument("--server", default=None, help="WebSocket URL, e.g. ws://127.0.0.1:8765/ws/stream")
    parser.add_argument("--mode", choices=["bilingual", "zh_only", "ja_only"], default=None)
    args = parser.parse_args()

    cfg = load_client_cfg()
    if args.server:
        cfg["ws_url"] = args.server
    if args.mode:
        cfg["mode"] = args.mode

    app = QApplication(sys.argv)
    app.setQuitOnLastWindowClosed(False)

    def on_pos_saved(margin_px: int) -> None:
        cfg["bottom_margin_px"] = margin_px
        save_client_cfg(cfg)

    overlay = TransparentSubtitleWindow(
        mode=cfg["mode"],
        zh_size_pt=int(cfg["zh_size_pt"]),
        ja_size_pt=int(cfg["ja_size_pt"]),
        stroke_px=float(cfg["stroke_px"]),
        bottom_margin_px=int(cfg["bottom_margin_px"]),
        on_position_saved=on_pos_saved,
    )

    ws_worker = SubtitleWsWorker(
        ws_url=cfg["ws_url"],
        mode=cfg["mode"],
        enable_partial=bool(cfg["enable_partial"]),
    )

    capture = WasapiLoopbackCapture(on_pcm_frame=ws_worker.enqueue_pcm)
    try:
        dev_name = capture.start()
    except Exception as exc:
        dev_name = f"采集失败: {exc}"

    tray = QSystemTrayIcon(make_tray_icon(False), app)
    tray.setToolTip(f"日影实时透明字幕\n声卡: {dev_name}")

    menu = QMenu()
    act_status = QAction(f"状态: 连接中 ({cfg['ws_url']})", menu)
    act_status.setEnabled(False)
    menu.addAction(act_status)

    act_dev = QAction(f"内录声卡: {dev_name}", menu)
    act_dev.setEnabled(False)
    menu.addAction(act_dev)
    menu.addSeparator()

    # 字幕模式切换
    mode_menu = QMenu("字幕显示模式", menu)
    mode_actions = {}
    for key, label in [("bilingual", "日中双语（上中下日）"), ("zh_only", "仅显示中文"), ("ja_only", "仅显示日文")]:
        act = QAction(label, mode_menu, checkable=True)
        act.setChecked(cfg["mode"] == key)
        def _bind_mode(k=key, lbl=label):
            cfg["mode"] = k
            save_client_cfg(cfg)
            for mk, ma in mode_actions.items():
                ma.setChecked(mk == k)
            overlay.set_mode(k)
            ws_worker.update_config(k)
            overlay.show_hint(f"已切换：{lbl}", hold_ms=2200)
        act.triggered.connect(_bind_mode)
        mode_menu.addAction(act)
        mode_actions[key] = act
    menu.addMenu(mode_menu)

    # 解锁/锁定拖动位置
    unlocked_state = {"val": False}
    act_lock = QAction("解锁拖动位置（当前点穿透）", menu)

    def toggle_lock() -> None:
        unlocked_state["val"] = not unlocked_state["val"]
        overlay.set_unlocked(unlocked_state["val"])
        act_lock.setText("锁定穿透（恢复透明）" if unlocked_state["val"] else "解锁拖动位置（当前点穿透）")

    overlay._on_request_lock = lambda: toggle_lock() if unlocked_state["val"] else None
    act_lock.triggered.connect(toggle_lock)
    menu.addAction(act_lock)

    # 字号快捷调节
    act_inc = QAction("放大字幕字号 (+2pt)", menu)
    act_dec = QAction("缩小字幕字号 (-2pt)", menu)

    def _chg_font(delta: int) -> None:
        zh_pt, ja_pt = overlay.adjust_font_size(delta)
        cfg["zh_size_pt"] = zh_pt
        cfg["ja_size_pt"] = ja_pt
        save_client_cfg(cfg)
        overlay.show_hint(f"当前中文字号：{zh_pt} pt", "日本語サイズプレビュー", hold_ms=2000)

    act_inc.triggered.connect(lambda: _chg_font(2))
    act_dec.triggered.connect(lambda: _chg_font(-2))
    menu.addAction(act_inc)
    menu.addAction(act_dec)

    # 切换 WASAPI 扬声器
    dev_menu = QMenu("切换内录扬声器", menu)
    for d in list_loopback_devices():
        lbl = f"{'★ ' if d.is_default else ''}{d.name}"
        a = QAction(lbl, dev_menu)
        def _pick_dev(_checked=False, idx=d.index):
            new_name = capture.start(idx)
            act_dev.setText(f"内录声卡: {new_name}")
            overlay.show_hint("已切换内录声卡", new_name, hold_ms=2500)
        a.triggered.connect(_pick_dev)
        dev_menu.addAction(a)
    menu.addMenu(dev_menu)

    # 修改服务器地址（支持本机 127.0.0.1 或局域网另一台 PC）
    act_srv = QAction("修改服务器地址...", menu)
    def _edit_server() -> None:
        text, ok = QInputDialog.getText(
            None,
            "设置字幕推理服务器地址",
            "WebSocket 地址（本机或局域网 GPU 服务器）：",
            text=cfg["ws_url"],
        )
        if ok and text.strip():
            cfg["ws_url"] = text.strip()
            save_client_cfg(cfg)
            ws_worker.set_url(cfg["ws_url"])
    act_srv.triggered.connect(_edit_server)
    menu.addAction(act_srv)

    menu.addSeparator()
    act_quit = QAction("退出透明字幕", menu)

    def quit_all() -> None:
        capture.stop()
        ws_worker.stop()
        tray.hide()
        overlay.close()
        app.quit()

    act_quit.triggered.connect(quit_all)
    menu.addAction(act_quit)

    tray.setContextMenu(menu)
    tray.show()

    def on_ws_status(ok: bool, desc: str) -> None:
        tray.setIcon(make_tray_icon(ok))
        act_status.setText(f"状态: {desc}")
        if ok:
            overlay.show_hint("PC 透明字幕已连接（点穿透中）", f"内录声卡: {capture.active_device_name}", hold_ms=3000)

    def on_ws_msg(msg: dict) -> None:
        lat = msg.get("latency_ms")
        if lat:
            act_status.setText(f"状态: 已连接 | 最近延迟 {lat} ms")
        overlay.handle_server_message(msg)

    ws_worker.status_changed.connect(on_ws_status)
    ws_worker.subtitle_received.connect(on_ws_msg)

    overlay.show()
    ws_worker.start()
    return app.exec()


if __name__ == "__main__":
    sys.exit(main())
