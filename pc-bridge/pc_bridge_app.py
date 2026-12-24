#!/usr/bin/env python3
"""AnyVideo PC Bridge — Modern Dark Desktop GUI & System Tray Application.

Unified companion app for Windows & Linux:
- Sidebar navigation: Overview, Connected Devices, Shared Folders, Settings
- Unified 3-mode Connection Manager: USB, Same Wi-Fi (LAN), Different Wi-Fi (UPnP / Tailscale)
- Live Connected Devices list with per-device Disconnect and Block / Unblock controls
- Persisted Start on System Boot (Windows Task Manager Startup Apps & Linux Autostart)
- Manual 6-digit Pairing Code display (no clipboard auto-copy, no auto-fill)
"""

from __future__ import annotations

import argparse
import ctypes
import os
import socket
import struct
import sys
from pathlib import Path

import pc_bridge

from PySide6.QtCore import QBuffer, QIODevice, QObject, QPointF, QRectF, QSize, Qt, QTimer, Signal
from PySide6.QtGui import QAction, QColor, QFont, QIcon, QPainter, QPen, QPixmap, QPolygonF
from PySide6.QtWidgets import (
    QApplication,
    QButtonGroup,
    QCheckBox,
    QFileDialog,
    QFrame,
    QHBoxLayout,
    QLabel,
    QListWidget,
    QListWidgetItem,
    QMainWindow,
    QMenu,
    QMessageBox,
    QPushButton,
    QScrollArea,
    QStackedWidget,
    QSystemTrayIcon,
    QVBoxLayout,
    QWidget,
)


QSS = """
QMainWindow, QWidget#windowRoot, QDialog, QMessageBox {
    background-color: #000000;
    color: #F5F2FF;
    font-family: "Segoe UI", "Inter", "Ubuntu", sans-serif;
}
QFrame#sidebar {
    background-color: #000000;
    border-right: 1px solid #261638;
}
QFrame#card {
    background-color: #000000;
    border: 1px solid #2D1846;
    border-radius: 14px;
}
QFrame#subCard {
    background-color: #000000;
    border: 1px solid #241338;
    border-radius: 11px;
}
QMenu {
    background-color: #000000;
    color: #F5F2FF;
    border: 1px solid #3D2060;
    padding: 4px;
}
QMenu::item {
    padding: 7px 14px;
    border-radius: 6px;
}
QMenu::item:selected {
    background-color: rgba(176, 38, 255, 0.28);
    color: #E2A8FF;
}
QLabel#muted {
    color: #9A93B2;
}
QLabel#sectionTag {
    color: #A297BA;
    font-size: 11px;
    font-weight: 700;
    letter-spacing: 0.8px;
}
QLabel#badgeOk {
    background-color: rgba(46, 229, 157, 0.14);
    color: #2EE59D;
    border: 1px solid rgba(46, 229, 157, 0.42);
    border-radius: 10px;
    padding: 3px 10px;
    font-weight: 600;
    font-size: 12px;
}
QLabel#badgePurple {
    background-color: rgba(176, 38, 255, 0.16);
    color: #CE7EFF;
    border: 1px solid rgba(176, 38, 255, 0.45);
    border-radius: 10px;
    padding: 3px 10px;
    font-weight: 600;
    font-size: 12px;
}
QLabel#badgeMuted {
    background-color: rgba(154, 147, 178, 0.10);
    color: #9E96B8;
    border: 1px solid rgba(154, 147, 178, 0.26);
    border-radius: 10px;
    padding: 3px 10px;
    font-weight: 600;
    font-size: 12px;
}
QPushButton#navBtn {
    background-color: #000000;
    color: #A89EC0;
    border: 1px solid transparent;
    border-radius: 10px;
    padding: 10px 14px;
    text-align: left;
    font-size: 13.5px;
    font-weight: 600;
}
QPushButton#navBtn:hover {
    background-color: #0E0716;
    color: #FFFFFF;
}
QPushButton#navBtn:checked {
    background-color: rgba(176, 38, 255, 0.18);
    color: #CE7EFF;
    border: 1px solid rgba(176, 38, 255, 0.45);
}
QPushButton {
    background-color: #08050D;
    color: #F5F2FF;
    border: 1px solid #2D1846;
    border-radius: 9px;
    padding: 7px 14px;
    font-weight: 600;
}
QPushButton:hover {
    background-color: #140A20;
    border-color: #CE7EFF;
}
QPushButton#accent {
    background-color: #9E2BFF;
    color: #FFFFFF;
    border: 1px solid #CE7EFF;
}
QPushButton#accent:hover {
    background-color: #B44CFF;
}
QPushButton#warn {
    background-color: rgba(176, 38, 255, 0.16);
    color: #D796FF;
    border: 1px solid rgba(176, 38, 255, 0.42);
}
QPushButton#warn:hover {
    background-color: rgba(176, 38, 255, 0.28);
}
QPushButton#danger {
    background-color: rgba(255, 89, 108, 0.14);
    color: #FF7B8A;
    border: 1px solid rgba(255, 89, 108, 0.38);
}
QPushButton#danger:hover {
    background-color: rgba(255, 89, 108, 0.26);
}
QListWidget {
    background-color: #000000;
    border: 1px solid #2D1846;
    border-radius: 10px;
    padding: 4px;
    color: #ECEAF4;
}
QListWidget::item {
    padding: 8px 10px;
    border-radius: 6px;
}
QListWidget::item:selected {
    background-color: rgba(176, 38, 255, 0.24);
    color: #E5B2FF;
}
QCheckBox {
    spacing: 8px;
    color: #ECEAF4;
    font-weight: 500;
}
QScrollArea {
    border: none;
    background-color: #000000;
}
"""


