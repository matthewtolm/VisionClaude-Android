"""Media scenarios for the cross-backend contract harness.

HTTP scenarios (photos, downloads, recordings, merge, storage, cleanup,
delete) prepare a fresh media directory with fixed identifiers and
modification times, so both backends see identical input and the responses
can be compared directly. Flows (multi-step scenarios: WebSocket recordings,
concurrency, follow-up downloads) return an observation dict in which
generated UUIDs are replaced by placeholders in order of appearance, and
media files are summarized with ffprobe instead of compared byte for byte.

Requires ffmpeg/ffprobe on PATH and the `websockets` package (listed in
media/requirements.txt).
"""

from __future__ import annotations

import json
import os
import re
import shutil
import struct
import subprocess
import tempfile
import threading
import time
from pathlib import Path

SID = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f01"
SID2 = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f02"
SID3 = "6f1c1a52-6a4b-4a7e-9d3e-0b8a2a6c1f03"
SEG1 = "a0000000-0000-4000-8000-000000000001"
SEG2 = "a0000000-0000-4000-8000-000000000002"
SEG3 = "a0000000-0000-4000-8000-000000000003"
MERGED1 = "b0000000-0000-4000-8000-000000000001"
MERGED2 = "b0000000-0000-4000-8000-000000000002"
MERGED3 = "b0000000-0000-4000-8000-000000000003"
MERGED4 = "b0000000-0000-4000-8000-000000000004"
MERGED5 = "b0000000-0000-4000-8000-000000000005"
PHOTO = "c0000000-0000-4000-8000-000000000001"
MISSING = "d0000000-0000-4000-8000-000000000009"
# Fixed modification times (seconds) so listings, ETags and cleanup ages match.
T0 = 1_765_000_000
OLD = time.time() - 3 * 86400
UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")


# ---------------------------------------------------------------------------
# Fixtures
# ---------------------------------------------------------------------------

class Fixtures:
    """Small MP4 segments generated once per run with ffmpeg."""

    def __init__(self, directory: Path) -> None:
        directory.mkdir(parents=True, exist_ok=True)
        self.silent = directory / "silent.mp4"
        self.audio = directory / "audio.mp4"
        common = ["ffmpeg", "-nostdin", "-v", "error", "-y", "-f", "lavfi", "-i", "color=red:s=64x48:r=10:d=1"]
        subprocess.run(common + ["-c:v", "libx264", "-pix_fmt", "yuv420p", str(self.silent)],
                       check=True, timeout=60)
        subprocess.run(common + ["-f", "lavfi", "-i", "anullsrc=r=24000:cl=mono", "-shortest",
                                 "-c:v", "libx264", "-pix_fmt", "yuv420p", "-c:a", "aac", str(self.audio)],
                       check=True, timeout=60)


FIXTURES: Fixtures | None = None


def videos(media: Path) -> Path:
    path = media / "videos"
    path.mkdir(parents=True, exist_ok=True)
    return path


def put(path: Path, data: bytes | str, mtime: float = T0) -> Path:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_bytes(data.encode() if isinstance(data, str) else data)
    os.utime(path, (mtime, mtime))
    return path


def manifest(media: Path, sid: str, status="completed", segments=None, mtime: float = T0, raw=None, name=None):
    if raw is None:
        segments = [{"id": s, "frames": 10} for s in (segments or [])] if segments is None or (
            segments and isinstance(segments[0], str)) else segments
        raw = json.dumps({"id": sid, "status": status, "segments": segments})
    return put(videos(media) / (name or sid + ".session.json"), raw, mtime)


def segment(media: Path, sid: str, audio=False, mtime: float = T0) -> Path:
    source = FIXTURES.audio if audio else FIXTURES.silent
    target = videos(media) / (sid + ".mp4")
    shutil.copyfile(source, target)
    os.utime(target, (mtime, mtime))
    return target


def merged(media: Path, mid: str, source=SID, mtime: float = OLD, raw=None, video=True):
    if video:
        put(videos(media) / (mid + ".mp4"), b"merged-" + mid.encode(), mtime)
    return put(videos(media) / (mid + ".merged.json"),
               raw if raw is not None else json.dumps({"id": mid, "source": source}), mtime)


def listing_root(media: Path) -> list[str]:
    return sorted(re.sub(r"[0-9a-f-]{36}", "<uuid>", p.name) for p in media.iterdir())


def listing(media: Path) -> list[str]:
    """Names under videos/ with UUIDs masked (leftover-file checks)."""
    directory = media / "videos"
    if not directory.is_dir():
        return []
    names = []
    for path in sorted(directory.iterdir()):
        name = re.sub(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}", "<uuid>", path.name)
        names.append(re.sub(r"^tmp\w{8}$", "<tmpdir>", name))
    return sorted(names)


# ---------------------------------------------------------------------------
# Observation helpers
# ---------------------------------------------------------------------------

def mask_ids(value, mapping=None):
    """Replace generated UUID strings with <id1>, <id2>... by first appearance;
    the fixed fixture identifiers are kept."""
    mapping = {} if mapping is None else mapping
    fixed = {SID, SID2, SID3, SEG1, SEG2, SEG3, MERGED1, MERGED2, MERGED3, MERGED4, MERGED5, PHOTO, MISSING}
    if isinstance(value, str):
        if UUID_RE.match(value) and value not in fixed:
            mapping.setdefault(value, f"<id{len(mapping) + 1}>")
            return mapping[value]
        return value
    if isinstance(value, list):
        return [mask_ids(v, mapping) for v in value]
    if isinstance(value, dict):
        return {k: mask_ids(v, mapping) for k, v in value.items()}
    return value


def probe(path: Path) -> dict:
    """Stream summary: codec, dimensions, decoded frame count, duration (0.1 s)."""
    out = subprocess.run(
        ["ffprobe", "-v", "error", "-count_frames", "-show_entries",
         "stream=codec_type,codec_name,width,height,nb_read_frames,sample_rate,channels:format=duration",
         "-of", "json", str(path)], capture_output=True, timeout=120)
    if out.returncode:
        return {"probe_error": True}
    data = json.loads(out.stdout)
    streams = []
    for s in data.get("streams", []):
        entry = {k: s[k] for k in ("codec_type", "codec_name", "width", "height", "sample_rate", "channels")
                 if k in s}
        if s.get("codec_type") == "video":
            entry["frames"] = int(s.get("nb_read_frames", 0))
        streams.append(entry)
    duration = data.get("format", {}).get("duration")
    return {"streams": streams, "duration": round(float(duration), 1) if duration else None}


