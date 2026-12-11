import os
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch
from fastapi.testclient import TestClient
import app as media

class VideoRetrievalTests(unittest.TestCase):
    def test_retrieval(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "videos").mkdir()
            identifier = str(uuid.uuid4())
            (root / "videos" / (identifier + ".mp4")).write_bytes(b"test payload")
            headers = {"Authorization": "Bearer " + "a" * 64}
            with patch.object(media, "ROOT", root), patch.dict(os.environ, {"MEDIA_TOKEN": "a" * 64}):
                with TestClient(media.app) as client:
                    self.assertEqual(client.get("/videos/" + identifier).status_code, 401)
                    response = client.get("/videos/" + identifier, headers=headers)
                    self.assertEqual(response.status_code, 200)
                    self.assertEqual(response.content, b"test payload")
                    self.assertEqual(client.get("/videos/" + str(uuid.uuid4()), headers=headers).status_code, 404)
