"""localcast protocol v2 server features: chapters, seek frames, search/recent index, photos, HLS transcode.

Kept apart from localcast.py so each piece is unit-testable without a running server.
Every function here takes real, already-authorised paths; id decoding / root checks stay in localcast.Library.
"""
from __future__ import annotations

import hashlib
import json
import os
import re
import shutil
import subprocess
import threading
import time
from pathlib import Path

IMAGE_EXTS = {".jpg", ".jpeg", ".png", ".webp", ".heic", ".heif", ".gif"}
FRAME_BUCKET_MS = 10_000
FRAME_W_DEFAULT, FRAME_W_MIN, FRAME_W_MAX = 320, 160, 640
IMAGE_W_DEFAULT, IMAGE_W_MAX = 1920, 3840
THUMB_W = 480
SEARCH_LIMIT_DEFAULT, RECENT_LIMIT_DEFAULT, LIST_LIMIT_MAX = 50, 40, 200
INDEX_MAX_AGE_S = 60
INDEX_MAX_ENTRIES = 20_000
HLS_SEGMENT_RE = re.compile(r"^(index\.m3u8|seg_\d{5}\.ts)$")
HLS_IDLE_KILL_S = 120
HLS_CACHE_MAX_BYTES = 5 << 30


def is_image(p: Path) -> bool:
    return p.suffix.lower() in IMAGE_EXTS


def clamp(v: int, lo: int, hi: int) -> int:
    return max(lo, min(hi, v))


def int_arg(raw: str | None, default: int) -> int:
    try:
        return int(raw) if raw not in (None, "") else default
    except ValueError:
        return default


def file_key(p: Path, st: os.stat_result) -> str:
    return f"{p}|{st.st_size}|{int(st.st_mtime)}"


def cache_name(*parts) -> str:
    return hashlib.sha1("|".join(map(str, parts)).encode()).hexdigest()


# ---------------------------------------------------------------- chapters

def parse_chapters(ffprobe_json: str) -> list[dict]:
    try:
        chs = json.loads(ffprobe_json or "{}").get("chapters", [])
    except ValueError:
        return []
    out = []
    for i, c in enumerate(chs):
        try:
            start = int(float(c["start_time"]) * 1000)
            end = int(float(c.get("end_time", 0)) * 1000)
        except (KeyError, TypeError, ValueError):
            continue
        title = (c.get("tags") or {}).get("title") or f"Chapter {i + 1}"
        out.append({"title": title, "startMs": start, "endMs": end})
    return out


def probe_chapters(p: Path) -> list[dict]:
    try:
        out = subprocess.run(["ffprobe", "-v", "error", "-show_chapters", "-of", "json", str(p)],
                             capture_output=True, text=True, timeout=20).stdout
    except (subprocess.TimeoutExpired, OSError):
        return []
    return parse_chapters(out)


# ---------------------------------------------------------------- seek frames

def frame_bucket(t_ms: int) -> int:
    return max(0, t_ms) // FRAME_BUCKET_MS * FRAME_BUCKET_MS


class FrameCache:
    """JPEG frames near a timestamp, bucketed to 10 s so scrubbing hits the cache."""

    def __init__(self, cache_dir: Path):
        self.dir = cache_dir / "frames"
        self.dir.mkdir(parents=True, exist_ok=True)
        self.lock = threading.Semaphore(2)  # ffmpeg is CPU-heavy; scrubbing fires many requests

    def get(self, p: Path, st: os.stat_result, t_ms: int, w: int) -> Path | None:
        t = frame_bucket(t_ms)
        out = self.dir / f"{cache_name(file_key(p, st), t, w)}.jpg"
        if out.exists():
            return out
        with self.lock:
            if out.exists():
                return out
            tmp = out.with_suffix(".part.jpg")
            r = subprocess.run(
                ["ffmpeg", "-v", "error", "-y", "-ss", f"{t / 1000:.3f}", "-i", str(p), "-frames:v", "1",
                 "-vf", f"scale={w}:-2:out_range=full,format=yuvj420p", "-q:v", "6", str(tmp)],
                capture_output=True, timeout=60,
            )
            if r.returncode != 0 or not tmp.exists():
                tmp.unlink(missing_ok=True)
                return None
            tmp.replace(out)
            return out


# ---------------------------------------------------------------- photos

