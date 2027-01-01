#!/usr/bin/env python3
"""AnyVideo PC Bridge core server & unified connection manager (Windows & Linux).

Features:
- Byte-Range streaming for instant seeking in large 4K Remuxes
- Two-way file operations on user-selected folders (or Full PC when toggled)
- Unified 3-mode connectivity:
  1. USB (automatic `adb reverse tcp:8765 tcp:8765`)
  2. Same Wi-Fi (LAN UDP discovery + direct HTTP)
  3. Different Wi-Fi (pure-Python UPnP IGD router port-forwarding + Tailscale/WAN endpoint)
- Per-device real-time session tracking with Disconnect and persistent Block / Unblock
- QR-only 256-bit single-use secret pairing (no clipboard auto-copy, 5-attempt/10-min rate-limit lockout)
- OS Login Auto-Start registration (Windows HKCU\\Run + Linux XDG autostart)
"""

from __future__ import annotations

import argparse
import base64
import ctypes
import hashlib
import hmac
import ipaddress
import json
import mimetypes
import os
import platform
import re
import secrets
import select
import shutil
import socket
import stat
import string
import struct
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, quote, urljoin, urlparse

VERSION = "1.4"
APP_NAME = "AnyVideo PC Bridge"
DEFAULT_PORT = 8765
DISCOVERY_PORT = 8766
STREAM_CHUNK = 1024 * 1024  # 1 MiB chunks for lower syscall/latency overhead

VIDEO_EXTS = {
    ".mkv", ".mp4", ".m4v", ".mov", ".avi", ".webm", ".ts", ".m2ts",
    ".mts", ".flv", ".wmv", ".mpg", ".mpeg", ".3gp", ".ogv", ".vob",
}
AUDIO_EXTS = {
    ".mp3", ".flac", ".m4a", ".aac", ".opus", ".ogg", ".wav", ".wma",
    ".mka", ".ac3", ".eac3", ".ec3", ".alac",
}

mimetypes.add_type("video/x-matroska", ".mkv")
mimetypes.add_type("audio/x-matroska", ".mka")
mimetypes.add_type("audio/flac", ".flac")
mimetypes.add_type("audio/opus", ".opus")
mimetypes.add_type("audio/ac3", ".ac3")
mimetypes.add_type("audio/eac3", ".eac3")
mimetypes.add_type("audio/eac3", ".ec3")
mimetypes.add_type("video/mp2t", ".m2ts")
mimetypes.add_type("video/mp2t", ".mts")
mimetypes.add_type("video/mp2t", ".ts")
mimetypes.add_type("application/x-subrip", ".srt")
mimetypes.add_type("text/x-ssa", ".ass")
mimetypes.add_type("text/x-ssa", ".ssa")


def config_dir() -> Path:
    if os.name == "nt":
        base = os.environ.get("APPDATA") or str(Path.home() / "AppData" / "Roaming")
        d = Path(base) / "AnyVideoPCBridge"
    else:
        xdg = os.environ.get("XDG_CONFIG_HOME") or str(Path.home() / ".config")
        d = Path(xdg) / "anyvideo-pc-bridge"
    d.mkdir(parents=True, exist_ok=True)
    return d


def config_file() -> Path:
    return config_dir() / "config.json"


def pid_file() -> Path:
    return config_dir() / "bridge.pid"


def _same_path(a: str, b: str) -> bool:
    return os.path.normcase(os.path.realpath(a)) == os.path.normcase(os.path.realpath(b))


def default_shared_folders() -> list[str]:
    """Only media folders by default. Never the home folder or a whole drive."""
    home = Path.home()
    out: list[str] = []
    for p in (home / "Videos", home / "Movies", home / "Music"):
        if p.is_dir():
            rp = str(p.resolve())
            if not any(_same_path(x, rp) for x in out):
                out.append(rp)
    return out


class BridgeConfig:
    def __init__(self) -> None:
        self.lock = threading.RLock()
        self.pc_id: str = secrets.token_hex(12)
        self.pair_required: bool = True
        self.share_all: bool = False
        self.share_mode_explicit: bool = False
        self.shared_folders: list[str] = default_shared_folders()
        self.port: int = DEFAULT_PORT
        self.auto_start: bool = False
        self.auto_tunnel: bool = False
        self.auto_update_check: bool = False
        self.blocked_devices: list[dict] = []  # [{id, name, ip, blocked_at}]
        self.load()

    def load(self) -> None:
        p = config_file()
        with self.lock:
            if p.is_file():
                try:
                    data = json.loads(p.read_text(encoding="utf-8"))
                    pc_id = str(data.get("pc_id", "")).strip()
                    if pc_id:
                        self.pc_id = pc_id
                    self.share_mode_explicit = bool(data.get("share_mode_explicit", False))
                    if "share_all" in data:
                        self.share_all = bool(data["share_all"]) if self.share_mode_explicit else False
                    if "auto_start" in data:
                        self.auto_start = bool(data["auto_start"])
                    self.auto_update_check = bool(data.get("auto_update_check", False))
                    if "auto_tunnel" in data:
                        self.auto_tunnel = bool(data["auto_tunnel"])
                    if isinstance(data.get("shared_folders"), list):
                        valid = []
                        for f in data["shared_folders"]:
                            if isinstance(f, str) and os.path.isdir(f):
                                norm = os.path.abspath(f)
                                if norm not in valid:
                                    valid.append(norm)
                        self.shared_folders = valid
                    if isinstance(data.get("port"), int) and 1 <= data["port"] <= 65535:
                        self.port = data["port"]
                    if isinstance(data.get("blocked_devices"), list):
                        cleaned = []
                        for item in data["blocked_devices"]:
                            if isinstance(item, dict) and (item.get("id") or item.get("ip")):
                                cleaned.append({
                                    "id": str(item.get("id", "")),
                                    "name": str(item.get("name", "Unknown device")),
                                    "ip": str(item.get("ip", "")),
                                    "blocked_at": str(item.get("blocked_at", "")),
                                })
                        self.blocked_devices = cleaned
                    if int(data.get("security_version", 0) or 0) < 2:
                        # Older versions shared the whole PC and opened it to the internet.
                        self.share_all = False
                        self.share_mode_explicit = False
                        self.shared_folders = default_shared_folders()
                        self.auto_tunnel = False
                except Exception:
                    pass
            self.save_locked()

    def save_locked(self) -> None:
        try:
            payload = {
                "security_version": 2,
                "pc_id": self.pc_id,
                "share_all": self.share_all,
                "share_mode_explicit": self.share_mode_explicit,
                "shared_folders": self.shared_folders,
                "port": self.port,
                "auto_start": self.auto_start,
                "auto_tunnel": self.auto_tunnel,
                "auto_update_check": self.auto_update_check,
                "blocked_devices": self.blocked_devices,
            }
            cf = config_file()
            cf.write_text(json.dumps(payload, indent=2), encoding="utf-8")
            if os.name != "nt":
                try:
                    os.chmod(cf, 0o600)
                except OSError:
                    pass
        except OSError:
            pass

    def set_share_all(self, allow_all: bool, explicit: bool = True) -> None:
        with self.lock:
            self.share_all = bool(allow_all)
            if explicit:
                self.share_mode_explicit = True
            self.save_locked()
        invalidate_list_cache()

    def set_auto_tunnel(self, enabled: bool) -> None:
        with self.lock:
            self.auto_tunnel = bool(enabled)
            self.save_locked()

    def add_folder(self, folder: str) -> bool:
        if not folder or not os.path.isdir(folder):
            return False
        norm = os.path.abspath(folder)
        with self.lock:
            if not any(_same_path(existing, norm) for existing in self.shared_folders):
                self.shared_folders.append(norm)
                self.save_locked()
            invalidate_list_cache()
            return True

    def remove_folder(self, folder: str) -> bool:
        norm = os.path.abspath(folder)
        with self.lock:
            before = len(self.shared_folders)
            self.shared_folders = [f for f in self.shared_folders if not _same_path(f, norm)]
            if len(self.shared_folders) != before:
                self.save_locked()
                invalidate_list_cache()
                return True
            return False

    def is_blocked(self, device_id: str, ip: str) -> bool:
        with self.lock:
            for item in self.blocked_devices:
                if device_id and item.get("id") == device_id:
                    return True
                if not device_id and ip and item.get("ip") == ip:
                    return True
            return False

    def block_device(self, device_id: str, name: str, ip: str) -> None:
        with self.lock:
            for item in self.blocked_devices:
                if (device_id and item.get("id") == device_id) or (not device_id and ip and item.get("ip") == ip):
                    item["name"] = name or item.get("name", "Device")
                    if ip:
                        item["ip"] = ip
                    self.save_locked()
                    return
            self.blocked_devices.append({
                "id": device_id,
                "name": name or "Android Device",
                "ip": ip,
                "blocked_at": time.strftime("%Y-%m-%d %H:%M"),
            })
            self.save_locked()

    def unblock_device(self, key: str) -> bool:
        with self.lock:
            before = len(self.blocked_devices)
            self.blocked_devices = [
                item for item in self.blocked_devices
                if item.get("id") != key and item.get("ip") != key
            ]
            if len(self.blocked_devices) != before:
                self.save_locked()
                return True
            return False


CONFIG = BridgeConfig()

