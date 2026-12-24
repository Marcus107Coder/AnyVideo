#!/usr/bin/env python3
"""Nord Player USB/LAN PC File Bridge (zero dependencies, Python 3 stdlib).

Exposes PC drives & quick folders over HTTP with:
- Byte-Range streaming for instant seeking in large 4K Remuxes
- Two-way file operations: list, download, upload, mkdir, rename, delete
- Automatic `adb reverse tcp:8765 tcp:8765` tunnel over USB cable
"""

import argparse
import ctypes
import hmac
import json
import mimetypes
import os
import secrets
import shutil
import socket
import string
import subprocess
import sys
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, quote, urlparse

VERSION = "1.4"
DEFAULT_PORT = 8765
DISCOVERY_PORT = 8766
PAIR_CODE = ""
PAIR_REQUIRED = True
ADB_CANDIDATES = [
    r"C:\platform-tools\adb.exe",
    os.path.expandvars(r"%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe"),
    "adb",
]
VIDEO_EXTS = {
    ".mkv", ".mp4", ".m4v", ".mov", ".avi", ".webm", ".ts", ".m2ts",
    ".mts", ".flv", ".wmv", ".mpg", ".mpeg", ".3gp", ".ogv", ".vob",
}
AUDIO_EXTS = {
    ".mp3", ".flac", ".m4a", ".aac", ".opus", ".ogg", ".wav", ".wma",
    ".mka", ".ac3", ".eac3", ".ec3", ".alac",
}
STREAM_CHUNK = 256 * 1024  # 256 KiB chunks for high-throughput Wi-Fi 6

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


def find_adb() -> str | None:
    for candidate in ADB_CANDIDATES:
        if os.path.isabs(candidate):
            if os.path.isfile(candidate):
                return candidate
        elif shutil.which(candidate):
            return candidate
    return None


def list_drives() -> list[dict]:
    drives = []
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
        usage = shutil.disk_usage("/")
        drives.append({
            "name": "Root (/)",
            "path": "/",
            "free": usage.free,
            "total": usage.total,
            "kind": "drive",
        })
    return drives


def list_quick_folders() -> list[dict]:
    home = Path.home()
    out = []
    for label in ("Downloads", "Videos", "Desktop", "Documents", "Music", "Pictures"):
        p = home / label
        if p.is_dir():
            out.append({"name": label, "path": str(p), "kind": "shortcut"})
    return out


def is_safe_delete_target(target: str) -> bool:
    norm = os.path.normcase(os.path.abspath(target))
    home = os.path.normcase(os.path.abspath(str(Path.home())))
    if norm == home:
        return False
    drive, rest = os.path.splitdrive(norm)
    if rest in ("", "\\", "/"):
        return False
    return True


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


