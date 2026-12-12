import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock
from session_supervisor import SessionSupervisor


class SupervisorTests(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.workspace = Path(tmp.name)
        self.config = self.workspace / "mcp.json"
        self.config.write_text("{}")
        self.process = Mock()
        self.process.poll.return_value = None
        self.spawn = Mock(return_value=self.process)
        self.probe = Mock(return_value=None)
        self.supervisor = SessionSupervisor(self.workspace, self.config, spawn=self.spawn, probe=self.probe)

    def test_start_and_no_overlap(self):
        self.assertEqual(self.supervisor.start("new", "repair")["state"], "starting")
        with self.assertRaises(RuntimeError):
            self.supervisor.start("resume", "other")
        self.spawn.assert_called_once()
        self.assertFalse(self.spawn.call_args.kwargs["shell"])
        self.assertIn("repair", self.spawn.call_args.args[0])

    def test_normal_exit_and_resume(self):
        self.supervisor.start("new", "repair")
        self.process.poll.return_value = 0
        self.assertEqual(self.supervisor.status()["state"], "stopped")
        self.process.poll.return_value = None
        self.assertEqual(self.supervisor.start("resume", "repair")["name"], "repair")

    def test_failure(self):
        self.supervisor.start("new", "repair")
        self.process.poll.return_value = 7
        self.assertEqual(self.supervisor.status(), {"state": "failed", "name": None, "exit_code": 7})

    def test_invalid_requests(self):
        for mode, name in (("exec", "repair"), ("new", "../bad"), ("resume", "a;ls"), ("new", "")):
            with self.assertRaises(ValueError):
                self.supervisor.start(mode, name)
        self.spawn.assert_not_called()

    def test_spawn_failure(self):
        self.spawn.side_effect = OSError("unavailable")
        with self.assertRaises(OSError):
            self.supervisor.start("new", "repair")
        self.assertEqual(self.supervisor.status()["state"], "failed")

    def test_readiness_and_disconnect(self):
        self.supervisor.start("new", "repair")
        self.assertEqual(self.supervisor.status()["state"], "starting")
        health = {"service": "visionclaude-channel", "version": 1,
                  "mcp_initialized": True, "active_session": "repair"}
        self.probe.return_value = health
        self.assertEqual(self.supervisor.status()["state"], "ready")
        self.probe.return_value = dict(health, active_session="other")
        self.assertEqual(self.supervisor.status()["state"], "starting")
        self.probe.return_value = dict(health, mcp_initialized=False)
        self.assertEqual(self.supervisor.status()["state"], "starting")
        self.probe.return_value = None
        self.assertEqual(self.supervisor.status()["state"], "starting")

    def test_drain(self):
        control = Mock(return_value={"draining": True})
        supervisor = SessionSupervisor(self.workspace, self.config, spawn=self.spawn,
                                       probe=self.probe, control=control)
        supervisor.start("new", "repair")
        self.probe.return_value = {"service": "visionclaude-channel", "version": 1,
                                   "mcp_initialized": True, "active_session": "other"}
        with self.assertRaises(RuntimeError):
            supervisor.drain()
        control.assert_not_called()
        self.probe.return_value["active_session"] = "repair"
        control.return_value = None
        with self.assertRaises(RuntimeError):
            supervisor.drain()
        control.return_value = {"draining": True}
        self.assertEqual(supervisor.drain()["state"], "draining")
        self.probe.return_value["draining"] = True
        self.assertEqual(supervisor.status()["state"], "draining")
        with self.assertRaises(RuntimeError):
            supervisor.start("resume", "other")
