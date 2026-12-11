import io
import tempfile
import unittest
from pathlib import Path
from PIL import Image
from continuous_recorder import ContinuousRecorder

class CaptureRotationTests(unittest.TestCase):
    def test_rotation(self):
        with tempfile.TemporaryDirectory() as tmp:
            now = [0]
            r = ContinuousRecorder(Path(tmp), segment_seconds=1, reserve_bytes=0,
                clock=lambda: now[0], capture_timed=True)
            r.start(2)
            buf = io.BytesIO()
            Image.new("RGB",(64,48),"red").save(buf,format="JPEG")
            try:
                for i in range(3):
                    now[0] += 5
                    r.append(buf.getvalue())
                result = r.stop()
                self.assertEqual([s["frames"] for s in result["segments"]], [2,1])
            finally:
                if r.session_id is not None:
                    r.stop(True)
