"""Bounded audio staging for capture-timed recording."""
from audio_timeline import split_pcm

class AudioBuffer:
    def __init__(self, segment_seconds, max_bytes=480000):
        self.segment_seconds = segment_seconds
        self.max_bytes = max_bytes
        self.pending = []
        self.size = 0
        self.late_samples = 0

    def push(self, timestamp_us, pcm, current_segment):
        parts = list(split_pcm(timestamp_us, pcm, self.segment_seconds))
        accepted = []
        for index, offset, data in parts:
            if index < current_segment:
                self.late_samples += len(data)//2
            elif index > current_segment + 1:
                raise ValueError("Audio too far ahead")
            else:
                accepted.append((index, offset, data))
        added = sum(len(p[2]) for p in accepted)
        if self.size + added > self.max_bytes:
            raise ValueError("Audio buffer full")
        self.pending.extend(accepted)
        self.size += added

    def drain(self, index, through_samples):
        ready, remaining = [], []
        for segment, offset, data in self.pending:
            if segment < index:
                self.late_samples += len(data)//2
            elif segment == index and offset < through_samples:
                count = min(len(data)//2, through_samples-offset)
                ready.append((offset, data[:count*2]))
                if count*2 < len(data):
                    remaining.append((segment, offset+count, data[count*2:]))
            else:
                remaining.append((segment, offset, data))
        self.pending = remaining
        self.size = sum(len(p[2]) for p in remaining)
        return sorted(ready, key=lambda p:p[0])
