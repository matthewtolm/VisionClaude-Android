"""Segmented recording engine; transport integration is separate."""
import json
import os
import shutil
import time
import uuid
from recorder import Recorder

class ContinuousRecorder:
    def __init__(self, directory, segment_seconds=600, duration_seconds=None,
                 reserve_bytes=1024**3, clock=time.monotonic):
        if not 1 <= segment_seconds <= 600:
            raise ValueError("Invalid segment duration")
        if duration_seconds is not None and duration_seconds <= 0:
            raise ValueError("Invalid recording duration")
        self.directory = directory
        self.segment_seconds = segment_seconds
        self.duration_seconds = duration_seconds
        self.reserve_bytes = reserve_bytes
        self.clock = clock
        self.recorder = Recorder(directory)
        self.session_id = None
        self.segments = []
        self.fps = 10

    def _persist(self, status):
        target = self.directory / (self.session_id + ".session.json")
        temporary = target.with_suffix(".tmp")
        with temporary.open("w") as out:
            json.dump({"id": self.session_id, "status": status, "segments": self.segments}, out)
            out.flush()
            os.fsync(out.fileno())
        os.replace(temporary, target)

    def _space(self):
        return shutil.disk_usage(self.directory).free >= self.reserve_bytes + 536870912

    def start(self, fps=10):
        if self.session_id is not None:
            raise RuntimeError("Session active")
        self.directory.mkdir(parents=True, exist_ok=True)
        if not self._space():
            raise RuntimeError("Insufficient storage")
        self.fps = fps
        self.recorder.start(fps)
        self.session_id = str(uuid.uuid4())
        self.segments = []
        self.started = self.segment_started = self.clock()
        self._persist("recording")
        return self.session_id

    def append(self, jpeg):
        if self.session_id is None:
            raise RuntimeError("No session")
        now = self.clock()
        if (self.duration_seconds is not None and now-self.started >= self.duration_seconds) or not self._space():
            return self.stop()
        if self.recorder.frames and (now-self.segment_started >= self.segment_seconds or
                                     self.recorder.frames >= min(18000, self.fps*self.segment_seconds)):
            self.segments.append(self.recorder.stop())
            self._persist("recording")
            self.recorder.start(self.fps)
            self.segment_started = now
        self.recorder.append(jpeg)
        return None

    def stop(self, interrupted=False):
        if self.session_id is None:
            raise RuntimeError("No session")
        try:
            if self.recorder.process is not None:
                try:
                    self.segments.append(self.recorder.stop())
                except (RuntimeError, OSError):
                    self._persist("partial")
                    return {"id": self.session_id, "segments": list(self.segments), "partial": True}
            self._persist("interrupted" if interrupted else "completed")
            return {"id": self.session_id, "segments": list(self.segments), "partial": False}
        finally:
            self.session_id = None
