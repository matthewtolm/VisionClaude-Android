# HackTemplate integration

Project is private and personal-use. Use upstream checkout as a separate dependency, not a vendored copy until license/permission is established. Upstream README explicitly documents cloning for local server setup.

Upstream: https://github.com/Znasif/HackTemplate
Inspected stream_wss.py blob: ddba0d22268d194553a26fb69010f8c46610921b

The existing FastAPI WebSocket gateway imports GeminiFlashStreamManager and instantiates it unconditionally. Its audio path automatically starts recording and Gemini sessions. Do not deploy this unchanged. It also permits wildcard CORS and has shared request state. Replace the Gemini audio path with Android speech recognition and VisionClaude channel integration; make recording explicit; isolate state and authenticate clients before accepting media.

Retain upstream media protocol and processor discovery, using the basic pass-through processor as the initial target. Add FFmpeg recording and MediaMTX streaming as separate services; add asynchronous COLMAP reconstruction later. No additional LLMs.

Local upstream checkout for inspection (not public deployment):
```sh
git clone https://github.com/Znasif/HackTemplate.git
cd HackTemplate
git rev-parse HEAD
```

Do not start the original server with real camera data until authentication, recording controls and Gemini removal are verified. This document is an integration decision, not a working adapter.
