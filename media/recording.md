# Recording prototype

Original FFmpeg encoder controller in recorder.py. Explicit start, append and stop operations, one session per controller. Encodes JPEG frames to silent H.264 MP4 at a fixed frame rate. Requires FFmpeg with libx264. Run python -m unittest test_recorder from media/ after installing dependencies and FFmpeg.

Not connected to HTTP/WebSocket or Android yet. Before exposure, validate decoded dimensions, implement bounded asynchronous input and write timeouts (pipe writes currently block), disconnect cleanup, wall-clock timestamps, total disk quotas, and session authorization. Frame and file size caps are preliminary, not a complete quota. No audio or livestreaming. The existing Docker image does not yet include FFmpeg. Do not expose this controller directly to untrusted clients.
