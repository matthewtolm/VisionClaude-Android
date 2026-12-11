"""Segmented recording engine; transport integration is separate."""
import json
import os
import shutil
import time
import uuid
from recorder import Recorder
from audio_mux import SegmentAudio
from audio_buffer import AudioBuffer
import subprocess

class ContinuousRecorder:
    def __init__(self, directory, segment_seconds=600, duration_seconds=None,
                 reserve_bytes=1024**3, clock=time.monotonic, audio=False, capture_timed=False):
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
        self.capture_timed = capture_timed
        self.total_frames = 0
        self.audio_enabled = audio
        self.audio = None
        self.audio_buffer = AudioBuffer(segment_seconds) if audio and capture_timed else None

    def _open_audio(self):
        if self.audio_enabled:
            self.audio = SegmentAudio(self.directory / (str(uuid.uuid4()) + ".pcm"))

    def append_audio(self, pcm, offset_samples):
        if self.session_id is None or self.audio is None:
            raise ValueError("Audio not enabled")
        self.audio.append(pcm, offset_samples)

    def append_timestamped_audio(self, timestamp_us, pcm):
        if self.session_id is None or self.audio_buffer is None:
            raise ValueError('Timestamped audio not enabled')
        self.audio_buffer.push(timestamp_us, pcm, len(self.segments))
        self._flush_audio()

    def _flush_audio(self):
        if self.audio_buffer is None or self.audio is None:
            return
        through = self.recorder.frames * 24000 // self.fps
        for offset, pcm in self.audio_buffer.drain(len(self.segments), through):
            skip = max(0, self.audio.samples - offset)
            if skip < len(pcm)//2:
                self.audio.append(pcm[skip*2:], offset+skip)

    def _finish_segment(self):
        self._flush_audio()
        audio, self.audio = self.audio, None
        try:
            result = self.recorder.stop()
            if audio is not None:
                try:
                    result["audio"] = audio.mux(self.directory / (result["id"] + ".mp4"))
                except (OSError, RuntimeError, subprocess.SubprocessError):
                    result["audio"] = False
                    result["audio_error"] = True
            return result
        finally:
            if audio is not None:
                audio.close()
                audio.path.unlink(missing_ok=True)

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
        self.total_frames = 0
        self.recorder.start(fps)
        self.session_id = str(uuid.uuid4())
        self.segments = []
        self.started = self.segment_started = self.clock()
        self._open_audio()
        self._persist("recording")
        return self.session_id

    def append(self, jpeg):
        if self.session_id is None:
            raise RuntimeError("No session")
        now = self.clock()
        if (self.duration_seconds is not None and (self.total_frames / self.fps if self.capture_timed else now-self.started) >= self.duration_seconds) or not self._space():
            return self.stop()
        if self.recorder.frames and ((not self.capture_timed and now-self.segment_started >= self.segment_seconds) or
                                     self.recorder.frames >= min(18000, self.fps*self.segment_seconds)):
            self.segments.append(self._finish_segment())
            self._persist("recording")
            self.recorder.start(self.fps)
            self._open_audio()
            self.segment_started = now
        self.recorder.append(jpeg)
        self.total_frames += 1
        self._flush_audio()
        return None

    def stop(self, interrupted=False):
        if self.session_id is None:
            raise RuntimeError("No session")
        try:
            if self.recorder.process is not None:
                try:
                    self.segments.append(self._finish_segment())
                except (RuntimeError, OSError):
                    self._persist("partial")
                    return {"id": self.session_id, "segments": list(self.segments), "partial": True}
            self._persist("interrupted" if interrupted else "completed")
            return {"id": self.session_id, "segments": list(self.segments), "partial": False}
        finally:
            self.session_id = None