class _SignalBus(QObject):
    changed = Signal()


def _find_logo_pixmap() -> QPixmap:
    candidates: list[Path] = []
    meipass = getattr(sys, "_MEIPASS", None)
    if meipass:
        candidates.append(Path(meipass) / "ic_launcher_fg.png")
    here = Path(__file__).resolve().parent
    candidates.extend([
        here / "ic_launcher_fg.png",
        here.parent / "app" / "src" / "main" / "res" / "drawable-nodpi" / "ic_launcher_fg.png",
        here / "pc_bridge_icon.png",
    ])
    for cand in candidates:
        if cand.is_file():
            pm = QPixmap(str(cand))
            if not pm.isNull():
                return pm
    return QPixmap()


def draw_app_icon_pixmap(size: int, active_devices: int = 0) -> QPixmap:
    """Render the AnyVideo Android logo on pitch black (#000000) for taskbar, window & tray."""
    s = size / 64.0
    pm = QPixmap(size, size)
    pm.fill(Qt.GlobalColor.transparent)
    p = QPainter(pm)
    p.setRenderHint(QPainter.RenderHint.Antialiasing)
    p.setRenderHint(QPainter.RenderHint.SmoothPixmapTransform)

    radius = 15.0 * s
    p.setBrush(QColor(0, 0, 0))
    p.setPen(QPen(QColor(206, 126, 255, 160), max(1.0, 2.0 * s)))
    p.drawRoundedRect(QRectF(2.0 * s, 2.0 * s, 60.0 * s, 60.0 * s), radius, radius)

    logo = _find_logo_pixmap()
    if not logo.isNull():
        pad = 3.0 * s
        target = QRectF(pad, pad, size - 2 * pad, size - 2 * pad)
        scaled = logo.scaled(int(target.width()), int(target.height()), Qt.AspectRatioMode.KeepAspectRatio, Qt.TransformationMode.SmoothTransformation)
        dx = (size - scaled.width()) / 2.0
        dy = (size - scaled.height()) / 2.0
        p.drawPixmap(int(round(dx)), int(round(dy)), scaled)
    else:
        p.setPen(Qt.PenStyle.NoPen)
        p.setBrush(QColor(206, 126, 255))
        p.drawPolygon(QPolygonF([
            QPointF(24.0 * s, 18.0 * s),
            QPointF(48.0 * s, 32.0 * s),
            QPointF(24.0 * s, 46.0 * s),
        ]))

    if active_devices > 0:
        p.setBrush(QColor(46, 229, 157))
        p.setPen(QPen(QColor(0, 0, 0), max(1.0, 2.0 * s)))
        p.drawEllipse(QRectF(45.0 * s, 45.0 * s, 16.0 * s, 16.0 * s))
    p.end()
    return pm


def make_app_icon(active_devices: int = 0) -> QIcon:
    icon = QIcon()
    for sz in (16, 24, 32, 48, 64, 128, 256):
        icon.addPixmap(draw_app_icon_pixmap(sz, active_devices))
    return icon


def export_static_icons(target_dir: Path | None = None) -> tuple[Path, Path]:
    """Write pc_bridge_icon.png (256px) and multi-size pc_bridge_icon.ico matching the tray icon."""
    out_dir = target_dir or Path(__file__).resolve().parent
    out_dir.mkdir(parents=True, exist_ok=True)
    png_path = out_dir / "pc_bridge_icon.png"
    ico_path = out_dir / "pc_bridge_icon.ico"

    draw_app_icon_pixmap(256, 0).save(str(png_path), "PNG")

    sizes = (16, 24, 32, 48, 64, 128, 256)
    png_blobs: list[tuple[int, bytes]] = []
    for sz in sizes:
        buf = QBuffer()
        buf.open(QIODevice.OpenModeFlag.WriteOnly)
        draw_app_icon_pixmap(sz, 0).save(buf, "PNG")
        png_blobs.append((sz, bytes(buf.data())))
        buf.close()

    header = struct.pack("<HHH", 0, 1, len(png_blobs))
    offset = 6 + 16 * len(png_blobs)
    entries = bytearray()
    for sz, blob in png_blobs:
        dim = 0 if sz >= 256 else sz
        entries.extend(struct.pack("<BBBBHHII", dim, dim, 0, 0, 1, 32, len(blob), offset))
        offset += len(blob)
    ico_path.write_bytes(header + bytes(entries) + b"".join(b for _, b in png_blobs))
    return png_path, ico_path


def _card(object_name: str = "card") -> tuple[QFrame, QVBoxLayout]:
    frame = QFrame()
    frame.setObjectName(object_name)
    lay = QVBoxLayout(frame)
    lay.setContentsMargins(18, 16, 18, 16)
    lay.setSpacing(10)
    return frame, lay


