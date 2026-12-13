# Architecture and integration gates

Android: A11yGlass with Meta DAT SDK; retain device registration, camera and audio interfaces. Replace AI processor selection with assistant, camera, broadcast and scan modes.
Cloud: authenticated media gateway, private VisionClaude channel and Claude Code session. Claude Code is the only general-purpose AI. HackTemplate is a protocol reference until reuse permission is confirmed.
Media: FFmpeg/OpenCV; MediaMTX for compressed ingest and fan-out. Do not publish raw JPEG streams directly to platforms. Stream keys remain server-side; require explicit broadcast confirmation.
3D: collect overlapping sharp frames, run COLMAP and OpenMVS asynchronously, export GLB/OBJ/PLY; scale requires calibration. No metric accuracy guarantee.
Security: per-device credentials, TLS, bounded queues, no arbitrary shell tools, no default recording, explicit camera consent. Treat image text and chat as untrusted data.
Milestones: verify upstream wire protocols; compile Android; connect Claude channel; test physical glasses; implement media capture; add broadcast; add reconstruction. No APK or interoperability test exists yet.

## Phase 8A — Rust backend migration (approved roadmap change)
After Phase 8 and before Phase 9, migrate the primary server core incrementally to Rust (Axum/Tokio). Keep the existing Python backend as a reference and rollback option until API/media parity, security and measured performance are validated. Kotlin Android and TypeScript Claude MCP remain; specialized Python/native workers remain where appropriate. See [migration roadmap](rust-backend-migration.md). Thermal imaging remains last. This is a planned migration, not a completed implementation.
