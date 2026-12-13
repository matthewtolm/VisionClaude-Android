import os
import unittest
import uuid
from unittest.mock import patch
from fastapi.testclient import TestClient
from app import app

class ClaudeGatewayTests(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {"MEDIA_TOKEN": "m" * 32, "VISIONCLAUDE_CHANNEL_TOKEN": ""})
        self.env.start()
        self.addCleanup(self.env.stop)
        self.client = TestClient(app)
        self.headers = {"Authorization": "Bearer " + "m" * 32}

    def test_auth_required(self):
        self.assertEqual(self.client.post("/claude/messages", json={"text": "hello"}).status_code, 401)

    def test_invalid_and_oversized(self):
        for body in ({}, {"text": " "}, {"text": 123}, {"text": "x" * 8001}):
            self.assertEqual(self.client.post("/claude/messages", json=body, headers=self.headers).status_code, 422)
        self.assertEqual(self.client.post("/claude/messages", content=b"x" * 32769, headers=self.headers).status_code, 413)

    def test_unconfigured(self):
        self.assertEqual(self.client.post("/claude/messages", json={"text": "hello"}, headers=self.headers).status_code, 503)
        self.assertEqual(self.client.get("/claude/status", headers=self.headers).json(),
                         {"channel_available": False, "account_status": "unverified"})

    def test_roundtrip_mock(self):
        identifier = str(uuid.uuid4())
        with patch("app.channel_request", return_value={"id": identifier}) as channel:
            response = self.client.post("/claude/messages", json={"text": "hello"}, headers=self.headers)
            self.assertEqual(response.status_code, 202)
            self.assertEqual(response.json(), {"id": identifier})
            self.assertEqual(channel.call_args.args[:2], ("/message", "POST"))
        for reply in ({"status": "pending"}, {"status": "completed", "text": "hello"}):
            with patch("app.channel_request", return_value=reply):
                response = self.client.get("/claude/replies/" + identifier, headers=self.headers)
                self.assertEqual(response.json(), reply)
                self.assertEqual(response.headers["cache-control"], "no-store")

    def test_invalid_reply(self):
        with patch("app.channel_request", return_value={"status": "completed", "text": 42}):
            self.assertEqual(self.client.get("/claude/replies/" + str(uuid.uuid4()), headers=self.headers).status_code, 502)

    def test_session_catalog(self):
        self.assertEqual(self.client.get("/claude/sessions").status_code, 401)
        self.assertEqual(self.client.get("/claude/sessions", headers=self.headers).status_code, 503)
        with patch("app.channel_request", return_value={"sessions": ["repair", "general"]}) as channel:
            response = self.client.get("/claude/sessions", headers=self.headers)
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.json(), {"sessions": ["repair", "general"]})
            self.assertEqual(response.headers["cache-control"], "no-store")
            channel.assert_called_once_with("/sessions")
        for names in (None, "repair", ["../escape"], [42], ["same", "same"], ["x"] * 1001):
            with patch("app.channel_request", return_value={"sessions": names}):
                self.assertEqual(self.client.get("/claude/sessions", headers=self.headers).status_code, 502)

    def test_active_session(self):
        path = "/claude/active-session"
        self.assertEqual(self.client.get(path).status_code, 401)
        self.assertEqual(self.client.get(path, headers=self.headers).status_code, 503)
        base = {"service": "visionclaude-channel", "version": 1}
        for ready, name, expected in ((True, "repair", 200), (False, None, 200),
                                      (True, None, 200), (False, "repair", 502),
                                      (True, "../bad", 502), ("yes", None, 502)):
            with patch("app.channel_request", return_value=dict(base, mcp_initialized=ready, active_session=name)):
                response = self.client.get(path, headers=self.headers)
                self.assertEqual(response.status_code, expected)
                if expected == 200:
                    self.assertEqual(response.json(), {"ready": ready, "active_session": name})
                    self.assertEqual(response.headers["cache-control"], "no-store")

    def test_reply_ack(self):
        identifier = str(uuid.uuid4())
        path = "/claude/replies/" + identifier + "/ack"
        self.assertEqual(self.client.post(path).status_code, 401)
        self.assertEqual(self.client.post(path, headers=self.headers).status_code, 503)
        with patch("app.channel_request", return_value={"acknowledged": True}) as channel:
            response = self.client.post(path, headers=self.headers)
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.json(), {"acknowledged": True})
            self.assertEqual(response.headers["cache-control"], "no-store")
            channel.assert_called_once_with("/ack/" + identifier, "POST", b"{}")
        for value in (False, None, 1, "true"):
            with patch("app.channel_request", return_value={"acknowledged": value}):
                self.assertEqual(self.client.post(path, headers=self.headers).status_code, 502)

    def test_usage_status(self):
        path = "/claude/usage"
        self.assertEqual(self.client.get(path).status_code, 401)
        self.assertEqual(self.client.get(path, headers=self.headers).status_code, 503)
        for value in (True, False, None, 1, "false"):
            with patch("app.channel_request", return_value={
                "service": "visionclaude-channel", "version": 1, "usage_suspended": value
            }):
                response = self.client.get(path, headers=self.headers)
                self.assertEqual(response.status_code, 200 if type(value) is bool else 502)
                if type(value) is bool:
                    self.assertEqual(response.json(), {"suspended": value, "suspension_reason": None,
                        "suspension_reset_at": None, "billing_verified": False,
                        "remaining_percent": None, "reset_at": None, "local_budget": None})
                    self.assertEqual(response.headers["cache-control"], "no-store")