def probe_bytes(data: bytes, workdir: Path) -> dict:
    with tempfile.NamedTemporaryFile(suffix=".mp4", dir=workdir) as handle:
        handle.write(data)
        handle.flush()
        return probe(Path(handle.name))


def jpeg_dims(data: bytes):
    i = 2
    while i + 4 <= len(data) and data[i] == 0xFF:
        marker = data[i + 1]
        length = struct.unpack(">H", data[i + 2:i + 4])[0]
        if 0xC0 <= marker <= 0xCF and marker not in (0xC4, 0xC8, 0xCC):
            height, width = struct.unpack(">HH", data[i + 5:i + 9])
            return [width, height]
        i += 2 + length
    return None


def summarize(status, headers, data, *, kind="json"):
    result = {"status": status, "content_type": headers.get("content-type", "").split(";")[0].strip(),
              "cache_control": headers.get("cache-control")}
    if kind == "json":
        try:
            result["body"] = json.loads(data) if data else None
        except ValueError:
            result["body"] = {"non_json": data[:200].decode("latin-1")}
    elif kind == "jpeg":
        result["jpeg"] = jpeg_dims(data) if status == 200 else data[:200].decode("latin-1")
    elif kind == "bytes":
        result["length"] = len(data)
    return result


# ---------------------------------------------------------------------------
# WebSocket client
# ---------------------------------------------------------------------------

class Socket:
    """Records every server event (JSON messages and the close code)."""

    def __init__(self, ctx, headers=None) -> None:
        from websockets.exceptions import InvalidStatus
        from websockets.sync.client import connect
        self.events: list = []
        self.conn = None
        try:
            self.conn = connect(f"ws://127.0.0.1:{ctx.port}/ws/media",
                                additional_headers=ctx.auth if headers is None else headers,
                                open_timeout=10, ping_interval=None, close_timeout=5,
                                max_size=None, proxy=None)
        except InvalidStatus as exc:
            self.events.append({"rejected": exc.response.status_code})

    @property
    def open(self) -> bool:
        return self.conn is not None and not any("closed" in e for e in self.events)

    def _closed(self, exc) -> None:
        rcvd = getattr(exc, "rcvd", None)
        self.events.append({"closed": rcvd.code if rcvd is not None else None})

    def recv(self, timeout=60.0):
        from websockets.exceptions import ConnectionClosed
        if not self.open:
            return None
        try:
            message = self.conn.recv(timeout=timeout)
        except ConnectionClosed as exc:
            self._closed(exc)
            return None
        except TimeoutError:
            self.events.append({"timeout": True})
            return None
        value = json.loads(message) if isinstance(message, str) else {"binary": len(message)}
        self.events.append(value)
        return value

    def send(self, payload) -> None:
        from websockets.exceptions import ConnectionClosed
        if not self.open:
            return
        try:
            self.conn.send(json.dumps(payload) if isinstance(payload, dict) else payload)
        except ConnectionClosed as exc:
            self._closed(exc)

    def until_closed(self, timeout=60.0) -> None:
        deadline = time.monotonic() + timeout
        while self.open and time.monotonic() < deadline:
            self.recv(timeout=max(0.1, deadline - time.monotonic()))

    def close(self) -> None:
        if self.conn is not None:
            self.conn.close()


MAKE_JPEG = None


def ws_frame(width=64, height=48) -> bytes:
    return MAKE_JPEG(width, height)


def packet(tag: bytes, timestamp: int, payload: bytes) -> bytes:
    return struct.pack(">4sQ", tag, timestamp) + payload


def wait_manifest(ctx, sid, timeout=30.0):
    """Polls until the manifest leaves the `recording` status."""
    deadline = time.monotonic() + timeout
    body = None
    while time.monotonic() < deadline:
        status, _, data = ctx.request("GET", f"/recordings/{sid}")
        if status == 200:
            body = json.loads(data)
            if body.get("status") != "recording":
                return body
        time.sleep(0.2)
    return body


def recording_observation(ctx, sock: Socket, *, probe_segments=True) -> dict:
    """Message sequence, saved manifest, ffprobe of each segment, leftovers."""
    obs = {"events": sock.events}
    started = next((e for e in sock.events if e.get("type") == "record.started"), None)
    if started:
        saved = wait_manifest(ctx, started["id"])
        obs["manifest"] = saved
        if probe_segments and saved:
            obs["segments"] = []
            for seg in saved.get("segments", []):
                status, _, data = ctx.request("GET", f"/videos/{seg['id']}")
                obs["segments"].append(probe_bytes(data, ctx.workdir) if status == 200 else {"status": status})
    obs["files"] = listing(ctx.media)
    return mask_ids(obs)


def reconnect(ctx, attempts=50) -> Socket:
    """The previous session may still be finalizing (1013 → 403); retry."""
    sock = Socket(ctx)
    for _ in range(attempts):
        if sock.conn is not None:
            return sock
        time.sleep(0.1)
        sock = Socket(ctx)
    return sock


# ---------------------------------------------------------------------------
# Scenario builders
# ---------------------------------------------------------------------------

