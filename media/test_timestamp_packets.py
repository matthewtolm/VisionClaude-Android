import struct
import unittest
from timestamp_packets import parse_packet, VideoPacer

class PacketTests(unittest.TestCase):
    def test_packets(self):
        p = struct.pack(">4sQ", b"PCM2", 12345) + bytes(20)
        self.assertEqual(parse_packet(p), (b"PCM2", 12345, bytes(20)))
        for invalid in (b"", p+b"x", b"BAD!"+p[4:]):
            with self.assertRaises(ValueError):
                parse_packet(invalid)

    def test_pacing(self):
        p = VideoPacer(10)
        self.assertEqual(p.frames(0, b"a"), (b"a",))
        self.assertEqual(p.frames(50000, b"b"), ())
        self.assertEqual(p.frames(300000, b"c"), (b"a", b"a", b"c"))
