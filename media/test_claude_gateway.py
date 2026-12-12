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
                    self.assertEqual(response.json(), {"suspended": value,
                        "billing_verified": False, "remaining_percent": None, "reset_at": None})
                    self.assertEqual(response.headers["cache-control"], "no-store")
