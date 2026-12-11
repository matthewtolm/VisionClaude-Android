"""Timestamped packet primitives, independent of legacy transport."""
import struct
from capture_clock import CaptureClock

def parse_packet(packet):
    if len(packet) < 13:
        raise ValueError("Truncated packet")
    tag, timestamp = struct.unpack(">4sQ", packet[:12])
    payload = packet[12:]
    if tag == b"VID2":
        if len(payload) > 2 * 1024 * 1024 - 12 or not payload.startswith(b"\xff\xd8"):
            raise ValueError("Invalid video packet")
    elif tag == b"PCM2":
        if len(payload) > 48000 or len(payload) % 2:
            raise ValueError("Invalid audio packet")
    else:
        raise ValueError("Unknown media packet")
    return tag, timestamp, payload

class VideoPacer:
    def __init__(self, fps):
        self.clock = CaptureClock(fps)
        self.previous = None

    def frames(self, timestamp_us, jpeg):
        count = self.clock.advance(timestamp_us)
        if count == 0:
            return ()
        frames = (self.previous or jpeg,) * (count - 1) + (jpeg,)
        self.previous = jpeg
        return frames
