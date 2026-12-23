#!/usr/bin/env -S uv run --quiet --script
# /// script
# requires-python = ">=3.11"
# dependencies = ["zeroconf>=0.132", "pillow>=10"]
# ///
"""localcast — share local videos with the localcast TV app, or play from other sources, over the LAN.

Protocol (shared with the phone app; spec: localcast/protocol/.../Protocol.kt):
  v1  GET /api/info, /api/browse[?dir=ID], /media/ID (Range), /thumb/ID
  v2  GET /api/video/ID (chapters), /frame/ID?t=&w=, /api/search?q=, /api/recent, /image/ID?w=,
      /hls/ID/index.m3u8 (+ segments), /api/subs/ID + /sub/SUBID (sidecar subtitles)
      — advertised in /api/info "features"
Servers announce themselves via mDNS as _localcast._tcp.
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import mimetypes
import os
import re
import shutil
import socket
import subprocess
import sys
import threading
from concurrent.futures import ThreadPoolExecutor
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import parse_qs, unquote, urlsplit

import features as F

PROTOCOL = 2
FEATURES = ["chapters", "frames", "search", "recent", "photos", "transcode", "subtitles"]
SERVICE_TYPE = "_localcast._tcp.local."
DEFAULT_PORT = 8790
VIDEO_EXTS = {".mp4", ".m4v", ".mkv", ".mov", ".webm", ".avi", ".3gp", ".ts", ".mts", ".m2ts"}
MIME_OVERRIDES = {
    ".mkv": "video/x-matroska", ".webm": "video/webm", ".mov": "video/quicktime",
    ".ts": "video/mp2t", ".mts": "video/mp2t", ".m2ts": "video/mp2t", ".3gp": "video/3gpp",
    ".m4v": "video/mp4", ".avi": "video/x-msvideo",
}
SUB_EXTS = {".srt", ".vtt", ".ass", ".ssa"}
SUB_DIRS = {"subs", "subtitles", "sub"}
SUB_MIME = {".srt": "application/x-subrip", ".vtt": "text/vtt", ".ass": "text/x-ssa", ".ssa": "text/x-ssa"}
SUB_MAX = 20
SUB_MAX_BYTES = 8 << 20
CHUNK = 1 << 20
CACHE_DIR = Path(os.environ.get("XDG_CACHE_HOME", Path.home() / ".cache")) / "localcast"


# ---------------------------------------------------------------- ids & paths

def encode_id(path: Path) -> str:
    return base64.urlsafe_b64encode(str(path).encode()).decode().rstrip("=")


def decode_id(vid: str) -> Path:
    pad = "=" * (-len(vid) % 4)
    return Path(base64.urlsafe_b64decode(vid + pad).decode())


class Library:
    """The set of shared roots; every path handed out or accepted must live inside one."""

    def __init__(self, roots: list[Path]):
        self.roots = [r.resolve() for r in roots]

    def resolve(self, vid: str) -> Path | None:
        """Decode an id to a real path inside a shared root, or None (bad id / traversal / symlink escape)."""
        try:
            p = decode_id(vid).resolve()
        except (ValueError, UnicodeDecodeError, OSError):
            return None
        for root in self.roots:
            if p == root or root in p.parents:
                return p
        return None


# ---------------------------------------------------------------- range parsing

class RangeError(ValueError):
    pass


def parse_range(header: str | None, size: int) -> tuple[int, int] | None:
    """Return inclusive (start, end) for a single-range header, None for a full response.

    Raises RangeError for unsatisfiable / malformed ranges (-> 416).
    """
    if not header:
        return None
    m = re.fullmatch(r"\s*bytes=(\d*)-(\d*)\s*", header)
    if not m or (m[1] == "" and m[2] == ""):
        raise RangeError(header)
    if m[1] == "":  # suffix: last N bytes
        n = int(m[2])
        if n == 0 or size == 0:
            raise RangeError(header)
        return max(0, size - n), size - 1
    start = int(m[1])
    end = int(m[2]) if m[2] else size - 1
    if start >= size or end < start:
        raise RangeError(header)
    return start, min(end, size - 1)


# ---------------------------------------------------------------- metadata & thumbs

class MetaCache:
    """ffprobe results, persisted and keyed by path+size+mtime."""

    def __init__(self, path: Path):
        self.path = path
        self.lock = threading.Lock()
        try:
            self.data = json.loads(path.read_text())
        except (OSError, ValueError):
            self.data = {}
        self.dirty = False

    @staticmethod
    def key(p: Path, st: os.stat_result) -> str:
        return f"{p}|{st.st_size}|{int(st.st_mtime)}"

    def get(self, p: Path, st: os.stat_result) -> dict:
        k = self.key(p, st)
        with self.lock:
            if k in self.data:
                return self.data[k]
        meta = probe(p)
        with self.lock:
            self.data[k] = meta
            self.dirty = True
        return meta

    def save(self) -> None:
        with self.lock:
            if not self.dirty:
                return
            self.path.parent.mkdir(parents=True, exist_ok=True)
            tmp = self.path.with_suffix(".tmp")
            tmp.write_text(json.dumps(self.data))
            tmp.replace(self.path)
            self.dirty = False


def probe(p: Path) -> dict:
    try:
        out = subprocess.run(
            ["ffprobe", "-v", "error", "-select_streams", "v:0",
             "-show_entries", "stream=width,height:stream_tags=rotate:stream_side_data=rotation:format=duration",
             "-of", "json", str(p)],
            capture_output=True, text=True, timeout=20,
        ).stdout
        j = json.loads(out or "{}")
    except (subprocess.TimeoutExpired, ValueError, OSError):
        return {"durationMs": 0, "width": 0, "height": 0}
    s = (j.get("streams") or [{}])[0]
    w, h = s.get("width", 0), s.get("height", 0)
    rot = s.get("tags", {}).get("rotate")
    for sd in s.get("side_data_list", []) or []:
        rot = sd.get("rotation", rot)
    if rot is not None and abs(int(float(rot))) % 180 == 90:
        w, h = h, w
    try:
        dur = int(float(j.get("format", {}).get("duration", 0)) * 1000)
    except (TypeError, ValueError):
        dur = 0
    return {"durationMs": dur, "width": w, "height": h}


class Thumbs:
    def __init__(self, cache_dir: Path, meta: MetaCache):
        self.dir = cache_dir / "thumbs"
        self.dir.mkdir(parents=True, exist_ok=True)
        self.meta = meta
        self.locks: dict[str, threading.Lock] = {}
        self.locks_guard = threading.Lock()

    def get(self, p: Path) -> Path | None:
        st = p.stat()
        name = hashlib.sha1(MetaCache.key(p, st).encode()).hexdigest() + ".jpg"
        out = self.dir / name
        if out.exists():
            return out
        with self.locks_guard:
            lock = self.locks.setdefault(name, threading.Lock())
        with lock:
            if out.exists():
                return out
            dur = self.meta.get(p, st)["durationMs"] / 1000
            seek = min(dur * 0.1, 30) if dur > 1 else 0
            tmp = out.with_suffix(".part.jpg")
            # Retry from the first frame: some files (e.g. GNOME screencasts) can't be decoded after a seek.
            for ss in dict.fromkeys((seek, 0)):
                tmp.unlink(missing_ok=True)
                r = subprocess.run(
                    ["ffmpeg", "-v", "error", "-y", "-ss", f"{ss:.2f}", "-i", str(p), "-frames:v", "1",
                     "-vf", "scale=480:-2:out_range=full,format=yuvj420p", "-q:v", "5", str(tmp)],
                    capture_output=True, timeout=60,
                )
                if r.returncode == 0 and tmp.exists():
                    tmp.replace(out)
                    return out
            tmp.unlink(missing_ok=True)
            return None


# ---------------------------------------------------------------- HTTP

def is_video(p: Path) -> bool:
    return p.suffix.lower() in VIDEO_EXTS


def is_sub(p: Path) -> bool:
    return p.suffix.lower() in SUB_EXTS


def sub_matches(video: Path, sub_name: str) -> bool:
    """Same stem as the video, optionally followed by a separator and tags (Movie.en.srt) — see Subtitles.kt."""
    v, s = video.stem.lower(), Path(sub_name).stem.lower()
    return s == v or (s.startswith(v) and s[len(v)] in "._- [(")


def find_subs(video: Path) -> list[tuple[Path, str, bool]]:
    """(path, display name, matched) for a video's sidecar subtitles; mirrors Subtitles.select in Subtitles.kt.

    Candidates: subtitle files next to the video, directly in a Subs/ folder, or in Subs/<name>/. Matched ones only
    (exact name first); when nothing matches, every file next to the video and directly in Subs/.
    """
    cands: list[tuple[Path, str, str | None]] = []  # (path, name, dir)

    def files(d: Path):
        try:
            return sorted(e for e in d.iterdir() if not e.name.startswith("."))
        except OSError:
            return []

    for e in files(video.parent):
        if e.is_file() and is_sub(e):
            cands.append((e, e.name, None))
        elif e.is_dir() and e.name.lower() in SUB_DIRS:
            for f in files(e):
                if f.is_file() and is_sub(f):
                    cands.append((f, f.name, e.name))
                elif f.is_dir():
                    cands += [(g, g.name, f"{e.name}/{f.name}") for g in files(f) if g.is_file() and is_sub(g)]

    def matched(c) -> bool:
        _, name, d = c
        if d and "/" in d:
            return d.split("/", 1)[1].lower() == video.stem.lower()
        return sub_matches(video, name)

    def display(c) -> str:
        return c[1] if c[2] is None else f"{c[2]}/{c[1]}"

    hits = [c for c in cands if matched(c)]
    chosen = hits or [c for c in cands if c[2] is None or "/" not in c[2]]
    exact = lambda c: not (c[2] is None and Path(c[1]).stem.lower() == video.stem.lower())  # noqa: E731
    chosen.sort(key=lambda c: (exact(c), display(c).lower()))
    return [(c[0], display(c), bool(hits)) for c in chosen[:SUB_MAX]]


def decode_sub(data: bytes) -> str:
    """BOM UTF-8/16, else UTF-8 if clean, else Windows-1252 — same as Subtitles.decode."""
    if data.startswith(b"\xef\xbb\xbf"):
        return data[3:].decode("utf-8", "replace")
    if data.startswith(b"\xff\xfe"):
        return data[2:].decode("utf-16-le", "replace")
    if data.startswith(b"\xfe\xff"):
        return data[2:].decode("utf-16-be", "replace")
    try:
        return data.decode("utf-8")
    except UnicodeDecodeError:
        return data.decode("cp1252", "replace")


def mime_of(p: Path) -> str:
    return MIME_OVERRIDES.get(p.suffix.lower()) or mimetypes.guess_type(p.name)[0] or "application/octet-stream"


class App:
    def __init__(self, name: str, lib: Library, cache_dir: Path):
        self.name = name
        self.lib = lib
        self.meta = MetaCache(cache_dir / "meta.json")
        self.thumbs = Thumbs(cache_dir, self.meta)
        self.pool = ThreadPoolExecutor(max_workers=4)
        self.frames = F.FrameCache(cache_dir)
        self.images = F.ImageCache(cache_dir)
        self.index = F.Index(lib.roots, is_video)
        self.transcoder = F.Transcoder(cache_dir)

    def browse(self, dir_id: str | None) -> dict | None:
        if not dir_id:
            dirs = [self.dir_entry(r) for r in self.lib.roots if r.is_dir()]
            return {"dirs": dirs, "videos": []}
        d = self.lib.resolve(dir_id)
        if d is None or not d.is_dir():
            return None
        dirs, files, images = [], [], []
        for e in sorted(d.iterdir(), key=lambda x: x.name.lower()):
            if e.name.startswith("."):
                continue
            try:
                if e.is_dir():
                    dirs.append(self.dir_entry(e))
                elif e.is_file() and is_video(e):
                    files.append(e)
                elif e.is_file() and F.is_image(e):
                    images.append(e)
            except OSError:
                continue
        videos = list(self.pool.map(self.video_entry, files))
        videos.sort(key=lambda v: v["mtime"], reverse=True)
        photos = list(self.pool.map(self.photo_entry, images))
        self.meta.save()
        return {"dirs": dirs, "videos": videos, "photos": photos}

    def dir_entry(self, d: Path) -> dict:
        try:
            count = sum(1 for e in d.iterdir()
                        if not e.name.startswith(".") and (e.is_dir() or is_video(e) or F.is_image(e)))
        except OSError:
            count = 0
        return {"id": encode_id(d), "name": d.name or str(d), "count": count}

    def video_entry(self, p: Path) -> dict:
        st = p.stat()
        m = self.meta.get(p, st)
        return {"id": encode_id(p), "name": p.name, "size": st.st_size,
                "mtime": int(st.st_mtime * 1000), **m}

    def located_entry(self, p: Path) -> dict:
        """video_entry + where it lives (search / recent / detail results)."""
        return {**self.video_entry(p), "folderId": encode_id(p.parent),
                "folderPath": F.folder_path(p, self.lib.roots)}

    def photo_entry(self, p: Path) -> dict:
        st = p.stat()
        w, h = F.ImageCache.size_of(p)
        return {"id": encode_id(p), "name": p.name, "size": st.st_size,
                "mtime": int(st.st_mtime * 1000), "width": w, "height": h}

    def video_detail(self, p: Path) -> dict:
        return {**self.located_entry(p), "chapters": F.probe_chapters(p)}

    def video_list(self, paths: list[Path]) -> dict:
        videos = list(self.pool.map(self.located_entry, paths))
        self.meta.save()
        return {"videos": videos}


def make_handler(app: App):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        server_version = "localcast/1"

        def log_message(self, fmt, *args):
            if os.environ.get("LOCALCAST_VERBOSE"):
                super().log_message(fmt, *args)

        def send_json(self, obj, code=200):
            body = json.dumps(obj).encode()
            self.send_response(code)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def fail(self, code, msg):
            self.send_json({"error": msg}, code)

        def do_HEAD(self):
            self.do_GET()

        def do_GET(self):
            url = urlsplit(self.path)
            path = unquote(url.path)
            try:
                q = {k: v[0] for k, v in parse_qs(url.query).items()}
                if path == "/api/info":
                    return self.send_json({"name": app.name, "platform": "linux", "protocol": PROTOCOL,
                                           "features": FEATURES})
                if path == "/api/browse":
                    res = app.browse(q.get("dir"))
                    return self.send_json(res) if res is not None else self.fail(404, "no such dir")
                if path.startswith("/media/"):
                    return self.send_media(path[len("/media/"):])
                if path.startswith("/thumb/"):
                    return self.send_thumb(path[len("/thumb/"):])
                if path.startswith("/api/video/"):
                    p = self.video_or_404(path[len("/api/video/"):])
                    return p and self.send_json(app.video_detail(p))
                if path.startswith("/frame/"):
                    return self.send_frame(path[len("/frame/"):], q)
                if path == "/api/search":
                    text = q.get("q", "").strip()
                    if not text:
                        return self.fail(400, "missing q")
                    limit = F.clamp(F.int_arg(q.get("limit"), F.SEARCH_LIMIT_DEFAULT), 1, F.LIST_LIMIT_MAX)
                    return self.send_json(app.video_list(app.index.search(text, limit)))
                if path == "/api/recent":
                    limit = F.clamp(F.int_arg(q.get("limit"), F.RECENT_LIMIT_DEFAULT), 1, F.LIST_LIMIT_MAX)
                    return self.send_json(app.video_list(app.index.recent(limit)))
                if path.startswith("/image/"):
                    return self.send_image(path[len("/image/"):], q)
                if path.startswith("/api/subs/"):
                    p = self.video_or_404(path[len("/api/subs/"):])
                    return p and self.send_json({"subs": [
                        {"id": encode_id(s), "name": name, "format": s.suffix.lower()[1:], "matched": m}
                        for s, name, m in find_subs(p)]})
                if path.startswith("/sub/"):
                    return self.send_sub(path[len("/sub/"):])
                if path.startswith("/hls/"):
                    vid, _, name = path[len("/hls/"):].partition("/")
                    return self.send_hls(vid, name)
                return self.fail(404, "not found")
            except (BrokenPipeError, ConnectionResetError):
                pass

        def video_or_404(self, vid) -> Path | None:
            p = app.lib.resolve(vid)
            if p is None or not p.is_file() or not is_video(p):
                self.fail(404, "no such video")
                return None
            return p

        def send_bytes(self, body: bytes, ctype: str, cache: str = "max-age=86400"):
            self.send_response(200)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(body)))
            if cache:
                self.send_header("Cache-Control", cache)
            self.end_headers()
            if self.command != "HEAD":
                self.wfile.write(body)

        def send_thumb(self, vid):
            p = app.lib.resolve(vid)
            if p is not None and p.is_file() and F.is_image(p):
                t = app.images.get(p, p.stat(), F.THUMB_W)
            elif p is not None and p.is_file() and is_video(p):
                t = app.thumbs.get(p)
            else:
                return self.fail(404, "no such video")
            if t is None:
                return self.fail(500, "thumbnail failed")
            self.send_bytes(t.read_bytes(), "image/jpeg")

        def send_frame(self, vid, q):
            p = self.video_or_404(vid)
            if p is None:
                return
            t = F.int_arg(q.get("t"), 0)
            w = F.clamp(F.int_arg(q.get("w"), F.FRAME_W_DEFAULT), F.FRAME_W_MIN, F.FRAME_W_MAX)
            f = app.frames.get(p, p.stat(), t, w)
            return self.send_bytes(f.read_bytes(), "image/jpeg") if f else self.fail(500, "frame failed")

        def send_image(self, iid, q):
            p = app.lib.resolve(iid)
            if p is None or not p.is_file() or not F.is_image(p):
                return self.fail(404, "no such photo")
            w = F.clamp(F.int_arg(q.get("w"), F.IMAGE_W_DEFAULT), 64, F.IMAGE_W_MAX)
            f = app.images.get(p, p.stat(), w)
            return self.send_bytes(f.read_bytes(), "image/jpeg") if f else self.fail(500, "image failed")

        def send_sub(self, sid):
            p = app.lib.resolve(sid)
            if p is None or not p.is_file() or not is_sub(p) or p.stat().st_size > SUB_MAX_BYTES:
                return self.fail(404, "no such subtitle")
            body = decode_sub(p.read_bytes()).encode("utf-8")
            self.send_bytes(body, SUB_MIME[p.suffix.lower()] + "; charset=utf-8", cache="no-cache")

        def send_hls(self, vid, name):
            p = self.video_or_404(vid)
            if p is None:
                return
            st = p.stat()
            if name == "index.m3u8":
                body = app.transcoder.playlist(p, st)
                if body is None:
                    return self.fail(500, "transcode failed")
                return self.send_bytes(body, "application/vnd.apple.mpegurl", cache="no-cache")
            seg = app.transcoder.segment(p, st, name)
            if seg is None:
                return self.fail(404, "no such segment")
            self.send_bytes(seg.read_bytes(), "video/mp2t")

        def send_media(self, vid):
            p = app.lib.resolve(vid)
            if p is None or not p.is_file() or not is_video(p):
                return self.fail(404, "no such video")
            size = p.stat().st_size
            try:
                rng = parse_range(self.headers.get("Range"), size)
            except RangeError:
                self.send_response(416)
                self.send_header("Content-Range", f"bytes */{size}")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            start, end = rng if rng else (0, size - 1)
            length = end - start + 1 if size else 0
            self.send_response(206 if rng else 200)
            self.send_header("Content-Type", mime_of(p))
            self.send_header("Accept-Ranges", "bytes")
            self.send_header("Content-Length", str(length))
            if rng:
                self.send_header("Content-Range", f"bytes {start}-{end}/{size}")
            self.end_headers()
            if self.command == "HEAD" or length == 0:
                return
            with open(p, "rb") as f:
                f.seek(start)
                left = length
                while left > 0:
                    buf = f.read(min(CHUNK, left))
                    if not buf:
                        break
                    self.wfile.write(buf)
                    left -= len(buf)

    return Handler


# ---------------------------------------------------------------- mDNS

def lan_ip() -> str:
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect(("10.255.255.255", 1))  # no packet is sent; just picks the outbound interface
        return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"
    finally:
        s.close()


def announce(name: str, ip: str, port: int):
    from zeroconf import ServiceInfo, Zeroconf

    zc = Zeroconf()
    info = ServiceInfo(
        SERVICE_TYPE, f"{name}.{SERVICE_TYPE}",
        addresses=[socket.inet_aton(ip)], port=port,
        properties={"protocol": str(PROTOCOL), "platform": "linux"},
        server=f"{socket.gethostname()}.local.",
    )
    zc.register_service(info, allow_name_change=True)
    return zc, info


# ---------------------------------------------------------------- CLI

def cmd_serve(a) -> int:
    roots = [Path(d).expanduser() for d in (a.dirs or ["~/Videos", "~/Pictures"])]
    missing = [str(r) for r in roots if not r.is_dir()]
    roots = [r for r in roots if r.is_dir()]
    for m in missing:
        print(f"localcast: skipping missing dir {m}", file=sys.stderr)
    if not roots:
        print("localcast: nothing to share", file=sys.stderr)
        return 1
    for tool in ("ffmpeg", "ffprobe"):
        if not shutil.which(tool):
            print(f"localcast: warning: {tool} not found — no thumbnails/durations", file=sys.stderr)
    app = App(a.name, Library(roots), CACHE_DIR)
    try:
        httpd = ThreadingHTTPServer((a.bind, a.port), make_handler(app))
    except OSError as e:
        print(f"localcast: cannot listen on {a.bind}:{a.port}: {e.strerror} (try --port)", file=sys.stderr)
        return 1
    httpd.daemon_threads = True
    ip = lan_ip() if a.bind in ("", "0.0.0.0") else a.bind
    zc = None
    if not a.no_mdns:
        try:
            zc, info = announce(a.name, ip, a.port)
        except Exception as e:  # mDNS is best-effort; add-by-IP still works
            print(f"localcast: mDNS announce failed: {e}", file=sys.stderr)
    print(f"localcast: '{a.name}' serving {', '.join(map(str, app.lib.roots))}")
    print(f"localcast: http://{ip}:{a.port}  (Ctrl-C to stop)")
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()
        app.meta.save()
        app.transcoder.shutdown()
        if zc:
            zc.unregister_all_services()
            zc.close()
    return 0


def discover(timeout: float) -> list[dict]:
    """Browse mDNS for localcast servers -> [{"name", "host", "port"}] (IPv4 preferred)."""
    from zeroconf import ServiceBrowser, Zeroconf
    import time

    zc = Zeroconf()
    found: dict[str, dict] = {}

    class L:
        def add_service(self, z, t, n):
            i = z.get_service_info(t, n)
            if not i:
                return
            addrs = i.parsed_addresses()
            v4 = [a for a in addrs if ":" not in a]
            host = (v4 or addrs or [None])[0]
            if host:
                found[n] = {"name": n.removesuffix("." + SERVICE_TYPE), "host": host, "port": i.port, "addrs": addrs}

        update_service = add_service

        def remove_service(self, *_):
            pass

    ServiceBrowser(zc, SERVICE_TYPE, L())
    time.sleep(timeout)
    zc.close()
    return sorted(found.values(), key=lambda s: s["name"].lower())


def cmd_discover(a) -> int:
    found = discover(a.timeout)
    for s in found:
        print(f"{s['name']}\t{','.join(s['addrs'])}:{s['port']}")
    return 0 if found else 1


# ---------------------------------------------------------------- client (play)

STATE_DIR = Path(os.environ.get("XDG_STATE_HOME", Path.home() / ".local" / "state")) / "localcast"
RESUME_MIN_MS = 10_000      # don't bother resuming the first 10 s
RESUME_DONE_FRACTION = 0.95  # same rule as the TV app


def fmt_duration(ms: int) -> str:
    s = max(0, int(ms) // 1000)
    h, m, s = s // 3600, s % 3600 // 60, s % 60
    return f"{h}:{m:02d}:{s:02d}" if h else f"{m}:{s:02d}"


def resume_key(server: str, v: dict) -> str:
    return f"{server}|{v['id']}|{v['size']}"


class ResumeStore:
    def __init__(self, path: Path):
        self.path = path
        try:
            self.data: dict[str, int] = json.loads(path.read_text())
        except (OSError, ValueError):
            self.data = {}

    def get(self, key: str) -> int:
        return int(self.data.get(key, 0))

    def update(self, key: str, pos_ms: int, dur_ms: int) -> None:
        if dur_ms > 0 and pos_ms >= dur_ms * RESUME_DONE_FRACTION:
            self.data.pop(key, None)
        elif pos_ms >= RESUME_MIN_MS:
            self.data[key] = int(pos_ms)
        else:
            return
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(self.data))
        tmp.replace(self.path)


def progress_bar(pos: int, dur: int, width: int = 6) -> str:
    if not pos or not dur:
        return ""
    filled = max(1, round(width * min(pos / dur, 1)))
    return "▓" * filled + "░" * (width - filled) + f" {fmt_duration(pos)}"


class Client:
    def __init__(self, host: str, port: int, timeout: float = 60):
        # generous: a phone waking from doze, or probing a folder of large files the first time, can take a while
        self.base = f"http://{host}:{port}"
        self.timeout = timeout

    def get(self, path: str):
        import urllib.request
        with urllib.request.urlopen(self.base + path, timeout=self.timeout) as r:
            return json.load(r)

    def info(self) -> dict:
        return self.get("/api/info")

    def browse(self, dir_id: str | None) -> dict:
        from urllib.parse import quote
        return self.get("/api/browse" + (f"?dir={quote(dir_id)}" if dir_id else ""))

    def media_url(self, vid: str) -> str:
        from urllib.parse import quote
        return f"{self.base}/media/{quote(vid, safe='')}"


def text_width(s: str) -> int:
    """Terminal columns: East-Asian wide/fullwidth chars take 2, combining marks 0."""
    import unicodedata
    return sum(0 if unicodedata.combining(ch) else 2 if unicodedata.east_asian_width(ch) in "WF" else 1 for ch in s)


def pad(s: str, width: int) -> str:
    """Pad (or truncate with …) to exactly `width` terminal columns."""
    if text_width(s) > width:
        while s and text_width(s) > width - 1:
            s = s[:-1]
        s += "…"
    return s + " " * (width - text_width(s))


def fzf(lines: list[str], header: str, prompt: str = "> ") -> str | None:
    """Pick one tab-separated line (first field hidden); None on Esc."""
    if not lines:
        return None
    r = subprocess.run(
        ["fzf", "--delimiter", "\t", "--with-nth", "2..", "--no-sort", "--layout", "reverse",
         "--height", "~90%", "--header", header, "--prompt", prompt, "--ansi", "--no-multi"],
        input="\n".join(lines), stdout=subprocess.PIPE, text=True,
    )
    if r.returncode != 0:  # 130 = Esc, 1 = no match
        return None
    return r.stdout.rstrip("\n") or None


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def natural_key(name: str) -> list:
    """Sort key so that 'E2' < 'E10' (digit runs compare as numbers, case ignored)."""
    return [int(t) if t.isdigit() else t for t in re.split(r"(\d+)", name.casefold())]


def play_queue(videos: list[dict], first_id: str) -> list[dict]:
    """The clicked video followed by the rest of its folder, in natural name order (no wrap-around)."""
    ordered = sorted(videos, key=lambda v: natural_key(v["name"]))
    i = next(i for i, v in enumerate(ordered) if v["id"] == first_id)
    return ordered[i:]


class QueueItem(dict):
    """{"url", "title", "start_ms", "key"} — one VLC playlist entry."""


def play_in_vlc(queue: list[QueueItem], on_progress) -> None:
    """Play a queue in VLC (Next button + auto-advance are VLC's own) until it exits.

    VLC's local HTTP interface is polled once a second; progress is reported per item as
    on_progress(key, pos_ms, dur_ms), at most every 5 s plus whenever the item changes or VLC exits.
    """
    import secrets
    import time
    import urllib.request

    port, pw = free_port(), secrets.token_hex(8)
    cmd = ["vlc", "--play-and-exit", "--no-video-title-show", "--no-random", "--no-loop", "--no-repeat",
           "--extraintf=http", "--http-host=127.0.0.1", f"--http-port={port}", f"--http-password={pw}"]
    for it in queue:  # options after an MRL apply to that playlist item only
        cmd += [it["url"], f":meta-title={it['title']}"]
        if it["start_ms"]:
            cmd.append(f":start-time={it['start_ms'] / 1000:.1f}")
    proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    auth = {"Authorization": "Basic " + base64.b64encode(f":{pw}".encode()).decode()}
    api = f"http://127.0.0.1:{port}/requests"
    by_url = {it["url"]: it for it in queue}
    plid_key: dict[int, str] = {}

    def fetch(path):
        with urllib.request.urlopen(urllib.request.Request(api + path, headers=auth), timeout=2) as r:
            return json.load(r)

    def key_for(plid: int) -> str | None:
        if plid not in plid_key:  # map VLC playlist ids -> our items via their URLs
            def walk(node):
                for ch in node.get("children", []):
                    if ch.get("type") == "leaf" and ch.get("uri") in by_url:
                        plid_key[int(ch["id"])] = by_url[ch["uri"]]["key"]
                    walk(ch)
            walk(fetch("/playlist.json"))
        return plid_key.get(plid)

    cur = None  # (key, pos, dur) of the item being watched
    last_save = 0.0
    try:
        while proc.poll() is None:
            time.sleep(1)
            try:
                st = fetch("/status.json")
                key = key_for(int(st.get("currentplid", -1)))
            except (OSError, ValueError):
                continue
            if key is None or st.get("state") not in ("playing", "paused") or not st.get("length"):
                continue
            dur = int(st["length"] * 1000)
            pos = int(float(st.get("position", 0)) * dur)  # sub-second precision vs. "time"
            if cur and cur[0] != key:  # advanced (Next / auto): flush the previous item first
                on_progress(*cur)
                last_save = 0.0
            cur = (key, pos, dur)
            if time.monotonic() - last_save >= 5:
                on_progress(*cur)
                last_save = time.monotonic()
    except KeyboardInterrupt:
        proc.terminate()
        proc.wait()
    if cur:
        on_progress(*cur)


def pick_server(a) -> tuple[Client, str] | None:
    if a.server:
        host, _, port = a.server.partition(":")
        c = Client(host, int(port or DEFAULT_PORT))
        return c, c.info()["name"]
    print("localcast: looking for sources…", file=sys.stderr)
    me = lan_ip()
    servers = [s for s in discover(a.timeout) if a.all or me not in s["addrs"]]
    if not servers:
        print("localcast: no sources found (start sharing on the phone, or pass HOST[:PORT])", file=sys.stderr)
        return None
    if len(servers) == 1:
        s = servers[0]
    else:
        lines = [f"{i}\t{s['name']}\t{s['host']}:{s['port']}" for i, s in enumerate(servers)]
        pick = fzf(lines, "pick a source")
        if pick is None:
            return None
        s = servers[int(pick.split("\t")[0])]
    return Client(s["host"], s["port"]), s["name"]


def cmd_play(a) -> int:
    for tool in ("fzf", "vlc"):
        if not shutil.which(tool):
            print(f"localcast: {tool} is required for play", file=sys.stderr)
            return 1
    try:
        picked = pick_server(a)
    except OSError as e:
        print(f"localcast: cannot reach {a.server}: {e}", file=sys.stderr)
        return 1
    if not picked:
        return 1
    client, server = picked
    resume = ResumeStore(STATE_DIR / "resume.json")
    stack: list[tuple[str | None, str]] = [(None, server)]  # (dir id, display name)
    while stack:
        dir_id, _ = stack[-1]
        crumb = " / ".join(n for _, n in stack)
        print(f"localcast: loading {crumb}…", file=sys.stderr, end="\r", flush=True)
        try:
            res = client.browse(dir_id)
            print("\033[2K", file=sys.stderr, end="", flush=True)
        except OSError as e:
            print(f"localcast: {crumb}: {e}", file=sys.stderr)
            return 1
        rows = [(f"d{d['id']}", f"▸ {d['name']}/", str(d.get("count", 0)), "") for d in res.get("dirs", [])]
        for v in res.get("videos", []):
            dur = v.get("durationMs", 0)
            pos = resume.get(resume_key(server, v))
            rows.append((f"v{v['id']}", f"  {v['name']}", fmt_duration(dur), progress_bar(pos, dur)))
        name_w = min(max((text_width(r[1]) for r in rows), default=0), 90)
        lines = [f"{k}\t{pad(n, name_w)}  {c:>8}  {b}".rstrip() for k, n, c, b in rows]
        if not lines:
            print(f"localcast: {crumb} is empty", file=sys.stderr)
            stack.pop()
            continue
        pick = fzf(lines, f"{crumb}   (Esc: up)")
        if pick is None:
            stack.pop()
            continue
        key = pick.split("\t")[0]
        kind, vid = key[0], key[1:]
        if kind == "d":
            d = next(x for x in res["dirs"] if x["id"] == vid)
            stack.append((vid, d["name"]))
            continue
        queue = [QueueItem(url=client.media_url(v["id"]), title=v["name"], key=resume_key(server, v),
                           start_ms=resume.get(resume_key(server, v)))
                 for v in play_queue(res["videos"], vid)]
        first = queue[0]
        print(f"localcast: playing {first['title']}" + (f" from {fmt_duration(first['start_ms'])}" if first["start_ms"] else "")
              + (f"  (+{len(queue) - 1} up next)" if len(queue) > 1 else ""), file=sys.stderr)
        play_in_vlc(queue, resume.update)
    return 0


def main(argv=None) -> int:
    p = argparse.ArgumentParser(prog="localcast", description=__doc__.split("\n")[0])
    sub = p.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("serve", help="share folders with the TV app")
    s.add_argument("dirs", nargs="*", help="folders to share (default: ~/Videos ~/Pictures)")
    s.add_argument("--port", type=int, default=DEFAULT_PORT)
    s.add_argument("--bind", default="0.0.0.0")
    s.add_argument("--name", default=socket.gethostname(), help="name shown on the TV")
    s.add_argument("--no-mdns", action="store_true", help="don't announce on the network")
    s.set_defaults(fn=cmd_serve)
    d = sub.add_parser("discover", help="list localcast servers on the network")
    d.add_argument("--timeout", type=float, default=3.0)
    d.set_defaults(fn=cmd_discover)
    pl = sub.add_parser("play", help="browse a source (e.g. the phone) and play in VLC")
    pl.add_argument("server", nargs="?", help="HOST[:PORT] (default: discover via mDNS)")
    pl.add_argument("--timeout", type=float, default=2.0, help="discovery time in seconds")
    pl.add_argument("--all", action="store_true", help="also list this laptop's own server")
    pl.set_defaults(fn=cmd_play)
    a = p.parse_args(argv)
    return a.fn(a)


if __name__ == "__main__":
    sys.exit(main())