def build(scenario, flow, make_jpeg, auth_header) -> list[dict]:
    global MAKE_JPEG
    MAKE_JPEG = make_jpeg
    S = []
    jpeg = {"Content-Type": "image/jpeg"}

    def media(name, method, path, expect, **kw):
        S.append(scenario(name, method, path, expect, profile="media", **kw))

    # Authentication on every media route (401 before any validation).
    routes = [("POST", "/photos"), ("GET", f"/photos/{PHOTO}"), ("GET", f"/videos/{SEG1}"),
              ("GET", f"/videos/{SEG1}/thumbnail"), ("GET", "/recordings"), ("GET", f"/recordings/{SID}"),
              ("POST", f"/recordings/{SID}/merge"), ("GET", "/storage"),
              ("POST", "/storage/cleanup-merged?confirm=true"), ("DELETE", f"/recordings/{SID}?confirm=true")]
    for method, path in routes:
        media(f"media auth missing {method} {path}", method, path, 401, auth=False)
        media(f"media auth wrong token {method} {path}", method, path, 401, auth=False,
              headers={"Authorization": "Bearer " + "x" * 45})
    media("media auth before validation", "GET", "/recordings?limit=abc", 401, auth=False)
    media("media auth before uuid", "GET", "/videos/nope", 401, auth=False)

    # Invalid path UUIDs (FastAPI validation body) and unrouted paths.
    for method, path in [("GET", "/photos/xyz"), ("GET", "/videos/xyz"), ("GET", "/videos/xyz/thumbnail"),
                         ("GET", "/recordings/xyz"), ("POST", "/recordings/xyz/merge"),
                         ("DELETE", "/recordings/xyz?confirm=true"), ("GET", "/videos/" + SEG1 + "0")]:
        media(f"media invalid uuid {method} {path}", method, path, 422)
    media("media delete invalid uuid and confirm", "DELETE", "/recordings/xyz?confirm=maybe", 422)
    media("media uppercase hyphenless uuid", "GET", "/videos/" + SEG1.upper().replace("-", ""), 200,
          setup=lambda m: segment(m, SEG1), compare_headers=("content-length", "etag", "last-modified"))
    media("media unknown route", "GET", "/videos", 404)
    media("media trailing slash redirect", "GET", "/recordings/?limit=5", 307, compare_headers=("location",))
    media("media trailing slash on item", "GET", f"/videos/{SEG1}/", 307, compare_headers=("location",))
    media("media trailing slash unrouted", "GET", "/videos/", 404)
    media("media wrong method", "PUT", "/storage", 405)
    for path in [f"/photos/{PHOTO}", f"/videos/{SEG1}", "/recordings", "/storage"]:
        media(f"media head refused {path}", "HEAD", path, 405)

    # Photos.
    small = make_jpeg(32, 24)
    for label, query in [("default", ""), ("bounds low", "?contrast=0.25&brightness=0.25"),
                         ("bounds high", "?contrast=3&brightness=3"), ("brightness", "?brightness=1.2"),
                         ("whitespace", "?contrast=%201.5%20"), ("underscore exponent", "?contrast=1_0e-1"),
                         ("repeated keeps last", "?contrast=9&contrast=2")]:
        media(f"photo accepted {label}", "POST", "/photos" + query, 201, headers=jpeg, body=small,
              normalize=mask_ids, after=listing_root)
    media("photo exif orientation", "POST", "/photos", 201, headers=jpeg, body=make_jpeg(40, 20, orientation=6),
          normalize=mask_ids)
    media("photo at pixel limit", "POST", "/photos", 201, headers=jpeg, body=make_jpeg(4000, 3000),
          normalize=mask_ids)
    for label, query in [("contrast low", "?contrast=0.24"), ("brightness high", "?brightness=3.01"),
                         ("nan", "?contrast=nan"), ("inf", "?brightness=inf"), ("negative", "?contrast=-1")]:
        media(f"photo enhancement outside range {label}", "POST", "/photos" + query, 422, headers=jpeg, body=small)
    for label, query in [("garbage", "?contrast=abc"), ("empty", "?brightness="), ("both", "?contrast=x&brightness=y"),
                         ("hex", "?contrast=0x1"), ("double underscore", "?contrast=1__0")]:
        media(f"photo query invalid {label}", "POST", "/photos" + query, 422, headers=jpeg, body=small)
    media("photo query invalid underscore with space", "POST", "/photos?contrast=%201_0", 422, headers=jpeg, body=small)
    media("photo query checked before content type", "POST", "/photos?contrast=abc", 422)
    media("photo range checked before content type", "POST", "/photos?contrast=5", 422)
    for label, ctype in [("missing", None), ("png", "image/png"), ("parameter", "image/jpeg; q=1"),
                         ("uppercase", "IMAGE/JPEG")]:
        media(f"photo content-type {label}", "POST", "/photos", 415,
              headers={"Content-Type": ctype} if ctype else {}, body=small)
    media("photo body too large", "POST", "/photos", 413, headers=jpeg, body=b"\xff" * (8 * 1024 * 1024 + 1))
    media("photo body exactly 8 MiB invalid", "POST", "/photos", 400, headers=jpeg, body=b"\xff" * (8 * 1024 * 1024))
    for label, data in [("garbage", b"invalid"), ("empty", b""), ("truncated", make_jpeg(64, 64)[:-200]),
                        ("missing eoi", make_jpeg(64, 64)[:-2]), ("too many pixels", make_jpeg(4001, 3000)),
                        ("png", b"\x89PNG\r\n\x1a\n" + bytes(64))]:
        media(f"photo invalid {label}", "POST", "/photos", 400, headers=jpeg, body=data)

    file_headers = ("accept-ranges", "content-length", "content-range", "etag", "last-modified")
    photo_setup = lambda m: put(m / (PHOTO + ".jpg"), make_jpeg(16, 16))
    media("photo download", "GET", f"/photos/{PHOTO}", 200, setup=photo_setup, compare_headers=file_headers)
    media("photo download missing", "GET", f"/photos/{MISSING}", 404, setup=photo_setup)
    media("photo download directory", "GET", f"/photos/{PHOTO}", 404,
          setup=lambda m: (m / (PHOTO + ".jpg")).mkdir(parents=True))

    # Video and manifest downloads, ranges, symlinks.
    seg_setup = lambda m: segment(m, SEG1)
    media("video download", "GET", f"/videos/{SEG1}", 200, setup=seg_setup, compare_headers=file_headers,
          body_kind="bytes")
    for label, value, status in [("single", "bytes=0-99", 206), ("open end", "bytes=100-", 206),
                                 ("suffix", "bytes=-50", 206), ("past end", "bytes=0-99999999", 206),
                                 ("merged overlap", "bytes=0-9,5-19", 206),
                                 ("not satisfiable", "bytes=99999999-", 416), ("malformed", "bytes", 400),
                                 ("wrong unit", "items=0-1", 400), ("start after end", "bytes=9-1", 400),
                                 ("empty", "bytes=-", 400)]:
        media(f"video range {label}", "GET", f"/videos/{SEG1}", status, setup=seg_setup,
              headers={"Range": value}, compare_headers=file_headers, body_kind="bytes")
    etag_setup = lambda m: segment(m, SEG1)
    media("video if-range stale", "GET", f"/videos/{SEG1}", 200, setup=etag_setup,
          headers={"Range": "bytes=0-9", "If-Range": '"stale"'}, compare_headers=file_headers, body_kind="bytes")
    media("video if-range date", "GET", f"/videos/{SEG1}", 206, setup=etag_setup,
          headers={"Range": "bytes=0-9", "If-Range": "Sat, 06 Dec 2025 05:46:40 GMT"},
          compare_headers=file_headers, body_kind="bytes")
    media("video download missing", "GET", f"/videos/{MISSING}", 404, setup=seg_setup)

    def symlinked(m):
        target = segment(m, SEG2)
        os.symlink(target, videos(m) / (SEG1 + ".mp4"))
    media("video symlink served", "GET", f"/videos/{SEG1}", 200, setup=symlinked, body_kind="bytes")
    media("manifest download", "GET", f"/recordings/{SID}", 200,
          setup=lambda m: manifest(m, SID, segments=[SEG1]), compare_headers=file_headers)
    media("manifest download missing", "GET", f"/recordings/{MISSING}", 404)

    # Thumbnails.
    media("thumbnail", "GET", f"/videos/{SEG1}/thumbnail", 200, setup=seg_setup, body_kind="jpeg")
    media("thumbnail missing", "GET", f"/videos/{MISSING}/thumbnail", 404)
    media("thumbnail invalid video", "GET", f"/videos/{SEG1}/thumbnail", 422,
          setup=lambda m: put(videos(m) / (SEG1 + ".mp4"), b"not a video"))

    # Recording listing.
    for label, query, status in [("limit 0", "?limit=0", 422), ("limit 101", "?limit=101", 422),
                                 ("offset negative", "?offset=-1", 422), ("offset too large", "?offset=100001", 422),
                                 ("limit garbage", "?limit=abc", 422), ("both garbage", "?limit=a&offset=b", 422),
                                 ("limit float", "?limit=1.5", 422), ("limit 1.0", "?limit=1.0", 200),
                                 ("limit 100 offset 100000", "?limit=100&offset=100000", 200),
                                 ("huge", "?limit=99999999999999999999", 422)]:
        media(f"recordings pagination {label}", "GET", "/recordings" + query, status)
    media("recordings empty", "GET", "/recordings", 200)

    def many(m):
        segment(m, SEG1)
        segment(m, SEG2)
        manifest(m, SID, segments=[SEG1, SEG2], mtime=T0 + 30)
        manifest(m, SID2, status="interrupted", segments=[SEG3, SEG1], mtime=T0 + 20)
        manifest(m, SID3, status="recording", segments=[], mtime=T0 + 10)
        manifest(m, MERGED1, segments="", mtime=T0 + 5)
        manifest(m, MERGED2, raw=json.dumps({"id": MERGED3, "status": "completed", "segments": []}), mtime=T0 + 40)
        manifest(m, MERGED3, raw="{not json", mtime=T0 + 50)
        manifest(m, MERGED4, raw=json.dumps({"id": MERGED4, "status": "completed", "segments": "abc"}), mtime=T0 + 1)
        manifest(m, MERGED5, raw=json.dumps({"id": MERGED5, "status": "completed",
                                              "segments": [{"id": "nope"}]}), mtime=T0 + 2)
        manifest(m, "x", raw=json.dumps({"id": "x", "status": "completed", "segments": []}), name="junk.session.json")
        manifest(m, SEG3, raw=json.dumps({"id": SEG3, "status": "completed", "segments": []}) + " " * (2 * 1024 * 1024),
                 mtime=T0 + 60)
        (videos(m) / (SEG2 + ".session.json")).mkdir()
        os.symlink(videos(m) / "absent", videos(m) / (PHOTO + ".session.json"))
        put(videos(m) / (SID + ".session.tmp"), "partial write")
    media("recordings listing", "GET", "/recordings", 200, setup=many)
    for query in ["?limit=2", "?limit=2&offset=2", "?limit=3&offset=6", "?offset=9", "?limit=1&offset=8"]:
        media(f"recordings listing page {query}", "GET", "/recordings" + query, 200, setup=many)
    media("recordings listing uppercase name", "GET", "/recordings", 200,
          setup=lambda m: manifest(m, SID, name=SID.upper() + ".session.json"))
    media("recordings listing equal mtimes", "GET", "/recordings", 200,
          setup=lambda m: (manifest(m, SID), manifest(m, SID2), manifest(m, SID3)))

    # Merge preconditions (successful merges are flows below).
    media("merge missing manifest", "POST", f"/recordings/{MISSING}/merge", 404)
    media("merge not finalized", "POST", f"/recordings/{SID}/merge", 409,
          setup=lambda m: (segment(m, SEG1), manifest(m, SID, status="recording", segments=[SEG1])))
    media("merge no segments", "POST", f"/recordings/{SID}/merge", 422, setup=lambda m: manifest(m, SID, segments=[]))
    media("merge empty string segments", "POST", f"/recordings/{SID}/merge", 422,
          setup=lambda m: manifest(m, SID, segments=""))
    media("merge too many segments", "POST", f"/recordings/{SID}/merge", 422,
          setup=lambda m: manifest(m, SID, segments=[{"id": SEG1}] * 1441))
    media("merge segment missing", "POST", f"/recordings/{SID}/merge", 409,
          setup=lambda m: (segment(m, SEG1), manifest(m, SID, segments=[SEG1, SEG2])))
    media("merge mixed audio", "POST", f"/recordings/{SID}/merge", 422,
          setup=lambda m: (segment(m, SEG1), segment(m, SEG2, audio=True), manifest(m, SID, segments=[SEG1, SEG2])))
    media("merge unreadable segment", "POST", f"/recordings/{SID}/merge", 422,
          setup=lambda m: (put(videos(m) / (SEG1 + ".mp4"), b"not a video"), manifest(m, SID, segments=[SEG1])))

    def huge(m):
        manifest(m, SID, segments=[SEG1])
        with open(videos(m) / (SEG1 + ".mp4"), "wb") as handle:
            handle.truncate(16 * 1024 ** 3 - 64 * 1024 ** 2 + 1)  # sparse
    media("merge exceeds download limit", "POST", f"/recordings/{SID}/merge", 413, setup=huge)
    media("merge corrupt manifest", "POST", f"/recordings/{SID}/merge", 500, setup=lambda m: manifest(m, SID, raw="{"))
    media("merge manifest without status", "POST", f"/recordings/{SID}/merge", 500,
          setup=lambda m: manifest(m, SID, raw=json.dumps({"segments": []})))
    media("merge invalid segment id", "POST", f"/recordings/{SID}/merge", 500,
          setup=lambda m: manifest(m, SID, segments=[{"id": "nope"}]))

    # Storage statistics (capacity/free/used are masked; merged totals compared).
    def stats(m):
        merged(m, MERGED1)
        merged(m, MERGED2, raw=json.dumps({"id": MERGED3, "source": SID}))
        merged(m, MERGED3, raw="{bad")
        merged(m, MERGED4, video=False)
        put(videos(m) / "junk.merged.json", json.dumps({"id": "junk"}))
    media("storage", "GET", "/storage", 200, setup=stats, normalize=mask_storage)
    media("storage empty root", "GET", "/storage", 200, normalize=mask_storage)

    # Cleanup of merged outputs.
    for label, query, status in [("missing confirm", "", 422), ("false", "?confirm=false", 422),
                                 ("invalid", "?confirm=maybe", 422), ("spaced", "?confirm=%20true", 422),
                                 ("yes", "?confirm=yes", 200), ("one", "?confirm=1", 200)]:
        media(f"cleanup confirm {label}", "POST", "/storage/cleanup-merged" + query, status)

    def cleanup_fixture(m):
        merged(m, MERGED1)  # old: removed
        merged(m, MERGED2, mtime=time.time())  # recent: skipped
        merged(m, MERGED3, raw=json.dumps({"id": MERGED3, "source": "nope"}))  # invalid source: skipped
        merged(m, MERGED4, raw=json.dumps({"id": MERGED1, "source": SID}))  # id mismatch: ignored
        merged(m, MERGED5, video=False)  # no video: ignored
        put(videos(m) / "junk.merged.json", "{}", OLD)  # invalid name: skipped
        target = merged(m, SEG3, raw=json.dumps({"id": SEG3, "source": SID}))
        os.rename(target, videos(m) / "target.json")
        os.symlink(videos(m) / "target.json", target)  # symlink marker: ignored
        merged(m, SEG2, raw=json.dumps({"id": SEG2, "source": SID}) + " " * 5000)  # oversized marker: ignored
        merged(m, SID, raw="[1]")  # not an object: skipped
        merged(m, SID2, raw=json.dumps({"id": SID2}))  # no source: skipped
    media("cleanup removes old merged outputs", "POST", "/storage/cleanup-merged?confirm=true", 200,
          setup=cleanup_fixture, after=listing)

    # Deletion.
    media("delete missing confirm", "DELETE", f"/recordings/{SID}", 422)
    media("delete confirm false", "DELETE", f"/recordings/{SID}?confirm=0", 422)
    media("delete missing", "DELETE", f"/recordings/{MISSING}?confirm=true", 404)
    media("delete not finalized", "DELETE", f"/recordings/{SID}?confirm=true", 409,
          setup=lambda m: manifest(m, SID, status="recording", segments=[SEG1]), after=listing)

    def shared(m):
        segment(m, SEG1)
        segment(m, SEG2)
        manifest(m, SID, segments=[SEG1, SEG2])
        manifest(m, SID2, segments=[SEG2])
    media("delete shared segment refused", "DELETE", f"/recordings/{SID}?confirm=true", 409,
          setup=shared, after=listing)

    def symlink_manifest(m):
        target = manifest(m, SID, segments=[SEG1], name="elsewhere.json")
        os.symlink(target, videos(m) / (SID + ".session.json"))
    media("delete symlinked manifest refused", "DELETE", f"/recordings/{SID}?confirm=true", 409,
          setup=symlink_manifest, after=listing)

    def symlink_segment(m):
        target = segment(m, SEG2)
        os.symlink(target, videos(m) / (SEG1 + ".mp4"))
        manifest(m, SID, segments=[SEG1])
    media("delete symlinked segment refused", "DELETE", f"/recordings/{SID}?confirm=true", 409,
          setup=symlink_segment, after=listing)
    media("delete id mismatch refused", "DELETE", f"/recordings/{SID}?confirm=true", 409,
          setup=lambda m: manifest(m, SID, raw=json.dumps({"id": SID2, "status": "completed", "segments": []})))
    media("delete invalid neighbour refused", "DELETE", f"/recordings/{SID}?confirm=true", 409,
          setup=lambda m: (manifest(m, SID, segments=[SEG1]), manifest(m, SID2, raw="{")), after=listing)
    media("delete oversized manifest refused", "DELETE", f"/recordings/{SID}?confirm=true", 409,
          setup=lambda m: manifest(m, SID, raw=json.dumps({"id": SID, "status": "completed", "segments": []})
                                   + " " * (2 * 1024 * 1024)))

    def deletable(m):
        segment(m, SEG1)
        segment(m, SEG2)
        manifest(m, SID, status="partial", segments=[SEG1, SEG2, SEG3, SEG1])
        manifest(m, SID2, segments=[])
        merged(m, MERGED1)
    media("delete removes segments and manifest", "DELETE", f"/recordings/{SID}?confirm=true", 200,
          setup=deletable, after=listing)

    # Flows: merges, downloads of merged output, locks, WebSocket sessions.
    S.extend(flows(flow, make_jpeg))
    return S