# Runtime state shared between server threads and GUI
RUNTIME_LOCK = threading.RLock()
USB_SERIALS: list[str] = []
# device_key -> dict(id, name, ip, mode, token, authenticated, revoked, first_seen, last_seen)
SESSIONS: dict[str, dict] = {}
ACTIVE_STREAM_SOCKETS: dict[str, set[socket.socket]] = {}
ACTIVE_PRESENCE: dict[str, str] = {}
TUNNEL_STATUS: dict[str, str] = {"state": "stopped", "url": "", "detail": "", "bin": ""}
_TUNNEL_LOCK = threading.RLock()
_TUNNEL_PROC: subprocess.Popen | None = None
ON_STATE_CHANGE = None


def _notify_state_change() -> None:
    cb = ON_STATE_CHANGE
    if cb is not None:
        try:
            cb()
        except Exception:
            pass


def is_path_allowed(target: str) -> bool:
    if not target or "\x00" in target:
        return False
    if target.replace("/", "\\").startswith("\\\\"):
        return False  # network (UNC) paths are never served
    try:
        real_target = os.path.normcase(os.path.realpath(os.path.abspath(target)))
    except OSError:
        return False
    with CONFIG.lock:
        if CONFIG.share_all:
            return True
        for root in CONFIG.shared_folders:
            try:
                real_root = os.path.normcase(os.path.realpath(os.path.abspath(root)))
                if os.path.commonpath([real_target, real_root]) == real_root:
                    return True
            except (ValueError, OSError):
                continue
    return False


LIST_CACHE_LOCK = threading.Lock()
LIST_CACHE: dict[str, tuple] = {}
ROOTS_CACHE: dict[str, tuple] = {}
RUNTIME_INSTANCE_ID: str = secrets.token_hex(8)


def invalidate_list_cache(path: str | None = None) -> None:
    with LIST_CACHE_LOCK:
        if path is None:
            LIST_CACHE.clear()
            ROOTS_CACHE.clear()
            return
        ap = os.path.normcase(os.path.abspath(path))
        parent = os.path.normcase(os.path.dirname(ap))
        for k in list(LIST_CACHE.keys()):
            kn = os.path.normcase(k)
            if kn == ap or kn == parent:
                LIST_CACHE.pop(k, None)


def _is_link(entry: os.DirEntry) -> bool:
    """Symlink or Windows junction: only these can point outside a shared folder."""
    try:
        if entry.is_symlink():
            return True
        return bool(getattr(entry.stat(follow_symlinks=False), "st_file_attributes", 0) & 0x400)
    except OSError:
        return True


RELEASES_API = "https://api.github.com/repos/Marcus107Coder/AnyVideo/releases/latest"
RELEASES_PAGE = "https://github.com/Marcus107Coder/AnyVideo/releases/latest"


def newer_release() -> str:
    """Version string of a newer GitHub release, or "" if this one is current."""
    req = urllib.request.Request(RELEASES_API, headers={"User-Agent": "AnyVideo-PC-Bridge"})
    with urllib.request.urlopen(req, timeout=8) as resp:
        tag = str(json.loads(resp.read().decode("utf-8")).get("tag_name", "")).lstrip("vV")

    def parts(v: str) -> tuple:
        return tuple(int(x) for x in v.split(".") if x.isdigit())

    return tag if parts(tag) > parts(VERSION) else ""


def is_safe_name(name: str) -> bool:
    if not name or name in (".", "..") or any(ord(c) < 32 for c in name):
        return False
    bad = '/\\:*?"<>|' if os.name == "nt" else "/"
    return not any(c in bad for c in name)


def is_safe_delete_target(target: str) -> bool:
    norm = os.path.normcase(os.path.realpath(os.path.abspath(target)))
    home = os.path.normcase(os.path.realpath(os.path.abspath(str(Path.home()))))
    if norm == home:
        return False
    drive, rest = os.path.splitdrive(norm)
    if rest in ("", "\\", "/"):
        return False
    with CONFIG.lock:
        for root in CONFIG.shared_folders:
            if norm == os.path.normcase(os.path.realpath(os.path.abspath(root))):
                return False
    return True


def find_adb() -> str | None:
    candidates = [
        str(Path(__file__).resolve().parent / ("adb.exe" if os.name == "nt" else "adb")),
        "adb",
    ]
    if os.name == "nt":
        candidates.extend([
            r"C:\platform-tools\adb.exe",
            os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"),
        ])
    else:
        candidates.extend([
            os.path.expanduser("~/Android/Sdk/platform-tools/adb"),
            "/usr/bin/adb",
            "/usr/local/bin/adb",
        ])
    for candidate in candidates:
        if os.path.isabs(candidate):
            if os.path.isfile(candidate):
                return candidate
        else:
            found = shutil.which(candidate)
            if found:
                return found
    return None


def _is_drive_root(path: str) -> bool:
    if os.name == "nt":
        drive, rest = os.path.splitdrive(os.path.abspath(path))
        return bool(drive) and rest in ("", "\\", "/")
    return os.path.abspath(path) == "/"


def list_drives() -> list[dict]:
    with CONFIG.lock:
        share_all = CONFIG.share_all
        folders = list(CONFIG.shared_folders)
    drives: list[dict] = []
    if not share_all:
        for folder in folders:
            if _is_drive_root(folder) and os.path.isdir(folder):
                try:
                    usage = shutil.disk_usage(folder)
                    drives.append({
                        "name": folder,
                        "path": folder,
                        "free": usage.free,
                        "total": usage.total,
                        "kind": "drive",
                    })
                except OSError:
                    continue
        return drives

    if os.name == "nt":
        bitmask = ctypes.windll.kernel32.GetLogicalDrives()
        for i, letter in enumerate(string.ascii_uppercase):
            if bitmask & (1 << i):
                root = f"{letter}:\\"
                try:
                    usage = shutil.disk_usage(root)
                    drives.append({
                        "name": f"Local Disk ({letter}:)",
                        "path": root,
                        "free": usage.free,
                        "total": usage.total,
                        "kind": "drive",
                    })
                except OSError:
                    continue
    else:
        for mp in ("/", os.path.expanduser("~"), "/media", "/mnt"):
            if os.path.isdir(mp):
                try:
                    usage = shutil.disk_usage(mp)
                    label = "Root (/)" if mp == "/" else mp
                    drives.append({
                        "name": label,
                        "path": mp,
                        "free": usage.free,
                        "total": usage.total,
                        "kind": "drive",
                    })
                except OSError:
                    continue
    return drives


def list_quick_folders() -> list[dict]:
    with CONFIG.lock:
        share_all = CONFIG.share_all
        folders = list(CONFIG.shared_folders)
    out: list[dict] = []
    if not share_all:
        for folder in folders:
            if os.path.isdir(folder) and not _is_drive_root(folder):
                name = os.path.basename(folder.rstrip("\\/")) or folder
                out.append({"name": name, "path": folder, "kind": "shortcut"})
        return out

    home = Path.home()
    candidates = [
        ("Downloads", home / "Downloads"),
        ("Videos", home / "Videos"),
        ("Desktop", home / "Desktop"),
        ("Documents", home / "Documents"),
        ("Music", home / "Music"),
        ("Pictures", home / "Pictures"),
        ("Desktop (OneDrive)", home / "OneDrive" / "Desktop"),
        ("Documents (OneDrive)", home / "OneDrive" / "Documents"),
        ("Pictures (OneDrive)", home / "OneDrive" / "Pictures"),
        ("Home Folder", home),
    ]
    seen: list[str] = []
    for label, p in candidates:
        if p.is_dir():
            rp = str(p.resolve())
            if not any(_same_path(x, rp) for x in seen):
                seen.append(rp)
                out.append({"name": label, "path": str(p), "kind": "shortcut"})
    return out


def is_video_file(name: str) -> bool:
    return os.path.splitext(name)[1].lower() in VIDEO_EXTS


def is_audio_file(name: str) -> bool:
    return os.path.splitext(name)[1].lower() in AUDIO_EXTS


def send_json(handler: BaseHTTPRequestHandler, status: int, payload: dict, close: bool = False) -> None:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req_conn = (handler.headers.get("Connection") or "").lower()
    keep_alive = (not close) and handler.request_version == "HTTP/1.1" and ("close" not in req_conn)
    handler.close_connection = not keep_alive
    handler.send_response(status)
    handler.send_header("Connection", "keep-alive" if keep_alive else "close")
    if keep_alive:
        handler.send_header("Keep-Alive", "timeout=60, max=200")
    handler.send_header("Content-Type", "application/json; charset=utf-8")
    handler.send_header("Content-Length", str(len(data)))
    handler.send_header("Cache-Control", "no-store")
    handler.end_headers()
    handler.wfile.write(data)


class FastHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = os.name != "nt"

    def server_bind(self) -> None:
        if os.name == "nt" and hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            try:
                self.socket.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
            except OSError:
                pass
        super().server_bind()
        self.socket.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)

    def handle_error(self, request, client_address) -> None:
        exc = sys.exc_info()[1]
        if isinstance(exc, (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, TimeoutError)):
            return
        super().handle_error(request, client_address)


def _all_ipv4_addrs() -> list[str]:
    ips: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and not ip.startswith("169.254.") and ip not in ips:
                ips.append(ip)
    except OSError:
        pass
    try:
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        s.connect(("8.8.8.8", 80))
        ip = s.getsockname()[0]
        s.close()
        if ip and not ip.startswith("127.") and ip not in ips:
            ips.insert(0, ip)
    except OSError:
        pass
    if os.name != "nt":
        try:
            proc = subprocess.run(["ip", "-4", "-o", "addr", "show", "up"], capture_output=True, text=True, timeout=2)
            for line in proc.stdout.splitlines():
                for tok in line.split():
                    if "/" in tok and tok.count(".") == 3:
                        ip = tok.split("/", 1)[0]
                        if not ip.startswith("127.") and not ip.startswith("169.254.") and ip not in ips:
                            ips.append(ip)
        except Exception:
            pass
    return ips


