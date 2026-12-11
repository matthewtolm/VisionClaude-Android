import io
import shutil
import tempfile
import unittest
from pathlib import Path
from PIL import Image
from continuous_recorder import ContinuousRecorder

@unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg required")
class ContinuousTests(unittest.TestCase):
    def test_rotation_and_stop(self):
        with tempfile.TemporaryDirectory() as tmp:
            now = [0]
            recorder = ContinuousRecorder(Path(tmp), segment_seconds=1,
                duration_seconds=3, reserve_bytes=0, clock=lambda: now[0])
            buf = io.BytesIO()
            Image.new("RGB", (64,48), "red").save(buf, "JPEG")
            frame = buf.getvalue()
            recorder.start(10)
            recorder.append(frame)
            now[0] = 1
            recorder.append(frame)
            now[0] = 3
            result = recorder.append(frame)
            self.assertFalse(result["partial"])
            self.assertEqual(len(result["segments"]), 2)
            for segment in result["segments"]:
                self.assertGreater((Path(tmp)/(segment["id"]+".mp4")).stat().st_size, 0)
