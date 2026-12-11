import os
import unittest
from unittest.mock import patch
from fastapi.testclient import TestClient
from starlette.websockets import WebSocketDisconnect
from app import app

class TransportTests(unittest.TestCase):
    def test_unauthorized(self):
        with patch.dict(os.environ, {"MEDIA_TOKEN": "a" * 64}):
            with TestClient(app) as client:
                with self.assertRaises(WebSocketDisconnect):
                    with client.websocket_connect("/ws/media"):
                        pass

    def test_ping(self):
        with patch.dict(os.environ, {"MEDIA_TOKEN": "a" * 64}):
            with TestClient(app) as client:
                with client.websocket_connect("/ws/media", headers={"Authorization": "Bearer " + "a" * 64}) as ws:
                    self.assertEqual(ws.receive_json()["type"], "ready")
                    ws.send_json({"type": "ping"})
                    self.assertEqual(ws.receive_json()["type"], "pong")