def tailscale_ips() -> list[str]:
    out = []
    for ip in _all_ipv4_addrs():
        parts = ip.split(".")
        if len(parts) == 4 and parts[0] == "100":
            try:
                if 64 <= int(parts[1]) <= 127:
                    out.append(ip)
            except ValueError:
                pass
    return out


def local_lan_ips() -> list[str]:
    ts = set(tailscale_ips())
    return [ip for ip in _all_ipv4_addrs() if ip not in ts]


def primary_lan_ip() -> str:
    lan = local_lan_ips()
    return lan[0] if lan else ""


def classify_connection_mode(ip: str) -> str:
    clean = (ip or "").strip()
    if clean in ("127.0.0.1", "::1", "::ffff:127.0.0.1"):
        return "USB"
    try:
        addr = ipaddress.ip_address(clean.removeprefix("::ffff:"))
        if addr.is_loopback:
            return "USB"
        if addr in ipaddress.ip_network("100.64.0.0/10"):
            return "Different Wi-Fi"
        if addr.is_private:
            # Check if client shares a /24 prefix with any local LAN interface
            for local in local_lan_ips():
                if local.rsplit(".", 1)[0] == str(addr).rsplit(".", 1)[0]:
                    return "Same Wi-Fi"
            return "Different Wi-Fi"
        return "Different Wi-Fi"
    except ValueError:
        return "Same Wi-Fi"


# ---------------------------------------------------------------------------
# Pure-Python UPnP IGD Port Mapping (Different Wi-Fi direct WAN connectivity)
# ---------------------------------------------------------------------------

def _ssdp_find_igd(timeout: float = 2.0) -> tuple[str, str] | None:
    """Returns (control_url, service_type) of WANIPConnection / WANPPPConnection if router exposes UPnP IGD."""
    msg = (
        "M-SEARCH * HTTP/1.1\r\n"
        "HOST: 239.255.255.250:1900\r\n"
        "MAN: \"ssdp:discover\"\r\n"
        "MX: 1\r\n"
        "ST: urn:schemas-upnp-org:service:WANIPConnection:1\r\n\r\n"
    ).encode("ascii")
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    sock.settimeout(timeout)
    try:
        sock.sendto(msg, ("239.255.255.250", 1900))
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            try:
                data, _ = sock.recvfrom(4096)
            except socket.timeout:
                break
            text = data.decode("utf-8", "replace")
            m = re.search(r"(?im)^LOCATION:\s*(\S+)", text)
            if not m:
                continue
            loc = m.group(1).strip()
            try:
                with urllib.request.urlopen(loc, timeout=2.0) as resp:
                    xml = resp.read().decode("utf-8", "replace")
                for svc in (
                    "urn:schemas-upnp-org:service:WANIPConnection:1",
                    "urn:schemas-upnp-org:service:WANIPConnection:2",
                    "urn:schemas-upnp-org:service:WANPPPConnection:1",
                ):
                    idx = xml.find(svc)
                    if idx < 0:
                        continue
                    tail = xml[idx:idx + 1200]
                    cm = re.search(r"<controlURL>([^<]+)</controlURL>", tail)
                    if cm:
                        ctrl_url = urljoin(loc, cm.group(1).strip())
                        return ctrl_url, svc
            except Exception:
                continue
    except OSError:
        return None
    finally:
        sock.close()
    return None


def _upnp_soap(ctrl_url: str, svc: str, action: str, inner_xml: str) -> str:
    body = (
        '<?xml version="1.0"?>'
        '<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" '
        's:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/">'
        f'<s:Body><u:{action} xmlns:u="{svc}">{inner_xml}</u:{action}></s:Body></s:Envelope>'
    ).encode("utf-8")
    req = urllib.request.Request(
        ctrl_url,
        data=body,
        method="POST",
        headers={
            "Content-Type": 'text/xml; charset="utf-8"',
            "SOAPAction": f'"{svc}#{action}"',
        },
    )
    with urllib.request.urlopen(req, timeout=3.0) as resp:
        return resp.read().decode("utf-8", "replace")


def remove_old_upnp_mapping(port: int) -> None:
    """Delete the router port forward that versions up to 1.2 created."""
    try:
        found = _ssdp_find_igd()
        if found:
            _upnp_soap(
                found[0],
                found[1],
                "DeletePortMapping",
                "<NewRemoteHost></NewRemoteHost>"
                f"<NewExternalPort>{port}</NewExternalPort>"
                "<NewProtocol>TCP</NewProtocol>",
            )
    except Exception:
        pass


# ---------------------------------------------------------------------------
# Discovery, Rate Limiting, Sessions & Device Control
# ---------------------------------------------------------------------------

def udp_discovery_loop(port: int, lan_enabled: bool, stop_event: threading.Event) -> None:
    if not lan_enabled:
        return
    try:
        sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind(("0.0.0.0", DISCOVERY_PORT))
        sock.settimeout(1.0)
    except OSError:
        return
    try:
        while not stop_event.is_set():
            try:
                data, addr = sock.recvfrom(256)
            except socket.timeout:
                continue
            except OSError:
                break
            if data.strip() == b"ANYVIDEO_DISCOVER":
                payload = json.dumps({
                    "host": socket.gethostname(),
                    "pcId": CONFIG.pc_id,
                    "instanceId": RUNTIME_INSTANCE_ID,
                    "port": port,
                    "ips": local_lan_ips(),
                    "version": VERSION,
                    "pairRequired": CONFIG.pair_required,
                }).encode("utf-8")
                try:
                    sock.sendto(payload, addr)
                except OSError:
                    pass
    finally:
        sock.close()


STRIKES: dict[str, list] = {}
STRIKE_LOCK = threading.Lock()


def check_secret(client: str, provided: str) -> int:
    """0 = correct, 1 = wrong or missing, 2 = locked out. Counts distinct wrong QR secrets."""
    expected = PAIR_SECRET
    with STRIKE_LOCK:
        now = time.monotonic()
        mine = STRIKES.setdefault(client, [set(), now, 0.0])
        total = STRIKES.setdefault("*", [set(), now, 0.0])
        if mine[2] > now or total[2] > now:
            return 2
        if provided and hmac.compare_digest(provided.encode(), expected.encode()):
            return 0
        if not provided:
            return 1
        for entry, item, limit in ((mine, provided[:24], 5), (total, client + "|" + provided[:24], 30)):
            if now - entry[1] > 600:
                entry[0].clear()
                entry[1] = now
            entry[0].add(item)
            if len(entry[0]) >= limit:
                entry[2] = now + 600
                entry[0].clear()
        return 1


def _register_stream_sock(dev_id: str, sock: socket.socket) -> None:
    if not dev_id:
        return
    with RUNTIME_LOCK:
        ACTIVE_STREAM_SOCKETS.setdefault(dev_id, set()).add(sock)


def _unregister_stream_sock(dev_id: str, sock: socket.socket) -> None:
    if not dev_id:
        return
    with RUNTIME_LOCK:
        bucket = ACTIVE_STREAM_SOCKETS.get(dev_id)
        if bucket is not None:
            bucket.discard(sock)
            if not bucket:
                ACTIVE_STREAM_SOCKETS.pop(dev_id, None)


def _close_device_sockets(dev_id: str) -> None:
    if not dev_id:
        return
    with RUNTIME_LOCK:
        socks = list(ACTIVE_STREAM_SOCKETS.pop(dev_id, set()))
        ACTIVE_PRESENCE.pop(dev_id, None)
    for sock in socks:
        try:
            sock.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            sock.close()
        except OSError:
            pass


def _is_session_active(dev_id: str) -> bool:
    if not CONFIG.pair_required:
        return not CONFIG.is_blocked(dev_id, "")
    with RUNTIME_LOCK:
        sess = SESSIONS.get(dev_id)
        return bool(sess and sess.get("authenticated") and not sess.get("revoked"))


def connected_devices_snapshot(stale_seconds: float = 45.0) -> list[dict]:
    now = time.monotonic()
    out: list[dict] = []
    stale_keys: list[str] = []
    with RUNTIME_LOCK:
        for k, s in SESSIONS.items():
            if s.get("revoked") or not s.get("authenticated"):
                continue
            age = now - s.get("last_seen", 0.0)
            if age <= stale_seconds:
                out.append({
                    "id": s["id"],
                    "name": s["name"],
                    "ip": s["ip"],
                    "mode": s["mode"],
                    "last_seen": s["last_seen"],
                    "age_sec": int(age),
                })
            else:
                stale_keys.append(k)
        for k in stale_keys:
            SESSIONS.pop(k, None)
            ACTIVE_PRESENCE.pop(k, None)
    out.sort(key=lambda d: d["last_seen"], reverse=True)
    return out


def disconnect_device(device_key: str) -> bool:
    changed = False
    target_ids: list[str] = []
    with RUNTIME_LOCK:
        for s in SESSIONS.values():
            if s["id"] == device_key or s["ip"] == device_key:
                s["revoked"] = True
                s["authenticated"] = False
                s["token"] = ""
                target_ids.append(s["id"])
                changed = True
    for tid in target_ids:
        _close_device_sockets(tid)
    if changed:
        _notify_state_change()
    return changed


