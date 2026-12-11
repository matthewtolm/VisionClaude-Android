import unittest
from capture_clock import CaptureClock, audio_sample_offset

class CaptureClockTests(unittest.TestCase):
    def test_pacing(self):
        c = CaptureClock(10)
        self.assertEqual(c.advance(0), 1)
        self.assertEqual(c.advance(50000), 0)
        self.assertEqual(c.advance(300000), 3)
        self.assertEqual(audio_sample_offset(300000), 7200)

    def test_discontinuity(self):
        c = CaptureClock(10)
        c.advance(100000)
        with self.assertRaises(ValueError):
            c.advance(99999)
        with self.assertRaises(ValueError):
            c.advance(3000000)
