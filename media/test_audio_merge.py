import json
import shutil
import subprocess
import tempfile
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch
import app

@unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
class AudioMergeTests(unittest.TestCase):
    def test_audio_merge(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            directory = root / "videos"
            directory.mkdir()
            ids = [str(uuid.uuid4()) for _ in range(2)]
            for identifier in ids:
                subprocess.run(["ffmpeg", "-v", "error", "-f", "lavfi", "-i",
                    "color=red:s=64x48:r=10:d=1", "-f", "lavfi", "-i",
                    "anullsrc=r=24000:cl=mono", "-shortest", "-c:v", "libx264",
                    "-pix_fmt", "yuv420p", "-c:a", "aac",
                    str(directory / (identifier + ".mp4"))], check=True, timeout=30)
            session = uuid.uuid4()
            (directory / (str(session) + ".session.json")).write_text(json.dumps({
                "status": "completed", "segments": [{"id": i} for i in ids]}))
            with patch.object(app, "ROOT", root):
                result = app.merge_recording(session)
                merged = directory / (result["id"] + ".mp4")
                probe = subprocess.check_output(["ffprobe", "-v", "error",
                    "-show_streams", "-of", "json", str(merged)])
                self.assertEqual({s["codec_type"] for s in json.loads(probe)["streams"]},
                    {"video", "audio"})
                silent = directory / "silent.mp4"
                subprocess.run(["ffmpeg", "-v", "error", "-i",
                    str(directory / (ids[1] + ".mp4")), "-an", "-c:v", "copy",
                    str(silent)], check=True, timeout=30)
                silent.replace(directory / (ids[1] + ".mp4"))
                with self.assertRaises(app.HTTPException) as error:
                    app.merge_recording(session)
                self.assertEqual(error.exception.status_code, 422)
                self.assertTrue(all((directory / (i + ".mp4")).exists() for i in ids))
