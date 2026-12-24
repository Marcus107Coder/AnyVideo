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
- Manual pairing code verification (6 digits, 5-attempt/10-min rate-limit lockout)
- OS Login Auto-Start registration (Windows HKCU\\Run + Linux XDG autostart)
"""

from __future__ import annotations

import argparse
import ctypes
import hmac
import ipaddress
import json
import mimetypes
import os
import re
import secrets
import shutil
import socket
import string
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, urljoin, urlparse

VERSION = "1.1"
APP_NAME = "AnyVideo PC Bridge"
DEFAULT_PORT = 8765
DISCOVERY_PORT = 8766
STREAM_CHUNK = 256 * 1024  # 256 KiB chunks for high-throughput streaming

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


def default_shared_folders() -> list[str]:
    home = Path.home()
    out: list[str] = []
    for name in ("Videos", "Movies", "Music", "Downloads"):
        p = home / name
        if p.is_dir():
            out.append(str(p.resolve()))
    if not out:
        out.append(str(home.resolve()))
    return out


class BridgeConfig:
    def __init__(self) -> None:
        self.lock = threading.RLock()
        self.pair_code: str = f"{secrets.randbelow(1_000_000):06d}"
        self.pair_required: bool = True
        self.share_all: bool = False
        self.shared_folders: list[str] = default_shared_folders()
        self.port: int = DEFAULT_PORT
        self.auto_start: bool = False
        self.remote_enabled: bool = True
        self.blocked_devices: list[dict] = []  # [{id, name, ip, blocked_at}]
        self.load()

    def load(self) -> None:
        p = config_file()
        with self.lock:
            if p.is_file():
                try:
                    data = json.loads(p.read_text(encoding="utf-8"))
                    code = str(data.get("pair_code", "")).strip()
                    if len(code) == 6 and code.isdigit():
                        self.pair_code = code
                    if "share_all" in data:
                        self.share_all = bool(data["share_all"])
                    if "auto_start" in data:
                        self.auto_start = bool(data["auto_start"])
                    if "remote_enabled" in data:
                        self.remote_enabled = bool(data["remote_enabled"])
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
                except Exception:
                    pass
            self.save_locked()

    def save_locked(self) -> None:
        try:
            payload = {
                "pair_code": self.pair_code,
                "share_all": self.share_all,
                "shared_folders": self.shared_folders,
                "port": self.port,
                "auto_start": self.auto_start,
                "remote_enabled": self.remote_enabled,
                "blocked_devices": self.blocked_devices,
            }
            config_file().write_text(json.dumps(payload, indent=2), encoding="utf-8")
        except OSError:
            pass

    def rotate_code(self) -> str:
        with self.lock:
            self.pair_code = f"{secrets.randbelow(1_000_000):06d}"
            self.save_locked()
            return self.pair_code

    def set_code(self, code: str) -> None:
        with self.lock:
            self.pair_code = code
            self.save_locked()

    def set_share_all(self, allow_all: bool) -> None:
        with self.lock:
            self.share_all = bool(allow_all)
            self.save_locked()

    def set_remote_enabled(self, enabled: bool) -> None:
        with self.lock:
            self.remote_enabled = bool(enabled)
            self.save_locked()

    def add_folder(self, folder: str) -> bool:
        if not folder or not os.path.isdir(folder):
            return False
        norm = os.path.abspath(folder)
        with self.lock:
            if not any(_same_path(existing, norm) for existing in self.shared_folders):
                self.shared_folders.append(norm)
                self.save_locked()
            return True

    def remove_folder(self, folder: str) -> bool:
        norm = os.path.abspath(folder)
        with self.lock:
            before = len(self.shared_folders)
            self.shared_folders = [f for f in self.shared_folders if not _same_path(f, norm)]
            if len(self.shared_folders) != before:
                self.save_locked()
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
UPNP_STATUS: dict[str, str] = {"state": "idle", "external_ip": "", "detail": ""}
ON_STATE_CHANGE = None


def _notify_state_change() -> None:
    cb = ON_STATE_CHANGE
    if cb is not None:
        try:
            cb()
        except Exception:
            pass


def _same_path(a: str, b: str) -> bool:
    return os.path.normcase(os.path.realpath(a)) == os.path.normcase(os.path.realpath(b))


def is_path_allowed(target: str) -> bool:
    if not target:
        return False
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
    for label in ("Downloads", "Videos", "Desktop", "Documents", "Music", "Pictures"):
        p = home / label
        if p.is_dir():
            out.append({"name": label, "path": str(p), "kind": "shortcut"})
    return out


def is_video_file(name: str) -> bool:
    return os.path.splitext(name)[1].lower() in VIDEO_EXTS


def is_audio_file(name: str) -> bool:
    return os.path.splitext(name)[1].lower() in AUDIO_EXTS


def send_json(handler: BaseHTTPRequestHandler, status: int, payload: dict) -> None:
    data = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    handler.send_response(status)
    handler.send_header("Content-Type", "application/json; charset=utf-8")
    handler.send_header("Content-Length", str(len(data)))
    handler.send_header("Cache-Control", "no-store")
    handler.end_headers()
    handler.wfile.write(data)


class FastHTTPServer(ThreadingHTTPServer):
    daemon_threads = True
    allow_reuse_address = True

    def server_bind(self) -> None:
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


def ensure_upnp_mapping(port: int) -> None:
    lan_ip = primary_lan_ip()
    if not lan_ip:
        with RUNTIME_LOCK:
            UPNP_STATUS.update({"state": "unavailable", "external_ip": "", "detail": "No active LAN IP"})
        _notify_state_change()
        return
    try:
        found = _ssdp_find_igd()
        if not found:
            with RUNTIME_LOCK:
                UPNP_STATUS.update({"state": "no_igd", "external_ip": "", "detail": "Router UPnP off (Tailscale supported)"})
            _notify_state_change()
            return
        ctrl_url, svc = found
        _upnp_soap(
            ctrl_url,
            svc,
            "AddPortMapping",
            "<NewRemoteHost></NewRemoteHost>"
            f"<NewExternalPort>{port}</NewExternalPort>"
            "<NewProtocol>TCP</NewProtocol>"
            f"<NewInternalPort>{port}</NewInternalPort>"
            f"<NewInternalClient>{lan_ip}</NewInternalClient>"
            "<NewEnabled>1</NewEnabled>"
            "<NewPortMappingDescription>AnyVideo PC Bridge</NewPortMappingDescription>"
            "<NewLeaseDuration>0</NewLeaseDuration>",
        )
        ext_resp = _upnp_soap(ctrl_url, svc, "GetExternalIPAddress", "")
        em = re.search(r"<NewExternalIPAddress>([^<]+)</NewExternalIPAddress>", ext_resp)
        ext_ip = em.group(1).strip() if em else ""
        with RUNTIME_LOCK:
            UPNP_STATUS.update({
                "state": "mapped",
                "external_ip": ext_ip,
                "ctrl_url": ctrl_url,
                "svc": svc,
                "detail": f"Port {port} forwarded via UPnP" if ext_ip else "UPnP mapped",
            })
        _notify_state_change()
    except Exception as e:
        with RUNTIME_LOCK:
            UPNP_STATUS.update({"state": "error", "external_ip": "", "detail": str(e)[:80]})
        _notify_state_change()


def remove_upnp_mapping(port: int) -> None:
    with RUNTIME_LOCK:
        ctrl_url = UPNP_STATUS.get("ctrl_url", "")
        svc = UPNP_STATUS.get("svc", "")
        UPNP_STATUS.update({"state": "idle", "external_ip": "", "ctrl_url": "", "svc": "", "detail": ""})
    if ctrl_url and svc:
        try:
            _upnp_soap(
                ctrl_url,
                svc,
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


def check_code(client: str, provided: str) -> int:
    """0 = correct, 1 = wrong or missing, 2 = locked out. Counts distinct wrong codes."""
    expected = CONFIG.pair_code
    with STRIKE_LOCK:
        now = time.monotonic()
        mine = STRIKES.setdefault(client, [set(), now, 0.0])
        total = STRIKES.setdefault("*", [set(), now, 0.0])
        if mine[2] > now or total[2] > now:
            return 2
        if hmac.compare_digest(provided.encode(), expected.encode()):
            return 0
        if not provided:
            return 1
        for entry, item, limit in ((mine, provided[:16], 5), (total, client + "|" + provided[:16], 30)):
            if now - entry[1] > 600:
                entry[0].clear()
                entry[1] = now
            entry[0].add(item)
            if len(entry[0]) >= limit:
                entry[2] = now + 600
                entry[0].clear()
        return 1


def connected_devices_snapshot(stale_seconds: float = 30.0) -> list[dict]:
    now = time.monotonic()
    out: list[dict] = []
    with RUNTIME_LOCK:
        for s in SESSIONS.values():
            if not s.get("revoked") and s.get("authenticated") and (now - s.get("last_seen", 0.0) <= stale_seconds):
                out.append({
                    "id": s["id"],
                    "name": s["name"],
                    "ip": s["ip"],
                    "mode": s["mode"],
                    "last_seen": s["last_seen"],
                    "age_sec": int(now - s["last_seen"]),
                })
    out.sort(key=lambda d: d["last_seen"], reverse=True)
    return out


def disconnect_device(device_key: str) -> bool:
    changed = False
    with RUNTIME_LOCK:
        for s in SESSIONS.values():
            if s["id"] == device_key or s["ip"] == device_key:
                s["revoked"] = True
                s["authenticated"] = False
                s["token"] = ""
                changed = True
    if changed:
        _notify_state_change()
    return changed


def block_device(device_key: str, name: str = "", ip: str = "") -> None:
    target_id = device_key
    target_name = name
    target_ip = ip
    with RUNTIME_LOCK:
        for s in SESSIONS.values():
            if s["id"] == device_key or s["ip"] == device_key:
                target_id = s["id"]
                target_name = target_name or s["name"]
                target_ip = target_ip or s["ip"]
                s["revoked"] = True
                s["authenticated"] = False
                s["token"] = ""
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
            self.connection.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        except OSError:
            pass

    def log_message(self, fmt: str, *args) -> None:
        return

    def _query(self) -> tuple[str, dict[str, str]]:
        parsed = urlparse(self.path)
        qs = {k: v[0] for k, v in parse_qs(parsed.query).items()}
        return parsed.path, qs

    def _client_ip(self) -> str:
        return (self.client_address[0] or "").strip()

    def _device_id(self, qs: dict[str, str]) -> str:
        hdr = (self.headers.get("X-AnyVideo-Device-Id") or "").strip()
        return (hdr or qs.get("deviceId") or self._client_ip())[:64]

    def _device_name(self, qs: dict[str, str]) -> str:
        hdr = (self.headers.get("X-AnyVideo-Device-Name") or "").strip()
        return (hdr or qs.get("deviceName") or f"Phone ({self._client_ip()})")[:64]

    def _is_loopback_ip(self) -> bool:
        return self._client_ip() in ("127.0.0.1", "::1", "::ffff:127.0.0.1")

    def _is_usb_local(self) -> bool:
        if not self._is_loopback_ip():
            return False
        if any(self.headers.get(h) is not None for h in ("X-Forwarded-For", "Forwarded")):
            return False
        host = (self.headers.get("Host") or "").strip().lower()
        if host.rfind(":") > host.rfind("]"):
            host = host[:host.rfind(":")]
        return host in ("127.0.0.1", "localhost", "[::1]")

    def _provided_token(self, qs: dict[str, str]) -> str:
        hdr = (self.headers.get("X-AnyVideo-Session") or "").strip()
        return hdr if hdr else (qs.get("token") or "").strip()

    def _provided_code(self, qs: dict[str, str]) -> str:
        hdr = (self.headers.get("X-AnyVideo-Code") or "").strip()
        return hdr if hdr else (qs.get("code") or "").strip()

    def _is_authorized(self, qs: dict[str, str]) -> tuple[bool, bool]:
        """Returns (authorized, revoked_by_pc)."""
        dev_id = self._device_id(qs)
        ip = self._client_ip()
        mode = "USB" if self._is_usb_local() else classify_connection_mode(ip)
        now = time.monotonic()

        with RUNTIME_LOCK:
            sess = SESSIONS.get(dev_id)
            if sess is not None:
                sess["last_seen"] = now
                sess["ip"] = ip
                sess["mode"] = mode
                if sess.get("revoked"):
                    # Remain disconnected unless USB reconnects fresh or device re-pairs
                    return False, True
                tok = self._provided_token(qs)
                if sess.get("authenticated") and tok and hmac.compare_digest(tok, sess.get("token", "")):
                    return True, False

        if self._is_usb_local() or not CONFIG.pair_required or not CONFIG.pair_code:
            # Record active USB session cleanly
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

        code = self._provided_code(qs)
        if code and check_code(ip, code) == 0:
            self._open_authenticated_session(dev_id, self._device_name(qs), ip, mode)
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
        raw = self.rfile.read(length) if length > 0 else b"{}"
        return json.loads(raw.decode("utf-8"))

    def _send_file(self, path: str, head_only: bool) -> None:
        if not path or not os.path.isfile(path):
            send_json(self, 404, {"error": "File not found"})
            return
        if not is_path_allowed(path):
            send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
            return
        try:
            st = os.stat(path)
        except OSError as e:
            send_json(self, 403, {"error": str(e)})
            return

        size = st.st_size
        mime, _ = mimetypes.guess_type(path)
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
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.end_headers()
                return
            if start < 0 or start >= size or end < start:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.end_headers()
                return
            end = min(end, size - 1)
            status = 206

        length = max(0, end - start + 1)
        self.close_connection = True
        self.send_response(status)
        self.send_header("Connection", "close")
        self.send_header("Content-Type", mime)
        self.send_header("Accept-Ranges", "bytes")
        self.send_header("Content-Length", str(length))
        if status == 206:
            self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
        self.send_header(
            "Content-Disposition",
            f'inline; filename="{os.path.basename(path).replace(chr(34), "_")}"',
        )
        self.end_headers()
        if head_only or length == 0:
            return

        try:
            self.connection.setsockopt(socket.SOL_SOCKET, socket.SO_SNDBUF, 256 * 1024)
        except OSError:
            pass

        try:
            with open(path, "rb") as f:
                f.seek(start)
                remaining = length
                while remaining > 0:
                    chunk = f.read(min(STREAM_CHUNK, remaining))
                    if not chunk:
                        break
                    self.wfile.write(chunk)
                    remaining -= len(chunk)
                self.wfile.flush()
        except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
            pass

    def do_HEAD(self) -> None:
        route, qs = self._query()
        if route == "/api/file":
            if self._check_blocked(qs):
                return
            ok, _ = self._is_authorized(qs)
            if not ok:
                self.send_response(401)
                self.end_headers()
                return
            self._send_file(qs.get("path", ""), head_only=True)
        else:
            send_json(self, 404, {"error": "Not found"})

    def do_GET(self) -> None:
        route, qs = self._query()
        try:
            if route == "/api/ping":
                if self._check_blocked(qs):
                    return
                dev_id = self._device_id(qs)
                ok, revoked = self._is_authorized(qs)
                if revoked:
                    send_json(self, 403, {"ok": False, "disconnected": True, "error": "Disconnected by PC"})
                    return
                pair_needed = CONFIG.pair_required and not self._is_usb_local()
                with RUNTIME_LOCK:
                    tok = (SESSIONS.get(dev_id) or {}).get("token", "") if ok else ""
                    mode = (SESSIONS.get(dev_id) or {}).get("mode", classify_connection_mode(self._client_ip()))
                send_json(self, 200, {
                    "ok": True,
                    "host": socket.gethostname(),
                    "platform": sys.platform,
                    "version": VERSION,
                    "mode": mode,
                    "pairRequired": pair_needed,
                    "authenticated": ok,
                    "sessionToken": tok,
                })
            elif route == "/api/roots":
                if not self._require_auth(qs):
                    return
                send_json(self, 200, {
                    "host": socket.gethostname(),
                    "shortcuts": list_quick_folders(),
                    "drives": list_drives(),
                })
            elif route == "/api/list":
                if not self._require_auth(qs):
                    return
                target = qs.get("path", "")
                if not target or not os.path.isdir(target):
                    send_json(self, 404, {"error": "Folder not found"})
                    return
                if not is_path_allowed(target):
                    send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
                    return
                entries = []
                with os.scandir(target) as it:
                    for entry in it:
                        try:
                            if not CONFIG.share_all and not is_path_allowed(entry.path):
                                continue
                            st = entry.stat(follow_symlinks=False)
                            is_dir = entry.is_dir(follow_symlinks=False)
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
            elif route == "/api/file":
                if not self._require_auth(qs):
                    return
                self._send_file(qs.get("path", ""), head_only=False)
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
        if not folder or not os.path.isdir(folder):
            send_json(self, 404, {"error": "Target folder not found"})
            return
        if not is_path_allowed(folder):
            send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
            return
        if not name:
            send_json(self, 400, {"error": "Missing file name"})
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
            send_json(self, 411, {"error": "Content-Length required"})
            return
        remaining = int(length_hdr)
        tmp = dest + ".nordtmp"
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
                with RUNTIME_LOCK:
                    SESSIONS.pop(dev_id, None)
                _notify_state_change()
                send_json(self, 200, {"ok": True})
                return

            if route == "/api/pair":
                if self._check_blocked(qs):
                    return
                body = self._read_json()
                code = str(body.get("code", "")).strip()
                dev_id = str(body.get("deviceId") or self._device_id(qs)).strip()[:64]
                dev_name = str(body.get("deviceName") or self._device_name(qs)).strip()[:64]
                ip = self._client_ip()
                mode = "USB" if self._is_usb_local() else classify_connection_mode(ip)
                expected = CONFIG.pair_code

                if not CONFIG.pair_required or not expected or self._is_usb_local():
                    result = 0
                else:
                    result = check_code(ip, code)

                if result == 2:
                    send_json(self, 429, {"ok": False, "error": "Too many wrong codes. Wait 10 minutes."})
                elif result == 0:
                    tok = self._open_authenticated_session(dev_id, dev_name, ip, mode)
                    send_json(self, 200, {
                        "ok": True,
                        "host": socket.gethostname(),
                        "mode": mode,
                        "sessionToken": tok,
                    })
                else:
                    send_json(self, 403, {"ok": False, "error": "Wrong pairing code"})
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
                if not parent or not os.path.isdir(parent) or not name:
                    send_json(self, 400, {"error": "Invalid folder path or name"})
                    return
                if not is_path_allowed(parent):
                    send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
                    return
                dest = os.path.join(parent, name)
                os.makedirs(dest, exist_ok=True)
                send_json(self, 200, {"ok": True, "path": dest})
            elif route == "/api/rename":
                target = body.get("path", "")
                new_name = os.path.basename(body.get("newName", "").strip())
                if not target or not os.path.exists(target) or not new_name:
                    send_json(self, 400, {"error": "Invalid path or new name"})
                    return
                if not is_path_allowed(target):
                    send_json(self, 403, {"error": "Folder is not shared in AnyVideo PC Bridge"})
                    return
                dest = os.path.join(os.path.dirname(target), new_name)
                os.rename(target, dest)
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
        if not target or not os.path.exists(target):
            send_json(self, 404, {"error": "Item not found"})
            return
        if not is_path_allowed(target) or not is_safe_delete_target(target):
            send_json(self, 403, {"error": "Refusing to delete a protected root or unshared folder"})
            return
        try:
            if os.path.isdir(target):
                shutil.rmtree(target)
            else:
                os.remove(target)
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


def adb_reverse_loop(adb: str, port: int, stop_event: threading.Event) -> None:
    last_active: tuple[str, ...] | None = None
    rule = f"tcp:{port}"
    kwargs: dict = {"capture_output": True, "text": True, "timeout": 5}
    if os.name == "nt":
        kwargs["creationflags"] = getattr(subprocess, "CREATE_NO_WINDOW", 0)
    while not stop_event.is_set():
        active: list[str] = []
        try:
            for serial in connected_adb_serials(adb):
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
        stop_event.wait(4.0)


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

class BridgeController:
    def __init__(self, host: str = "0.0.0.0", port: int = DEFAULT_PORT, pair_required: bool = True, enable_upnp: bool = True) -> None:
        self.host = host
        self.port = port
        self.enable_upnp = enable_upnp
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
            if self.enable_upnp and CONFIG.remote_enabled:
                threading.Thread(target=ensure_upnp_mapping, args=(self.port,), daemon=True).start()

        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        return True

    def refresh_remote_mapping(self) -> None:
        if self.host == "0.0.0.0" and CONFIG.remote_enabled:
            threading.Thread(target=ensure_upnp_mapping, args=(self.port,), daemon=True).start()
        else:
            threading.Thread(target=remove_upnp_mapping, args=(self.port,), daemon=True).start()

    def stop(self) -> None:
        self.stop_event.set()
        if self.server is not None:
            try:
                self.server.shutdown()
                self.server.server_close()
            except Exception:
                pass
            self.server = None
        if self.enable_upnp:
            remove_upnp_mapping(self.port)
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
