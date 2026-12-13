import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("usage_lock.py")

class UsageLockTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.home = Path(self.tmp.name)
        self.env = dict(os.environ, HOME=str(self.home))

    def run_lock(self, *args):
        return subprocess.run([sys.executable, str(SCRIPT), *args],
                              env=self.env, capture_output=True, text=True)

    def test_persistent_and_explicit_resume(self):
        self.assertEqual(self.run_lock("status").stdout.strip(), "not_suspended")
        for _ in range(2):
            self.assertEqual(self.run_lock("suspend").returncode, 0)
        self.assertEqual(self.run_lock("status").stdout.strip(), "suspended")
        self.assertNotEqual(self.run_lock("resume").returncode, 0)
        self.assertEqual(self.run_lock("status").stdout.strip(), "suspended")
        self.assertEqual(self.run_lock("resume", "--confirm").returncode, 0)
        self.assertEqual(self.run_lock("status").stdout.strip(), "not_suspended")

    def test_insecure_directory_rejected(self):
        root = self.home / ".visionclaude"
        root.mkdir()
        root.chmod(0o755)
        self.assertNotEqual(self.run_lock("status").returncode, 0)

    def test_symlink_marker_blocks(self):
        root = self.home / ".visionclaude"
        root.mkdir(mode=0o700)
        (root / "usage.suspended").symlink_to(self.home / "missing")
        self.assertEqual(self.run_lock("status").stdout.strip(), "suspended")

    def test_provider_exhaustion_marker(self):
        result = self.run_lock("suspend", "--reason", "provider_exhausted", "--reset-at", "2026-12-13T05:00:00Z")
        self.assertEqual(result.returncode, 0, result.stderr)
        marker = self.home / ".visionclaude" / "usage.suspended"
        self.assertEqual(json.loads(marker.read_text()),
                         {"reason": "provider_exhausted", "reset_at": "2026-12-13T05:00:00Z"})
        self.assertEqual(marker.stat().st_mode & 0o777, 0o600)
        # An existing suspension and its reason are preserved.
        self.assertEqual(self.run_lock("suspend").returncode, 0)
        self.assertEqual(json.loads(marker.read_text())["reason"], "provider_exhausted")

    def test_operator_marker_stays_empty_for_compatibility(self):
        self.assertEqual(self.run_lock("suspend").returncode, 0)
        self.assertEqual((self.home / ".visionclaude" / "usage.suspended").read_text(), "")

    def test_invalid_reset_time_rejected(self):
        for args in (("--reset-at", "2026-12-13T05:00:00Z"),
                     ("--reason", "provider_exhausted", "--reset-at", "tomorrow"),
                     ("--reason", "provider_exhausted", "--reset-at", "2026-13-40T99:00:00Z")):
            self.assertNotEqual(self.run_lock("suspend", *args).returncode, 0)
        self.assertEqual(self.run_lock("status").stdout.strip(), "not_suspended")

    def test_reset_budget_requires_confirmation(self):
        root = self.home / ".visionclaude"
        root.mkdir(mode=0o700)
        ledger = root / "request-ledger.json"
        ledger.write_text('{"version":1,"requests":[1],"images":[]}')
        self.assertNotEqual(self.run_lock("reset-budget").returncode, 0)
        self.assertTrue(ledger.exists())
        self.assertEqual(self.run_lock("reset-budget", "--confirm").returncode, 0)
        self.assertFalse(ledger.exists())
