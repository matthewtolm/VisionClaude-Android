# Independent media service

Original implementation; no HackTemplate or additional LLM dependency. Pillow is used for initial photo enhancement; OpenCV and FFmpeg will be added for video. Single-user prototype, not public-facing.

Generate a random secret (openssl rand -hex 32), put it in .env as MEDIA_TOKEN, then run docker compose up --build from repository root. The service binds to localhost only. GET /health checks availability. POST /photos accepts image/jpeg with Authorization: Bearer TOKEN and optional contrast and brightness query parameters (0.25–3). GET /photos/UUID retrieves the result with the same authorization.

Images are re-encoded without original EXIF metadata. No automatic recording. Storage quotas, retention, rate limiting, TLS and Android connection are still outstanding. No live video or MCP integration yet. Do not expose publicly.
