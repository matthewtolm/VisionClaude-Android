#!/usr/bin/env python3
"""Cross-backend contract harness for the VisionClaude media gateway.

Runs one scripted scenario list against the Python reference backend
(media/app.py under uvicorn) and/or the Rust core binary, both talking to the
same fake Claude channel on an ephemeral loopback port, and compares status
codes, JSON bodies, Cache-Control headers and the requests each backend sent
to the channel.

Standard library plus `websockets` (from media/requirements.txt) for the
WebSocket flows; media scenarios also need ffmpeg/ffprobe on PATH (Python
3.12+). Exit status is nonzero on any mismatch. Media files are written under
contract/.work (real disk: the recorder needs 1.5 GiB free).

    python3 contract/run_contract.py                 # both backends (default)
    python3 contract/run_contract.py --python        # Python only
    python3 contract/run_contract.py --rust PATH     # Rust only
    python3 contract/run_contract.py --python --rust PATH
"""

from __future__ import annotations

import argparse
import difflib
import http.client
import http.server
import json
import os
import socket
import shutil
import struct
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import documents_contract  # noqa: E402
import media_contract  # noqa: E402

REPO = Path(__file__).resolve().parent.parent
MEDIA_DIR = REPO / "media"
DEFAULT_RUST = REPO / "rust-backend" / "target" / "release" / "visionclaude-core"
DEFAULT_WORK = REPO / "contract" / ".work"

MEDIA_TOKEN = "contract-media-token-" + "m" * 24
CHANNEL_TOKEN = "contract-channel-token-" + "c" * 24
AUTH = {"Authorization": "Bearer " + MEDIA_TOKEN}
ID = "0f8fad5b-d9cb-469f-a165-70867728950e"

# Scenario names whose mismatch is a documented, accepted divergence (see
# contract/README.md). They are reported but do not fail the run unless
# --strict is given. When one starts matching, the harness says so; remove it.
KNOWN_DIVERGENCES: dict[str, str] = {}


# ---------------------------------------------------------------------------
# Minimal stdlib JPEG writer: a solid mid-gray baseline grayscale image.
# Every 8x8 block has DC difference 0 and no AC coefficients, so the entropy
# coded data is the same 6 bits per block ("00" DC category 0, "1010" EOB).
# ---------------------------------------------------------------------------

def _segment(marker: int, payload: bytes) -> bytes:
    return struct.pack(">BBH", 0xFF, marker, len(payload) + 2) + payload


