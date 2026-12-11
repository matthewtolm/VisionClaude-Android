"""Local operator-only lifecycle foundation. No remote control or forced termination."""
import re
import subprocess
import sys
import threading
from pathlib import Path


class SessionSupervisor:
    def __init__(self, workspace, config, *, spawn=subprocess.Popen):
        self.workspace = Path(workspace).resolve(strict=True)
        self.config = Path(config).resolve(strict=True)
        if not self.workspace.is_dir() or not self.config.is_file():
            raise ValueError("Invalid workspace or config")
        self._spawn = spawn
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