class BridgeWindow(QMainWindow):
    def __init__(self, ctrl: pc_bridge.BridgeController, start_in_tray: bool = False) -> None:
        super().__init__()
        self.ctrl = ctrl
        self._force_quit = False
        self._tray_hint_shown = False
        self._code_visible = False
        self._active_diff_url = ""
        self._active_conn_code = ""

        self.setWindowTitle(f"{pc_bridge.APP_NAME} v{pc_bridge.VERSION}")
        self.setWindowIcon(make_app_icon(0))
        self.setMinimumSize(820, 620)
        self.resize(900, 680)

        shell = QWidget()
        shell.setObjectName("windowRoot")
        shell_lay = QHBoxLayout(shell)
        shell_lay.setContentsMargins(0, 0, 0, 0)
        shell_lay.setSpacing(0)
        self.setCentralWidget(shell)

        # Sidebar
        sidebar = QFrame()
        sidebar.setObjectName("sidebar")
        sidebar.setFixedWidth(220)
        sb_lay = QVBoxLayout(sidebar)
        sb_lay.setContentsMargins(14, 18, 14, 16)
        sb_lay.setSpacing(6)

        brand_title = QLabel("AnyVideo")
        brand_title.setFont(QFont("Segoe UI", 17, QFont.Weight.Bold))
        brand_title.setStyleSheet("color: #CE7EFF;")
        brand_sub = QLabel(f"PC Bridge v{pc_bridge.VERSION}")
        brand_sub.setObjectName("muted")
        sb_lay.addWidget(brand_title)
        sb_lay.addWidget(brand_sub)
        sb_lay.addSpacing(12)

        self.pages = QStackedWidget()
        self.nav_group = QButtonGroup(self)
        self.nav_group.setExclusive(True)

        self.btn_overview = self._nav_button("🏠   Overview", 0)
        self.btn_devices = self._nav_button("📱   Devices (0)", 1)
        self.btn_folders = self._nav_button("📁   Shared Folders", 2)
        self.btn_settings = self._nav_button("⚙   Settings", 3)
        for btn in (self.btn_overview, self.btn_devices, self.btn_folders, self.btn_settings):
            sb_lay.addWidget(btn)
        self.btn_overview.setChecked(True)

        sb_lay.addStretch(1)

        self.side_status = QLabel("● Bridge Online")
        self.side_status.setObjectName("badgeOk")
        sb_lay.addWidget(self.side_status)
        sb_lay.addSpacing(6)

        hide_btn = QPushButton("Minimize to Tray")
        hide_btn.clicked.connect(self.hide)
        sb_lay.addWidget(hide_btn)

        quit_btn = QPushButton("Quit Bridge")
        quit_btn.setObjectName("danger")
        quit_btn.clicked.connect(self._quit_completely)
        sb_lay.addWidget(quit_btn)

        shell_lay.addWidget(sidebar)
        shell_lay.addWidget(self.pages, 1)

        self.pages.addWidget(self._build_overview_page())
        self.pages.addWidget(self._build_devices_page())
        self.pages.addWidget(self._build_folders_page())
        self.pages.addWidget(self._build_settings_page())

        # Tray icon
        self.tray = QSystemTrayIcon(make_app_icon(0), self)
        self.tray.setToolTip(f"{pc_bridge.APP_NAME} — Running")
        tray_menu = QMenu()
        act_open = QAction("Open AnyVideo PC Bridge", self)
        act_open.triggered.connect(self._restore_window)
        self.act_tray_code = QAction("Show Pairing Code", self)
        self.act_tray_code.triggered.connect(self._toggle_code_visibility)
        self.act_tray_startup = QAction("Start on System Boot", self)
        self.act_tray_startup.setCheckable(True)
        self.act_tray_startup.setChecked(pc_bridge.is_startup_enabled())
        self.act_tray_startup.toggled.connect(self._on_startup_toggled)
        act_quit = QAction("Quit Bridge", self)
        act_quit.triggered.connect(self._quit_completely)

        tray_menu.addAction(act_open)
        tray_menu.addSeparator()
        tray_menu.addAction(self.act_tray_code)
        tray_menu.addAction(self.act_tray_startup)
        tray_menu.addSeparator()
        tray_menu.addAction(act_quit)
        self.tray.setContextMenu(tray_menu)
        self.tray.activated.connect(self._on_tray_activated)
        self.tray.show()

        self._bus = _SignalBus()
        self._bus.changed.connect(self.refresh_ui)
        pc_bridge.ON_STATE_CHANGE = lambda: self._bus.changed.emit()

        self._timer = QTimer(self)
        self._timer.timeout.connect(self.refresh_ui)
        self._timer.start(2000)

        self._reload_folders()
        self.refresh_ui()
        if not start_in_tray:
            self.show()

    def _nav_button(self, text: str, page_index: int) -> QPushButton:
        btn = QPushButton(text)
        btn.setObjectName("navBtn")
        btn.setCheckable(True)
        btn.clicked.connect(lambda: self.pages.setCurrentIndex(page_index))
        self.nav_group.addButton(btn, page_index)
        return btn

    def _build_overview_page(self) -> QWidget:
        page = QWidget()
        lay = QVBoxLayout(page)
        lay.setContentsMargins(24, 22, 24, 22)
        lay.setSpacing(14)

        hdr = QHBoxLayout()
        col = QVBoxLayout()
        t = QLabel("Connection Overview")
        t.setFont(QFont("Segoe UI", 18, QFont.Weight.Bold))
        s = QLabel(f"PC Name: {socket.gethostname()}  •  Port {self.ctrl.port}")
        s.setObjectName("muted")
        col.addWidget(t)
        col.addWidget(s)
        hdr.addLayout(col, 1)
        self.ov_device_badge = QLabel("0 Connected")
        self.ov_device_badge.setObjectName("badgeMuted")
        hdr.addWidget(self.ov_device_badge)
        lay.addLayout(hdr)

        # Manual Authorization Code Card (NO auto-copy)
        code_card, code_lay = _card()
        c_top = QHBoxLayout()
        ct = QLabel("1. AUTHORIZATION CODE (REQUIRED FOR USB, SAME WI-FI & DIFFERENT WI-FI)")
        ct.setObjectName("sectionTag")
        c_top.addWidget(ct, 1)
        self.toggle_code_btn = QPushButton("Show Codes")
        self.toggle_code_btn.clicked.connect(self._toggle_code_visibility)
        new_btn = QPushButton("New Auth Code")
        new_btn.clicked.connect(self._rotate_code)
        c_top.addWidget(self.toggle_code_btn)
        c_top.addWidget(new_btn)
        code_lay.addLayout(c_top)

        self.code_display = QLabel("• • • • • •")
        self.code_display.setFont(QFont("Consolas", 28, QFont.Weight.Bold))
        self.code_display.setStyleSheet("color: #CE7EFF; letter-spacing: 6px;")
        code_note = QLabel("Type this 6-digit Authorization Code on Android for every mode (USB, Same Wi-Fi, Different Wi-Fi). 5 non-local wrong guesses lock out for 10 min.")
        code_note.setObjectName("muted")
        code_note.setWordWrap(True)
        code_lay.addWidget(self.code_display)
        code_lay.addWidget(code_note)
        lay.addWidget(code_card)

        # Unified 3-Mode Connection Card
        conn_card, conn_lay = _card()
        ch = QLabel("UNIFIED CONNECTION MODES")
        ch.setObjectName("sectionTag")
        conn_lay.addWidget(ch)

        self.usb_row_title, self.usb_row_sub, self.usb_row_badge = self._mode_row(conn_lay, "🔌  1. USB Cable (ADB Bridge)")
        self.lan_row_title, self.lan_row_sub, self.lan_row_badge = self._mode_row(conn_lay, "📶  2. Same Wi-Fi (LAN)")
        self.diff_row_title, self.diff_row_sub, self.diff_row_badge, diff_lay = self._mode_row(
            conn_lay, "🌐  3. Different Wi-Fi (2. Connection Code — Mobile Data / Remote)", return_layout=True
        )
        self.conn_code_display = QLabel("Connection Code: —")
        self.conn_code_display.setFont(QFont("Consolas", 15, QFont.Weight.Bold))
        self.conn_code_display.setStyleSheet("color: #2EE59D; letter-spacing: 2px;")
        self.conn_code_display.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
        diff_lay.addWidget(self.conn_code_display)

        diff_actions = QHBoxLayout()
        diff_actions.setSpacing(8)
        self.tunnel_btn = QPushButton("Start Remote Tunnel")
        self.tunnel_btn.setObjectName("accent")
        self.tunnel_btn.clicked.connect(self._toggle_remote_tunnel)
        self.refresh_conn_code_btn = QPushButton("New Conn Code")
        self.refresh_conn_code_btn.clicked.connect(self._refresh_conn_code)
        self.refresh_conn_code_btn.setEnabled(False)
        diff_actions.addWidget(self.tunnel_btn)
        diff_actions.addWidget(self.refresh_conn_code_btn)
        diff_actions.addStretch(1)
        diff_lay.addLayout(diff_actions)
        lay.addWidget(conn_card)

        lay.addStretch(1)
        return page

    def _mode_row(
        self, parent_lay: QVBoxLayout, title: str, return_layout: bool = False
    ) -> tuple:
        sub_card, row_lay = _card("subCard")
        row_lay.setContentsMargins(14, 10, 14, 10)
        row_lay.setSpacing(5)
        top = QHBoxLayout()
        t_lbl = QLabel(title)
        t_lbl.setFont(QFont("Segoe UI", 11, QFont.Weight.Bold))
        badge = QLabel("Checking")
        badge.setObjectName("badgeMuted")
        top.addWidget(t_lbl, 1)
        top.addWidget(badge)
        sub_lbl = QLabel("")
        sub_lbl.setObjectName("muted")
        sub_lbl.setWordWrap(True)
        sub_lbl.setTextInteractionFlags(Qt.TextInteractionFlag.TextSelectableByMouse)
        row_lay.addLayout(top)
        row_lay.addWidget(sub_lbl)
        parent_lay.addWidget(sub_card)
        if return_layout:
            return t_lbl, sub_lbl, badge, row_lay
        return t_lbl, sub_lbl, badge

    def _build_devices_page(self) -> QWidget:
        page = QWidget()
        lay = QVBoxLayout(page)
        lay.setContentsMargins(24, 22, 24, 22)
        lay.setSpacing(12)

        hdr = QHBoxLayout()
        col = QVBoxLayout()
        t = QLabel("Connected & Blocked Devices")
        t.setFont(QFont("Segoe UI", 18, QFont.Weight.Bold))
        self.dev_count_lbl = QLabel("0 devices connected")
        self.dev_count_lbl.setObjectName("muted")
        col.addWidget(t)
        col.addWidget(self.dev_count_lbl)
        hdr.addLayout(col, 1)
        lay.addLayout(hdr)

        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        inner = QWidget()
        inner_lay = QVBoxLayout(inner)
        inner_lay.setContentsMargins(0, 0, 4, 0)
        inner_lay.setSpacing(14)

        act_lbl = QLabel("ACTIVE DEVICES")
        act_lbl.setObjectName("sectionTag")
        inner_lay.addWidget(act_lbl)
        self.active_dev_box = QVBoxLayout()
        self.active_dev_box.setSpacing(8)
        inner_lay.addLayout(self.active_dev_box)

        blk_lbl = QLabel("BLOCKED DEVICES")
        blk_lbl.setObjectName("sectionTag")
        inner_lay.addWidget(blk_lbl)
        self.blocked_dev_box = QVBoxLayout()
        self.blocked_dev_box.setSpacing(8)
        inner_lay.addLayout(self.blocked_dev_box)

        inner_lay.addStretch(1)
        scroll.setWidget(inner)
        lay.addWidget(scroll, 1)
        return page

    def _build_folders_page(self) -> QWidget:
        page = QWidget()
        lay = QVBoxLayout(page)
        lay.setContentsMargins(24, 22, 24, 22)
        lay.setSpacing(14)

        t = QLabel("Shared Folders")
        t.setFont(QFont("Segoe UI", 18, QFont.Weight.Bold))
        s = QLabel("Choose which folders connected phones are allowed to browse and stream.")
        s.setObjectName("muted")
        lay.addWidget(t)
        lay.addWidget(s)

        card, c_lay = _card()
        self.share_all_cb = QCheckBox("Allow Full PC Access (all local drives & user folders)")
        self.share_all_cb.setChecked(pc_bridge.CONFIG.share_all)
        self.share_all_cb.toggled.connect(self._on_share_all_toggled)
        c_lay.addWidget(self.share_all_cb)

        self.folder_list = QListWidget()
        c_lay.addWidget(self.folder_list, 1)

        btns = QHBoxLayout()
        self.add_folder_btn = QPushButton("+ Add Folder")
        self.add_folder_btn.setObjectName("accent")
        self.add_folder_btn.clicked.connect(self._add_folder)
        self.rem_folder_btn = QPushButton("Remove Selected")
        self.rem_folder_btn.clicked.connect(self._remove_folder)
        btns.addWidget(self.add_folder_btn)
        btns.addWidget(self.rem_folder_btn)
        btns.addStretch(1)
        c_lay.addLayout(btns)
        lay.addWidget(card, 1)
        return page

    def _build_settings_page(self) -> QWidget:
        page = QWidget()
        lay = QVBoxLayout(page)
        lay.setContentsMargins(24, 22, 24, 22)
        lay.setSpacing(14)

        t = QLabel("Settings")
        t.setFont(QFont("Segoe UI", 18, QFont.Weight.Bold))
        lay.addWidget(t)

        card, c_lay = _card()
        sh = QLabel("SYSTEM & NETWORK")
        sh.setObjectName("sectionTag")
        c_lay.addWidget(sh)

        self.startup_cb = QCheckBox("Start AnyVideo PC Bridge automatically on system boot (Task Manager / Autostart)")
        self.startup_cb.setChecked(pc_bridge.is_startup_enabled())
        self.startup_cb.toggled.connect(self._on_startup_toggled)
        c_lay.addWidget(self.startup_cb)

        self.upnp_cb = QCheckBox("Enable Different Wi-Fi UPnP port mapping on router (when supported)")
        self.upnp_cb.setChecked(pc_bridge.CONFIG.remote_enabled)
        self.upnp_cb.toggled.connect(self._on_upnp_toggled)
        c_lay.addWidget(self.upnp_cb)

        self.auto_tunnel_cb = QCheckBox("Auto-start Different Wi-Fi Remote Tunnel when PC Bridge launches")
        self.auto_tunnel_cb.setChecked(pc_bridge.CONFIG.auto_tunnel)
        self.auto_tunnel_cb.toggled.connect(self._on_auto_tunnel_toggled)
        c_lay.addWidget(self.auto_tunnel_cb)

        fw_row = QHBoxLayout()
        self.fw_lbl = QLabel("Checking Firewall status…")
        self.fw_lbl.setObjectName("muted")
        self.fw_lbl.setWordWrap(True)
        fw_row.addWidget(self.fw_lbl, 1)
        if os.name == "nt":
            self.fw_btn = QPushButton("Allow Firewall Port")
            self.fw_btn.clicked.connect(self._allow_firewall)
            fw_row.addWidget(self.fw_btn)
        c_lay.addLayout(fw_row)
        self._refresh_firewall_status()

        port_lbl = QLabel(f"Listening TCP Port: {self.ctrl.port}   •   Discovery UDP Port: {pc_bridge.DISCOVERY_PORT}")
        port_lbl.setObjectName("muted")
        c_lay.addWidget(port_lbl)

        cfg_lbl = QLabel(f"Config File: {pc_bridge.config_file()}")
        cfg_lbl.setObjectName("muted")
        cfg_lbl.setWordWrap(True)
        c_lay.addWidget(cfg_lbl)

        lay.addWidget(card)
        lay.addStretch(1)
        return page

    def _clear_layout(self, layout: QVBoxLayout) -> None:
        while layout.count():
            item = layout.takeAt(0)
            w = item.widget()
            if w is not None:
                w.deleteLater()

    def _refresh_device_lists(self, devices: list[dict], blocked: list[dict]) -> None:
        self._clear_layout(self.active_dev_box)
        if not devices:
            empty = QLabel("No devices currently connected.")
            empty.setObjectName("muted")
            self.active_dev_box.addWidget(empty)
        else:
            for d in devices:
                card, lay = _card("subCard")
                lay.setContentsMargins(14, 10, 14, 10)
                row = QHBoxLayout()
                info = QVBoxLayout()
                info.setSpacing(2)
                name_lbl = QLabel(d["name"])
                name_lbl.setFont(QFont("Segoe UI", 11, QFont.Weight.Bold))
                meta_lbl = QLabel(f"{d['ip']}  •  {d['mode']}  •  active {d['age_sec']}s ago")
                meta_lbl.setObjectName("muted")
                info.addWidget(name_lbl)
                info.addWidget(meta_lbl)

                mode_pill = QLabel(d["mode"])
                mode_pill.setObjectName("badgeOk" if d["mode"] == "USB" else "badgePurple")

                disc_btn = QPushButton("Disconnect")
                disc_btn.setObjectName("warn")
                dev_id = d["id"]
                dev_name = d["name"]
                dev_ip = d["ip"]
                disc_btn.clicked.connect(lambda _=False, k=dev_id: pc_bridge.disconnect_device(k))

                blk_btn = QPushButton("Block")
                blk_btn.setObjectName("danger")
                blk_btn.clicked.connect(
                    lambda _=False, k=dev_id, n=dev_name, ip=dev_ip: pc_bridge.block_device(k, n, ip)
                )

                row.addLayout(info, 1)
                row.addWidget(mode_pill)
                row.addWidget(disc_btn)
                row.addWidget(blk_btn)
                lay.addLayout(row)
                self.active_dev_box.addWidget(card)

        self._clear_layout(self.blocked_dev_box)
        if not blocked:
            empty_b = QLabel("No blocked devices.")
            empty_b.setObjectName("muted")
            self.blocked_dev_box.addWidget(empty_b)
        else:
            for b in blocked:
                card, lay = _card("subCard")
                lay.setContentsMargins(14, 10, 14, 10)
                row = QHBoxLayout()
                info = QVBoxLayout()
                info.setSpacing(2)
                n_lbl = QLabel(b.get("name") or "Blocked Device")
                n_lbl.setFont(QFont("Segoe UI", 11, QFont.Weight.Bold))
                m_lbl = QLabel(f"IP: {b.get('ip') or '?'}  •  ID: {b.get('id') or '-'}  •  Blocked {b.get('blocked_at') or ''}")
                m_lbl.setObjectName("muted")
                info.addWidget(n_lbl)
                info.addWidget(m_lbl)

                unblk_btn = QPushButton("Unblock")
                key = b.get("id") or b.get("ip") or ""
                unblk_btn.clicked.connect(lambda _=False, k=key: pc_bridge.unblock_device(k))

                row.addLayout(info, 1)
                row.addWidget(unblk_btn)
                lay.addLayout(row)
                self.blocked_dev_box.addWidget(card)

    def _restore_window(self) -> None:
        self.showNormal()
        self.activateWindow()
        self.raise_()

    def _on_tray_activated(self, reason: QSystemTrayIcon.ActivationReason) -> None:
        if reason in (QSystemTrayIcon.ActivationReason.Trigger, QSystemTrayIcon.ActivationReason.DoubleClick):
            if self.isVisible() and not self.isMinimized():
                self.hide()
            else:
                self._restore_window()

    def _toggle_code_visibility(self) -> None:
        self._code_visible = not self._code_visible
        self.refresh_ui()

    def _rotate_code(self) -> None:
        pc_bridge.CONFIG.rotate_code()
        self.refresh_ui()

    def _reload_folders(self) -> None:
        self.folder_list.clear()
        with pc_bridge.CONFIG.lock:
            share_all = pc_bridge.CONFIG.share_all
            folders = list(pc_bridge.CONFIG.shared_folders)
        if share_all:
            it = QListWidgetItem("Whole PC shared (all local drives & folders)")
            it.setFlags(Qt.ItemFlag.NoItemFlags)
            self.folder_list.addItem(it)
        else:
            for f in folders:
                self.folder_list.addItem(QListWidgetItem(f))
        self.add_folder_btn.setEnabled(not share_all)
        self.rem_folder_btn.setEnabled(not share_all)

    def _on_share_all_toggled(self, checked: bool) -> None:
        pc_bridge.CONFIG.set_share_all(checked)
        self._reload_folders()

    def _add_folder(self) -> None:
        chosen = QFileDialog.getExistingDirectory(self, "Choose Folder to Share With AnyVideo")
        if chosen:
            pc_bridge.CONFIG.add_folder(chosen)
            self._reload_folders()

    def _remove_folder(self) -> None:
        row = self.folder_list.currentItem()
        if row is not None:
            pc_bridge.CONFIG.remove_folder(row.text())
            self._reload_folders()

    def _on_startup_toggled(self, checked: bool) -> None:
        if checked:
            pc_bridge.enable_startup(str(Path(__file__).resolve()))
        else:
            pc_bridge.disable_startup()
        actual = pc_bridge.is_startup_enabled()
        for w in (self.startup_cb, self.act_tray_startup):
            w.blockSignals(True)
            w.setChecked(actual)
            w.blockSignals(False)

    def _on_upnp_toggled(self, checked: bool) -> None:
        pc_bridge.CONFIG.set_remote_enabled(checked)
        self.ctrl.refresh_remote_mapping()
        self.refresh_ui()

    def _on_auto_tunnel_toggled(self, checked: bool) -> None:
        pc_bridge.CONFIG.set_auto_tunnel(checked)
        if checked:
            pc_bridge.start_remote_tunnel(self.ctrl.port, auto_download=True)
        self.refresh_ui()

    def _toggle_remote_tunnel(self) -> None:
        with pc_bridge._TUNNEL_LOCK:
            st = pc_bridge.TUNNEL_STATUS.get("state", "stopped")
        if st in ("running", "starting", "downloading"):
            pc_bridge.stop_remote_tunnel()
        else:
            pc_bridge.start_remote_tunnel(self.ctrl.port, auto_download=True)
        self.refresh_ui()

    def _refresh_conn_code(self) -> None:
        pc_bridge.schedule_conn_code_publish(force=True)
        self.refresh_ui()

    def _refresh_firewall_status(self) -> None:
        ok, msg = pc_bridge.check_firewall_rule(self.ctrl.port)
        self.fw_lbl.setText(f"Firewall: {msg}")
        if hasattr(self, "fw_btn"):
            self.fw_btn.setText("Re-apply Rule" if ok else "Allow Firewall Port")

    def _allow_firewall(self) -> None:
        ok, msg = pc_bridge.ensure_windows_firewall_rule(self.ctrl.port)
        self._refresh_firewall_status()
        QMessageBox.information(self, pc_bridge.APP_NAME, msg)

    def refresh_ui(self) -> None:
        code = pc_bridge.CONFIG.pair_code
        if self._code_visible:
            self.code_display.setText(" ".join(code))
            self.toggle_code_btn.setText("Hide Codes")
            self.act_tray_code.setText(f"Hide Codes ({code})")
        else:
            self.code_display.setText("• • • • • •")
            self.toggle_code_btn.setText("Show Codes")
            self.act_tray_code.setText("Show Codes")

        devices = pc_bridge.connected_devices_snapshot()
        with pc_bridge.CONFIG.lock:
            blocked = list(pc_bridge.CONFIG.blocked_devices)
        with pc_bridge.RUNTIME_LOCK:
            usbs = list(pc_bridge.USB_SERIALS)
            upnp = dict(pc_bridge.UPNP_STATUS)

        count = len(devices)
        self.btn_devices.setText(f"📱   Devices ({count})")
        self.dev_count_lbl.setText(f"{count} device(s) connected  •  {len(blocked)} blocked")
        self.ov_device_badge.setText(f"{count} Connected")
        self.ov_device_badge.setObjectName("badgeOk" if count > 0 else "badgeMuted")
        self.ov_device_badge.style().polish(self.ov_device_badge)

        icon = make_app_icon(count)
        QApplication.setWindowIcon(icon)
        self.setWindowIcon(icon)
        self.tray.setIcon(icon)
        self.tray.setToolTip(f"{pc_bridge.APP_NAME} — {count} device(s) connected")

        # Mode 1: USB
        if usbs:
            self.usb_row_badge.setText("Connected")
            self.usb_row_badge.setObjectName("badgeOk")
            self.usb_row_sub.setText(f"ADB tunnel active ({', '.join(usbs)}) — tap USB Cable on Android & enter code")
        else:
            self.usb_row_badge.setText("Waiting")
            self.usb_row_badge.setObjectName("badgeMuted")
            self.usb_row_sub.setText("Plug in USB cable with USB Debugging enabled")
        self.usb_row_badge.style().polish(self.usb_row_badge)

        # Mode 2: Same Wi-Fi (LAN)
        lan = pc_bridge.local_lan_ips()
        if lan:
            self.lan_row_badge.setText("Ready")
            self.lan_row_badge.setObjectName("badgeOk")
            self.lan_row_sub.setText("Address: " + ", ".join(f"{ip}:{self.ctrl.port}" for ip in lan))
        else:
            self.lan_row_badge.setText("Offline")
            self.lan_row_badge.setObjectName("badgeMuted")
            self.lan_row_sub.setText("No Wi-Fi / Ethernet IP detected")
        self.lan_row_badge.style().polish(self.lan_row_badge)

        # Mode 3: Different Wi-Fi (2 Codes: Connection Code + Auth Code)
        with pc_bridge._TUNNEL_LOCK:
            tun = dict(pc_bridge.TUNNEL_STATUS)
        with pc_bridge._CONN_CODE_LOCK:
            cc = dict(pc_bridge.CONN_CODE_STATUS)
        ts = pc_bridge.tailscale_ips()
        ext_ip = upnp.get("external_ip", "")
        endpoints = []
        primary_diff_url = ""
        if tun.get("state") == "running" and tun.get("url"):
            primary_diff_url = tun["url"]
            endpoints.append("Remote Tunnel online")
        if ts:
            ts_url = f"http://{ts[0]}:{self.ctrl.port}"
            if not primary_diff_url:
                primary_diff_url = ts_url
            endpoints.append("Tailscale ready")
        if ext_ip:
            upnp_url = f"http://{ext_ip}:{self.ctrl.port}"
            if not primary_diff_url:
                primary_diff_url = upnp_url
            endpoints.append("UPnP forwarded")

        self._active_diff_url = primary_diff_url
        self._active_conn_code = cc.get("code", "")
        self.refresh_conn_code_btn.setEnabled(bool(primary_diff_url))

        tun_state = tun.get("state", "stopped")
        if tun_state in ("downloading", "starting"):
            self.tunnel_btn.setText("Stop Tunnel")
            self.tunnel_btn.setObjectName("warn")
        elif tun_state == "running":
            self.tunnel_btn.setText("Stop Tunnel")
            self.tunnel_btn.setObjectName("danger")
        else:
            self.tunnel_btn.setText("Start Remote Tunnel")
            self.tunnel_btn.setObjectName("accent")
        self.tunnel_btn.style().polish(self.tunnel_btn)

        cc_state = cc.get("state", "idle")
        if self._active_conn_code:
            shown_cc = self._active_conn_code if self._code_visible else "• • • • •"
            self.conn_code_display.setText(f"Connection Code:  {shown_cc}")
            self.diff_row_badge.setText("Ready")
            self.diff_row_badge.setObjectName("badgeOk")
            hint = "" if self._code_visible else " (click Show Codes above to reveal)"
            self.diff_row_sub.setText(
                f"{' • '.join(endpoints)} — Type this Connection Code + Auth Code on Android{hint}."
            )
        elif cc_state == "publishing":
            self.conn_code_display.setText("Connection Code:  Generating…")
            self.diff_row_badge.setText("Preparing")
            self.diff_row_badge.setObjectName("badgePurple")
            self.diff_row_sub.setText(cc.get("detail") or "Generating Different Wi-Fi Connection Code…")
        elif cc_state == "error":
            self.conn_code_display.setText("Connection Code:  Unavailable")
            self.diff_row_badge.setText("Error")
            self.diff_row_badge.setObjectName("badgeMuted")
            self.diff_row_sub.setText(cc.get("detail") or "Could not publish Connection Code — click New Conn Code to retry.")
        elif tun_state in ("downloading", "starting", "error"):
            self.conn_code_display.setText("Connection Code:  —")
            self.diff_row_badge.setText("Connecting" if tun_state != "error" else "Error")
            self.diff_row_badge.setObjectName("badgePurple" if tun_state != "error" else "badgeMuted")
            self.diff_row_sub.setText(tun.get("detail") or "Preparing Remote Tunnel…")
        else:
            self.conn_code_display.setText("Connection Code:  —")
            self.diff_row_badge.setText("Setup")
            self.diff_row_badge.setObjectName("badgeMuted")
            upnp_note = upnp.get("detail") or "Router UPnP unavailable"
            self.diff_row_sub.setText(f"{upnp_note} — Click 'Start Remote Tunnel' to get a Different Wi-Fi Connection Code.")
        self.diff_row_badge.style().polish(self.diff_row_badge)

        self._refresh_device_lists(devices, blocked)

    def closeEvent(self, event) -> None:  # noqa: N802
        if not self._force_quit and self.tray.isVisible():
            event.ignore()
            self.hide()
            if not self._tray_hint_shown:
                self._tray_hint_shown = True
                self.tray.showMessage(
                    pc_bridge.APP_NAME,
                    "Running in the System Tray. Click the tray icon to reopen or Quit.",
                    QSystemTrayIcon.MessageIcon.Information,
                    3000,
                )
            return
        super().closeEvent(event)

    def _quit_completely(self) -> None:
        self._force_quit = True
        self.tray.hide()
        self.ctrl.stop()
        QApplication.quit()


