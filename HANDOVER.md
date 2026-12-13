# Start here — Claude Code handover
Repository: matthewtolm/VisionClaude-Android. Read CLAUDE.md first, then PROJECT_REQUIREMENTS.md, ROADMAP.md, DEVELOPMENT_STATUS.md, ARCHITECTURE.md, TESTING.md, SECURITY.md and AGENTS.md. Inspect git status/log, current tree, README, upstreams.json and all relevant docs before changes. Preserve existing work and explicit requirements.
## Immediate engineering batch
1. Verify current CI and baseline; create development branch. Lock Rust dependencies, add formatting and locked tests. Inventory Python API/protocol/storage contract.
2. Finish Phase 8 protections: persistent bounded request accounting, truthful status, supported native auth/exhaustion validation, large-job limits; no paid fallback. Keep channel authoritative rather than duplicating inconsistent budgets.
3. Implement Rust Claude gateway and usage endpoints with parity tests; then media WSS, recording, storage and FFmpeg orchestration. Keep Python reference and rollback until validated.
4. In parallel where safe, prepare Android microphone ownership and multilingual voice interfaces; do not claim wake-word support until real implementation and hardware tests. Preserve A11yGlass.
5. Continue remaining roadmap in substantial batches. Update DEVELOPMENT_STATUS.md and ROADMAP.md with actual evidence, commit IDs and blockers. Use reviewed PRs and CI, not untested wholesale rewrites.
## Detailed requirements sources
docs/dual-assistant-roadmap.md, unified-voice-assistant.md, multilingual-assistant.md, live-translation.md, visual-part-finder.md, electrical-diagnostics.md, mechanical-service-assistant.md, thermal-imaging.md, usage-protection.md, rust-backend-migration.md, conversation-history.md, claude-deployment.md, claude-authentication.md, hardware-validation.md, architecture.md, hacktemplate-integration.md, server-profiles.md, continuous-recording.md, recording-safety.md, large-video-downloads.md and protocol/audio docs. Read actual contents, not just filenames.
## Owner involvement
Ask only for genuine blockers: physical glasses tests, official account authorization, paid services, hardware purchases, deployment approval, destructive changes or ambiguous safety-critical requirements. No server purchased. No live Claude runtime validated. Do not enable paid usage. Thermal imaging strictly last.
## Session checkpoint
Before ending each session report changes, tests actually run, failures, unverified behavior, next batch and any owner action. Commit coherent changes to branch; do not claim background continuation or completion without evidence.