def mask_storage(obs: dict) -> dict:
    body = obs.get("body")
    if isinstance(body, dict):
        for key in ("capacity_bytes", "free_bytes", "used_bytes"):
            if key in body:
                body[key] = "int" if isinstance(body[key], int) and body[key] >= 0 else body[key]
    return obs


# ---------------------------------------------------------------------------
# Flows
# ---------------------------------------------------------------------------

def merge_flow(audio: bool):
    def run(ctx):
        segment(ctx.media, SEG1, audio=audio)
        segment(ctx.media, SEG2, audio=audio)
        manifest(ctx.media, SID, status="interrupted", segments=[SEG1, SEG2])
        status, headers, data = ctx.request("POST", f"/recordings/{SID}/merge")
        obs = {"merge": summarize(status, headers, data)}
        if status == 200:
            output = json.loads(data)["id"]
            s2, h2, d2 = ctx.request("GET", f"/videos/{output}")
            obs["download"] = {"status": s2, "content_type": h2.get("content-type"), "probe": probe_bytes(d2, ctx.workdir)}
            marker = json.loads((ctx.media / "videos" / (output + ".merged.json")).read_text())
            obs["marker"] = marker
            s3, _, d3 = ctx.request("GET", "/storage")
            obs["storage"] = {k: v for k, v in json.loads(d3).items() if k.startswith("merged")}
            obs["listing"] = json.loads(ctx.request("GET", "/recordings")[2])
        obs["files"] = listing(ctx.media)
        return mask_ids(obs)
    return run


