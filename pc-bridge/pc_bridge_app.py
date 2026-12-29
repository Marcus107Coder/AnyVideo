#!/usr/bin/env python3
"""AnyVideo PC Bridge — Modern Dark Desktop GUI & System Tray Application.

Unified companion app for Windows & Linux:
- Sidebar navigation: Overview, Connected Devices, Shared Folders, Settings
- Unified 3-mode Connection Manager: USB, Same Wi-Fi (LAN), Different Wi-Fi (Tunnel / Tailscale)
- Live Connected Devices list with per-device Disconnect and Block / Unblock controls
- Persisted Start on System Boot (Windows Task Manager Startup Apps & Linux Autostart)
- QR-only 256-bit single-use secret pairing (auto-rotates on pair & refreshes when Remote Tunnel comes online)
"""

from __future__ import annotations

import argparse
import ctypes
import os
import socket
import struct
import sys
import threading
import webbrowser
from pathlib import Path

import pc_bridge
import qrcode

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
    update_checked = Signal(str, str, bool)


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


def _qr_pixmap(text: str) -> QPixmap:
    qr = qrcode.QRCode(border=4, error_correction=qrcode.constants.ERROR_CORRECT_L)
    qr.add_data(text)
    qr.make(fit=True)
    matrix = qr.get_matrix()
    cell = max(5, 290 // len(matrix))
    size = cell * len(matrix)
    pix = QPixmap(size, size)
    pix.fill(QColor("white"))
    painter = QPainter(pix)
    for y, row in enumerate(matrix):
        for x, dark in enumerate(row):
            if dark:
                painter.fillRect(x * cell, y * cell, cell, cell, QColor("black"))
    painter.end()
    return pix


class BridgeWindow(QMainWindow):
    def __init__(self, ctrl: pc_bridge.BridgeController, start_in_tray: bool = False) -> None:
        super().__init__()
        self.ctrl = ctrl
        self._force_quit = False
        self._tray_hint_shown = False
        self._qr_visible = True
        self._active_diff_url = ""
        self._latest_release_ver = ""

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
        self.btn_updates = self._nav_button("🔄   Updates", 3)
        self.btn_settings = self._nav_button("⚙   Settings", 4)
        for btn in (self.btn_overview, self.btn_devices, self.btn_folders, self.btn_updates, self.btn_settings):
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
        self.pages.addWidget(self._build_updates_page())
        self.pages.addWidget(self._build_settings_page())

        # Tray icon
        self.tray = QSystemTrayIcon(make_app_icon(0), self)
        self.tray.setToolTip(f"{pc_bridge.APP_NAME} — Running")
        tray_menu = QMenu()
        act_open = QAction("Open AnyVideo PC Bridge", self)
        act_open.triggered.connect(self._restore_window)
        self.act_tray_code = QAction("Hide QR Code", self)
        self.act_tray_code.triggered.connect(self._toggle_qr_visibility)
        self.act_tray_startup = QAction("Start on System Boot", self)
        self.act_tray_startup.setCheckable(True)
        self.act_tray_startup.setChecked(pc_bridge.is_startup_enabled())
        self.act_tray_startup.toggled.connect(self._on_startup_toggled)
        act_tray_update = QAction("Check for Updates", self)
        act_tray_update.triggered.connect(lambda: self._check_updates(quiet=False))
        act_quit = QAction("Quit Bridge", self)
        act_quit.triggered.connect(self._quit_completely)

        tray_menu.addAction(act_open)
        tray_menu.addSeparator()
        tray_menu.addAction(self.act_tray_code)
        tray_menu.addAction(self.act_tray_startup)
        tray_menu.addAction(act_tray_update)
        tray_menu.addSeparator()
        tray_menu.addAction(act_quit)
        self.tray.setContextMenu(tray_menu)
        self.tray.activated.connect(self._on_tray_activated)
        self.tray.show()

        self._update_checking = False
        self._bus = _SignalBus()
        self._bus.changed.connect(self.refresh_ui)
        self._bus.update_checked.connect(self._on_update_result)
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
        outer_lay = QVBoxLayout(page)
        outer_lay.setContentsMargins(0, 0, 0, 0)
        scroll = QScrollArea()
        scroll.setWidgetResizable(True)
        inner = QWidget()
        lay = QVBoxLayout(inner)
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

        # QR-Only Pairing Card (High-contrast QR visible by default + Hide/Show toggle + Auto-rotates on pair)
        qr_card, qr_lay = _card()
        q_top = QHBoxLayout()
        qt = QLabel("QR-ONLY PAIRING (SINGLE-USE 256-BIT SECRET)")
        qt.setObjectName("sectionTag")
        q_top.addWidget(qt, 1)
        self.toggle_qr_btn = QPushButton("Hide QR")
        self.toggle_qr_btn.clicked.connect(self._toggle_qr_visibility)
        new_qr_btn = QPushButton("New QR")
        new_qr_btn.clicked.connect(self._refresh_conn_code)
        q_top.addWidget(self.toggle_qr_btn)
        q_top.addWidget(new_qr_btn)
        qr_lay.addLayout(q_top)

        qr_body = QHBoxLayout()
        qr_body.setSpacing(18)
        self.qr_label = QLabel()
        self.qr_label.setAlignment(Qt.AlignmentFlag.AlignCenter)
        self.qr_label.setStyleSheet("background-color: #FFFFFF; border-radius: 12px; padding: 8px;")
        qr_body.addWidget(self.qr_label)

        qr_info = QVBoxLayout()
        qr_info.setSpacing(8)
        self.qr_status_lbl = QLabel("Scan this QR code with AnyVideo on your phone")
        self.qr_status_lbl.setFont(QFont("Segoe UI", 12, QFont.Weight.Bold))
        self.qr_status_lbl.setWordWrap(True)
        qr_hint = QLabel(
            "Works automatically over USB Cable, Same Wi-Fi, and Different Wi-Fi (Remote Tunnel).\n"
            "For security, each QR carries a single-use 256-bit secret and rotates automatically as soon as a phone pairs."
        )
        qr_hint.setObjectName("muted")
        qr_hint.setWordWrap(True)
        qr_info.addWidget(self.qr_status_lbl)
        qr_info.addWidget(qr_hint)
        qr_info.addStretch(1)
        qr_body.addLayout(qr_info, 1)
        qr_lay.addLayout(qr_body)
        self._qr_token = ""
        lay.addWidget(qr_card)

        # Easy Shared Access Switcher on Overview (Selected Folders vs Whole PC Access)
        acc_card, acc_lay = _card()
        at = QLabel("SHARED ACCESS MODE")
        at.setObjectName("sectionTag")
        acc_lay.addWidget(at)
        acc_row = QHBoxLayout()
        acc_row.setSpacing(8)
        self.ov_sel_btn = QPushButton("📁  Selected Folders (Default)")
        self.ov_all_btn = QPushButton("🖥  Whole PC Access")
        self.ov_sel_btn.clicked.connect(lambda: self._set_share_all(False))
        self.ov_all_btn.clicked.connect(lambda: self._set_share_all(True))
        acc_row.addWidget(self.ov_sel_btn)
        acc_row.addWidget(self.ov_all_btn)
        manage_btn = QPushButton("Manage Folders →")
        manage_btn.clicked.connect(lambda: self.pages.setCurrentIndex(2))
        acc_row.addWidget(manage_btn)
        acc_lay.addLayout(acc_row)
        self.ov_share_lbl = QLabel("")
        self.ov_share_lbl.setObjectName("muted")
        self.ov_share_lbl.setWordWrap(True)
        acc_lay.addWidget(self.ov_share_lbl)
        lay.addWidget(acc_card)

        # Unified 3-Mode Connection Card
        conn_card, conn_lay = _card()
        ch = QLabel("CONNECTION TRANSPORTS")
        ch.setObjectName("sectionTag")
        conn_lay.addWidget(ch)

        self.usb_row_title, self.usb_row_sub, self.usb_row_badge = self._mode_row(conn_lay, "🔌  1. USB Cable (ADB Bridge)")
        self.lan_row_title, self.lan_row_sub, self.lan_row_badge = self._mode_row(conn_lay, "📶  2. Same Wi-Fi (LAN)")
        self.diff_row_title, self.diff_row_sub, self.diff_row_badge, diff_lay = self._mode_row(
            conn_lay, "🌐  3. Different Wi-Fi (Mobile Data / Remote Tunnel)", return_layout=True
        )

        diff_actions = QHBoxLayout()
        diff_actions.setSpacing(8)
        self.tunnel_btn = QPushButton("Start Remote Tunnel")
        self.tunnel_btn.setObjectName("accent")
        self.tunnel_btn.clicked.connect(self._toggle_remote_tunnel)
        diff_actions.addWidget(self.tunnel_btn)
        diff_actions.addStretch(1)
        diff_lay.addLayout(diff_actions)
        conn_lay.addStretch(0)
        lay.addWidget(conn_card)

        lay.addStretch(1)
        scroll.setWidget(inner)
        outer_lay.addWidget(scroll)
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
        sw_lbl = QLabel("SHARED ACCESS LEVEL")
        sw_lbl.setObjectName("sectionTag")
        c_lay.addWidget(sw_lbl)

        sw_row = QHBoxLayout()
        sw_row.setSpacing(8)
        self.fol_sel_btn = QPushButton("📁  Selected Folders Only (Default)")
        self.fol_all_btn = QPushButton("🖥  Whole PC Access (All Drives)")
        self.fol_sel_btn.clicked.connect(lambda: self._set_share_all(False))
        self.fol_all_btn.clicked.connect(lambda: self._set_share_all(True))
        sw_row.addWidget(self.fol_sel_btn)
        sw_row.addWidget(self.fol_all_btn)
        c_lay.addLayout(sw_row)

        self.folder_mode_banner = QLabel("")
        self.folder_mode_banner.setObjectName("muted")
        self.folder_mode_banner.setWordWrap(True)
        c_lay.addWidget(self.folder_mode_banner)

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

    def _build_updates_page(self) -> QWidget:
        page = QWidget()
        lay = QVBoxLayout(page)
        lay.setContentsMargins(24, 22, 24, 22)
        lay.setSpacing(14)

        t = QLabel("Updates")
        t.setFont(QFont("Segoe UI", 18, QFont.Weight.Bold))
        s = QLabel("Check GitHub Releases for newer AnyVideo & PC Bridge builds.")
        s.setObjectName("muted")
        lay.addWidget(t)
        lay.addWidget(s)

        card, c_lay = _card()
        uh = QLabel("VERSION & AUTO-UPDATE")
        uh.setObjectName("sectionTag")
        c_lay.addWidget(uh)

        cur_lbl = QLabel(f"Installed Version: v{pc_bridge.VERSION}")
        cur_lbl.setFont(QFont("Segoe UI", 12, QFont.Weight.Bold))
        c_lay.addWidget(cur_lbl)

        self.upd_status_lbl = QLabel("Status: Click Check for Updates to query GitHub.")
        self.upd_status_lbl.setObjectName("muted")
        self.upd_status_lbl.setWordWrap(True)
        c_lay.addWidget(self.upd_status_lbl)

        btn_row = QHBoxLayout()
        btn_row.setSpacing(8)
        self.upd_check_btn = QPushButton("Check for Updates")
        self.upd_check_btn.setObjectName("accent")
        self.upd_check_btn.clicked.connect(self._check_updates)
        self.upd_open_btn = QPushButton("Open Download Page")
        self.upd_open_btn.clicked.connect(lambda: webbrowser.open(pc_bridge.RELEASES_PAGE))
        btn_row.addWidget(self.upd_check_btn)
        btn_row.addWidget(self.upd_open_btn)
        btn_row.addStretch(1)
        c_lay.addLayout(btn_row)

        self.upd_auto_cb = QCheckBox("Auto-Update: check GitHub for a new release when PC Bridge starts")
        self.upd_auto_cb.setChecked(pc_bridge.CONFIG.auto_update_check)
        self.upd_auto_cb.toggled.connect(self._on_update_toggled)
        c_lay.addWidget(self.upd_auto_cb)

        lay.addWidget(card)
        lay.addStretch(1)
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

        self.auto_tunnel_cb = QCheckBox("Auto-start Different Wi-Fi Remote Tunnel when PC Bridge launches")
        self.auto_tunnel_cb.setChecked(pc_bridge.CONFIG.auto_tunnel)
        self.auto_tunnel_cb.toggled.connect(self._on_auto_tunnel_toggled)
        c_lay.addWidget(self.auto_tunnel_cb)

        self.update_cb = QCheckBox("Check GitHub for a new version when PC Bridge starts")
        self.update_cb.setChecked(pc_bridge.CONFIG.auto_update_check)
        self.update_cb.toggled.connect(self._on_update_toggled)
        c_lay.addWidget(self.update_cb)
        self.update_btn = QPushButton("Check for Updates")
        self.update_btn.clicked.connect(self._check_updates)
        c_lay.addWidget(self.update_btn)
        if pc_bridge.CONFIG.auto_update_check:
            QTimer.singleShot(3000, lambda: self._check_updates(quiet=True))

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

    def _toggle_qr_visibility(self) -> None:
        self._qr_visible = not self._qr_visible
        self.refresh_ui()

    def _set_share_all(self, allow_all: bool) -> None:
        pc_bridge.CONFIG.set_share_all(allow_all)
        self._reload_folders()
        self.refresh_ui()

    def _reload_folders(self) -> None:
        self.folder_list.clear()
        with pc_bridge.CONFIG.lock:
            share_all = pc_bridge.CONFIG.share_all
            folders = list(pc_bridge.CONFIG.shared_folders)
        if share_all:
            it = QListWidgetItem("Whole PC shared (all local drives & user folders)")
            it.setFlags(Qt.ItemFlag.NoItemFlags)
            self.folder_list.addItem(it)
            self.folder_mode_banner.setText("Whole PC Access is ACTIVE — all drives and user folders are visible to paired phones.")
        else:
            for f in folders:
                self.folder_list.addItem(QListWidgetItem(f))
            self.folder_mode_banner.setText("Selected Folders mode (default) — only the folders listed below are shared.")
        self.add_folder_btn.setEnabled(not share_all)
        self.rem_folder_btn.setEnabled(not share_all)
        for btn_sel, btn_all in ((self.ov_sel_btn, self.ov_all_btn), (self.fol_sel_btn, self.fol_all_btn)):
            btn_sel.setObjectName("accent" if not share_all else "")
            btn_all.setObjectName("accent" if share_all else "")
            btn_sel.style().polish(btn_sel)
            btn_all.style().polish(btn_all)
        if hasattr(self, "ov_share_lbl"):
            if share_all:
                self.ov_share_lbl.setText("Active: Whole PC Access (all local drives)")
            else:
                names = ", ".join(os.path.basename(f.rstrip("\\/")) or f for f in folders) or "None"
                self.ov_share_lbl.setText(f"Active: Selected Folders only ({names})")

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

    def _on_update_toggled(self, checked: bool) -> None:
        with pc_bridge.CONFIG.lock:
            pc_bridge.CONFIG.auto_update_check = bool(checked)
            pc_bridge.CONFIG.save_locked()
        for w in (self.update_cb, getattr(self, "upd_auto_cb", None)):
            if w is not None and w.isChecked() != bool(checked):
                w.blockSignals(True)
                w.setChecked(bool(checked))
                w.blockSignals(False)

    def _check_updates(self, _clicked: bool = False, quiet: bool = False) -> None:
        if self._update_checking:
            return
        self._update_checking = True
        if hasattr(self, "upd_status_lbl"):
            self.upd_status_lbl.setText("Status: Checking GitHub Releases…")
        if not quiet:
            for btn in (getattr(self, "update_btn", None), getattr(self, "upd_check_btn", None)):
                if btn is not None:
                    btn.setEnabled(False)
                    btn.setText("Checking…")

        def worker() -> None:
            try:
                latest = pc_bridge.newer_release() or ""
                self._bus.update_checked.emit(latest, "", quiet)
            except Exception as e:
                self._bus.update_checked.emit("", str(e), quiet)

        threading.Thread(target=worker, daemon=True).start()

    def _on_update_result(self, latest: str, err: str, quiet: bool) -> None:
        self._update_checking = False
        for btn in (getattr(self, "update_btn", None), getattr(self, "upd_check_btn", None)):
            if btn is not None:
                btn.setEnabled(True)
                btn.setText("Check for Updates")
        if err:
            if hasattr(self, "upd_status_lbl"):
                self.upd_status_lbl.setText("Status: Could not reach GitHub Releases.")
            if not quiet:
                QMessageBox.information(self, pc_bridge.APP_NAME, "Could not check GitHub for updates.")
            return
        if latest:
            self._latest_release_ver = latest
            if hasattr(self, "btn_updates"):
                self.btn_updates.setText(f"🔄   Updates (v{latest}!)")
            if hasattr(self, "upd_status_lbl"):
                self.upd_status_lbl.setText(f"Status: New version v{latest} is available (installed: v{pc_bridge.VERSION}).")
            text = f"AnyVideo v{latest} is available (installed: v{pc_bridge.VERSION}). Open the download page?"
            if QMessageBox.question(self, pc_bridge.APP_NAME, text) == QMessageBox.StandardButton.Yes:
                webbrowser.open(pc_bridge.RELEASES_PAGE)
        else:
            if hasattr(self, "upd_status_lbl"):
                self.upd_status_lbl.setText(f"Status: Up to date (v{pc_bridge.VERSION} is the latest release).")
            if not quiet:
                QMessageBox.information(
                    self,
                    pc_bridge.APP_NAME,
                    f"You have the latest version (v{pc_bridge.VERSION}).",
                )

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
        pc_bridge.rotate_pair_secret()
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
        if self._qr_visible:
            self.toggle_qr_btn.setText("Hide QR")
            self.act_tray_code.setText("Hide QR Code")
            token = pc_bridge.pairing_token()
            if token != self._qr_token:
                self._qr_token = token
                self.qr_label.setPixmap(_qr_pixmap(token))
            self.qr_label.setVisible(True)
            with pc_bridge._TUNNEL_LOCK:
                _t_state = pc_bridge.TUNNEL_STATUS.get("state", "stopped")
                _t_url = pc_bridge.TUNNEL_STATUS.get("url", "").strip()
            if _t_state == "running" and _t_url:
                self.qr_status_lbl.setText("Scan QR — includes USB, Same Wi-Fi & HTTPS Remote Tunnel")
            elif _t_state in ("starting", "downloading"):
                self.qr_status_lbl.setText("Remote Tunnel starting… QR will update automatically when ready")
            elif pc_bridge.tailscale_ips():
                self.qr_status_lbl.setText("Scan QR — includes USB, Same Wi-Fi & Tailscale")
            else:
                self.qr_status_lbl.setText("Scan QR (USB / Same Wi-Fi) — click Start Remote Tunnel below for Different Wi-Fi")
        else:
            self.toggle_qr_btn.setText("Show QR")
            self.act_tray_code.setText("Show QR Code")
            self.qr_label.setVisible(False)
            self.qr_status_lbl.setText("QR code hidden — click Show QR when ready to pair")

        devices = pc_bridge.connected_devices_snapshot()
        with pc_bridge.CONFIG.lock:
            blocked = list(pc_bridge.CONFIG.blocked_devices)
        with pc_bridge.RUNTIME_LOCK:
            usbs = list(pc_bridge.USB_SERIALS)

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
            self.usb_row_sub.setText(f"ADB tunnel active ({', '.join(usbs)}) — scan the QR code on Android")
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

        # Mode 3: Different network (Remote Tunnel / Tailscale)
        with pc_bridge._TUNNEL_LOCK:
            tun = dict(pc_bridge.TUNNEL_STATUS)
        ts = pc_bridge.tailscale_ips()
        tun_state = tun.get("state", "stopped")
        online = tun_state == "running" and bool(tun.get("url"))
        self._active_diff_url = tun.get("url", "") if online else (f"http://{ts[0]}:{self.ctrl.port}" if ts else "")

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

        if self._active_diff_url:
            self.diff_row_badge.setText("Ready")
            self.diff_row_badge.setObjectName("badgeOk")
            self.diff_row_sub.setText(("Encrypted HTTPS tunnel online" if online else "Tailscale ready") + f" ({self._active_diff_url}) — embedded in QR code above.")
        elif tun_state == "downloading":
            self.diff_row_badge.setText("Downloading")
            self.diff_row_badge.setObjectName("badgePurple")
            self.diff_row_sub.setText(tun.get("detail") or "Downloading Cloudflare Quick Tunnel helper…")
        elif tun_state == "starting":
            self.diff_row_badge.setText("Starting")
            self.diff_row_badge.setObjectName("badgePurple")
            self.diff_row_sub.setText(tun.get("detail") or "Starting Remote Tunnel… QR refreshes automatically when ready.")
        elif tun_state == "error":
            self.diff_row_badge.setText("Error")
            self.diff_row_badge.setObjectName("badgeMuted")
            self.diff_row_sub.setText(tun.get("detail") or "Remote Tunnel failed to start — click Start Remote Tunnel to retry.")
        else:
            self.diff_row_badge.setText("Off")
            self.diff_row_badge.setObjectName("badgeMuted")
            auto_hint = " (auto-start is OFF in Settings)" if not pc_bridge.CONFIG.auto_tunnel else ""
            self.diff_row_sub.setText(
                f"Remote Tunnel is off{auto_hint}. Click Start Remote Tunnel for Different Wi-Fi / Mobile Data — QR updates automatically once Ready."
            )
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

    ctrl = pc_bridge.BridgeController(host=args.host, port=args.port, pair_required=True)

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
