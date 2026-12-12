"""Local operator-only lifecycle foundation. No remote control or forced termination."""
import re
import json
import os
import urllib.request
import subprocess
import sys
import threading
from pathlib import Path


def channel_control(action):
    if action not in ('health', 'drain', 'undrain'):
        raise ValueError('Invalid channel action')
    token = os.environ.get("VISIONCLAUDE_CHANNEL_TOKEN", "")
    if len(token) < 32:
        return None
    class NoRedirect(urllib.request.HTTPRedirectHandler):
        def redirect_request(self, req, fp, code, msg, headers, newurl):
            return None
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())
    request = urllib.request.Request("http://127.0.0.1:18790/" + action,
                                     method="GET" if action == "health" else "POST",
                                     headers={"Authorization": "Bearer " + token})
    try:
        with opener.open(request, timeout=2) as response:
            raw = response.read(8193)
            if len(raw) > 8192:
                return None
            data = json.loads(raw)
            return data if isinstance(data, dict) else None
    except (OSError, ValueError):
        return None


def channel_health():
    return channel_control('health')


class SessionSupervisor:
    def __init__(self, workspace, config, *, spawn=subprocess.Popen, probe=channel_health, control=channel_control):
        self.workspace = Path(workspace).resolve(strict=True)
        self.config = Path(config).resolve(strict=True)
        if not self.workspace.is_dir() or not self.config.is_file():
            raise ValueError("Invalid workspace or config")
        self._spawn = spawn
        self._probe = probe
        self._control = control
        self._lock = threading.Lock()
        self._process = None
        self._name = None
        self._state = "stopped"
        self._exit_code = None

    def _refresh(self):
        if self._process is not None:
            code = self._process.poll()
            if code is not None:
                self._exit_code = code
                self._state = "stopped" if code == 0 else "failed"
                self._process = None
                self._name = None

    def status(self):
        with self._lock:
            self._refresh()
            if self._process is not None:
                health = self._probe()
                self._refresh()
                if self._process is not None:
                    ready = (isinstance(health, dict)
                             and health.get("service") == "visionclaude-channel"
                             and health.get("version") == 1
                             and health.get("mcp_initialized") is True
                             and health.get("active_session") == self._name)
                    self._state = ("draining" if health.get("draining") is True else "ready") if ready else "starting"
            return {"state": self._state, "name": self._name,
                    "exit_code": self._exit_code}

    def start(self, mode, name):
        if mode not in ("new", "resume") or not isinstance(name, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", name):
            raise ValueError("Invalid conversation request")
        with self._lock:
            self._refresh()
            if self._process is not None:
                raise RuntimeError("Conversation already running; exit it normally first")
            launcher = Path(__file__).resolve().with_name("session_launcher.py")
            argv = [sys.executable, str(launcher), mode, "--name", name,
                    "--workspace", str(self.workspace), "--config", str(self.config)]
            self._exit_code = None
            try:
                self._process = self._spawn(argv, cwd=self.workspace, shell=False)
            except OSError:
                self._state = "failed"
                self._name = None
                raise
            self._name = name
            # Process existence does not establish MCP readiness.
            self._state = "starting"
            return {"state": self._state, "name": self._name, "exit_code": None}

    def drain(self):
        """Pause admission; never terminate a process based on request counts."""
        with self._lock:
            self._refresh()
            if self._process is None:
                raise RuntimeError("No running conversation")
            health = self._probe()
            if not isinstance(health, dict) or health.get("service") != "visionclaude-channel" or health.get("version") != 1 or health.get("mcp_initialized") is not True or health.get("active_session") != self._name:
                raise RuntimeError("Channel identity or readiness unavailable")
            result = self._control("drain")
            if not isinstance(result, dict) or result.get("draining") is not True:
                raise RuntimeError("Drain not confirmed")
            self._refresh()
            if self._process is None:
                raise RuntimeError("Conversation exited during drain")
            self._state = "draining"
            return {"state": self._state, "name": self._name}

    def _verified_health(self):
        self._refresh()
        if self._process is None:
            raise RuntimeError("No running conversation")
        health = self._probe()
        self._refresh()
        if (self._process is None or not isinstance(health, dict)
                or health.get("service") != "visionclaude-channel"
                or health.get("version") != 1
                or health.get("mcp_initialized") is not True
                or health.get("active_session") != self._name):
            raise RuntimeError("Channel identity or readiness unavailable")
        return health

    def drain_progress(self):
        with self._lock:
            health = self._verified_health()
            if health.get("draining") is not True:
                raise RuntimeError("Channel is not draining")
            counts = {}
            for key in ("pending_requests", "retained_replies", "unacknowledged_replies"):
                value = health.get(key)
                if type(value) is not int or not 0 <= value <= 8:
                    raise RuntimeError("Invalid channel counters")
                counts[key] = value
            if (counts["unacknowledged_replies"] > counts["retained_replies"]
                    or counts["pending_requests"] + counts["retained_replies"] > 8):
                raise RuntimeError("Inconsistent channel counters")
            return dict(counts, admission_drained=True,
                        outstanding_clear=counts["pending_requests"] == 0
                        and counts["unacknowledged_replies"] == 0,
                        safe_to_terminate=False)

    def cancel_drain(self):
        """Local operator only; does not override future billing policy."""
        with self._lock:
            health = self._verified_health()
            if health.get("draining") is not True:
                raise RuntimeError("Channel is not draining")
            result = self._control("undrain")
            if not isinstance(result, dict) or result.get("draining") is not False:
                raise RuntimeError("Resume not confirmed")
            health = self._verified_health()
            if health.get("draining") is not False:
                raise RuntimeError("Channel resume not verified")
            self._state = "ready"
            return {"state": self._state, "name": self._name}
