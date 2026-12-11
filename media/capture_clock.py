"""Map capture timestamps to a constant-rate timeline without compressing gaps."""
class CaptureClock:
    def __init__(self, fps, max_gap_us=2_000_000):
        if type(fps) is not int or not 1 <= fps <= 30:
            raise ValueError("Invalid fps")
        self.fps = fps
        self.max_gap_us = max_gap_us
        self.last_us = None
        self.last_slot = -1

    def advance(self, timestamp_us):
        if type(timestamp_us) is not int or timestamp_us < 0:
            raise ValueError("Invalid timestamp")
        if self.last_us is None:
            if timestamp_us > self.max_gap_us:
                raise ValueError("Initial capture gap too large")
        elif timestamp_us < self.last_us or timestamp_us-self.last_us > self.max_gap_us:
            raise ValueError("Capture discontinuity")
        slot = timestamp_us * self.fps // 1_000_000
        count = slot - self.last_slot
        self.last_us = timestamp_us
        self.last_slot = slot
        return count

def audio_sample_offset(timestamp_us):
    if type(timestamp_us) is not int or timestamp_us < 0:
        raise ValueError("Invalid timestamp")
    return timestamp_us * 24000 // 1_000_000
