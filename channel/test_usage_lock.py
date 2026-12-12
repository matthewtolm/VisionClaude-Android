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
