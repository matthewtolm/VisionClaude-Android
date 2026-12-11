"""Pure sample-domain segmentation for 24 kHz mono signed 16-bit PCM."""
from capture_clock import audio_sample_offset

def split_pcm(timestamp_us, pcm, segment_seconds):
    if type(segment_seconds) is not int or not 1 <= segment_seconds <= 600:
        raise ValueError("Invalid segment duration")
    if not pcm or len(pcm) % 2 or len(pcm) > 48000:
        raise ValueError("Invalid PCM chunk")
    position = audio_sample_offset(timestamp_us)
    segment_samples = segment_seconds * 24000
    cursor = 0
    while cursor < len(pcm):
        index, offset = divmod(position, segment_samples)
        count = min(segment_samples - offset, (len(pcm)-cursor)//2)
        yield index, offset, pcm[cursor:cursor+count*2]
        position += count
        cursor += count*2
