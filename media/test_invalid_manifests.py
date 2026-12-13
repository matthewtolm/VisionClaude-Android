"""Malformed storage must never produce a 500 (bugs found by the Rust parity harness)."""
import io
import json
import os
import struct
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient
from PIL import Image
from starlette.websockets import WebSocketDisconnect

import app as media
import transport

TOKEN = "a" * 64
HEADERS = {"Authorization": "Bearer " + TOKEN}


class InvalidManifestTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        (self.root / "videos").mkdir()
        self.env = patch.dict(os.environ, {"MEDIA_TOKEN": TOKEN, "MEDIA_DIRECTORY": self.tmp.name})
        self.env.start()
        self.rootpatch = patch.object(media, "ROOT", self.root)
        self.rootpatch.start()
        self.client = TestClient(media.app, raise_server_exceptions=False)

    def tearDown(self):
        self.rootpatch.stop()
        self.env.stop()
        self.tmp.cleanup()

    def write_manifest(self, segment_id):
        identifier = str(uuid.uuid4())
        manifest = {"id": identifier, "status": "completed", "segments": [{"id": segment_id}]}
        (self.root / "videos" / (identifier + ".session.json")).write_text(json.dumps(manifest))
        return identifier

    def test_non_string_segment_ids_are_skipped_in_listing(self):
        for bad in (123, [1], {"x": 1}, True):
            self.write_manifest(bad)
        response = self.client.get("/recordings", headers=HEADERS)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()["recordings"], [])

    def test_non_string_segment_id_refuses_delete_with_409(self):
        identifier = self.write_manifest(123)
        response = self.client.delete("/recordings/" + identifier + "?confirm=true", headers=HEADERS)
        self.assertEqual(response.status_code, 409)
        self.assertTrue((self.root / "videos" / (identifier + ".session.json")).exists())

    def test_non_string_marker_source_is_skipped_by_cleanup(self):
        identifier = str(uuid.uuid4())
        (self.root / "videos" / (identifier + ".merged.json")).write_text(json.dumps({"id": identifier, "source": 42}))
        (self.root / "videos" / (identifier + ".mp4")).write_bytes(b"x")
        response = self.client.post("/storage/cleanup-merged?confirm=true", headers=HEADERS)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json()["skipped"], 1)
        self.assertTrue((self.root / "videos" / (identifier + ".mp4")).exists())


def bomb_jpeg():
    """A valid small JPEG whose SOF header is rewritten to declare 10000x10000 (100 MP)."""
    buffer = io.BytesIO()
    Image.new("RGB", (16, 16), "red").save(buffer, "JPEG", optimize=False, progressive=False)
    data = bytearray(buffer.getvalue())
    sof = data.index(b"\xff\xc0")
    data[sof + 5:sof + 9] = struct.pack(">HH", 10000, 10000)
    return bytes(data)


class FrameBombTests(unittest.TestCase):
    def test_huge_declared_dimensions_are_an_invalid_frame(self):
        data = bomb_jpeg()
        with self.assertRaises(ValueError):
            transport.validated_frame(data)

    def test_socket_closes_1008_on_bomb_frame(self):
        data = bomb_jpeg()
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"MEDIA_TOKEN": TOKEN, "MEDIA_DIRECTORY": tmp}):
            with TestClient(media.app) as client:
                with client.websocket_connect("/ws/media", headers=HEADERS) as ws:
                    self.assertEqual(ws.receive_json()["type"], "ready")
                    ws.send_json({"type": "record.start", "fps": 10, "segment_seconds": 1})
                    self.assertEqual(ws.receive_json()["type"], "record.started")
                    ws.send_bytes(data)
                    with self.assertRaises(WebSocketDisconnect) as closed:
                        while True:
                            ws.receive_json()
                    self.assertEqual(closed.exception.code, 1008)


if __name__ == "__main__":
    unittest.main()