def concurrent(ctx, requests, delay=0.6):
    """Starts the first request, then the others while it is running."""
    results = [None] * len(requests)

    def worker(i):
        method, path = requests[i]
        status, headers, data = ctx.request(method, path)
        results[i] = summarize(status, headers, data)

    first = threading.Thread(target=worker, args=(0,))
    first.start()
    time.sleep(delay)
    others = [threading.Thread(target=worker, args=(i,)) for i in range(1, len(requests))]
    for t in others:
        t.start()
    for t in others + [first]:
        t.join(timeout=120)
    return results


def lock_flow(ctx):
    segment(ctx.media, SEG1)
    manifest(ctx.media, SID, segments=[SEG1])
    results = concurrent(ctx, [("POST", f"/recordings/{SID}/merge"), ("POST", f"/recordings/{SID}/merge")])
    results += concurrent(ctx, [("POST", f"/recordings/{SID}/merge"), ("POST", "/storage/cleanup-merged?confirm=true")])
    results += concurrent(ctx, [("POST", f"/recordings/{SID}/merge"), ("DELETE", f"/recordings/{SID}?confirm=true")])
    return mask_ids({"results": results, "files": listing(ctx.media)})


def thumbnail_flow(ctx):
    segment(ctx.media, SEG1)
    path = f"/videos/{SEG1}/thumbnail"
    results = []

    def worker():
        status, headers, data = ctx.request("GET", path)
        results.append(status)

    threads = [threading.Thread(target=worker) for _ in range(3)]
    for t in threads:
        t.start()
        time.sleep(0.2)
    for t in threads:
        t.join(timeout=60)
    status, _, _ = ctx.request("GET", path)
    return {"concurrent": sorted(results), "after": status}