def block_device(device_key: str, name: str = "", ip: str = "") -> None:
    target_id = device_key
    target_name = name
    target_ip = ip
    target_ids: list[str] = []
    with RUNTIME_LOCK:
        for s in SESSIONS.values():
            if s["id"] == device_key or s["ip"] == device_key:
                target_id = s["id"]
                target_name = target_name or s["name"]
                target_ip = target_ip or s["ip"]
                s["revoked"] = True
                s["authenticated"] = False
                s["token"] = ""
                target_ids.append(s["id"])
    for tid in target_ids:
        _close_device_sockets(tid)
    CONFIG.block_device(target_id, target_name, target_ip)
    _notify_state_change()


def unblock_device(device_key: str) -> bool:
    ok = CONFIG.unblock_device(device_key)
    if ok:
        _notify_state_change()
    return ok


class BridgeHandler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def setup(self) -> None:
        super().setup()
        try:
            self.connection.settimeout(60.0)
            self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass

    def log_message(self, fmt: str, *args) -> None:
        return

    def _query(self) -> tuple[str, dict[str, str]]:
        parsed = urlparse(self.path)
        qs = {k: v[0] for k, v in parse_qs(parsed.query).items()}
        return parsed.path, qs

    def _peer_ip(self) -> str:
        return (self.client_address[0] or "").strip()

    def _client_ip(self) -> str:
        peer = self._peer_ip()
        if peer in ("127.0.0.1", "::1", "::ffff:127.0.0.1") and not self._is_usb_local():
            cf = (self.headers.get("CF-Connecting-IP") or "").strip()
            if cf:
                return cf[:64]
            xff = (self.headers.get("X-Forwarded-For") or "").split(",")[0].strip()
            if xff:
                return xff[:64]
        return peer

    def _device_id(self, qs: dict[str, str]) -> str:
        hdr = (self.headers.get("X-AnyVideo-Device-Id") or "").strip()
        return (hdr or qs.get("deviceId") or self._client_ip())[:64]

    def _device_name(self, qs: dict[str, str]) -> str:
        hdr = (self.headers.get("X-AnyVideo-Device-Name") or "").strip()
        return (hdr or qs.get("deviceName") or f"Phone ({self._client_ip()})")[:64]

    def _is_loopback_ip(self) -> bool:
        return self._peer_ip() in ("127.0.0.1", "::1", "::ffff:127.0.0.1")

    def _is_usb_local(self) -> bool:
        if not self._is_loopback_ip():
            return False
        if any(
            self.headers.get(h) is not None
            for h in ("CF-Connecting-IP", "CF-Ray", "X-Forwarded-For", "Forwarded")
        ):
            return False
        host = (self.headers.get("Host") or "").strip().lower()
        if host.rfind(":") > host.rfind("]"):
            host = host[:host.rfind(":")]
        return host in ("127.0.0.1", "localhost", "[::1]")

    def _should_keep_alive(self) -> bool:
        if self.request_version != "HTTP/1.1":
            return False
        conn_hdr = (self.headers.get("Connection") or "").lower()
        return "close" not in conn_hdr

    def _provided_token(self, qs: dict[str, str]) -> str:
        hdr = (self.headers.get("X-AnyVideo-Session") or "").strip()
        return hdr if hdr else (qs.get("token") or "").strip()

    def _connection_mode(self) -> str:
        if self._is_usb_local():
            return "USB"
        if self._is_loopback_ip():
            return "Different Wi-Fi"
        return classify_connection_mode(self._client_ip())

    def _is_authorized(self, qs: dict[str, str]) -> tuple[bool, bool]:
        """Returns (authorized, revoked_by_pc)."""
        dev_id = self._device_id(qs)
        ip = self._client_ip()
        mode = self._connection_mode()
        now = time.monotonic()

        with RUNTIME_LOCK:
            sess = SESSIONS.get(dev_id)
            if sess is not None:
                if sess.get("revoked"):
                    # Remain disconnected until device re-pairs cleanly
                    return False, True
                tok = self._provided_token(qs)
                if sess.get("authenticated") and tok and hmac.compare_digest(tok, sess.get("token", "")):
                    sess["last_seen"] = now
                    sess["ip"] = ip
                    sess["mode"] = mode
                    return True, False

        if not CONFIG.pair_required:
            # Only open an unauthenticated session when pairing is explicitly disabled (--no-pair)
            with RUNTIME_LOCK:
                existing = SESSIONS.get(dev_id)
                if existing is not None and existing.get("revoked"):
                    return False, True
                tok = (existing.get("token") if existing else "") or secrets.token_urlsafe(18)
                SESSIONS[dev_id] = {
                    "id": dev_id,
                    "name": self._device_name(qs),
                    "ip": ip,
                    "mode": mode,
                    "token": tok,
                    "authenticated": True,
                    "revoked": False,
                    "first_seen": now,
                    "last_seen": now,
                }
            _notify_state_change()
            return True, False

        return False, False

    def _open_authenticated_session(self, dev_id: str, name: str, ip: str, mode: str) -> str:
        now = time.monotonic()
        tok = secrets.token_urlsafe(18)
        with RUNTIME_LOCK:
            SESSIONS[dev_id] = {
                "id": dev_id,
                "name": name,
                "ip": ip,
                "mode": mode,
                "token": tok,
                "authenticated": True,
                "revoked": False,
                "first_seen": now,
                "last_seen": now,
            }
        _notify_state_change()
        return tok

    def _check_blocked(self, qs: dict[str, str]) -> bool:
        if CONFIG.is_blocked(self._device_id(qs), self._client_ip()):
            send_json(self, 403, {"ok": False, "blocked": True, "error": "This device is blocked by the PC."})
            return True
        return False

    def _require_auth(self, qs: dict[str, str]) -> bool:
        if self._check_blocked(qs):
            return False
        ok, revoked = self._is_authorized(qs)
        if ok:
            return True
        if revoked:
            send_json(self, 401, {"error": "Disconnected by PC", "disconnected": True})
        else:
            send_json(self, 401, {"error": "Pairing code required"})
        return False

    def _read_json(self) -> dict:
        length = int(self.headers.get("Content-Length", "0"))
        if length < 0 or length > 64 * 1024:
            self.close_connection = True
            raise ValueError("Request body too large")
        raw = self.rfile.read(length) if length > 0 else b"{}"
        data = json.loads(raw.decode("utf-8"))
        if not isinstance(data, dict):
            raise ValueError("Invalid request")
        return data

    def _send_file(self, path: str, head_only: bool, dev_id: str = "") -> None:
        if not path or "\x00" in path:
            send_json(self, 400, {"error": "Invalid file path"})
            return
        if path.replace("/", "\\").startswith("\\\\"):
            send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
            return
        try:
            resolved_path = os.path.realpath(os.path.abspath(path))
        except OSError as e:
            send_json(self, 403, {"error": str(e)})
            return
        if not is_path_allowed(resolved_path):
            send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
            return

        # Open first and fstat the open fd to close path-swap TOCTOU window
        fh = None
        try:
            fh = open(resolved_path, "rb")
            st = os.fstat(fh.fileno())
            if not stat.S_ISREG(st.st_mode):
                fh.close()
                fh = None
                send_json(self, 404, {"error": "File not found"})
                return
        except FileNotFoundError:
            if fh is not None:
                fh.close()
            send_json(self, 404, {"error": "File not found"})
            return
        except PermissionError as e:
            if fh is not None:
                fh.close()
            send_json(self, 403, {"error": str(e)})
            return
        except OSError as e:
            if fh is not None:
                fh.close()
            send_json(self, 403, {"error": str(e)})
            return

        try:
            size = st.st_size
            mime, _ = mimetypes.guess_type(resolved_path)
            if not mime:
                mime = "application/octet-stream"

            start = 0
            end = size - 1
            status = 200
            range_hdr = self.headers.get("Range")
            if range_hdr and range_hdr.startswith("bytes="):
                spec = range_hdr[6:].split(",")[0].strip()
                parts = spec.split("-", 1)
                try:
                    if parts[0]:
                        start = int(parts[0])
                        end = int(parts[1]) if parts[1] else size - 1
                    else:
                        suffix = int(parts[1])
                        start = max(0, size - suffix)
                        end = size - 1
                except ValueError:
                    keep_alive = self._should_keep_alive()
                    self.close_connection = not keep_alive
                    self.send_response(416)
                    self.send_header("Connection", "keep-alive" if keep_alive else "close")
                    self.send_header("Content-Range", f"bytes */{size}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                if start < 0 or start >= size or end < start:
                    keep_alive = self._should_keep_alive()
                    self.close_connection = not keep_alive
                    self.send_response(416)
                    self.send_header("Connection", "keep-alive" if keep_alive else "close")
                    self.send_header("Content-Range", f"bytes */{size}")
                    self.send_header("Content-Length", "0")
                    self.end_headers()
                    return
                end = min(end, size - 1)
                status = 206

            length = max(0, end - start + 1)
            keep_alive = self._should_keep_alive()
            self.close_connection = not keep_alive
            self.send_response(status)
            self.send_header("Connection", "keep-alive" if keep_alive else "close")
            if keep_alive:
                self.send_header("Keep-Alive", "timeout=60, max=200")
            self.send_header("Content-Type", mime)
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(length))
            if status == 206:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            raw_name = os.path.basename(resolved_path)
            ascii_name = raw_name.encode("ascii", "replace").decode("ascii").replace('"', "_")
            utf8_name = quote(raw_name, safe="")
            self.send_header(
                "Content-Disposition",
                f'inline; filename="{ascii_name}"; filename*=UTF-8\'\'{utf8_name}',
            )
            self.end_headers()
            if head_only or length == 0:
                return

            try:
                self.connection.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 2 * 1024 * 1024)
            except OSError:
                pass

            _register_stream_sock(dev_id, self.connection)
            try:
                fh.seek(start)
                remaining = length
                while remaining > 0:
                    if dev_id and not _is_session_active(dev_id):
                        self.close_connection = True
                        break
                    chunk = fh.read(min(STREAM_CHUNK, remaining))
                    if not chunk:
                        self.close_connection = True
                        break
                    self.wfile.write(chunk)
                    remaining -= len(chunk)
                    if dev_id:
                        with RUNTIME_LOCK:
                            s = SESSIONS.get(dev_id)
                            if s:
                                s["last_seen"] = time.monotonic()
                self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                self.close_connection = True
            finally:
                _unregister_stream_sock(dev_id, self.connection)
        finally:
            try:
                fh.close()
            except OSError:
                pass

    def _handle_presence(self, qs: dict[str, str]) -> None:
        if not self._require_auth(qs):
            return
        dev_id = self._device_id(qs)
        tok = self._provided_token(qs)
        conn_id = secrets.token_hex(8)
        with RUNTIME_LOCK:
            ACTIVE_PRESENCE[dev_id] = conn_id
        self.close_connection = True
        self.send_response(200)
        self.send_header("Connection", "close")
        self.send_header("Content-Type", "text/plain")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        try:
            self.wfile.write(b"ok\n")
            self.wfile.flush()
        except OSError:
            pass
        try:
            while _is_session_active(dev_id):
                r, _, _ = select.select([self.connection], [], [], 2.0)
                with RUNTIME_LOCK:
                    if ACTIVE_PRESENCE.get(dev_id) != conn_id:
                        return
                    sess = SESSIONS.get(dev_id)
                    if not sess or sess.get("revoked") or not sess.get("authenticated"):
                        return
                    sess["last_seen"] = time.monotonic()
                if r:
                    data = self.connection.recv(1)
                    if not data:
                        break
        except (OSError, ValueError):
            pass
        # Client socket closed cleanly or process died: end session immediately if still ours
        removed = False
        with RUNTIME_LOCK:
            if ACTIVE_PRESENCE.get(dev_id) == conn_id:
                ACTIVE_PRESENCE.pop(dev_id, None)
                cur = SESSIONS.get(dev_id)
                if cur and not cur.get("revoked") and (not tok or hmac.compare_digest(tok, cur.get("token", ""))):
                    SESSIONS.pop(dev_id, None)
                    removed = True
        if removed:
            _close_device_sockets(dev_id)
            _notify_state_change()

    def do_HEAD(self) -> None:
        route, qs = self._query()
        if route == "/api/file":
            if self._check_blocked(qs):
                return
            ok, _ = self._is_authorized(qs)
            if not ok:
                keep_alive = self._should_keep_alive()
                self.close_connection = not keep_alive
                self.send_response(401)
                self.send_header("Connection", "keep-alive" if keep_alive else "close")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self._send_file(qs.get("path", ""), head_only=True, dev_id=self._device_id(qs))
        else:
            send_json(self, 404, {"error": "Not found"})

    def do_GET(self) -> None:
        route, qs = self._query()
        try:
            if route == "/api/ping":
                if self._check_blocked(qs):
                    return
                dev_id = self._device_id(qs)
                mode = self._connection_mode()
                ok, revoked = self._is_authorized(qs)
                if revoked and self._provided_token(qs):
                    send_json(self, 403, {"ok": False, "disconnected": True, "error": "Disconnected by PC"})
                    return
                pair_needed = bool(CONFIG.pair_required)
                with RUNTIME_LOCK:
                    sess = SESSIONS.get(dev_id) or {}
                    tok = sess.get("token", "") if ok else ""
                    active_mode = sess.get("mode", "") if (sess.get("authenticated") and not sess.get("revoked")) else ""
                    resp_mode = sess.get("mode", mode) if ok else mode
                send_json(self, 200, {
                    "ok": True,
                    "pcId": CONFIG.pc_id,
                    "instanceId": RUNTIME_INSTANCE_ID,
                    "host": socket.gethostname(),
                    "platform": sys.platform,
                    "version": VERSION,
                    "mode": resp_mode,
                    "activeMode": active_mode,
                    "pairRequired": pair_needed,
                    "qrOnly": True,
                    "authenticated": ok,
                    "sessionToken": tok,
                })
            elif route == "/api/roots":
                if not self._require_auth(qs):
                    return
                with CONFIG.lock:
                    cfg_sig = (CONFIG.share_all, tuple(CONFIG.shared_folders))
                with LIST_CACHE_LOCK:
                    r_hit = ROOTS_CACHE.get("roots")
                    if r_hit and r_hit[0] == cfg_sig and time.monotonic() - r_hit[1] < 10.0:
                        shortcuts, drives = r_hit[2]
                    else:
                        shortcuts = drives = None
                if shortcuts is None:
                    shortcuts = list_quick_folders()
                    drives = list_drives()
                    with LIST_CACHE_LOCK:
                        ROOTS_CACHE["roots"] = (cfg_sig, time.monotonic(), (shortcuts, drives))
                send_json(self, 200, {
                    "pcId": CONFIG.pc_id,
                    "host": socket.gethostname(),
                    "shortcuts": shortcuts,
                    "drives": drives,
                })
            elif route == "/api/list":
                if not self._require_auth(qs):
                    return
                target = qs.get("path", "")
                if not is_path_allowed(target):
                    send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
                    return
                if not os.path.isdir(target):
                    send_json(self, 404, {"error": "Folder not found"})
                    return
                key = os.path.abspath(target)
                with CONFIG.lock:
                    cfg_share_all = CONFIG.share_all
                    cfg_folders = tuple(CONFIG.shared_folders)
                stamp = (os.stat(target).st_mtime_ns, cfg_share_all, cfg_folders)
                with LIST_CACHE_LOCK:
                    hit = LIST_CACHE.get(key)
                    if hit and hit[0] == stamp and time.monotonic() - hit[1] < 30.0:
                        entries = hit[2]
                    else:
                        entries = None
                if entries is None:
                    entries = []
                    with os.scandir(target) as it:
                        for entry in it:
                            try:
                                is_lnk = _is_link(entry)
                                if not cfg_share_all and is_lnk and not is_path_allowed(entry.path):
                                    continue
                                if is_lnk:
                                    try:
                                        st = entry.stat(follow_symlinks=True)
                                    except OSError:
                                        st = entry.stat(follow_symlinks=False)
                                else:
                                    # Non-symlink Win32 FindNextFile entries already contain stat metadata (zero extra syscalls)
                                    st = entry.stat(follow_symlinks=False)
                                is_dir = stat.S_ISDIR(st.st_mode)
                                name = entry.name
                                if name.startswith("$") and is_dir:
                                    continue
                                mime, _ = mimetypes.guess_type(name)
                                entries.append({
                                    "name": name,
                                    "path": entry.path,
                                    "isDir": is_dir,
                                    "size": 0 if is_dir else st.st_size,
                                    "mtime": int(st.st_mtime * 1000),
                                    "isVideo": (not is_dir) and is_video_file(name),
                                    "isAudio": (not is_dir) and is_audio_file(name),
                                    "mime": mime or "application/octet-stream",
                                })
                            except OSError:
                                continue
                    entries.sort(key=lambda e: (not e["isDir"], e["name"].lower()))
                    with LIST_CACHE_LOCK:
                        if len(LIST_CACHE) >= 128:
                            oldest = min(LIST_CACHE.items(), key=lambda kv: kv[1][1])[0]
                            LIST_CACHE.pop(oldest, None)
                        LIST_CACHE[key] = (stamp, time.monotonic(), entries)
                parent = os.path.dirname(target.rstrip("\\/"))
                if not parent or os.path.normcase(parent) == os.path.normcase(target.rstrip("\\/")):
                    parent = ""
                elif len(parent) == 2 and parent[1] == ":":
                    parent += "\\"
                if parent and not is_path_allowed(parent):
                    parent = ""
                send_json(self, 200, {
                    "path": os.path.abspath(target),
                    "parent": parent,
                    "entries": entries,
                })
            elif route == "/api/presence":
                self._handle_presence(qs)
                return
            elif route == "/api/file":
                if not self._require_auth(qs):
                    return
                self._send_file(qs.get("path", ""), head_only=False, dev_id=self._device_id(qs))
            elif route == "/api/speedtest":
                if not self._require_auth(qs):
                    return
                mb = max(1, min(256, int(qs.get("mb", "32") or "32")))
                total = mb * 1024 * 1024
                self.close_connection = True
                self.send_response(200)
                self.send_header("Connection", "close")
                self.send_header("Content-Type", "application/octet-stream")
                self.send_header("Content-Length", str(total))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                zero = b"\x00" * STREAM_CHUNK
                rem = total
                try:
                    while rem > 0:
                        n = min(len(zero), rem)
                        self.wfile.write(zero[:n] if n < len(zero) else zero)
                        rem -= n
                    self.wfile.flush()
                except OSError:
                    pass
            else:
                send_json(self, 404, {"error": "Unknown route"})
        except PermissionError:
            send_json(self, 403, {"error": "Access denied"})
        except Exception as e:
            send_json(self, 500, {"error": str(e)})

    def _handle_upload(self, qs: dict[str, str]) -> None:
        folder = qs.get("path", "")
        name = os.path.basename(qs.get("name", "").strip())
        if not is_path_allowed(folder):
            send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
            return
        if not os.path.isdir(folder):
            send_json(self, 404, {"error": "Target folder not found"})
            return
        if not is_safe_name(name):
            send_json(self, 400, {"error": "Invalid file name"})
            return

        dest = os.path.join(folder, name)
        if qs.get("overwrite", "0") != "1" and os.path.exists(dest):
            stem, ext = os.path.splitext(name)
            idx = 1
            while os.path.exists(os.path.join(folder, f"{stem} ({idx}){ext}")):
                idx += 1
            dest = os.path.join(folder, f"{stem} ({idx}){ext}")

        length_hdr = self.headers.get("Content-Length")
        if length_hdr is None:
            send_json(self, 411, {"error": "Content-Length required"}, close=True)
            return
        try:
            remaining = int(length_hdr)
        except ValueError:
            send_json(self, 400, {"error": "Invalid Content-Length header"}, close=True)
            return
        if remaining < 0:
            send_json(self, 400, {"error": "Content-Length cannot be negative"}, close=True)
            return
        tmp = dest + f".{secrets.token_hex(4)}.avtmp"
        if not is_path_allowed(dest) or not is_path_allowed(tmp):
            send_json(self, 403, {"error": "Upload not allowed"}, close=True)
            return
        written = 0
        try:
            with open(tmp, "wb") as f:
                while remaining > 0:
                    chunk = self.rfile.read(min(STREAM_CHUNK, remaining))
                    if not chunk:
                        raise ConnectionError("Upload interrupted")
                    f.write(chunk)
                    remaining -= len(chunk)
                    written += len(chunk)
            os.replace(tmp, dest)
            invalidate_list_cache(folder)
            send_json(self, 200, {
                "ok": True,
                "path": dest,
                "name": os.path.basename(dest),
                "size": written,
            })
        except Exception as e:
            try:
                if os.path.exists(tmp):
                    os.remove(tmp)
            except OSError:
                pass
            send_json(self, 500, {"error": str(e)})

    def do_PUT(self) -> None:
        route, qs = self._query()
        if route == "/api/upload":
            if not self._require_auth(qs):
                return
            self._handle_upload(qs)
        else:
            send_json(self, 404, {"error": "Unknown route"})

    def do_POST(self) -> None:
        route, qs = self._query()
        try:
            if route == "/api/disconnect":
                try:
                    self._read_json()
                except Exception:
                    pass
                dev_id = self._device_id(qs)
                tok = self._provided_token(qs)
                with RUNTIME_LOCK:
                    sess = SESSIONS.get(dev_id)
                    mine = bool(sess and tok and hmac.compare_digest(tok, sess.get("token", "")))
                    if mine:
                        SESSIONS.pop(dev_id, None)
                        ACTIVE_PRESENCE.pop(dev_id, None)
                if sess and not mine:
                    send_json(self, 401, {"error": "Not your session"})
                    return
                if mine:
                    _close_device_sockets(dev_id)
                _notify_state_change()
                send_json(self, 200, {"ok": True}, close=True)
                return

            if route == "/api/pair":
                if self._check_blocked(qs):
                    return
                body = self._read_json()
                dev_id = str(body.get("deviceId") or self._device_id(qs)).strip()[:64]
                dev_name = str(body.get("deviceName") or self._device_name(qs)).strip()[:64]
                ip = self._client_ip()
                mode = self._connection_mode()

                secret = str(body.get("secret", "")).strip()

                if not CONFIG.pair_required:
                    result = 0
                elif self._is_usb_local():
                    result = 0 if (secret and hmac.compare_digest(secret.encode(), PAIR_SECRET.encode())) else 1
                else:
                    result = check_secret(ip, secret)

                if result == 2:
                    send_json(self, 429, {"ok": False, "error": "Too many failed pairing attempts. Wait 10 minutes."})
                elif result == 0:
                    with RUNTIME_LOCK:
                        existing = SESSIONS.get(dev_id)
                        if existing and (time.monotonic() - existing.get("last_seen", 0.0) > 45.0):
                            SESSIONS.pop(dev_id, None)
                            ACTIVE_PRESENCE.pop(dev_id, None)
                            existing = None
                        if existing and existing.get("authenticated") and not existing.get("revoked"):
                            ex_mode = existing.get("mode") or "another method"
                            send_json(self, 409, {
                                "ok": False,
                                "alreadyConnected": True,
                                "mode": ex_mode,
                                "error": f"Already connected via {ex_mode} — disconnect first",
                            })
                            return

                    tok = self._open_authenticated_session(dev_id, dev_name, ip, mode)
                    # Rotate 256-bit QR secret immediately after every pair so spent QRs cannot be reused
                    if CONFIG.pair_required:
                        rotate_pair_secret()
                        _notify_state_change()
                    send_json(self, 200, {
                        "ok": True,
                        "pcId": CONFIG.pc_id,
                        "host": socket.gethostname(),
                        "mode": mode,
                        "sessionToken": tok,
                    })
                else:
                    send_json(self, 403, {"ok": False, "error": "Scan the current QR code shown in AnyVideo PC Bridge."})
                return

            if not self._require_auth(qs):
                return
            if route == "/api/upload":
                self._handle_upload(qs)
                return
            body = self._read_json()
            if route == "/api/mkdir":
                parent = body.get("path", "")
                name = os.path.basename(body.get("name", "").strip())
                if not is_path_allowed(parent):
                    send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
                    return
                if not os.path.isdir(parent) or not is_safe_name(name):
                    send_json(self, 400, {"error": "Invalid folder path or name"})
                    return
                if not is_path_allowed(os.path.join(parent, name)):
                    send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
                    return
                dest = os.path.join(parent, name)
                os.makedirs(dest, exist_ok=True)
                invalidate_list_cache(parent)
                send_json(self, 200, {"ok": True, "path": dest})
            elif route == "/api/rename":
                target = body.get("path", "")
                new_name = os.path.basename(body.get("newName", "").strip())
                if not is_path_allowed(target) or not is_safe_delete_target(target):
                    send_json(self, 403, {"error": "That item cannot be renamed"})
                    return
                dest = os.path.join(os.path.dirname(target), new_name)
                if not os.path.exists(target) or not is_safe_name(new_name) or os.path.exists(dest):
                    send_json(self, 400, {"error": "Invalid path, name, or name already used"})
                    return
                os.rename(target, dest)
                invalidate_list_cache(target)
                send_json(self, 200, {"ok": True, "path": dest})
            else:
                send_json(self, 404, {"error": "Unknown route"})
        except Exception as e:
            send_json(self, 500, {"error": str(e)})

    def do_DELETE(self) -> None:
        route, qs = self._query()
        if route != "/api/delete":
            send_json(self, 404, {"error": "Unknown route"})
            return
        if not self._require_auth(qs):
            return
        target = qs.get("path", "")
        if not is_path_allowed(target) or not is_safe_delete_target(target):
            send_json(self, 403, {"error": "Refusing to delete a protected root or unshared folder"})
            return
        if not os.path.exists(target):
            send_json(self, 404, {"error": "Item not found"})
            return
        try:
            if os.path.isdir(target):
                shutil.rmtree(target)
                invalidate_list_cache()
            else:
                os.remove(target)
                invalidate_list_cache(target)
            send_json(self, 200, {"ok": True})
        except Exception as e:
            send_json(self, 500, {"error": str(e)})