def local_lan_ips() -> list[str]:
    ips: list[str] = []
    try:
        for info in socket.getaddrinfo(socket.gethostname(), None, socket.AF_INET):
            ip = info[4][0]
            if not ip.startswith("127.") and ip not in ips:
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
    return ips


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
                    "pairRequired": PAIR_REQUIRED,
                }).encode("utf-8")
                try:
                    sock.sendto(payload, addr)
                except OSError:
                    pass
    finally:
        sock.close()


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
        if sys.stdout is None:
            return
        # Keep console output compact and readable
        msg = fmt % args
        if "/api/ping" not in msg:
            print(f"[{time.strftime('%H:%M:%S')}] {self.client_address[0]} {msg}")

    def _query(self) -> tuple[str, dict[str, str]]:
        parsed = urlparse(self.path)
        qs = {k: v[0] for k, v in parse_qs(parsed.query).items()}
        return parsed.path, qs

    def _is_loopback(self) -> bool:
        ip = (self.client_address[0] or "").strip()
        return ip in ("127.0.0.1", "::1", "::ffff:127.0.0.1")

    def _provided_code(self, qs: dict[str, str]) -> str:
        hdr = (self.headers.get("X-AnyVideo-Code") or "").strip()
        return hdr if hdr else (qs.get("code") or "").strip()

    def _is_authorized(self, qs: dict[str, str]) -> bool:
        if not PAIR_REQUIRED or self._is_loopback() or not PAIR_CODE:
            return True
        provided = self._provided_code(qs)
        return bool(provided) and hmac.compare_digest(provided, PAIR_CODE)

    def _require_auth(self, qs: dict[str, str]) -> bool:
        if self._is_authorized(qs):
            return True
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
        raw_name = os.path.basename(path)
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
            if not self._is_authorized(qs):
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
                pair_needed = PAIR_REQUIRED and not self._is_loopback()
                send_json(self, 200, {
                    "ok": True,
                    "host": socket.gethostname(),
                    "platform": sys.platform,
                    "version": VERSION,
                    "pairRequired": pair_needed,
                    "authenticated": self._is_authorized(qs),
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
                entries = []
                with os.scandir(target) as it:
                    for entry in it:
                        try:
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
                if parent and os.path.normcase(parent) == os.path.normcase(target.rstrip("\\/")):
                    parent = ""
                elif len(parent) == 2 and parent[1] == ":":
                    parent += "\\"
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
            if route == "/api/pair":
                body = self._read_json()
                code = str(body.get("code", "")).strip()
                if not PAIR_REQUIRED or not PAIR_CODE or (code and hmac.compare_digest(code, PAIR_CODE)):
                    send_json(self, 200, {"ok": True, "host": socket.gethostname()})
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
                dest = os.path.join(parent, name)
                os.makedirs(dest, exist_ok=True)
                send_json(self, 200, {"ok": True, "path": dest})
            elif route == "/api/rename":
                target = body.get("path", "")
                new_name = os.path.basename(body.get("newName", "").strip())
                if not target or not os.path.exists(target) or not new_name:
                    send_json(self, 400, {"error": "Invalid path or new name"})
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
        if not is_safe_delete_target(target):
            send_json(self, 403, {"error": "Refusing to delete a protected root folder"})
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
    proc = subprocess.run(
        [adb, "devices"],
        capture_output=True, text=True, timeout=5,
        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
    )
    serials: list[str] = []
    for line in proc.stdout.splitlines()[1:]:
        parts = line.split()
        if len(parts) >= 2 and parts[1] == "device":
            serials.append(parts[0])
    return serials


def restart_adb_server(adb: str) -> None:
    flags = getattr(subprocess, "CREATE_NO_WINDOW", 0) | getattr(subprocess, "DETACHED_PROCESS", 0)
    try:
        subprocess.run(
            [adb, "kill-server"],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            timeout=5, creationflags=flags,
        )
    except Exception:
        pass
    try:
        subprocess.run(
            [adb, "start-server"],
            stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
            timeout=10, creationflags=flags,
        )
    except Exception:
        pass


def adb_reverse_loop(adb: str, port: int, stop_event: threading.Event) -> None:
    last_active: tuple[str, ...] | None = None
    empty_polls = 0
    rule = f"tcp:{port}"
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
                lst = subprocess.run(
                    [adb, "-s", serial, "reverse", "--list"],
                    capture_output=True, text=True, timeout=5,
                    creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                )
                already_mapped = lst.returncode == 0 and rule in lst.stdout
                if already_mapped:
                    active.append(serial)
                else:
                    proc = subprocess.run(
                        [adb, "-s", serial, "reverse", rule, rule],
                        capture_output=True, text=True, timeout=5,
                        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                    )
                    if proc.returncode == 0:
                        active.append(serial)
        except Exception:
            pass
        cur = tuple(sorted(active))
        if cur != last_active:
            if sys.stdout is not None:
                if cur:
                    joined = ", ".join(cur)
                    print(f"[USB] Tunnel active ({joined}): phone 127.0.0.1:{port} -> PC 127.0.0.1:{port}")
                else:
                    print("[USB] Waiting for phone (plug in USB with USB Debugging on)...")
            last_active = cur
        stop_event.wait(6.0)


def main() -> None:
    global PAIR_CODE, PAIR_REQUIRED
    parser = argparse.ArgumentParser(description="AnyVideo PC File Bridge (USB + Wi-Fi)")
    parser.add_argument("--host", default="0.0.0.0", help="Bind address (default 0.0.0.0 for Wi-Fi + USB)")
    parser.add_argument("--usb-only", action="store_true", help="Bind 127.0.0.1 for USB only")
    parser.add_argument("--port", type=int, default=DEFAULT_PORT, help="TCP port")
    parser.add_argument("--code", default="", help="Fixed 6-digit pairing code for Wi-Fi")
    parser.add_argument("--no-pair", action="store_true", help="Disable Wi-Fi pairing code check")
    args = parser.parse_args()
    if args.usb_only:
        args.host = "127.0.0.1"

    PAIR_REQUIRED = not args.no_pair
    PAIR_CODE = args.code.strip() or f"{secrets.randbelow(1_000_000):06d}"

    for stream in (sys.stdout, sys.stderr):
        if stream is not None and hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(line_buffering=True)
            except Exception:
                pass

    adb = find_adb()
    stop_event = threading.Event()
    if adb:
        try:
            flags = getattr(subprocess, "CREATE_NO_WINDOW", 0) | getattr(subprocess, "DETACHED_PROCESS", 0)
            subprocess.run(
                [adb, "start-server"],
                stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                timeout=10, creationflags=flags,
            )
        except Exception:
            pass
        t = threading.Thread(target=adb_reverse_loop, args=(adb, args.port, stop_event), daemon=True)
        t.start()
    else:
        print("[USB] adb not found — Wi-Fi/manual IP mode only.")

    lan_mode = args.host == "0.0.0.0"
    if lan_mode:
        td = threading.Thread(target=udp_discovery_loop, args=(args.port, True, stop_event), daemon=True)
        td.start()

    try:
        server = FastHTTPServer((args.host, args.port), BridgeHandler)
    except OSError as e:
        if sys.stderr is not None:
            print(f"[ERROR] Port {args.port} is already in use or blocked ({e}). Close the other bridge window first.")
        return
    if sys.stdout is not None:
        print(f"AnyVideo PC Bridge v{VERSION} listening on http://{args.host}:{args.port}")
        print(f"PC Name: {socket.gethostname()}")
        if lan_mode:
            for ip in local_lan_ips():
                print(f"[Wi-Fi] Connect from any phone: http://{ip}:{args.port}")
            if PAIR_REQUIRED:
                print(f"[Wi-Fi] 6-digit Pairing Code (unlimited tries): {PAIR_CODE}")
        print("[USB] Plugging in over USB auto-authorizes without a pairing code.")
        print("Keep this window open while browsing/playing PC files. Press Ctrl+C to stop.\n")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nStopping bridge...")
    finally:
        stop_event.set()
        server.server_close()
        if adb:
            try:
                for serial in connected_adb_serials(adb):
                    subprocess.run(
                        [adb, "-s", serial, "reverse", "--remove", f"tcp:{args.port}"],
                        capture_output=True, timeout=3,
                        creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0),
                    )
            except Exception:
                pass


if __name__ == "__main__":
    main()