def ws_rejected(headers_fn):
    def run(ctx):
        return {"events": Socket(ctx, headers=headers_fn(ctx)).events}
    return run


def ws_ping(ctx):
    sock = Socket(ctx)
    sock.recv()
    sock.send({"type": "ping"})
    sock.recv()
    sock.send(b"\x00binary before recording is discarded")
    sock.send({"type": "ping"})
    sock.recv()
    sock.close()
    return {"events": sock.events, "files": listing(ctx.media)}


def ws_invalid(command):
    def run(ctx):
        sock = Socket(ctx)
        sock.recv()
        sock.send(command)
        sock.until_closed()
        sock.close()
        return {"events": sock.events, "files": listing(ctx.media)}
    return run


def ws_second_start(ctx):
    sock = Socket(ctx)
    sock.recv()
    sock.send({"type": "record.start", "fps": 10})
    sock.recv()
    sock.send(ws_frame())
    sock.send({"type": "record.start", "fps": 10})
    sock.until_closed()
    sock.close()
    return recording_observation(ctx, sock)


def ws_v1(audio: bool):
    def run(ctx):
        sock = Socket(ctx)
        sock.recv()
        if audio:
            # One frame per segment (fps 1, 1 s segments): rotation is frame-count
            # driven and deterministic. PCM1 offsets are per segment.
            sock.send({"type": "record.start", "fps": 1, "segment_seconds": 1, "audio": True})
            sock.recv()
            for _ in range(3):
                sock.send(ws_frame())
                sock.send(b"PCM1" + struct.pack(">I", 0) + bytes(48000))
        else:
            sock.send({"type": "record.start", "fps": 10})
            sock.recv()
            for _ in range(12):
                sock.send(ws_frame())
        sock.send({"type": "record.stop"})
        while sock.open and not any(e.get("type") == "record.stopped" for e in sock.events):
            sock.recv()
        sock.close()
        return recording_observation(ctx, sock)
    return run


def ws_v2_audio(ctx):
    sock = Socket(ctx)
    sock.recv()
    sock.send({"type": "record.start", "version": 2, "fps": 10, "audio": True, "segment_seconds": 1})
    sock.recv()
    frame = ws_frame()
    for i in range(20):
        stamp = i * 100000
        sock.send(packet(b"PCM2", stamp, bytes(4800)))
        sock.send(packet(b"VID2", stamp, frame))
    sock.send({"type": "record.stop"})
    sock.recv()
    sock.close()
    return recording_observation(ctx, sock)


def ws_v2_pacing(ctx):
    sock = Socket(ctx)
    sock.recv()
    sock.send({"type": "record.start", "version": 2, "fps": 10})
    sock.recv()
    for stamp in (0, 50000, 300000, 310000, 1_000_000):
        sock.send(packet(b"VID2", stamp, ws_frame()))
    sock.send({"type": "record.stop"})
    sock.recv()
    sock.close()
    return recording_observation(ctx, sock)