def connected_adb_serials(adb: str) -> list[str]:
    kwargs: dict = {"capture_output": True, "text": True, "timeout": 5}
    if os.name == "nt":
        kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    proc = subprocess.run([adb, "devices"], **kwargs)
    serials: list[str] = []
    for line in proc.stdout.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.append(parts[0])
    return serials


def restart_adb_server(adb: str) -> None:
    kwargs: dict = {
        "stdin": subprocess.DEVNULL,
        "stdout": subprocess.DEVNULL,
        "stderr": subprocess.DEVNULL,
        "timeout": 8,
    }
    if os.name == "nt":
        kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0) | getattr(subprocess, "DETACHED_PROCESS", 0)
    for sub in ("kill-server", "start-server"):
        try:
            subprocess.run([adb, sub], **kwargs)
        except Exception:
            pass


def adb_reverse_loop(adb: str, port: int, stop_event: threading.Event) -> None:
    last_active: tuple[str, ...] | None = None
    empty_polls = 0
    rule = f"tcp:{port}"
    kwargs: dict = {"capture_output": True, "text": True, "timeout": 5}
    if os.name == "nt":
        kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    while not stop_event.is_set():
        active: list[str] = []
        try:
            serials = connected_adb_serials(adb)
            if not serials:
                empty_polls += 1
                if empty_polls >= 4:
                    empty_polls = 0
                    restart_adb_server(adb)
                    serials = connected_adb_serials(adb)
            else:
                empty_polls = 0
            for serial in serials:
                lst = subprocess.run([adb, "-s", serial, "reverse", "--list"], **kwargs)
                if lst.returncode == 0 and rule in lst.stdout:
                    active.append(serial)
                else:
                    proc = subprocess.run([adb, "-s", serial, "reverse", rule, rule], **kwargs)
                    if proc.returncode == 0:
                        active.append(serial)
        except Exception:
            pass
        cur = tuple(sorted(active))
        if cur != last_active:
            with RUNTIME_LOCK:
                USB_SERIALS[:] = list(cur)
            _notify_state_change()
            last_active = cur
        stop_event.wait(2.0)


