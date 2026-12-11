"""Bounded, explicit, single-session JPEG recording prototype."""
import os
import subprocess
import threading
import uuid
from pathlib import Path

class Recorder:
    def __init__(self, directory: Path):
        self.directory = directory
        self.lock = threading.Lock()
        self.process = None
        self.identifier = None
        self.frames = 0

    def start(self, fps: int = 10):
        if not 1 <= fps <= 30:
            raise ValueError("Invalid frame rate")
        with self.lock:
            if self.process is not None:
                raise RuntimeError("Recording already active")
            self.directory.mkdir(parents=True, exist_ok=True, mode=0o700)
            identifier = str(uuid.uuid4())
            target = self.directory / (identifier + ".partial.mp4")
            self.process = subprocess.Popen([
                "ffmpeg", "-nostdin", "-loglevel", "error", "-n",
                "-f", "image2pipe", "-framerate", str(fps), "-vcodec", "mjpeg",
                "-i", "pipe:0", "-an", "-vf", "scale=trunc(iw/2)*2:trunc(ih/2)*2",
                "-c:v", "libx264", "-preset", "veryfast", "-pix_fmt", "yuv420p",
                "-movflags", "+faststart", "-fs", "536870912", str(target)
            ], stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            self.identifier = identifier
            self.frames = 0
            return identifier

    def append(self, jpeg: bytes):
        if not 4 <= len(jpeg) <= 8 * 1024 * 1024:
            raise ValueError("Invalid frame size")
        if not jpeg.startswith(b"\xff\xd8") or not jpeg.endswith(b"\xff\xd9"):
            raise ValueError("Invalid JPEG markers")
        with self.lock:
            if self.process is None or self.process.poll() is not None:
                raise RuntimeError("No running recorder")
            if self.frames >= 18000:
                raise RuntimeError("Frame limit reached; stop recording")
            self.process.stdin.write(jpeg)
            self.process.stdin.flush()
            self.frames += 1

    def stop(self):
        with self.lock:
            if self.process is None:
                raise RuntimeError("No active recording")
            process, identifier = self.process, self.identifier
            partial = self.directory / (identifier + ".partial.mp4")
            try:
                try:
                    process.stdin.close()
                except BrokenPipeError:
                    pass
                try:
                    status = process.wait(timeout=20)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
                    raise RuntimeError("Encoder timed out")
                if status != 0 or not self.frames or not partial.is_file():
                    raise RuntimeError("Recording failed")
                final = self.directory / (identifier + ".mp4")
                os.replace(partial, final)
                return {"id": identifier, "frames": self.frames}
            finally:
                self.process = None
                self.identifier = None
                self.frames = 0
                partial.unlink(missing_ok=True)