def ws_v2_duration(ctx):
    sock = Socket(ctx)
    sock.recv()
    sock.send({"type": "record.start", "version": 2, "fps": 10, "duration_seconds": 1})
    sock.recv()
    for i in range(15):
        sock.send(packet(b"VID2", i * 100000, ws_frame()))
    sock.recv()  # record.stopped sent by the server at the limit
    sock.send({"type": "ping"})
    sock.recv()
    sock.send({"type": "record.stop"})  # no session any more: 1008
    sock.until_closed()
    sock.close()
    return recording_observation(ctx, sock)


def ws_v2_error(build_packets):
    def run(ctx):
        sock = Socket(ctx)
        sock.recv()
        sock.send({"type": "record.start", "version": 2, "fps": 10})
        sock.recv()
        for p in build_packets():
            sock.send(p)
        sock.until_closed()
        sock.close()
        return recording_observation(ctx, sock)
    return run


def ws_disconnect(ctx):
    sock = Socket(ctx)
    sock.recv()
    sock.send({"type": "record.start", "fps": 10})
    sock.recv()
    for _ in range(3):
        sock.send(ws_frame())
    sock.send({"type": "ping"})
    sock.recv()  # pong: all frames processed
    sock.close()
    return recording_observation(ctx, sock)


def ws_second_connection(ctx):
    first = Socket(ctx)
    first.recv()
    second = Socket(ctx)
    first.send({"type": "ping"})
    first.recv()
    first.close()
    third = reconnect(ctx)
    third.recv()
    third.close()
    return {"first": first.events, "second": second.events, "third": third.events}


def ws_idle(ctx):
    sock = Socket(ctx)
    sock.recv()
    started = time.monotonic()
    sock.recv(timeout=45)
    elapsed = time.monotonic() - started
    sock.close()
    return {"events": sock.events, "closed_after_30s": 29 <= elapsed <= 40}


def ws_oversized_frame(ctx):
    sock = Socket(ctx)
    sock.recv()
    sock.send({"type": "record.start", "fps": 10})
    sock.recv()
    sock.send(b"\xff\xd8" + bytes(2 * 1024 * 1024))
    sock.until_closed()
    sock.close()
    return recording_observation(ctx, sock)


def flows(flow, make_jpeg) -> list[dict]:
    F = []
    merged_ok = lambda n: lambda o: (o["merge"]["status"] == 200 and o["download"]["status"] == 200
                                     and len(o["download"]["probe"]["streams"]) == n
                                     and o["download"]["probe"]["streams"][0]["frames"] == 20
                                     and o["storage"]["merged_count"] == 1)
    F.append(flow("merge silent segments then download", merge_flow(False), check=merged_ok(1)))
    F.append(flow("merge audio segments then download", merge_flow(True), check=merged_ok(2)))
    F.append(flow("merge lock busy", lock_flow, profile="slow-ffmpeg",
                  check=lambda o: [r["status"] for r in o["results"]] == [200, 409, 200, 409, 200, 409]))
    F.append(flow("thumbnail concurrency limit", thumbnail_flow, profile="slow-ffmpeg",
                  check=lambda o: o == {"concurrent": [200, 200, 429], "after": 200}))

    def photo_roundtrip(ctx):
        status, headers, data = ctx.request("POST", "/photos?contrast=1.5&brightness=0.8",
                                            {"Content-Type": "image/jpeg"}, make_jpeg(40, 20, orientation=6))
        obs = {"post": summarize(status, headers, data)}
        if status == 201:
            photo = json.loads(data)["id"]
            s2, h2, d2 = ctx.request("GET", f"/photos/{photo}")
            obs["get"] = summarize(s2, h2, d2, kind="jpeg")
            obs["unauthenticated"] = ctx.request("GET", f"/photos/{photo}", auth=False)[0]
            obs["file_mode"] = oct(os.stat(ctx.media).st_mode & 0o777)
        return mask_ids(obs)
    F.append(flow("photo upload then download", photo_roundtrip))

    # WebSocket transport.
    rejected = lambda o: o["events"] == [{"rejected": 403}]
    closed = lambda o: o["events"][-1] == {"closed": 1008}
    ready = {"type": "ready", "version": 1, "recording_versions": [1, 2]}

    def stopped(o, frames, status="completed", audio=None):
        last = [e for e in o["events"] if e.get("type") == "record.stopped"]
        segs = o.get("manifest", {}).get("segments", [])
        return (o["events"][0] == ready and bool(last) and o["manifest"]["status"] == status
                and [s["frames"] for s in segs] == frames
                and (audio is None or [s.get("audio") for s in segs] == [audio] * len(segs))
                and all(p["streams"][0]["frames"] == f for p, f in zip(o["segments"], frames)))

    F.append(flow("ws auth missing", ws_rejected(lambda ctx: {}), check=rejected))
    F.append(flow("ws auth wrong token", ws_rejected(lambda ctx: {"Authorization": "Bearer " + "x" * 45}),
                  check=rejected))
    F.append(flow("ws ready and ping", ws_ping,
                  check=lambda o: o["events"] == [ready, {"type": "pong"}, {"type": "pong"}]))
    for label, command in [("not json", "nope"), ("list", "[]"), ("unknown type", {"type": "bogus"}),
                           ("missing type", {}), ("too long", json.dumps({"type": "ping", "pad": "x" * 1100})),
                           ("stop without session", {"type": "record.stop"}),
                           ("fps zero", {"type": "record.start", "fps": 0}),
                           ("fps float", {"type": "record.start", "fps": 10.0}),
                           ("fps bool", {"type": "record.start", "fps": True}),
                           ("segment null", {"type": "record.start", "segment_seconds": None}),
                           ("duration zero", {"type": "record.start", "duration_seconds": 0}),
                           ("audio string", {"type": "record.start", "audio": "yes"}),
                           ("version 3", {"type": "record.start", "version": 3})]:
        F.append(flow(f"ws invalid command {label}", ws_invalid(command), check=closed))
    F.append(flow("ws second record.start closes and interrupts", ws_second_start,
                  check=lambda o: closed(o) and o["manifest"]["status"] == "interrupted"))
    F.append(flow("ws v1 recording", ws_v1(False), check=lambda o: stopped(o, [12])))
    F.append(flow("ws v1 recording with audio and segment notices", ws_v1(True),
                  check=lambda o: stopped(o, [1, 1, 1], audio=True) and [
                      e["index"] for e in o["events"] if e.get("type") == "record.segment"] == [1, 2]
                  and all(len(p["streams"]) == 2 for p in o["segments"])))
    F.append(flow("ws v2 recording with audio", ws_v2_audio,
                  check=lambda o: stopped(o, [10, 10], audio=True)
                  and all(len(p["streams"]) == 2 for p in o["segments"])))
    F.append(flow("ws v2 pacing", ws_v2_pacing, check=lambda o: stopped(o, [11])))
    F.append(flow("ws v2 duration limit", ws_v2_duration, check=lambda o: stopped(o, [10]) and closed(o)))
    F.append(flow("ws v2 audio without audio enabled is partial", ws_v2_error(
        lambda: [packet(b"PCM2", 0, bytes(100))]),
        check=lambda o: closed(o) and o["manifest"]["status"] == "partial"))
    F.append(flow("ws v2 discontinuity", ws_v2_error(
        lambda: [packet(b"VID2", 0, ws_frame()), packet(b"VID2", 2_100_001, ws_frame())])))
    F.append(flow("ws v2 invalid packet", ws_v2_error(
        lambda: [packet(b"VID2", 0, ws_frame()), b"JUNK" + bytes(20)])))
    F.append(flow("ws v2 invalid jpeg", ws_v2_error(
        lambda: [packet(b"VID2", 0, b"\xff\xd8" + bytes(100))])))
    F.append(flow("ws v1 oversized frame", ws_oversized_frame))
    F.append(flow("ws disconnect mid-recording is interrupted", ws_disconnect,
                  check=lambda o: o["manifest"]["status"] == "interrupted"
                  and [s["frames"] for s in o["manifest"]["segments"]] == [3]))
    F.append(flow("ws second connection refused", ws_second_connection,
                  check=lambda o: o["second"] == [{"rejected": 403}] and o["third"] == [ready]))
    F.append(flow("ws idle timeout", ws_idle, check=lambda o: closed(o) and o["closed_after_30s"]))
    return F