class ImageCache:
    """Downscaled, EXIF-upright JPEGs of photos (Pillow; ffmpeg fallback for formats Pillow can't open)."""

    def __init__(self, cache_dir: Path):
        self.dir = cache_dir / "images"
        self.dir.mkdir(parents=True, exist_ok=True)

    def get(self, p: Path, st: os.stat_result, w: int) -> Path | None:
        out = self.dir / f"{cache_name(file_key(p, st), w)}.jpg"
        if out.exists():
            return out
        tmp = out.with_suffix(".part.jpg")
        if not (self._pillow(p, tmp, w) or self._ffmpeg(p, tmp, w)):
            tmp.unlink(missing_ok=True)
            return None
        tmp.replace(out)
        return out

    @staticmethod
    def _pillow(p: Path, out: Path, w: int) -> bool:
        try:
            from PIL import Image, ImageOps
            with Image.open(p) as im:
                im = ImageOps.exif_transpose(im)
                im.thumbnail((w, w * 4))  # bound by width; keeps aspect, never upscales
                im.convert("RGB").save(out, "JPEG", quality=85)
            return True
        except Exception:  # unsupported format (e.g. HEIC without a plugin), corrupt file, missing Pillow
            return False

    @staticmethod
    def _ffmpeg(p: Path, out: Path, w: int) -> bool:
        r = subprocess.run(["ffmpeg", "-v", "error", "-y", "-i", str(p), "-frames:v", "1",
                            "-vf", f"scale='min({w},iw)':-2:out_range=full,format=yuvj420p", "-q:v", "3", str(out)],
                           capture_output=True, timeout=60)
        return r.returncode == 0 and out.exists()

    @staticmethod
    def size_of(p: Path) -> tuple[int, int]:
        """Upright (w, h) from the header only — cheap enough for listings."""
        try:
            from PIL import Image
            with Image.open(p) as im:
                w, h = im.size
                if im.getexif().get(0x0112) in (5, 6, 7, 8):  # EXIF orientations that rotate 90°
                    w, h = h, w
                return w, h
        except Exception:
            return 0, 0


# ---------------------------------------------------------------- search / recent index

class Index:
    """Flat list of every video under the shared roots, refreshed in the background when stale."""

    def __init__(self, roots: list[Path], is_video, max_age_s: float = INDEX_MAX_AGE_S):
        self.roots = roots
        self.is_video = is_video
        self.max_age_s = max_age_s
        self.entries: list[tuple[Path, int, float]] = []  # (path, size, mtime)
        self.built_at = 0.0
        self.lock = threading.Lock()
        self.refreshing = False

    def walk(self) -> list[tuple[Path, int, float]]:
        found = []
        for root in self.roots:
            for d, subdirs, files in os.walk(root):
                subdirs[:] = sorted(s for s in subdirs if not s.startswith("."))
                for f in files:
                    if f.startswith("."):
                        continue
                    p = Path(d) / f
                    if not self.is_video(p):
                        continue
                    try:
                        st = p.stat()
                    except OSError:
                        continue
                    found.append((p, st.st_size, st.st_mtime))
                    if len(found) >= INDEX_MAX_ENTRIES:
                        return found
        return found

    def _refresh(self) -> None:
        entries = self.walk()
        with self.lock:
            self.entries, self.built_at, self.refreshing = entries, time.monotonic(), False

    def snapshot(self) -> list[tuple[Path, int, float]]:
        """Current entries; builds synchronously the first time, then refreshes in the background."""
        with self.lock:
            fresh = self.built_at and time.monotonic() - self.built_at < self.max_age_s
            first = not self.built_at
            if not fresh and not first and not self.refreshing:
                self.refreshing = True
                threading.Thread(target=self._refresh, daemon=True).start()
        if first:
            self._refresh()
        with self.lock:
            return list(self.entries)

    def search(self, q: str, limit: int) -> list[Path]:
        needle = q.casefold().strip()
        hits = [e for e in self.snapshot() if needle in e[0].name.casefold()]
        hits.sort(key=lambda e: e[2], reverse=True)
        return [e[0] for e in hits[:limit]]

    def recent(self, limit: int) -> list[Path]:
        return [e[0] for e in sorted(self.snapshot(), key=lambda e: e[2], reverse=True)[:limit]]


def folder_path(p: Path, roots: list[Path]) -> str:
    """'Videos/Camera' for ~/Videos/Camera/x.mp4 — root's own name + path below it."""
    for r in roots:
        if r in p.parents:
            rel = p.parent.relative_to(r)
            return r.name if str(rel) == "." else f"{r.name}/{rel}"
    return p.parent.name


