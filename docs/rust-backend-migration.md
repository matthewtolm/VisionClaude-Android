# Phase 8A — Rust backend migration

Approved roadmap insertion after Phase 8 (Claude usage protection), before Phase 9 (multilingual Hey Claude). Thermal imaging remains the final milestone.

## Architecture
- Rust with Axum and Tokio for the primary remote API, authentication, WebSocket transport, bounded buffers, recording orchestration, storage, quotas and job coordination.
- Preserve Kotlin/A11yGlass and Meta SDK on Android; preserve TypeScript/Bun Claude Code MCP integration and subscription protections.
- Retain Python for specialized workers where appropriate; use FFmpeg and established native reconstruction tools rather than rewriting codecs or algorithms.
- Preserve existing Android HTTP/WSS contracts and recording formats. Existing Python backend remains the reference and rollback option until parity is demonstrated.

## Migration checklist
1. Inventory endpoints, protocol versions, authentication, error responses, storage formats and tests.
2. Establish separate Rust crate, locked dependencies, formatting, linting, tests and CI.
3. Implement health, capabilities, authenticated HTTP API and bounded requests.
4. Port usage status, persistent suspension, request budgets and Claude gateway without weakening billing safeguards.
5. Port WebSocket media transport, timestamp pacing, audio handling, backpressure and reconnect semantics.
6. Port recording segmentation, FFmpeg orchestration, manifests, merge, playback, thumbnails and storage cleanup.
7. Add contract and cross-backend regression tests, including malformed input, interrupted recordings and disk exhaustion.
8. Benchmark CPU, memory, latency, throughput and recording integrity under representative loads, including staged 100-client tests. Distinguish connected clients from active encoders and AI users.
9. Validate Android compatibility and live hardware behavior; document deployment, rollback and storage compatibility.
10. Switch default backend only after parity, security review and measured performance acceptance.

## Constraints
No wholesale rewrite, no paid infrastructure purchase, no weakening of existing protections, no assumption that Rust alone enables 100 concurrent users or reduces Claude charges. Native Claude authentication, provider billing validation, multiuser authorization and actual production capacity remain separate requirements. Migration is planned, not implemented. No performance improvement is claimed without benchmarks.
