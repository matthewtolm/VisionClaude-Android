# Media gateway prototype

Original starter code, not yet connected to A11yGlass or VisionClaude. Supports authenticated single JPEG upload to local disk, not streaming or reconstruction. JPEG marker checks are not full image validation. Single-user only; storage quotas, retention, TLS, rate limits and full decoding must be implemented before public exposure.

Requires Node.js 20+. Run npm test, then set MEDIA_TOKEN to a randomly generated secret of at least 32 characters and run npm start. Binds to localhost:8080. POST /photos with Content-Type: image/jpeg and Authorization: Bearer <token>. GET /health checks availability. Do not expose directly to the internet.