def run() -> int:
    parser = argparse.ArgumentParser(description="AnyVideo PC Bridge Desktop GUI")
    parser.add_argument("--tray", action="store_true", help="Start minimized in System Tray")
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--port", type=int, default=pc_bridge.DEFAULT_PORT)
    args = parser.parse_args()

    if os.name == "nt":
        try:
            ctypes.windll.shell32.SetCurrentProcessExplicitAppUserModelID("Marcus107Coder.AnyVideo.PCBridge")
        except Exception:
            pass

    app = QApplication(sys.argv)
    app.setApplicationName(pc_bridge.APP_NAME)
    app.setApplicationDisplayName(pc_bridge.APP_NAME)
    app.setDesktopFileName("anyvideo-pc-bridge")
    app.setWindowIcon(make_app_icon(0))
    app.setQuitOnLastWindowClosed(False)
    app.setStyleSheet(QSS)

    ctrl = pc_bridge.BridgeController(host=args.host, port=args.port, pair_required=True, enable_upnp=True)

    if not ctrl.start():
        QMessageBox.information(
            None,
            pc_bridge.APP_NAME,
            f"{pc_bridge.APP_NAME} is already running on port {args.port}. Check your System Tray.",
        )
        return 0

    win = BridgeWindow(ctrl, start_in_tray=args.tray)
    rc = app.exec()
    ctrl.stop()
    return rc


if __name__ == "__main__":
    raise SystemExit(main() if "main" in globals() else run())
