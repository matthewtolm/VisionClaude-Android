import io
import os
import struct
import tempfile
import unittest
from unittest.mock import patch
from PIL import Image
from fastapi.testclient import TestClient
from app import app

class TimestampTransportTests(unittest.TestCase):
    def test_timestamped_video(self):
        token = "t"*32
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"MEDIA_TOKEN":token,"MEDIA_DIRECTORY":tmp}):
            with TestClient(app) as client:
                with client.websocket_connect("/ws/media", headers={"Authorization":"Bearer "+token}) as ws:
                    self.assertIn(2, ws.receive_json()["recording_versions"])
                    ws.send_json({"type":"record.start","version":2,"fps":10})
                    self.assertEqual(ws.receive_json()["type"],"record.started")
                    buf = io.BytesIO()
                    Image.new("RGB",(64,48),"red").save(buf,format="JPEG")
                    for timestamp in (0,50000,300000):
                        ws.send_bytes(struct.pack(">4sQ",b"VID2",timestamp)+buf.getvalue())
                    ws.send_json({"type":"record.stop"})
                    result = ws.receive_json()
                    self.assertEqual(result["type"],"record.stopped")
                    self.assertEqual(sum(s["frames"] for s in result["segments"]),4)