# ---------------------------------------------------------------------------
# OS Startup Registration (Windows HKCU\Run + Linux XDG Autostart)
# ---------------------------------------------------------------------------

def _startup_command(app_entry: str | None = None) -> str:
    if getattr(sys, "frozen", False):
        return f'"{sys.executable}" --tray'
    target = app_entry or str(Path(__file__).resolve().parent / "pc_bridge_app.py")
    if os.name == "nt":
        py_dir = Path(sys.executable).parent
        pyw = py_dir / "pythonw.exe"
        exe = str(pyw if pyw.is_file() else Path(sys.executable))
        return f'"{exe}" "{target}" --tray'
    return f'"{sys.executable}" "{target}" --tray'


def is_startup_enabled() -> bool:
    if os.name == "nt":
        try:
            import winreg
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Run", 0, winreg.KEY_READ) as k:
                winreg.QueryValueEx(k, APP_NAME)
            try:
                with winreg.OpenKey(
                    winreg.HKEY_CURRENT_USER,
                    r"Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run",
                    0,
                    winreg.KEY_READ,
                ) as ak:
                    val, _ = winreg.QueryValueEx(ak, APP_NAME)
                    if isinstance(val, (bytes, bytearray)) and len(val) >= 1 and (val[0] & 1) == 1:
                        return False
            except FileNotFoundError:
                pass
            return True
        except Exception:
            return False
    desktop = Path.home() / ".config" / "autostart" / "anyvideo-pc-bridge.desktop"
    return desktop.is_file()


