import os
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
import uuid
from usage_policy import BLOCKED

LAUNCHER = Path(__file__).with_name("session_launcher.py")

class SessionLauncherTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.root = Path(self.tmp.name)
        self.workspace = self.root / "workspace"
        self.workspace.mkdir()
        self.config = self.root / "mcp.json"
        self.config.write_text("{}")
        self.bin = self.root / "bin"
        self.bin.mkdir()
        fake = self.bin / "claude"
        fake.write_text('#!/bin/sh\nprintf "%s\\n" "$@" > "$HOME/args"\nexit "${FAKE_EXIT:-0}"\n')
        fake.chmod(0o700)
        self.env = dict(os.environ, HOME=str(self.root), PATH=str(self.bin)+os.pathsep+os.environ["PATH"], VISIONCLAUDE_CHANNEL_TOKEN="x"*32, VISIONCLAUDE_SUBSCRIPTION_CONFIRMED="1")
        for key in BLOCKED:
            self.env.pop(key, None)

    def launch(self, mode, name="default", workspace=None, code=0, extra=()):
        return subprocess.run([sys.executable, str(LAUNCHER), mode, "--name", name,
                               "--workspace", str(workspace or self.workspace), "--config", str(self.config), *extra],
                              env=dict(self.env, FAKE_EXIT=str(code)), capture_output=True, text=True)

    def args(self):
        return (self.root / "args").read_text().splitlines()

    def test_new_resume(self):
        self.assertEqual(self.launch("new", "repair").returncode, 0)
        args = self.args()
        self.assertEqual(args[0], "--session-id")
        uuid.UUID(args[1])
        self.assertEqual(self.launch("resume", "repair").returncode, 0)
        self.assertEqual(self.args()[:2], ["--resume", args[1]])

    def test_duplicate_and_isolation(self):
        self.assertEqual(self.launch("new", "repair").returncode, 0)
        self.assertNotEqual(self.launch("new", "repair").returncode, 0)
        other = self.root / "other"
        other.mkdir()
        self.assertNotEqual(self.launch("resume", "repair", other).returncode, 0)
        self.assertEqual(self.launch("new", "repair", other).returncode, 0)

    def test_failed_launch_and_invalid_name(self):
        self.assertEqual(self.launch("new", "failed", code=7).returncode, 7)
        self.assertNotEqual(self.launch("resume", "failed").returncode, 0)
        self.assertNotEqual(self.launch("new", "../escape").returncode, 0)

    def test_list_and_recover(self):
        self.assertEqual(self.launch("new", "repair").returncode, 0)
        identifier = self.args()[1]
        listing = self.launch("list")
        self.assertEqual(listing.returncode, 0)
        self.assertEqual(json.loads(listing.stdout), [{"name": "repair", "session_id": identifier}])
        recovered = str(uuid.uuid4())
        self.assertEqual(self.launch("recover", "recovered", extra=("--session-id", recovered)).returncode, 0)
        self.assertEqual(self.args()[:2], ["--resume", recovered])
        self.assertEqual(self.launch("resume", "recovered").returncode, 0)
        self.assertEqual(self.args()[:2], ["--resume", recovered])
        self.assertNotEqual(self.launch("recover", "repair", extra=("--session-id", recovered)).returncode, 0)
        self.assertNotEqual(self.launch("recover", "invalid", extra=("--session-id", "bad")).returncode, 0)
        self.assertNotEqual(self.launch("recover", "failed", code=7, extra=("--session-id", recovered)).returncode, 0)
        self.assertNotEqual(self.launch("resume", "failed").returncode, 0)

    def test_subscription_gate(self):
        self.env.pop("VISIONCLAUDE_SUBSCRIPTION_CONFIRMED")
        for mode in ("new", "resume", "recover"):
            self.assertNotEqual(self.launch(mode).returncode, 0)
        self.assertFalse((self.root / "args").exists())
        self.assertEqual(self.launch("list").returncode, 0)
        self.env["VISIONCLAUDE_SUBSCRIPTION_CONFIRMED"] = "1"
        for key in BLOCKED:
            self.env[key] = "configured"
            result = self.launch("new")
            self.assertNotEqual(result.returncode, 0)
            self.assertNotIn("configured", result.stderr)
            self.assertFalse((self.root / "args").exists())
            del self.env[key]
        self.assertEqual(self.launch("new").returncode, 0)

if __name__ == "__main__":
    unittest.main()
