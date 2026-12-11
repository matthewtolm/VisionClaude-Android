"""Per-segment audio sidecar; caller supplies synchronized 24 kHz mono PCM."""
import os
import subprocess
from pathlib import Path

RATE = 24000
MAX_PCM = RATE * 2 * 600

class SegmentAudio:
    def __init__(self, path: Path):
        self.path = path
        self.samples = 0
        self.file = path.open("xb")

    def append(self, pcm: bytes, offset_samples: int):
        if not pcm or len(pcm) % 2 or len(pcm) > RATE * 2:
            raise ValueError("Invalid PCM chunk")
        if type(offset_samples) is not int or offset_samples < self.samples:
            raise ValueError("Overlapping audio")
        end = offset_samples + len(pcm)//2
        if end * 2 > MAX_PCM:
            raise ValueError("Audio segment limit")
        gap = offset_samples - self.samples
        while gap:
            count = min(gap, RATE)
            self.file.write(bytes(count * 2))
            gap -= count
        self.file.write(pcm)
        self.samples = end

    def close(self):
        self.file.close()

    def mux(self, video: Path):
        self.close()
        if not self.samples:
            self.path.unlink(missing_ok=True)
            return False
        output = video.with_suffix(".audio.partial.mp4")
        try:
            subprocess.run(["ffmpeg", "-nostdin", "-v", "error", "-n",
                "-i", str(video), "-f", "s16le", "-ar", str(RATE), "-ac", "1",
                "-i", str(self.path), "-map", "0:v:0", "-map", "1:a:0",
                "-c:v", "copy", "-c:a", "aac", "-b:a", "96k",
                "-af", "apad", "-shortest", "-movflags", "+faststart", str(output)],
                check=True, timeout=180, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            if not output.is_file() or output.stat().st_size == 0:
                raise RuntimeError("Empty mux output")
            os.replace(output, video)
            self.path.unlink()
            return True
        finally:
            output.unlink(missing_ok=True)
