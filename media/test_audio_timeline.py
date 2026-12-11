import unittest
from audio_timeline import split_pcm

class AudioTimelineTests(unittest.TestCase):
    def test_boundary(self):
        pcm = bytes(range(20))
        parts = list(split_pcm(999750, pcm, 1))
        self.assertEqual(parts, [(0,23994,pcm[:12]),(1,0,pcm[12:])])
        self.assertEqual(b"".join(p[2] for p in parts), pcm)

    def test_exact_boundary(self):
        self.assertEqual(list(split_pcm(1000000, b"ab", 1)), [(1,0,b"ab")])

    def test_invalid(self):
        for pcm in (b"", b"x", bytes(48002)):
            with self.assertRaises(ValueError):
                list(split_pcm(0, pcm, 1))
