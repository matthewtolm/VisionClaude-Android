# Dual-assistant roadmap

Status: planned, not implemented or hardware validated.

- Preserve native Hey Meta functionality without firmware modifications.
- Add optional Hey Claude local wake-word detection, disabled by default.
- Support opt-in microphone foreground service for locked-screen listening, subject to Android permissions and device restrictions.
- Prefer glasses microphone and speakers when supported; expose actual audio route and phone microphone fallback.
- Coordinate microphone ownership with recording, translation, calls and native assistant activity where observable; suspend and recover on audio interruptions.
- Do not upload standby audio. After activation, play a chime and capture the question for speech recognition and Claude Code through VisionClaude MCP.
- Add optional follow-up listening, sensitivity settings and explicit stop controls.
- Investigate official Meta Voice Invocations as an additional activation route, subject to SDK support and approval.
- Test native Hey Meta coexistence, Bluetooth routing, camera streaming, screen-off operation, battery, false activations and recovery on physical hardware. Do not claim simultaneous microphone access until validated.

Sequence: complete Claude Code message routing and Android chat first, then speech input/output, microphone coordination, wake-word detection and coexistence testing.
