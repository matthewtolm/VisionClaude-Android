import json
import shutil
import subprocess
import tempfile
import unittest
from pathlib import Path
from audio_mux import SegmentAudio

class AudioTests(unittest.TestCase):
    def test_offsets(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp)/"audio.pcm"
            a = SegmentAudio(p)
            a.append(b"\x01\x00"*10, 5)
            with self.assertRaises(ValueError):
                a.append(b"\x00\x00", 0)
            a.close()
            self.assertEqual(p.read_bytes(), bytes(10)+b"\x01\x00"*10)

    @unittest.skipUnless(shutil.which("ffmpeg") and shutil.which("ffprobe"), "FFmpeg required")
    def test_mux(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp)
            video = p/"video.mp4"
            subprocess.run(["ffmpeg","-v","error","-f","lavfi","-i","color=red:s=64x48:r=10:d=1","-c:v","libx264","-pix_fmt","yuv420p",str(video)],check=True)
            a = SegmentAudio(p/"audio.pcm")
            a.append(bytes(48000),0)
            self.assertTrue(a.mux(video))
            result = subprocess.check_output(["ffprobe","-v","error","-show_streams","-of","json",str(video)])
            self.assertEqual({s["codec_type"] for s in json.loads(result)["streams"]},{"video","audio"})