def budget(**overrides):
    windows = [{"window": name, "seconds": seconds, "requests": 1, "request_limit": limit,
                "images": 0, "image_limit": images}
               for name, seconds, limit, images in (("minute", 60, 6, 2), ("hour", 3600, 40, 15), ("day", 86400, 200, 60))]
    value = {"persistent": True, "windows": windows}
    value.update(overrides)
    return value


class UsageContractTests(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {"MEDIA_TOKEN": "m" * 32, "VISIONCLAUDE_CHANNEL_TOKEN": ""})
        self.env.start()
        self.addCleanup(self.env.stop)
        self.client = TestClient(app)
        self.headers = {"Authorization": "Bearer " + "m" * 32}

    def usage(self, **health):
        payload = {"service": "visionclaude-channel", "version": 1, **health}
        with patch("app.channel_request", return_value=payload):
            return self.client.get("/claude/usage", headers=self.headers)

    def test_exhaustion_reason_and_budget_reported(self):
        response = self.usage(usage_suspended=True, usage_suspension_reason="provider_exhausted",
                              usage_suspension_reset_at="2026-12-13T05:00:00Z", local_budget=budget())
        self.assertEqual(response.status_code, 200)
        data = response.json()
        self.assertEqual(data["suspension_reason"], "provider_exhausted")
        self.assertEqual(data["suspension_reset_at"], "2026-12-13T05:00:00Z")
        # Provider telemetry fields stay unknown.
        self.assertIsNone(data["reset_at"])
        self.assertIsNone(data["remaining_percent"])
        self.assertFalse(data["billing_verified"])
        self.assertEqual(data["local_budget"], budget())

    def test_inconsistent_reason_rejected(self):
        for health in ({"usage_suspended": True, "usage_suspension_reason": None},
                       {"usage_suspended": False, "usage_suspension_reason": "operator"},
                       {"usage_suspended": True, "usage_suspension_reason": "other"},
                       {"usage_suspended": True, "usage_suspension_reason": "operator",
                        "usage_suspension_reset_at": "2026-12-13T05:00:00Z"},
                       {"usage_suspended": True, "usage_suspension_reason": "provider_exhausted",
                        "usage_suspension_reset_at": 5},
                       {"usage_suspended": True, "usage_suspension_reason": "provider_exhausted",
                        "usage_suspension_reset_at": "x" * 65}):
            self.assertEqual(self.usage(**health).status_code, 502, health)

    def test_legacy_channel_without_reason_accepted(self):
        response = self.usage(usage_suspended=True)
        self.assertEqual(response.status_code, 200)
        self.assertIsNone(response.json()["suspension_reason"])

    def test_malformed_local_budget_rejected(self):
        good = budget()
        bad_windows = [
            good["windows"][::-1],
            good["windows"][:2],
            [dict(good["windows"][0], requests=-1)] + good["windows"][1:],
            [dict(good["windows"][0], requests=1.5)] + good["windows"][1:],
            [dict(good["windows"][0], requests=True)] + good["windows"][1:],
            [dict(good["windows"][0], image_limit=7)] + good["windows"][1:],
            [dict(good["windows"][0], request_limit=0, image_limit=0)] + good["windows"][1:],
            [dict(good["windows"][0], seconds=61)] + good["windows"][1:],
            [dict(good["windows"][0], images=100001)] + good["windows"][1:],
        ]
        for windows in bad_windows:
            self.assertEqual(self.usage(usage_suspended=False, local_budget=budget(windows=windows)).status_code, 502)
        for value in (None, [], {"windows": good["windows"]}, budget(persistent="yes")):
            self.assertEqual(self.usage(usage_suspended=False, local_budget=value).status_code, 502)

    def test_channel_port_validation(self):
        with patch.dict(os.environ, {"VISIONCLAUDE_CHANNEL_TOKEN": "c" * 32}):
            for port in ("0", "80", "65536", "abc", "-1", " 18790"):
                with patch.dict(os.environ, {"VISIONCLAUDE_CHANNEL_PORT": port}):
                    self.assertEqual(self.client.post("/claude/messages", json={"text": "hi"},
                                                      headers=self.headers).status_code, 503)
                    self.assertEqual(self.client.get("/claude/status", headers=self.headers).json()["channel_available"], False)
