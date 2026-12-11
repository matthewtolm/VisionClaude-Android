import io
import os
import shutil
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch
from PIL import Image
from fastapi.testclient import TestClient
import app as media

@unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg required")
class RecordingWorkflow(unittest.TestCase):
    def test_record_and_download(self):
        with tempfile.TemporaryDirectory() as tmp:
            headers = {"Authorization": "Bearer " + "a"*64}
            with patch.dict(os.environ, {"MEDIA_TOKEN": "a"*64, "MEDIA_DIRECTORY": tmp}), patch.object(media, "ROOT", Path(tmp)):
                with TestClient(media.app) as client:
                    with client.websocket_connect("/ws/media", headers=headers) as ws:
                        self.assertEqual(ws.receive_json()["type"], "ready")
                        ws.send_json({"type":"record.start","fps":10,"segment_seconds":1})
                        started = ws.receive_json()
                        self.assertEqual(started["type"], "record.started")
                        buf = io.BytesIO()
                        Image.new("RGB",(64,48),"red").save(buf,"JPEG")
                        for _ in range(12):
                            ws.send_bytes(buf.getvalue())
                        ws.send_json({"type":"record.stop"})
                        result = ws.receive_json()
                        self.assertEqual(result["type"], "record.stopped")
                        self.assertEqual(result["id"], started["id"])
                        self.assertFalse(result["partial"])
                        self.assertGreaterEqual(len(result["segments"]),2)
                    manifest_url = "/recordings/" + started["id"]
                    self.assertEqual(client.get(manifest_url).status_code, 401)
                    manifest = client.get(manifest_url, headers=headers)
                    self.assertEqual(manifest.status_code, 200)
                    self.assertEqual(manifest.json()["status"], "completed")
                    self.assertEqual(manifest.json()["segments"], result["segments"])
                    for segment in result["segments"]:
                        url = "/videos/" + segment["id"]
                        self.assertEqual(client.get(url).status_code,401)
                        response = client.get(url,headers=headers)
                        self.assertEqual(response.status_code,200)
                        self.assertIn(b"ftyp",response.content[:32])

                    merge_url = manifest_url + "/merge"
                    self.assertEqual(client.post(merge_url).status_code, 401)
                    merged = client.post(merge_url, headers=headers)
                    self.assertEqual(merged.status_code, 200)
                    output = client.get("/videos/" + merged.json()["id"], headers=headers)
                    self.assertEqual(output.status_code, 200)
                    self.assertIn(b"ftyp", output.content[:32])