def enable_startup(app_entry: str | None = None) -> None:
    cmd = _startup_command(app_entry)
    with CONFIG.lock:
        CONFIG.auto_start = True
        CONFIG.save_locked()
    if os.name == "nt":
        import winreg
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Run") as k:
            winreg.SetValueEx(k, APP_NAME, 0, winreg.REG_SZ, cmd)
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, r"Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run") as ak:
            winreg.SetValueEx(ak, APP_NAME, 0, winreg.REG_BINARY, b"\x02\x00\x00\x00" + b"\x00" * 8)
        startup_dir = Path(os.environ.get("APPDATA", "")) / "Microsoft" / "Windows" / "Start Menu" / "Programs" / "Startup"
        for legacy in ("AnyVideo-PC-Bridge.lnk", "NordPlayer-PC-Bridge.lnk"):
            p = startup_dir / legacy
            if p.is_file():
                try:
                    p.unlink()
                except OSError:
                    pass
    else:
        autostart_dir = Path.home() / ".config" / "autostart"
        autostart_dir.mkdir(parents=True, exist_ok=True)
        desktop = autostart_dir / "anyvideo-pc-bridge.desktop"
        icon_file = Path(__file__).resolve().parent / "pc_bridge_icon.png"
        icon_val = str(icon_file) if (not getattr(sys, "frozen", False) and icon_file.is_file()) else "anyvideo-pc-bridge"
        desktop.write_text(
            "[Desktop Entry]\n"
            "Type=Application\n"
            f"Name={APP_NAME}\n"
            "Comment=Stream and share selected PC folders with AnyVideo\n"
            f"Exec={cmd}\n"
            f"Icon={icon_val}\n"
            "StartupWMClass=anyvideo-pc-bridge\n"
            "Terminal=false\n"
            "X-GNOME-Autostart-enabled=true\n",
            encoding="utf-8",
        )


def disable_startup() -> None:
    with CONFIG.lock:
        CONFIG.auto_start = False
        CONFIG.save_locked()
    if os.name == "nt":
        import winreg
        for sub in (
            r"Software\Microsoft\Windows\CurrentVersion\Run",
            r"Software\Microsoft\Windows\CurrentVersion\Explorer\StartupApproved\Run",
        ):
            try:
                with winreg.OpenKey(winreg.HKEY_CURRENT_USER, sub, 0, winreg.KEY_SET_VALUE) as k:
                    winreg.DeleteValue(k, APP_NAME)
            except FileNotFoundError:
                pass
        startup_dir = Path(os.environ.get("APPDATA", "")) / "Microsoft" / "Windows" / "Start Menu" / "Programs" / "Startup"
        for legacy in ("AnyVideo-PC-Bridge.lnk", "NordPlayer-PC-Bridge.lnk"):
            p = startup_dir / legacy
            if p.is_file():
                try:
                    p.unlink()
                except OSError:
                    pass
    else:
        desktop = Path.home() / ".config" / "autostart" / "anyvideo-pc-bridge.desktop"
        if desktop.is_file():
            desktop.unlink()


# ---------------------------------------------------------------------------
# Unified BridgeController
# ---------------------------------------------------------------------------

# ---------------------------------------------------------------------------
# Different Wi-Fi Helpers: Built-in Cloudflare Quick Tunnel + Firewall Check
# ---------------------------------------------------------------------------

def _cloudflared_download_url() -> str | None:
    arch = platform.machine().lower()
    if os.name == "nt":
        if "arm" in arch:
            return None
        return "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe"
    if sys.platform.startswith("linux"):
        if arch in ("aarch64", "arm64"):
            return "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-arm64"
        if arch in ("x86_64", "amd64"):
            return "https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-linux-amd64"
    return None


def find_cloudflared() -> str | None:
    exe_name = "cloudflared.exe" if os.name == "nt" else "cloudflared"
    candidates = [
        str(Path(__file__).resolve().parent / exe_name),
        str(config_dir() / "bin" / exe_name),
    ]
    for p in candidates:
        if os.path.isfile(p):
            return p
    return shutil.which("cloudflared")


def collect_remote_urls(port: int | None = None) -> list[str]:
    p = port or CONFIG.port
    urls: list[str] = []
    with _TUNNEL_LOCK:
        tun_state = TUNNEL_STATUS.get("state", "stopped")
        tun_url = TUNNEL_STATUS.get("url", "").strip()
    if tun_state == "running" and tun_url:
        urls.append(tun_url)
    for ip in tailscale_ips():
        u = f"http://{ip}:{p}"
        if u not in urls:
            urls.append(u)
    return urls


PAIR_SECRET: str = secrets.token_urlsafe(32)


def rotate_pair_secret() -> None:
    global PAIR_SECRET
    PAIR_SECRET = secrets.token_urlsafe(32)


def pairing_token() -> str:
    """Text shown as a QR code. Never uploaded anywhere."""
    urls = [f"http://{ip}:{CONFIG.port}" for ip in local_lan_ips()]
    urls += [u for u in collect_remote_urls() if u not in urls]
    payload = json.dumps(
        {"u": urls, "h": socket.gethostname(), "p": CONFIG.pc_id, "s": PAIR_SECRET},
        separators=(",", ":"),
    )
    return "AV2." + base64.urlsafe_b64encode(payload.encode("utf-8")).decode("ascii").rstrip("=")


def _set_tunnel_status(state: str, url: str = "", detail: str = "", bin_path: str = "") -> None:
    with _TUNNEL_LOCK:
        TUNNEL_STATUS.update({
            "state": state,
            "url": url,
            "detail": detail,
            "bin": bin_path or TUNNEL_STATUS.get("bin", ""),
        })
    _notify_state_change()


def stop_remote_tunnel() -> None:
    global _TUNNEL_PROC
    with _TUNNEL_LOCK:
        proc = _TUNNEL_PROC
        _TUNNEL_PROC = None
    if proc is not None:
        try:
            proc.terminate()
            proc.wait(timeout=3)
        except Exception:
            try:
                proc.kill()
            except Exception:
                pass
    _set_tunnel_status("stopped", "", "")


def _download_cloudflared_sync() -> tuple[str | None, str]:
    url = _cloudflared_download_url()
    if not url:
        return None, ""
    bin_dir = config_dir() / "bin"
    bin_dir.mkdir(parents=True, exist_ok=True)
    exe_name = "cloudflared.exe" if os.name == "nt" else "cloudflared"
    dest = bin_dir / exe_name
    tmp = bin_dir / (exe_name + ".part")
    # Best-effort fetch of GitHub Release asset SHA-256 digest when available
    expected_sha256 = ""
    try:
        meta_req = urllib.request.Request(
            "https://api.github.com/repos/cloudflare/cloudflared/releases/latest",
            headers={"User-Agent": "AnyVideo-PC-Bridge"},
        )
        with urllib.request.urlopen(meta_req, timeout=10) as mr:
            rel = json.loads(mr.read().decode("utf-8"))
            target_asset = url.rsplit("/", 1)[-1]
            for asset in rel.get("assets", []):
                if asset.get("name") == target_asset:
                    dig = str(asset.get("digest", "")).strip()
                    if dig.lower().startswith("sha256:"):
                        expected_sha256 = dig.split(":", 1)[1].strip().lower()
                    break
    except Exception:
        expected_sha256 = ""

    hasher = hashlib.sha256()
    req = urllib.request.Request(url, headers={"User-Agent": "AnyVideo-PC-Bridge"})
    with urllib.request.urlopen(req, timeout=45) as resp, open(tmp, "wb") as out:
        while True:
            chunk = resp.read(256 * 1024)
            if not chunk:
                break
            hasher.update(chunk)
            out.write(chunk)
    actual_sha256 = hasher.hexdigest().lower()
    if expected_sha256 and not hmac.compare_digest(actual_sha256, expected_sha256):
        try:
            tmp.unlink()
        except OSError:
            pass
        raise RuntimeError("cloudflared SHA-256 verification failed")
    os.replace(tmp, dest)
    if os.name != "nt":
        os.chmod(dest, 0o755)
    note = f"verified sha256:{actual_sha256[:12]}" if expected_sha256 else f"sha256:{actual_sha256[:12]} (no upstream digest)"
    return str(dest), note