def make_jpeg(width: int, height: int, orientation: int | None = None) -> bytes:
    out = bytearray(b"\xff\xd8")
    if orientation is not None:
        tiff = b"MM\x00\x2a\x00\x00\x00\x08" + struct.pack(">HHHIHHI", 1, 0x0112, 3, 1, orientation, 0, 0)
        out += _segment(0xE1, b"Exif\x00\x00" + tiff)
    else:
        out += _segment(0xE0, b"JFIF\x00\x01\x01\x00\x00\x01\x00\x01\x00\x00")
    out += _segment(0xDB, b"\x00" + bytes([1] * 64))
    out += _segment(0xC0, struct.pack(">BHHB", 8, height, width, 1) + b"\x01\x11\x00")
    dc_counts = bytes([0, 1, 5, 1, 1, 1, 1, 1, 1, 0, 0, 0, 0, 0, 0, 0])
    out += _segment(0xC4, b"\x00" + dc_counts + bytes(range(12)))
    ac_counts = bytes([0, 2, 1, 3, 3, 2, 4, 3, 5, 5, 4, 4, 0, 0, 1, 0x7D])
    ac_values = bytes.fromhex(
        "01020300041105122131410613516107227114328191a1082342b1c11552d1f02433627282090a161718191a25262728292a3435363738393a434445464748494a535455565758595a636465666768696a737475767778797a838485868788898a92939495969798999aa2a3a4a5a6a7a8a9aab2b3b4b5b6b7b8b9bac2c3c4c5c6c7c8c9cad2d3d4d5d6d7d8d9dae1e2e3e4e5e6e7e8e9eaf1f2f3f4f5f6f7f8f9fa"
    )
    out += _segment(0xC4, b"\x10" + ac_counts + ac_values)
    out += _segment(0xDA, b"\x01\x01\x00\x00\x3f\x00")
    blocks = ((width + 7) // 8) * ((height + 7) // 8)
    bits = "001010" * blocks
    bits += "1" * (-len(bits) % 8)
    data = int(bits, 2).to_bytes(len(bits) // 8, "big") if bits else b""
    out += data.replace(b"\xff", b"\xff\x00")
    out += b"\xff\xd9"
    return bytes(out)


def jpeg_size(data: bytes) -> tuple[int, int] | None:
    """Width and height from the first SOF marker, or None."""
    i = 2
    while i + 4 <= len(data) and data[i] == 0xFF:
        marker = data[i + 1]
        length = struct.unpack(">H", data[i + 2:i + 4])[0]
        if 0xC0 <= marker <= 0xCF and marker not in (0xC4, 0xC8, 0xCC):
            height, width = struct.unpack(">HH", data[i + 5:i + 9])
            return width, height
        i += 2 + length
    return None


# ---------------------------------------------------------------------------
# Fake channel
# ---------------------------------------------------------------------------

class FakeChannel:
    def __init__(self) -> None:
        self.script: dict[str, dict] = {}
        self.log: list[dict] = []
        self.lock = threading.Lock()
        channel = self

        class Handler(http.server.BaseHTTPRequestHandler):
            def log_message(self, *args):  # silence
                pass

            def _handle(self):
                length = int(self.headers.get("Content-Length") or 0)
                body = self.rfile.read(length) if length else b""
                path = self.path
                with channel.lock:
                    channel.log.append({
                        "method": self.command, "path": path,
                        "authorized": self.headers.get("Authorization") == "Bearer " + CHANNEL_TOKEN,
                        "body": body,
                    })
                    entry = channel.script.get(path) or channel.script.get("*") or {
                        "status": 404, "json": {"error": "unscripted"}}
                if entry.get("drop"):
                    self.close_connection = True
                    try:
                        self.connection.shutdown(socket.SHUT_RDWR)
                    except OSError:
                        pass
                    return
                payload = entry["raw"] if "raw" in entry else json.dumps(entry.get("json")).encode()
                try:
                    self.send_response(entry.get("status", 200))
                    for name, value in entry.get("headers", {}).items():
                        self.send_header(name, value)
                    self.send_header("Content-Type", "application/json")
                    self.send_header("Content-Length", str(len(payload)))
                    self.end_headers()
                    self.wfile.write(payload)
                except OSError:
                    pass  # client stopped reading an oversized response

            do_GET = do_POST = do_DELETE = _handle

        self.server = http.server.ThreadingHTTPServer(("127.0.0.1", 0), Handler)
        self.server.daemon_threads = True
        self.port = self.server.server_address[1]
        threading.Thread(target=self.server.serve_forever, daemon=True).start()

    def reset(self, script: dict[str, dict]) -> None:
        with self.lock:
            self.script = dict(script)
            self.log = []

    def requests(self) -> list[dict]:
        with self.lock:
            return [dict(entry) for entry in self.log]

    def close(self) -> None:
        self.server.shutdown()
        self.server.server_close()


def free_port() -> int:
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


# ---------------------------------------------------------------------------
# Backends
# ---------------------------------------------------------------------------

class Backend:
    def __init__(self, name: str, command: list[str], cwd: Path, env: dict, port: int, logdir: Path):
        self.name = name
        self.port = port
        self.log_path = logdir / f"{name}-{port}.log"
        self.log_file = open(self.log_path, "wb")
        self.process = subprocess.Popen(command, cwd=cwd, env=env, stdout=self.log_file,
                                        stderr=subprocess.STDOUT)
        deadline = time.monotonic() + 30
        while True:
            if self.process.poll() is not None:
                raise RuntimeError(f"{name} exited during startup:\n{self.log_tail()}")
            try:
                status, _, _ = self.request("GET", "/health", {}, b"")
                if status == 200:
                    return
            except OSError:
                pass
            if time.monotonic() > deadline:
                self.stop()
                raise RuntimeError(f"{name} did not become healthy:\n{self.log_tail()}")
            time.sleep(0.1)

    def log_tail(self) -> str:
        self.log_file.flush()
        return self.log_path.read_text(errors="replace")[-4000:]

    def request(self, method: str, path: str, headers: dict, body: bytes):
        connection = http.client.HTTPConnection("127.0.0.1", self.port, timeout=30)
        try:
            try:
                connection.request(method, path, body=body or None, headers=headers)
            except (BrokenPipeError, ConnectionResetError):
                # The backend answered early (for example 413/507 from headers) and closed the
                # connection while the body was still being sent; its response is still readable.
                pass
            response = connection.getresponse()
            data = response.read()
            return response.status, {k.lower(): v for k, v in response.getheaders()}, data
        finally:
            connection.close()

    def stop(self) -> None:
        if self.process.poll() is None:
            self.process.terminate()
            try:
                self.process.wait(timeout=10)
            except subprocess.TimeoutExpired:
                self.process.kill()
                self.process.wait()
        self.log_file.close()


def backend_env(profile: dict, channel_port: int, media_directory: str, slow_bin: Path | None = None) -> dict:
    env = {k: v for k, v in os.environ.items()
           if not k.lower().endswith("_proxy") and k not in ("MEDIA_TOKEN", "VISIONCLAUDE_CHANNEL_TOKEN",
                                                              "VISIONCLAUDE_CHANNEL_PORT")}
    env["MEDIA_TOKEN"] = MEDIA_TOKEN
    env["MEDIA_DIRECTORY"] = media_directory
    env["VISIONCLAUDE_CHANNEL_TOKEN"] = profile.get("channel_token", CHANNEL_TOKEN)
    port = profile.get("channel_port", "fake")
    env["VISIONCLAUDE_CHANNEL_PORT"] = str(channel_port) if port == "fake" else str(port)
    env.update(profile.get("env", {}))
    if profile.get("slow_ffmpeg") and slow_bin is not None:
        env["PATH"] = str(slow_bin) + os.pathsep + env.get("PATH", "")
    return env


def make_slow_bin(workdir: Path) -> Path:
    """ffmpeg/ffprobe wrappers that start 2 s late, to hold locks open."""
    directory = workdir / "slowbin"
    directory.mkdir(exist_ok=True)
    for tool in ("ffmpeg", "ffprobe"):
        real = shutil.which(tool)
        script = directory / tool
        script.write_text(f"#!/bin/sh\nsleep 2\nexec {real} \"$@\"\n")
        script.chmod(0o755)
    return directory


def start_backend(kind: str, rust_path: Path | None, python_exe: str, env: dict, logdir: Path,
                  documents_worker: bool = True) -> Backend:
    port = free_port()
    if kind == "python":
        command = [python_exe, "-m", "uvicorn", "app:app", "--host", "127.0.0.1",
                   "--port", str(port), "--log-level", "warning"]
        return Backend("python", command, MEDIA_DIR, env, port, logdir)
    env = dict(env, VISIONCLAUDE_CORE_PORT=str(port))
    if documents_worker:
        # Rust runs the same untrusted-PDF worker as Python, with the same interpreter.
        env.update(VISIONCLAUDE_DOCUMENTS_WORKER=str(MEDIA_DIR / "documents_worker.py"),
                   VISIONCLAUDE_DOCUMENTS_PYTHON=python_exe)
    return Backend("rust", [str(rust_path)], REPO / "rust-backend", env, port, logdir)


# ---------------------------------------------------------------------------
# Scenarios
# ---------------------------------------------------------------------------

def health(**extra) -> dict:
    data = {"service": "visionclaude-channel", "version": 1, "mcp_initialized": True,
            "active_session": "repair", "usage_suspended": False, "draining": False,
            "pending_requests": 0, "retained_replies": 0, "unacknowledged_replies": 0}
    data.update(extra)
    return data


def budget(**window_overrides) -> dict:
    windows = [
        {"window": "minute", "seconds": 60, "requests": 1, "request_limit": 6, "images": 0, "image_limit": 2},
        {"window": "hour", "seconds": 3600, "requests": 3, "request_limit": 60, "images": 1, "image_limit": 20},
        {"window": "day", "seconds": 86400, "requests": 9, "request_limit": 300, "images": 2, "image_limit": 100},
    ]
    windows[0].update(window_overrides)
    return {"persistent": True, "windows": windows}


def ok(json_body, status=200, **kw) -> dict:
    return dict(status=status, json=json_body, **kw)


def scenario(name, method, path, expect, *, profile="main", channel=None, headers=None, body=b"",
             auth=True, known=None, expect_body=None, setup=None, normalize=None, compare_headers=(),
             body_kind="json", after=None):
    request_headers = dict(AUTH if auth else {})
    request_headers.update(headers or {})
    if isinstance(body, (dict, list)):
        body = json.dumps(body, ensure_ascii=False).encode()
        request_headers.setdefault("Content-Type", "application/json")
    elif isinstance(body, str):
        body = body.encode()
    return {"name": name, "method": method, "path": path, "expect": expect, "profile": profile,
            "channel": channel or {}, "headers": request_headers, "body": body, "known": known,
            "expect_body": expect_body, "setup": setup, "normalize": normalize,
            "compare_headers": compare_headers, "body_kind": body_kind, "after": after}


def flow(name, fn, *, profile="media", known=None, check=None):
    """Multi-step scenario: `fn(ctx)` returns a comparable observation;
    `check(obs)` asserts the documented contract (returns True when met)."""
    return {"name": name, "flow": fn, "profile": profile, "expect": None, "known": known,
            "expect_body": None, "setup": None, "check": check}


def build_scenarios() -> list[dict]:
    reply = f"/claude/replies/{ID}"
    ack = reply + "/ack"
    jpeg_type = {"Content-Type": "image/jpeg"}
    msg = {"/message": ok({"id": ID}, 202)}
    S = []

    # Authentication: every route, no header / wrong token / wrong scheme.
    routes = [("GET", "/claude/status"), ("POST", "/claude/messages"), ("POST", "/claude/vision"),
              ("GET", reply), ("POST", ack), ("GET", "/claude/sessions"),
              ("GET", "/claude/active-session"), ("GET", "/claude/usage")]
    for method, path in routes:
        S.append(scenario(f"auth missing {method} {path}", method, path, 401, auth=False,
                          body={"text": "hi"} if path == "/claude/messages" else b""))
        S.append(scenario(f"auth wrong token {method} {path}", method, path, 401, auth=False,
                          headers={"Authorization": "Bearer " + "x" * 45}))
    S.append(scenario("auth wrong scheme", "GET", "/claude/sessions", 401, auth=False,
                      headers={"Authorization": "bearer " + MEDIA_TOKEN}))
    S.append(scenario("empty reply segment unrouted", "GET", "/claude/replies/", 404, auth=False))
    S.append(scenario("empty ack segment unrouted", "POST", "/claude/replies//ack", 404, auth=False))
    S.append(scenario("auth before uuid validation", "GET", "/claude/replies/nope", 401, auth=False))
    S.append(scenario("auth before body limit", "POST", "/claude/messages", 401, auth=False,
                      body=b"x" * 40000))

    # Status.
    S.append(scenario("status available", "GET", "/claude/status", 200,
                      channel={"/health": ok(health())}))
    S.append(scenario("status not initialized", "GET", "/claude/status", 200,
                      channel={"/health": ok(health(mcp_initialized=False, active_session=None))}))
    S.append(scenario("status version float", "GET", "/claude/status", 200,
                      channel={"/health": ok(health(version=1.0))}))
    S.append(scenario("status wrong service", "GET", "/claude/status", 200,
                      channel={"/health": ok(health(service="other"))}))
    S.append(scenario("status channel 500", "GET", "/claude/status", 200,
                      channel={"/health": ok(health(), 500)}))
    S.append(scenario("status non-object", "GET", "/claude/status", 200,
                      channel={"/health": {"raw": b"[1]"}}))
    S.append(scenario("status padded beyond 8193", "GET", "/claude/status", 200,
                      channel={"/health": {"raw": json.dumps(health()).encode() + b" " * 20000}}))
    S.append(scenario("status redirect", "GET", "/claude/status", 200,
                      channel={"/health": ok({}, 302, headers={"Location": "/elsewhere"}),
                               "/elsewhere": ok(health())}))

    # Messages.
    S.append(scenario("message accepted", "POST", "/claude/messages", 202, channel=msg,
                      body={"text": "héllo 👋", "extra": True}))
    S.append(scenario("message 8000 utf16 units", "POST", "/claude/messages", 202, channel=msg,
                      body={"text": "👋" * 4000}))
    S.append(scenario("message braced channel id", "POST", "/claude/messages", 202,
                      channel={"/message": ok({"id": "{" + ID.upper() + "}"}, 202)}, body={"text": "x"}))
    S.append(scenario("message hyphenless channel id", "POST", "/claude/messages", 202,
                      channel={"/message": ok({"id": ID.replace("-", "")}, 202)}, body={"text": "x"}))
    for label, body in [("empty object", {}), ("blank", {"text": "  \n"}), ("number", {"text": 123}),
                        ("null", {"text": None}), ("too long", {"text": "x" * 8001}),
                        ("too many utf16 units", {"text": "👋" * 4001}), ("list", ["text"]),
                        ("not json", "not json"), ("empty body", b""),
                        ("info separator blank", {"text": "\u001c　"})]:
        S.append(scenario(f"message invalid {label}", "POST", "/claude/messages", 422, channel=msg, body=body))
    S.append(scenario("message too large", "POST", "/claude/messages", 413, channel=msg,
                      body=b" " * 32769))
    S.append(scenario("message exactly 32768 bytes", "POST", "/claude/messages", 202, channel=msg,
                      body=b'{"text":"hi"}' + b" " * (32768 - 13)))
    for label, ident in [("garbage", "nope"), ("number", 5), ("missing", None)]:
        S.append(scenario(f"message invalid channel id {label}", "POST", "/claude/messages", 502,
                          channel={"/message": ok({} if ident is None else {"id": ident}, 202)},
                          body={"text": "x"}))

    # Channel HTTP error mapping across representative routes.
    for code, expected in [(404, 404), (422, 422), (429, 429), (500, 503), (400, 503), (401, 503),
                           (503, 503), (302, 503)]:
        script = {"*": ok({"id": ID, "status": "pending"}, code)}
        S.append(scenario(f"channel {code} messages", "POST", "/claude/messages", expected,
                          channel=script, body={"text": "hi"}))
        S.append(scenario(f"channel {code} replies", "GET", reply, expected, channel=script))
        S.append(scenario(f"channel {code} ack", "POST", ack, expected, channel=script))
        S.append(scenario(f"channel {code} sessions", "GET", "/claude/sessions", expected, channel=script))
        S.append(scenario(f"channel {code} active-session", "GET", "/claude/active-session", expected,
                          channel=script))
        S.append(scenario(f"channel {code} usage", "GET", "/claude/usage", expected, channel=script))
        S.append(scenario(f"channel {code} vision", "POST", "/claude/vision", expected, channel=script,
                          headers=jpeg_type, body=make_jpeg(16, 16)))
    S.append(scenario("channel redirect not followed", "GET", "/claude/sessions", 503,
                      channel={"/sessions": ok({}, 307, headers={"Location": "/elsewhere"}),
                               "/elsewhere": ok({"sessions": ["leak"]})}))
    S.append(scenario("channel drops connection", "GET", "/claude/sessions", 503,
                      channel={"/sessions": {"drop": True}}))

    # Channel response body rules.
    exact = b'{"sessions":["a"]}'
    S.append(scenario("channel response exactly 131072 bytes", "GET", "/claude/sessions", 200,
                      channel={"/sessions": {"raw": exact + b" " * (131072 - len(exact))}}))
    S.append(scenario("channel response 131073 bytes", "GET", "/claude/sessions", 502,
                      channel={"/sessions": {"raw": exact + b" " * (131073 - len(exact))}}))
    S.append(scenario("channel response 4 MiB", "GET", "/claude/sessions", 502,
                      channel={"/sessions": {"raw": b" " * (4 * 1024 * 1024)}}))
    for label, raw in [("list", b"[]"), ("string", b'"x"'), ("null", b"null")]:
        S.append(scenario(f"channel non-object {label}", "GET", "/claude/sessions", 502,
                          channel={"/sessions": {"raw": raw}}))
    for label, raw in [("empty", b""), ("truncated", b"{"), ("garbage", b"not json")]:
        S.append(scenario(f"channel invalid json {label}", "GET", "/claude/sessions", 503,
                          channel={"/sessions": {"raw": raw}}))
    S.append(scenario("channel utf8 bom", "GET", "/claude/sessions", 200,
                      channel={"/sessions": {"raw": b'\xef\xbb\xbf{"sessions":[]}'}}))

    # Replies and acknowledgements.
    for label, data in [("pending", {"status": "pending"}), ("completed", {"status": "completed", "text": "done"}),
                        ("completed 16000", {"status": "completed", "text": "é" * 16000}),
                        ("pending extra", {"status": "pending", "text": 5})]:
        S.append(scenario(f"reply {label}", "GET", reply, 200, channel={f"/reply/{ID}": ok(data)}))
    for label, data in [("text number", {"status": "completed", "text": 42}),
                        ("text missing", {"status": "completed"}),
                        ("text too long", {"status": "completed", "text": "x" * 16001}),
                        ("unknown status", {"status": "failed"})]:
        S.append(scenario(f"reply invalid {label}", "GET", reply, 502, channel={f"/reply/{ID}": ok(data)}))
    S.append(scenario("reply uppercase hyphenless path", "GET",
                      "/claude/replies/" + ID.upper().replace("-", ""), 200,
                      channel={f"/reply/{ID}": ok({"status": "pending"})}))
    S.append(scenario("ack accepted", "POST", ack, 200, channel={f"/ack/{ID}": ok({"acknowledged": True})}))
    for label, data in [("false", {"acknowledged": False}), ("one", {"acknowledged": 1}), ("missing", {})]:
        S.append(scenario(f"ack invalid {label}", "POST", ack, 502, channel={f"/ack/{ID}": ok(data)}))

    # Unsupported path UUIDs.
    for raw in ["xyz", "A" * 36, ID + "0", "", ID[:-1] + "g"]:
        if raw:
            S.append(scenario(f"reply invalid uuid {raw}", "GET", "/claude/replies/" + raw, 422))
        S.append(scenario(f"ack invalid uuid {raw or 'empty'}", "POST",
                          "/claude/replies/" + raw + "/ack", 422 if raw else 404))

    # Sessions and active session.
    for label, names in [("empty", []), ("names", ["repair", "general_1", "a-b"]), ("64 chars", ["x" * 64])]:
        S.append(scenario(f"sessions {label}", "GET", "/claude/sessions", 200,
                          channel={"/sessions": ok({"sessions": names})}))
    for label, names in [("null", None), ("string", "repair"), ("traversal", ["../escape"]), ("number", [42]),
                         ("empty name", [""]), ("65 chars", ["x" * 65]), ("non ascii", ["é"]),
                         ("too many", [f"s{i}" for i in range(1001)]), ("duplicate", ["same", "same"])]:
        S.append(scenario(f"sessions invalid {label}", "GET", "/claude/sessions", 502,
                          channel={"/sessions": ok({"sessions": names})}))
    for label, ready, name, expected in [("ready named", True, "repair", 200), ("idle", False, None, 200),
                                         ("ready unnamed", True, None, 200), ("idle named", False, "repair", 502),
                                         ("bad name", True, "../bad", 502), ("ready string", "yes", None, 502)]:
        S.append(scenario(f"active-session {label}", "GET", "/claude/active-session", expected,
                          channel={"/health": ok(health(mcp_initialized=ready, active_session=name))}))
    S.append(scenario("active-session wrong service", "GET", "/claude/active-session", 502,
                      channel={"/health": ok(health(service="other"))}))

    # Usage (Batch 2 shape).
    def usage(suspended, reason=None, reset=None, local=None):
        return {"suspended": suspended, "suspension_reason": reason, "suspension_reset_at": reset,
                "billing_verified": False, "remaining_percent": None, "reset_at": None, "local_budget": local}

    usage_ok = [
        ("legacy", health(), usage(False)),
        ("legacy suspended", health(usage_suspended=True), usage(True)),
        ("not suspended with budget", health(usage_suspension_reason=None, usage_suspension_reset_at=None,
                                             local_budget=budget()), usage(False, local=budget())),
        ("operator", health(usage_suspended=True, usage_suspension_reason="operator"), usage(True, "operator")),
        ("invalid_state", health(usage_suspended=True, usage_suspension_reason="invalid_state"),
         usage(True, "invalid_state")),
        ("provider exhausted", health(usage_suspended=True, usage_suspension_reason="provider_exhausted",
                                      usage_suspension_reset_at="2026-12-13T05:00:00Z"),
         usage(True, "provider_exhausted", "2026-12-13T05:00:00Z")),
    ]
    for label, data, body in usage_ok:
        S.append(scenario(f"usage {label}", "GET", "/claude/usage", 200, channel={"/health": ok(data)},
                          expect_body=body))
    usage_bad = [
        ("suspended string", health(usage_suspended="false")),
        ("suspended missing", {"service": "visionclaude-channel", "version": 1}),
        ("wrong service", health(service="other")),
        ("reason outside enum", health(usage_suspended=True, usage_suspension_reason="quota")),
        ("reason without suspension", health(usage_suspension_reason="operator")),
        ("suspended null reason", health(usage_suspended=True, usage_suspension_reason=None)),
        ("reset without provider_exhausted", health(usage_suspended=True, usage_suspension_reason="operator",
                                                    usage_suspension_reset_at="2026-12-13T05:00:00Z")),
        ("reset too long", health(usage_suspended=True, usage_suspension_reason="provider_exhausted",
                                  usage_suspension_reset_at="x" * 65)),
        ("budget null", health(local_budget=None)),
        ("budget persistent string", health(local_budget=dict(budget(), persistent="yes"))),
        ("budget two windows", health(local_budget=dict(budget(), windows=budget()["windows"][:2]))),
        ("budget wrong order", health(local_budget=dict(budget(), windows=budget()["windows"][::-1]))),
        ("budget negative count", health(local_budget=budget(requests=-1))),
        ("budget float count", health(local_budget=budget(requests=1.5))),
        ("budget count too large", health(local_budget=budget(images=100001))),
        ("budget image limit above request limit", health(local_budget=budget(image_limit=7))),
        ("budget zero request limit", health(local_budget=budget(request_limit=0))),
    ]
    for label, data in usage_bad:
        S.append(scenario(f"usage invalid {label}", "GET", "/claude/usage", 502, channel={"/health": ok(data)}))

    # Vision.
    S.append(scenario("vision small default prompt", "POST", "/claude/vision", 202, channel=msg,
                      headers=jpeg_type, body=make_jpeg(320, 200)))
    S.append(scenario("vision resized", "POST", "/claude/vision", 202, channel=msg,
                      headers=jpeg_type, body=make_jpeg(1600, 900)))
    S.append(scenario("vision orientation 6", "POST", "/claude/vision?text=What+is+this%3F", 202, channel=msg,
                      headers={"Content-Type": "image/jpeg; charset=binary"},
                      body=make_jpeg(1800, 1000, orientation=6)))
    S.append(scenario("vision orientation 3", "POST", "/claude/vision", 202, channel=msg,
                      headers=jpeg_type, body=make_jpeg(300, 100, orientation=3)))
    S.append(scenario("vision repeated text keeps last", "POST", "/claude/vision?text=first&text=last", 202,
                      channel=msg, headers=jpeg_type, body=make_jpeg(8, 8)))
    S.append(scenario("vision 1000 char prompt", "POST", "/claude/vision?text=" + "%C3%A9" * 1000, 202,
                      channel=msg, headers=jpeg_type, body=make_jpeg(8, 8)))
    for label, ctype in [("missing", None), ("png", "image/png"), ("uppercase", "IMAGE/JPEG"),
                         ("space before parameter", "image/jpeg ;q=1"), ("jpg", "image/jpg")]:
        S.append(scenario(f"vision content-type {label}", "POST", "/claude/vision?text=", 415, channel=msg,
                          headers={"Content-Type": ctype} if ctype else {}, body=b"\0" * 2048))
    for label, query in [("empty", "?text="), ("bare", "?text"), ("spaces", "?text=%20+"),
                         ("too long", "?text=" + "x" * 1001)]:
        S.append(scenario(f"vision prompt {label}", "POST", "/claude/vision" + query, 422, channel=msg,
                          headers=jpeg_type, body=make_jpeg(8, 8)))
    S.append(scenario("vision body too large", "POST", "/claude/vision", 413, channel=msg,
                      headers=jpeg_type, body=b"\xff" * 1048577))
    for label, data in [("garbage", b"not a jpeg"), ("empty", b""), ("png", b"\x89PNG\r\n\x1a\n" + b"\0" * 64),
                        ("header only", make_jpeg(64, 64)[:20]), ("too many pixels", make_jpeg(1500, 1500)),
                        ("soi only", b"\xff\xd8\xff"), ("truncated scan", make_jpeg(256, 256)[:-200]),
                        ("missing eoi", make_jpeg(64, 64)[:-2])]:
        S.append(scenario(f"vision invalid jpeg {label}", "POST", "/claude/vision", 422, channel=msg,
                          headers=jpeg_type, body=data))
    S.append(scenario("vision at pixel limit", "POST", "/claude/vision", 202, channel=msg,
                      headers=jpeg_type, body=make_jpeg(2100, 1000)))
    S.append(scenario("vision invalid channel id", "POST", "/claude/vision", 502,
                      channel={"/message": ok({"id": "bad"}, 202)}, headers=jpeg_type, body=make_jpeg(8, 8)))

    # Unknown route and method.
    S.append(scenario("unknown claude route", "GET", "/claude/nope", 404))
    S.append(scenario("wrong method", "GET", "/claude/messages", 405))

    # Channel down: nothing listens on the configured port.
    S.append(scenario("down messages", "POST", "/claude/messages", 503, profile="down", body={"text": "hi"}))
    S.append(scenario("down sessions", "GET", "/claude/sessions", 503, profile="down"))
    S.append(scenario("down status", "GET", "/claude/status", 200, profile="down"))
    # Channel not configured: short token or invalid port.
    for profile in ("short-token", "bad-port"):
        S.append(scenario(f"{profile} messages", "POST", "/claude/messages", 503, profile=profile,
                          body={"text": "hi"}))
        S.append(scenario(f"{profile} vision", "POST", "/claude/vision", 503, profile=profile,
                          headers=jpeg_type, body=make_jpeg(8, 8)))
        S.append(scenario(f"{profile} usage", "GET", "/claude/usage", 503, profile=profile))
        S.append(scenario(f"{profile} status", "GET", "/claude/status", 200, profile=profile))
        S.append(scenario(f"{profile} message validation first", "POST", "/claude/messages", 422,
                          profile=profile, body={"text": " "}))
    # Non-ASCII digits in the channel port must be rejected (fixed in Python 2026-12-12).
    for profile in ("superscript-port", "arabic-indic-port"):
        S.append(scenario(f"{profile} messages", "POST", "/claude/messages", 503, profile=profile,
                          body={"text": "hi"}))
        S.append(scenario(f"{profile} status", "GET", "/claude/status", 200, profile=profile))
    S.extend(local_data_scenarios())
    S.extend(media_contract.build(scenario, flow, make_jpeg, AUTH))
    S.extend(documents_contract.build(scenario, flow, AUTH, CHANNEL_TOKEN))
    return S


MESSAGE_ID = "7c9e6679-7425-40de-944b-e07fc1f90ae7"


def listing(**overrides) -> dict:
    item = {"group": "exact_match", "title": "Injector", "merchant": "Example Parts",
            "url": "https://shop.example.com/p/1", "price": {"amount": "89.50", "currency": "USD"},
            "condition": "new", "shipping": None, "availability": "In stock",
            "checked_at": "2026-12-13T11:55:00Z", "match_evidence": "Part number matches",
            "uncertainty": "None identified", "source": "claude_web_research", "verified_by_app": False}
    item.update(overrides)
    return item


def part_set(results=None, **overrides) -> dict:
    item = {"id": ID, "message_id": MESSAGE_ID, "garage_profile_id": None,
            "created_at": "2026-12-13T12:00:00.000Z",
            "query": {"markings": [], "part_numbers": ["0280158117"]},
            "results": [listing()] if results is None else results, "notes": None}
    item.update(overrides)
    return {"set": item}


def local_data_scenarios() -> list[dict]:
    """Garage (/garage) and Visual Part Finder (/parts): channel-backed local data."""
    S = []
    profile = {"id": ID, "name": "Truck", "vin": "1HGCM82633A004352", "odometer": 120345.5,
               "tags": ["diesel", "fleet"]}
    garage_get = f"/garage/{ID}"
    routes = [("GET", "/garage"), ("GET", garage_get), ("POST", "/garage/active"),
              ("DELETE", garage_get + "?confirm=true"), ("GET", "/parts"), ("GET", f"/parts/{ID}"),
              ("DELETE", f"/parts/{ID}?confirm=true")]
    for method, path in routes:
        S.append(scenario(f"local auth missing {method} {path}", method, path, 401, auth=False,
                          body={"id": None} if method == "POST" else b""))
        S.append(scenario(f"local auth wrong token {method} {path}", method, path, 401, auth=False,
                          headers={"Authorization": "Bearer " + CHANNEL_TOKEN}))
    S.append(scenario("garage auth before uuid", "GET", "/garage/nope", 401, auth=False))

    # Listing.
    S.append(scenario("garage list", "GET", "/garage", 200,
                      channel={"/garage": ok({"profiles": [profile], "active_id": ID})}))
    S.append(scenario("garage list missing active", "GET", "/garage", 200,
                      channel={"/garage": ok({"profiles": [], "extra": 1})}))
    S.append(scenario("garage list 500 profiles", "GET", "/garage", 200,
                      channel={"/garage": ok({"profiles": [{"id": ID}] * 500, "active_id": None})}))
    for label, data in [("profiles string", {"profiles": "x"}), ("profiles missing", {"active_id": None}),
                        ("501 profiles", {"profiles": [{"id": ID}] * 501}),
                        ("profile not object", {"profiles": [ID]}), ("bad id", {"profiles": [{"id": "nope"}]}),
                        ("uppercase id", {"profiles": [{"id": ID.upper()}]}),
                        ("braced id", {"profiles": [{"id": "{" + ID + "}"}]}),
                        ("active invalid", {"profiles": [], "active_id": "nope"}),
                        ("active number", {"profiles": [], "active_id": 5})]:
        S.append(scenario(f"garage list invalid {label}", "GET", "/garage", 502, channel={"/garage": ok(data)}))
    exact = b'{"profiles":[],"active_id":null}'
    S.append(scenario("garage list exactly 1 MiB", "GET", "/garage", 200,
                      channel={"/garage": {"raw": exact + b" " * (1048576 - len(exact))}}))
    S.append(scenario("garage list 1 MiB + 1", "GET", "/garage", 502,
                      channel={"/garage": {"raw": exact + b" " * (1048577 - len(exact))}}))
    for code, expected in [(404, 404), (429, 429), (500, 503)]:
        S.append(scenario(f"garage list channel {code}", "GET", "/garage", expected,
                          channel={"/garage": ok({}, code)}))

    # One profile.
    S.append(scenario("garage get", "GET", garage_get, 200,
                      channel={garage_get: ok({"profile": profile, "active": True,
                                               "vin_inspection": {"valid": True, "wmi": "1HG"}})}))
    S.append(scenario("garage get no vin inspection", "GET", "/garage/" + ID.upper().replace("-", ""), 200,
                      channel={garage_get: ok({"profile": {"id": ID}, "active": False})}))
    for label, data in [("id mismatch", {"profile": {"id": MESSAGE_ID}, "active": True}),
                        ("profile missing", {"active": True}), ("active string", {"profile": {"id": ID}, "active": "true"}),
                        ("active number", {"profile": {"id": ID}, "active": 1}),
                        ("active missing", {"profile": {"id": ID}})]:
        S.append(scenario(f"garage get invalid {label}", "GET", garage_get, 502, channel={garage_get: ok(data)}))
    S.append(scenario("garage get active is not a uuid", "GET", "/garage/active", 422))
    S.append(scenario("garage get invalid uuid", "GET", "/garage/nope", 422))
    S.append(scenario("garage get channel 404", "GET", garage_get, 404, channel={garage_get: ok({}, 404)}))

    # Active profile.
    for label, body, reply in [("set", {"id": ID}, {"active_id": ID}), ("clear", {"id": None}, {"active_id": None}),
                               ("clear missing reply", {"id": None}, {})]:
        S.append(scenario(f"garage active {label}", "POST", "/garage/active", 200,
                          channel={"/garage/active": ok(reply)}, body=body))
    for label, body in [("extra key", {"id": ID, "x": 1}), ("no id", {}), ("uppercase", {"id": ID.upper()}),
                        ("number", {"id": 5}), ("list", [ID]), ("not json", "nope"), ("empty", b"")]:
        S.append(scenario(f"garage active invalid {label}", "POST", "/garage/active", 422,
                          channel={"/garage/active": ok({"active_id": ID})}, body=body))
    S.append(scenario("garage active 1025 bytes", "POST", "/garage/active", 413,
                      body=b'{"id":null}' + b" " * (1025 - 11)))
    S.append(scenario("garage active exactly 1024 bytes", "POST", "/garage/active", 200,
                      channel={"/garage/active": ok({"active_id": None})},
                      body=b'{"id":null}' + b" " * (1024 - 11)))
    S.append(scenario("garage active channel mismatch", "POST", "/garage/active", 502,
                      channel={"/garage/active": ok({"active_id": MESSAGE_ID})}, body={"id": ID}))
    S.append(scenario("garage active channel 404", "POST", "/garage/active", 404,
                      channel={"/garage/active": ok({}, 404)}, body={"id": ID}))
    small = b'{"active_id":null}'
    S.append(scenario("garage active reply over 128 KiB", "POST", "/garage/active", 502,
                      channel={"/garage/active": {"raw": small + b" " * (131073 - len(small))}}, body={"id": None}))

    # Confirmed deletes (the channel is not called without confirmation).
    for kind in ("garage", "parts"):
        base = f"/{kind}/{ID}"
        channel = {base + "?confirm=true": ok({"deleted": True})}
        for query in ("", "?confirm=false", "?confirm=0"):
            S.append(scenario(f"{kind} delete unconfirmed {query or 'none'}", "DELETE", base + query, 422,
                              channel=channel))
        S.append(scenario(f"{kind} delete confirmed", "DELETE", base + "?confirm=yes", 200, channel=channel))
        S.append(scenario(f"{kind} delete invalid uuid and confirm", "DELETE", f"/{kind}/nope?confirm=maybe", 422))
        S.append(scenario(f"{kind} delete channel says no", "DELETE", base + "?confirm=true", 502,
                          channel={base + "?confirm=true": ok({"deleted": 1})}))
        S.append(scenario(f"{kind} delete channel 404", "DELETE", base + "?confirm=true", 404,
                          channel={base + "?confirm=true": ok({}, 404)}))
    S.append(scenario("garage delete active is not a uuid", "DELETE", "/garage/active?confirm=true", 422))
    small = b'{"deleted":true}'
    S.append(scenario("garage delete reply over 128 KiB", "DELETE", f"/garage/{ID}?confirm=true", 502,
                      channel={f"/garage/{ID}?confirm=true": {"raw": small + b" " * (131073 - len(small))}}))
    S.append(scenario("parts delete reply 1 MiB", "DELETE", f"/parts/{ID}?confirm=true", 200,
                      channel={f"/parts/{ID}?confirm=true": {"raw": small + b" " * (1048576 - len(small))}}))

    # Parts.
    sets = [{"id": ID, "message_id": MESSAGE_ID, "created_at": "2026-12-13T12:00:00.000Z", "result_count": 1}]
    S.append(scenario("parts list", "GET", "/parts", 200, channel={"/parts": ok({"sets": sets})}))
    S.append(scenario("parts list 200 sets", "GET", "/parts", 200,
                      channel={"/parts": ok({"sets": sets * 200})}))
    for label, data in [("sets missing", {}), ("201 sets", {"sets": sets * 201}),
                        ("bad message id", {"sets": [dict(sets[0], message_id="x")]}),
                        ("set not object", {"sets": [ID]})]:
        S.append(scenario(f"parts list invalid {label}", "GET", "/parts", 502, channel={"/parts": ok(data)}))
    part = f"/parts/{ID}"
    S.append(scenario("parts get", "GET", part, 200, channel={part: ok(part_set())}))
    S.append(scenario("parts get 30 results", "GET", part, 200,
                      channel={part: ok(part_set([listing(url=f"https://shop.example.com/p/{i}") for i in range(30)]))}))
    good_urls = ["https://www.ebay.com/itm/1", "https://shop.example.com/a?b=c#d", "https://example.com./x",
                 "https://example.com:/x", "https://bücher.de/katalog", "https://shop.example.com/a[1]?b=[2]"]
    for url in good_urls:
        S.append(scenario(f"parts get url ok {url}", "GET", part, 200,
                          channel={part: ok(part_set([listing(url=url)]))}))
    bad_urls = ["http://example.com/", "https://user:pw@example.com/", "https://example.com@evil.com/",
                "https://127.0.0.1/", "https://[::1]/", "https://[v1.example.com]/", "https://localhost/",
                "https://a.local/", "https://router.LAN/", "https://metadata.internal/", "https://intranet/",
                "https://example.com:8443/", "https://example.com:443/", "https://example.com:x/",
                "https://example.com/a b", "https://example.com/a\\b", "https:example.com", "https://1.2.3.4/",
                "https://example.123/", "https://example.\u0663/", "https://example.\u00b2/",
                "https://exa\ufe56mple.com/", "https://example.com/\u200b", "https://" + "a" * 2048 + ".com/", ""]
    for url in bad_urls:
        S.append(scenario(f"parts get url refused {url[:60]!r}", "GET", part, 502,
                          channel={part: ok(part_set([listing(url=url)]))}))
    for label, data in [("31 results", part_set([listing()] * 31)), ("id mismatch", part_set(id=MESSAGE_ID)),
                        ("message id", part_set(message_id="x")),
                        ("results missing", {"set": {"id": ID, "message_id": MESSAGE_ID}}),
                        ("group", part_set([listing(group="guess")])), ("source", part_set([listing(source="web")])),
                        ("verified", part_set([listing(verified_by_app=True)])),
                        ("verified zero", part_set([listing(verified_by_app=0)])),
                        ("title number", part_set([listing(title=5)])),
                        ("merchant missing", part_set([{k: v for k, v in listing().items() if k != "merchant"}])),
                        ("checked_at null", part_set([listing(checked_at=None)])), ("set list", {"set": []})]:
        S.append(scenario(f"parts get invalid {label}", "GET", part, 502, channel={part: ok(data)}))
    S.append(scenario("parts get invalid uuid", "GET", "/parts/nope", 422))

    # Methods.
    for method, path in [("PUT", "/garage"), ("POST", "/parts"), ("HEAD", "/garage"), ("PUT", "/garage/active"),
                         ("POST", f"/garage/{ID}"), ("PUT", f"/parts/{ID}"), ("HEAD", f"/parts/{ID}")]:
        S.append(scenario(f"local method {method} {path}", method, path, 405))
    S.append(scenario("garage trailing slash redirect", "GET", "/garage/", 307, compare_headers=("location",)))
    return S


PROFILES = {
    "main": {},
    "down": {"channel_port": "closed"},
    "short-token": {"channel_token": "short"},
    "bad-port": {"channel_port": "80"},
    "superscript-port": {"channel_port": "\u00b2"},
    "arabic-indic-port": {"channel_port": "\u0661\u0660\u0662\u0664\u0660"},
    "media": {},
    "slow-ffmpeg": {"slow_ffmpeg": True},
    **documents_contract.PROFILES,
}
CLEARED_PROFILES = ("media", "slow-ffmpeg", *documents_contract.PROFILES)


# ---------------------------------------------------------------------------
# Execution and comparison
# ---------------------------------------------------------------------------

def normalize_channel_request(entry: dict) -> dict:
    body = entry["body"]
    try:
        parsed = json.loads(body) if body else None
    except ValueError:
        parsed = {"undecodable": body[:64].hex()}
    if isinstance(parsed, dict) and isinstance(parsed.get("image"), str):
        import base64
        try:
            image = base64.b64decode(parsed["image"], validate=True)
            parsed["image"] = {"jpeg_size": list(jpeg_size(image) or ()), "under_1mib": len(image) <= 1048576}
        except ValueError:
            parsed["image"] = "invalid base64"
    return {"method": entry["method"], "path": entry["path"], "authorized": entry["authorized"],
            "body": parsed}


class Context:
    """What a flow may use: the backend, its media directory, a scratch dir."""

    def __init__(self, backend: Backend, media: Path, workdir: Path) -> None:
        self.backend = backend
        self.port = backend.port
        self.media = media
        self.workdir = workdir
        self.auth = dict(AUTH)

    def request(self, method, path, headers=None, body=b"", auth=True):
        merged = dict(AUTH if auth else {})
        merged.update(headers or {})
        return self.backend.request(method, path, merged, body)


def clear(directory: Path) -> None:
    for child in directory.iterdir():
        if child.is_dir() and not child.is_symlink():
            shutil.rmtree(child)
        else:
            child.unlink()


def observe(backend: Backend, channel: FakeChannel, item: dict) -> dict:
    channel.reset(item["channel"])
    status, headers, data = backend.request(item["method"], item["path"], item["headers"], item["body"])
    kind = item.get("body_kind", "json")
    if kind == "bytes":
        body = {"length": len(data), "head": data[:64].hex()}
    elif kind == "jpeg":
        body = {"jpeg_size": list(jpeg_size(data) or ())} if status == 200 else data[:200].decode("latin-1")
    else:
        try:
            body = json.loads(data) if data else None
        except ValueError:
            body = {"non_json": data[:200].decode("latin-1")}
    content_type = headers.get("content-type", "").split(";")[0].strip()
    result = {
        "status": status,
        "body": body,
        "cache_control": headers.get("cache-control"),
        "content_type": content_type,
        "channel_requests": [normalize_channel_request(e) for e in channel.requests()],
    }
    for name in item.get("compare_headers", ()):
        value = headers.get(name)
        if name == "location" and value:
            value = value.replace(f"127.0.0.1:{backend.port}", "HOST")
        result["header " + name] = value
    return result


def run_backend(kind: str, args, scenarios: list[dict], channel: FakeChannel, workdir: Path) -> dict:
    results = {}
    closed_port = free_port()
    for profile, settings in PROFILES.items():
        items = [s for s in scenarios if s["profile"] == profile]
        if not items:
            continue
        settings = dict(settings)
        if settings.get("channel_port") == "closed":
            settings["channel_port"] = closed_port
        media = Path(tempfile.mkdtemp(prefix=f"{kind}-{profile}-", dir=workdir))
        env = backend_env(settings, channel.port, str(media), workdir / "slowbin")
        backend = start_backend(kind, args.rust, args.python_exe, env, workdir)
        ctx = Context(backend, media, workdir)
        try:
            for item in items:
                if profile in CLEARED_PROFILES:
                    clear(media)
                    if item.get("setup"):
                        item["setup"](media)
                if item.get("flow"):
                    try:
                        obs = item["flow"](ctx)
                    except Exception as exc:  # report, keep running
                        obs = {"flow_error": f"{type(exc).__name__}: {exc}"}
                else:
                    obs = observe(backend, channel, item)
                    if item.get("after"):
                        obs["after"] = item["after"](media)
                if item.get("normalize"):
                    obs = item["normalize"](obs)
                results[item["name"]] = obs
        finally:
            backend.stop()
    return results


def run_compat(args, channel: FakeChannel, workdir: Path):
    """Both backends on one media directory: each reads the other's recordings."""
    import contextlib
    media = Path(tempfile.mkdtemp(prefix="compat-", dir=workdir))

    @contextlib.contextmanager
    def both():
        env = backend_env({}, channel.port, str(media))
        python = start_backend("python", None, args.python_exe, env, workdir)
        try:
            rust = start_backend("rust", args.rust, args.python_exe, env, workdir)
            try:
                yield Context(python, media, workdir), Context(rust, media, workdir)
            finally:
                rust.stop()
        finally:
            python.stop()

    results = media_contract.storage_compatibility(both) if not args.filter or args.filter in "storage compat" else []

    @contextlib.contextmanager
    def documents_pair():
        # Rust gets no worker, so only Python's extractor touches the shared directory.
        directory = Path(tempfile.mkdtemp(prefix="compat-documents-", dir=workdir))
        env = backend_env(documents_contract.PROFILES["documents"], channel.port, str(directory))
        python = start_backend("python", None, args.python_exe, env, workdir)
        try:
            rust = start_backend("rust", args.rust, args.python_exe, env, workdir, documents_worker=False)
            try:
                yield Context(python, directory, workdir), Context(rust, directory, workdir)
            finally:
                rust.stop()
        finally:
            python.stop()

    if not args.filter or args.filter in "documents compat":
        results += documents_contract.compatibility(documents_pair, CHANNEL_TOKEN)
    return results


def show(value) -> list[str]:
    text = json.dumps(value, indent=2, sort_keys=True, ensure_ascii=False)
    lines = text.splitlines()
    return [line if len(line) <= 200 else line[:200] + "...(truncated)" for line in lines]


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--python", action="store_true", help="run the Python reference backend")
    parser.add_argument("--rust", type=Path, metavar="PATH", help="run the Rust core binary at PATH")
    parser.add_argument("--python-exe", default=sys.executable,
                        help="interpreter with media/requirements.txt installed (default: this one)")
    parser.add_argument("--strict", action="store_true", help="treat known divergences as failures")
    parser.add_argument("--filter", default="", help="only run scenarios whose name contains this text")
    parser.add_argument("--dump", type=Path, help="write every observation as JSON to this file")
    parser.add_argument("--work-dir", type=Path, default=DEFAULT_WORK,
                        help="parent of the temporary media directories (needs 1.5 GiB free; default contract/.work)")
    args = parser.parse_args()
    if not args.python and args.rust is None:
        args.python = True
        args.rust = DEFAULT_RUST
    if args.rust is not None:
        args.rust = args.rust.resolve()
        if not args.rust.is_file():
            print(f"Rust binary not found: {args.rust} (run cargo build --release)", file=sys.stderr)
            return 2

    documents_contract.PYTHON_EXE = args.python_exe
    scenarios = [s for s in build_scenarios() if args.filter in s["name"]]
    names = [s["name"] for s in scenarios]
    if len(set(names)) != len(names):
        print("duplicate scenario names", file=sys.stderr)
        return 2
    kinds = (["python"] if args.python else []) + (["rust"] if args.rust is not None else [])

    channel = FakeChannel()
    failures = 0
    known_hits = 0
    compat = []
    args.work_dir.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix="visionclaude-contract-", dir=args.work_dir) as tmp:
        results = {}
        try:
            if any(s["profile"] in ("media", "slow-ffmpeg") for s in scenarios):
                media_contract.FIXTURES = media_contract.Fixtures(Path(tmp) / "fixtures")
                make_slow_bin(Path(tmp))
            for kind in kinds:
                results[kind] = run_backend(kind, args, scenarios, channel, Path(tmp))
            if len(kinds) == 2 and (not args.filter or args.filter in "storage compat"
                                    or args.filter in "documents compat"):
                compat = run_compat(args, channel, Path(tmp))
        except RuntimeError as exc:
            print(f"FAIL backend startup: {exc}", file=sys.stderr)
            return 1
        finally:
            channel.close()

    for item in scenarios:
        name = item["name"]
        known = item["known"] or KNOWN_DIVERGENCES.get(name)
        problems = []
        for kind in kinds:
            if item["expect"] is None:
                if "flow_error" in results[kind][name]:
                    problems.append((kind, f"{kind} flow error: {results[kind][name]['flow_error']}"))
                elif item.get("check") and not item["check"](results[kind][name]):
                    problems.append((kind, f"{kind} observation does not meet the documented contract"))
                continue
            got = results[kind][name]["status"]
            if got != item["expect"]:
                problems.append((kind, f"{kind} status {got}, contract expects {item['expect']}"))
            if item["expect_body"] is not None and results[kind][name]["body"] != item["expect_body"]:
                problems.append((kind, f"{kind} body differs from the documented contract body"))
        diff = []
        if len(kinds) == 2:
            a, b = (results[k][name] for k in kinds)
            if a != b:
                diff = list(difflib.unified_diff(show(a), show(b), kinds[0], kinds[1], lineterm="", n=2))
        if not problems and not diff:
            if known and len(kinds) == 2:
                print(f"NOTE {name}: listed as a known divergence but now matches; remove it")
            continue
        # A known divergence excuses the Python reference only: Rust must
        # always meet the documented contract.
        excused = known and not args.strict and all(kind == "python" for kind, _ in problems)
        if excused:
            known_hits += 1
            print(f"KNOWN {name}: {known}")
        else:
            failures += 1
            print(f"FAIL {name}")
        for _, line in problems:
            print("    " + line)
        for line in diff:
            print("    " + line)

    if args.dump:
        args.dump.write_text(json.dumps({"results": results, "compat": compat}, indent=1, default=str))
    for name, problems, obs in compat:
        if problems:
            failures += 1
            print(f"FAIL {name}")
            for line in problems:
                print("    " + line)
            for line in show(obs):
                print("    " + line)

    total = len(scenarios) + len(compat)
    print(f"\n{total} scenarios x {len(kinds)} backend(s) ({', '.join(kinds)}): "
          f"{total - failures - known_hits} passed, {failures} failed, {known_hits} known divergences")
    return 1 if failures else 0


if __name__ == "__main__":
    sys.exit(main())
