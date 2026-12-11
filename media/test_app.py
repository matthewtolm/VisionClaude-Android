import io
import os
import tempfile
import unittest
from pathlib import Path
from PIL import Image
from fastapi.testclient import TestClient
import app as media

class MediaTests(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.old_root = media.ROOT
        media.ROOT = Path(self.temp.name)
        self.old_token = os.environ.get("MEDIA_TOKEN")
        os.environ["MEDIA_TOKEN"] = "a" * 64
        self.client = TestClient(media.app)
        self.headers = {"Authorization": "Bearer " + "a" * 64, "Content-Type": "image/jpeg"}
    def tearDown(self):
        self.client.close()
        media.ROOT = self.old_root
        if self.old_token is None:
            os.environ.pop("MEDIA_TOKEN", None)
        else:
            os.environ["MEDIA_TOKEN"] = self.old_token
        self.temp.cleanup()
    def test_health(self):
        self.assertEqual(self.client.get("/health").status_code, 200)
    def test_auth(self):
        self.assertEqual(self.client.post("/photos").status_code, 401)
    def test_invalid_image(self):
        self.assertEqual(self.client.post("/photos", headers=self.headers, content=b"invalid").status_code, 400)
    def test_roundtrip(self):
        data = io.BytesIO()
        Image.new("RGB", (32, 24), "red").save(data, "JPEG")
        response = self.client.post("/photos?brightness=1.2", headers=self.headers, content=data.getvalue())
        self.assertEqual(response.status_code, 201)
        result = response.json()
        self.assertEqual(result["width"], 32)
        self.assertEqual(self.client.get("/photos/" + result["id"], headers=self.headers).status_code, 200)
        self.assertEqual(self.client.get("/photos/" + result["id"]).status_code, 401)

if __name__ == "__main__":
    unittest.main()