def start_remote_tunnel(port: int, auto_download: bool = True) -> None:
    """Launch a Cloudflare Quick Tunnel in background for Different Wi-Fi / Mobile Data."""
    global _TUNNEL_PROC
    with _TUNNEL_LOCK:
        if _TUNNEL_PROC is not None and _TUNNEL_PROC.poll() is None:
            return
        _set_tunnel_status("starting", "", "Preparing Remote Tunnel…")

    def worker() -> None:
        global _TUNNEL_PROC
        bin_path = find_cloudflared()
        integrity_note = ""
        if not bin_path and auto_download:
            _set_tunnel_status("downloading", "", "Downloading Cloudflare Quick Tunnel helper…")
            try:
                bin_path, integrity_note = _download_cloudflared_sync()
            except Exception as e:
                _set_tunnel_status("error", "", f"Download failed: {str(e)[:90]}")
                return
        if not bin_path:
            _set_tunnel_status("error", "", "Install cloudflared or use Tailscale for Different Wi-Fi")
            return

        detail_start = f"Connecting Remote Tunnel… ({integrity_note})" if integrity_note else "Connecting Remote Tunnel…"
        _set_tunnel_status("starting", "", detail_start, bin_path=bin_path)
        kwargs: dict = {
            "stdout": subprocess.PIPE,
            "stderr": subprocess.STDOUT,
            "stdin": subprocess.DEVNULL,
            "text": True,
            "encoding": "utf-8",
            "errors": "replace",
            "bufsize": 1,
        }
        if os.name == "nt":
            kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
        try:
            proc = subprocess.Popen(
                [bin_path, "tunnel", "--url", f"http://127.0.0.1:{port}", "--no-autoupdate"],
                **kwargs,
            )
        except Exception as e:
            _set_tunnel_status("error", "", f"Tunnel launch failed: {str(e)[:90]}", bin_path=bin_path)
            return

        with _TUNNEL_LOCK:
            _TUNNEL_PROC = proc

        def _mark_ready_when_live(target_proc: subprocess.Popen, url: str) -> None:
            import urllib.request
            for _ in range(25):
                if _TUNNEL_PROC is not target_proc or target_proc.poll() is not None:
                    return
                try:
                    req = urllib.request.Request(f"{url}/api/ping", method="GET")
                    with urllib.request.urlopen(req, timeout=2) as resp:
                        if 200 <= getattr(resp, "status", 200) < 300:
                            break
                except Exception:
                    pass
                time.sleep(0.6)
            if _TUNNEL_PROC is target_proc and target_proc.poll() is None:
                _set_tunnel_status("running", url, "Encrypted tunnel ready — included in QR code", bin_path=bin_path)

        found_url = ""
        url_re = re.compile(r"https://[a-z0-9-]+\.trycloudflare\.com", re.I)
        try:
            assert proc.stdout is not None
            for line in proc.stdout:
                m = url_re.search(line)
                if m and not found_url:
                    found_url = m.group(0).rstrip("/")
                    _set_tunnel_status("starting", "", "Warming up Remote Tunnel…", bin_path=bin_path)
                    threading.Thread(
                        target=_mark_ready_when_live,
                        args=(proc, found_url),
                        daemon=True,
                    ).start()
        except Exception:
            pass
        rc = proc.wait()
        with _TUNNEL_LOCK:
            was_current = (_TUNNEL_PROC is proc)
            if was_current:
                _TUNNEL_PROC = None
                cur_state = TUNNEL_STATUS.get("state")
        if was_current and cur_state != "stopped":
            msg = "Tunnel exited cleanly" if rc == 0 else f"Tunnel stopped (exit {rc})"
            _set_tunnel_status("stopped" if rc == 0 else "error", "", msg, bin_path=bin_path)

    threading.Thread(target=worker, daemon=True).start()


def check_firewall_rule(port: int = DEFAULT_PORT) -> tuple[bool, str]:
    """Check whether inbound firewall allows AnyVideo PC Bridge (best-effort)."""
    if os.name != "nt":
        return True, "Linux: ensure TCP 8765 & UDP 8766 are open if ufw/firewalld is active"
    try:
        r = subprocess.run(
            ["netsh", "advfirewall", "firewall", "show", "rule", f"name={APP_NAME}"],
            capture_output=True,
            text=True,
            timeout=4,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if r.returncode == 0 and str(port) in (r.stdout or ""):
            return True, f"Windows Firewall rule active (TCP {port}, UDP {DISCOVERY_PORT})"
        return False, f"No Windows Firewall rule for TCP {port} / UDP {DISCOVERY_PORT}"
    except Exception as e:
        return False, str(e)[:80]


def ensure_windows_firewall_rule(port: int = DEFAULT_PORT) -> tuple[bool, str]:
    """Add inbound TCP & UDP Windows Firewall rules scoped to Private/Domain networks (prompts UAC if needed)."""
    if os.name != "nt":
        return False, "Automatic firewall configuration is Windows-only"
    cmds = (
        f'netsh advfirewall firewall delete rule name="{APP_NAME}" >nul 2>&1 & '
        f'netsh advfirewall firewall add rule name="{APP_NAME}" dir=in action=allow protocol=TCP localport={port} profile=private,domain & '
        f'netsh advfirewall firewall add rule name="{APP_NAME}" dir=in action=allow protocol=UDP localport={DISCOVERY_PORT} profile=private,domain'
    )
    hotspot_note = " (Private/Domain only; if using a Public phone hotspot, mark network Private or start Remote Tunnel)"
    try:
        r = subprocess.run(
            ["cmd", "/c", cmds],
            capture_output=True,
            text=True,
            timeout=8,
            creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
        )
        if r.returncode == 0:
            return True, f"Allowed TCP {port} & UDP {DISCOVERY_PORT} in Windows Firewall{hotspot_note}"
    except Exception:
        pass
    try:
        rc = ctypes.windll.shell32.ShellExecuteW(None, "runas", "cmd.exe", f"/c {cmds}", None, 0)
        if rc > 32:
            time.sleep(1.2)
            ok, msg = check_firewall_rule(port)
            return ok, ((msg + hotspot_note) if ok else "Requested Firewall permission — check UAC prompt")
        return False, "Administrator approval cancelled"
    except Exception as e:
        return False, str(e)[:80]


class BridgeController:
    def __init__(self, host: str = "0.0.0.0", port: int = DEFAULT_PORT, pair_required: bool = True) -> None:
        self.host = host
        self.port = port
        CONFIG.pair_required = pair_required
        CONFIG.port = port
        self.stop_event = threading.Event()
        self.server: FastHTTPServer | None = None
        self.adb: str | None = None

    def start(self) -> bool:
        self.stop_event.clear()
        try:
            self.server = FastHTTPServer((self.host, self.port), BridgeHandler)
        except OSError:
            self.server = None
            return False

        try:
            pid_file().write_text(str(os.getpid()), encoding="utf-8")
        except OSError:
            pass

        self.adb = find_adb()
        if self.adb:
            try:
                kwargs: dict = {
                    "stdin": subprocess.DEVNULL,
                    "stdout": subprocess.DEVNULL,
                    "stderr": subprocess.DEVNULL,
                    "timeout": 10,
                }
                if os.name == "nt":
                    kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0) | getattr(subprocess, "DETACHED_PROCESS", 0)
                subprocess.run([self.adb, "start-server"], **kwargs)
            except Exception:
                pass
            threading.Thread(target=adb_reverse_loop, args=(self.adb, self.port, self.stop_event), daemon=True).start()

        if self.host == "0.0.0.0":
            threading.Thread(target=udp_discovery_loop, args=(self.port, True, self.stop_event), daemon=True).start()
            threading.Thread(target=remove_old_upnp_mapping, args=(self.port,), daemon=True).start()
            if CONFIG.auto_tunnel:
                start_remote_tunnel(self.port, auto_download=True)

        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return True

    def stop(self) -> None:
        self.stop_event.set()
        stop_remote_tunnel()
        with RUNTIME_LOCK:
            dev_ids = list(set(SESSIONS.keys()) | set(ACTIVE_STREAM_SOCKETS.keys()))
            SESSIONS.clear()
            ACTIVE_PRESENCE.clear()
        for did in dev_ids:
            _close_device_sockets(did)
        if self.server is not None:
            try:
                self.server.shutdown()
                self.server.server_close()
            except Exception:
                pass
            self.server = None
        if self.adb:
            try:
                kwargs: dict = {"capture_output": True, "timeout": 3}
                if os.name == "nt":
                    kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
                for serial in connected_adb_serials(self.adb):
                    subprocess.run([self.adb, "-s", serial, "reverse", "--remove", f"tcp:{self.port}"], **kwargs)
            except Exception:
                pass
        try:
            if pid_file().is_file():
                pid_file().unlink()
        except OSError:
            pass
