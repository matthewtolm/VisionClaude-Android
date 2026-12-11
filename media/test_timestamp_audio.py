import io
import json
import os
import struct
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from PIL import Image
from fastapi.testclient import TestClient
from app import app

class TimestampAudioTests(unittest.TestCase):
    def test_two_segments(self):
        token = "t"*32
        with tempfile.TemporaryDirectory() as tmp, patch.dict(os.environ, {"MEDIA_TOKEN":token,"MEDIA_DIRECTORY":tmp}):
            with TestClient(app) as client:
                with client.websocket_connect("/ws/media", headers={"Authorization":"Bearer "+token}) as ws:
                    ws.receive_json()
                    ws.send_json({"type":"record.start","version":2,"fps":10,"audio":True,"segment_seconds":1})
                    self.assertEqual(ws.receive_json()["type"],"record.started")
                    buf = io.BytesIO()
                    Image.new("RGB",(64,48),"red").save(buf,format="JPEG")
                    for i in range(20):
                        stamp = i*100000
                        ws.send_bytes(struct.pack(">4sQ",b"PCM2",stamp)+bytes(4800))
                        ws.send_bytes(struct.pack(">4sQ",b"VID2",stamp)+buf.getvalue())
                    ws.send_json({"type":"record.stop"})
                    result = ws.receive_json()
                    self.assertEqual(result["type"],"record.stopped")
                    self.assertEqual([s["frames"] for s in result["segments"]],[10,10])
                    for segment in result["segments"]:
                        self.assertTrue(segment["audio"])
                        path = Path(tmp)/"videos"/(segment["id"]+".mp4")
                        streams = json.loads(subprocess.check_output(["ffprobe","-v","error","-show_streams","-of","json",str(path)]))["streams"]
                        self.assertEqual({s["codec_type"] for s in streams},{"audio","video"})
                        for stream in streams:
                            self.assertAlmostEqual(float(stream["duration"]),1.0,delta=0.12)