# ---------------------------------------------------------------------------
# Cross-backend storage compatibility (both backends on one directory)
# ---------------------------------------------------------------------------

def record_v2(ctx) -> str | None:
    sock = Socket(ctx)
    sock.recv()
    sock.send({"type": "record.start", "version": 2, "fps": 10, "audio": True, "segment_seconds": 1})
    started = sock.recv()
    frame = ws_frame()
    for i in range(15):
        sock.send(packet(b"PCM2", i * 100000, bytes(4800)))
        sock.send(packet(b"VID2", i * 100000, frame))
    sock.send({"type": "record.stop"})
    sock.recv()
    sock.close()
    return started.get("id") if started else None


def consume(ctx, sid: str) -> dict:
    """List, read, merge, download, thumbnail and storage via `ctx`."""
    obs = {}
    listing_body = json.loads(ctx.request("GET", "/recordings")[2])
    entry = next((r for r in listing_body["recordings"] if r["id"] == sid), None)
    obs["listed"] = {"status": entry["status"], "segments": len(entry["segments"])} if entry else None
    manifest_body = json.loads(ctx.request("GET", f"/recordings/{sid}")[2])
    obs["manifest_status"] = manifest_body["status"]
    obs["segment_probes"] = []
    for seg in manifest_body["segments"]:
        status, _, data = ctx.request("GET", f"/videos/{seg['id']}")
        obs["segment_probes"].append(probe_bytes(data, ctx.workdir) if status == 200 else status)
    status, _, data = ctx.request("POST", f"/recordings/{sid}/merge")
    obs["merge_status"] = status
    if status == 200:
        output = json.loads(data)["id"]
        s2, _, d2 = ctx.request("GET", f"/videos/{output}")
        obs["merged_probe"] = probe_bytes(d2, ctx.workdir) if s2 == 200 else s2
        s3, _, d3 = ctx.request("GET", f"/videos/{output}/thumbnail")
        obs["thumbnail"] = jpeg_dims(d3) if s3 == 200 else s3
    obs["storage_merged"] = json.loads(ctx.request("GET", "/storage")[2])["merged_count"]
    return obs


def storage_compatibility(make_ctx) -> list[tuple[str, list[str], dict]]:
    """Returns (name, problems, observation) for each direction."""
    results = []
    with make_ctx() as (python, rust):
        for name, producer, consumer in [("storage compat python records, rust reads", python, rust),
                                         ("storage compat rust records, python reads", rust, python)]:
            problems = []
            sid = record_v2(producer)
            if sid is None:
                results.append((name, ["recording did not start"], {}))
                continue
            wait_manifest(producer, sid)
            obs = consume(consumer, sid)
            expected_segment = {"streams": [{"codec_type": "video", "codec_name": "h264", "width": 64, "height": 48,
                                             "frames": 10},
                                            {"codec_type": "audio", "codec_name": "aac", "sample_rate": "24000",
                                             "channels": 1}], "duration": 1.0}
            if obs.get("listed") != {"status": "completed", "segments": 2}:
                problems.append(f"listing {obs.get('listed')}")
            if obs.get("merge_status") != 200:
                problems.append(f"merge status {obs.get('merge_status')}")
            probes = obs.get("segment_probes", [])
            if len(probes) != 2 or probes[0] != expected_segment:
                problems.append("segment probe differs from expectation")
            merged_probe = obs.get("merged_probe", {})
            if not isinstance(merged_probe, dict) or [s["codec_type"] for s in merged_probe.get("streams", [])] != [
                    "video", "audio"] or merged_probe["streams"][0].get("frames") != 15:
                problems.append("merged output probe")
            if obs.get("thumbnail") != [240, 180]:
                problems.append(f"thumbnail {obs.get('thumbnail')}")
            status, _, data = producer.request("DELETE", f"/recordings/{sid}?confirm=true")
            obs["delete_by_producer"] = status
            if status != 200 or json.loads(data) != {"removed_segments": 2}:
                problems.append(f"delete via producer {status}")
            results.append((name, problems, obs))
    return results
