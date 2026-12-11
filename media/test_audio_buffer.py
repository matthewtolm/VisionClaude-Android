import unittest
from audio_buffer import AudioBuffer

class AudioBufferTests(unittest.TestCase):
    def test_cross_boundary(self):
        b = AudioBuffer(1)
        data = bytes(range(20))
        b.push(999750, data, 0)
        self.assertEqual(b.drain(0,24000), [(23994,data[:12])])
        self.assertEqual(b.drain(1,24000), [(0,data[12:])])
        self.assertEqual(b.size,0)

    def test_bounds(self):
        b = AudioBuffer(1,max_bytes=4)
        with self.assertRaises(ValueError):
            b.push(0,b"abcdef",0)
        with self.assertRaises(ValueError):
            b.push(3000000,b"ab",0)
        b.push(0,b"ab",1)
        self.assertEqual(b.late_samples,1)

    def test_partial_drain(self):
        b = AudioBuffer(1)
        b.push(0,b"abcdefgh",0)
        self.assertEqual(b.drain(0,2),[(0,b"abcd")])
        self.assertEqual(b.drain(0,4),[(2,b"efgh")])