# ---------------------------------------------------------------- HLS transcode

class Transcoder:
    """On-demand H.264/AAC HLS (event playlist) for files the TV can't decode. One active job at a time."""

    def __init__(self, cache_dir: Path):
        self.dir = cache_dir / "hls"
        self.dir.mkdir(parents=True, exist_ok=True)
        self.lock = threading.Lock()
        self.job: tuple[str, subprocess.Popen] | None = None  # (job dir name, process)
        self.last_hit: dict[str, float] = {}
        threading.Thread(target=self._reaper, daemon=True).start()

    def job_dir(self, p: Path, st: os.stat_result) -> Path:
        return self.dir / cache_name(file_key(p, st))

    def ensure(self, p: Path, st: os.stat_result) -> Path:
        """Start (or keep) the transcode for p; returns its directory."""
        d = self.job_dir(p, st)
        self.last_hit[d.name] = time.monotonic()
        if (d / "done").exists():
            return d
        with self.lock:
            if self.job and self.job[0] == d.name and self.job[1].poll() is None:
                return d
            self._stop_locked()
            shutil.rmtree(d, ignore_errors=True)  # a half-finished earlier run can't be resumed
            d.mkdir(parents=True)
            self._evict_locked(keep=d.name)
            cmd = ["ffmpeg", "-v", "error", "-nostdin", "-y", "-i", str(p),
                   "-map", "0:v:0", "-map", "0:a:0?",
                   "-c:v", "libx264", "-preset", "veryfast", "-crf", "22", "-pix_fmt", "yuv420p",
                   "-vf", "scale=-2:'min(1080,ih)'", "-force_key_frames", "expr:gte(t,n_forced*6)",
                   "-c:a", "aac", "-ac", "2", "-b:a", "160k",
                   "-f", "hls", "-hls_time", "6", "-hls_playlist_type", "event",
                   "-hls_segment_filename", str(d / "seg_%05d.ts"), str(d / "index.m3u8")]
            proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=open(d / "ffmpeg.log", "wb"))
            self.job = (d.name, proc)
            threading.Thread(target=self._mark_done, args=(d, proc), daemon=True).start()
            return d

    @staticmethod
    def _mark_done(d: Path, proc: subprocess.Popen) -> None:
        if proc.wait() == 0:
            (d / "done").touch()

    def playlist(self, p: Path, st: os.stat_result, timeout_s: float = 20) -> bytes | None:
        """The playlist once its first segment exists (waits for ffmpeg to get going)."""
        d = self.ensure(p, st)
        deadline = time.monotonic() + timeout_s
        pl = d / "index.m3u8"
        while time.monotonic() < deadline:
            if pl.exists() and (d / "seg_00000.ts").exists():
                return pl.read_bytes()
            if self.job and self.job[0] == d.name and self.job[1].poll() not in (None, 0):
                return None  # ffmpeg failed
            time.sleep(0.25)
        return None

    def segment(self, p: Path, st: os.stat_result, name: str) -> Path | None:
        if not HLS_SEGMENT_RE.match(name) or name == "index.m3u8":
            return None
        d = self.job_dir(p, st)
        self.last_hit[d.name] = time.monotonic()
        f = d / name
        return f if f.exists() else None

    def _stop_locked(self) -> None:
        if self.job and self.job[1].poll() is None:
            self.job[1].terminate()
            try:
                self.job[1].wait(5)
            except subprocess.TimeoutExpired:
                self.job[1].kill()
        self.job = None

    def _evict_locked(self, keep: str) -> None:
        dirs = sorted((x for x in self.dir.iterdir() if x.is_dir() and x.name != keep), key=lambda x: x.stat().st_mtime)
        total = sum(f.stat().st_size for x in dirs for f in x.iterdir())
        while dirs and total > HLS_CACHE_MAX_BYTES:
            x = dirs.pop(0)
            total -= sum(f.stat().st_size for f in x.iterdir())
            shutil.rmtree(x, ignore_errors=True)

    def _reaper(self) -> None:
        """Stop a transcode nobody has fetched from for a while (TV closed the player)."""
        while True:
            time.sleep(15)
            with self.lock:
                if self.job and self.job[1].poll() is None:
                    if time.monotonic() - self.last_hit.get(self.job[0], 0) > HLS_IDLE_KILL_S:
                        self._stop_locked()

    def shutdown(self) -> None:
        with self.lock:
            self._stop_locked()
