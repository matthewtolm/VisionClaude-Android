import shutil
import tempfile
import unittest
import io
from pathlib import Path
from PIL import Image
from recorder import Recorder

@unittest.skipUnless(shutil.which("ffmpeg"), "FFmpeg required")
class RecorderTests(unittest.TestCase):
    def test_record_and_finalize(self):
        with tempfile.TemporaryDirectory() as folder:
            recorder = Recorder(Path(folder))
            identifier = recorder.start(10)
            try:
                with self.assertRaises(RuntimeError):
                    recorder.start()
                frame = io.BytesIO()
                Image.new("RGB", (64, 48), "red").save(frame, "JPEG")
                for _ in range(10):
                    recorder.append(frame.getvalue())
            finally:
                result = recorder.stop()
            self.assertEqual(result["id"], identifier)
            self.assertEqual(result["frames"], 10)
            self.assertGreater((Path(folder) / (identifier + ".mp4")).stat().st_size, 0)
