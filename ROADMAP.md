# Development roadmap
Status snapshot at handover; see DEVELOPMENT_STATUS.md for evidence. Implemented does not mean production-ready.
| Phase | Scope | Status |
|---|---|---|
|1|A11yGlass Android/Meta SDK foundation|Baseline hardware tested by owner|
|2|Named remote server connectivity|Implemented, CI tested|
|3|Video/audio segmented recording|Implemented, further hardware tests needed|
|4|Gallery/storage/playback/merge|Implemented, further hardware tests needed|
|5|Claude Code MCP gateway|Partial, live runtime unverified. Rust gateway routes at parity with Python (225-scenario contract harness, 2026-12-12)|
|6|Camera visual intelligence|Partial, live runtime unverified|
|7|Persistent named conversations|Partial, safe switching unfinished; catalog regex bug fixed 2026-12-12|
|8|Subscription usage/spending protection|Local protections implemented 2026-12-12: persistent minute/hour/day ledger, suspension reasons, fail-closed state, truthful usage status. Pending: live provider-exhaustion detection on a real account, large-job admission (with Phases 11/15)|
|8A|Rust backend migration|Steps 1–7 done 2026-12-13: Claude gateway, media HTTP, recording WebSocket, storage, FFmpeg merge; garage/parts/document routes ported 2026-12-13 (document PDF parsing stays in the Python worker); 697-scenario Python/Rust harness passes --strict locally. Python stays primary until hardware/production validation. Next: benchmarks (step 8), device validation|
|9|Multilingual Hey Claude, coexist Hey Meta|Implemented 2026-12-13, not hardware-validated: en (sherpa-onnx) + ru/uk (Vosk) wake listener, mic arbiter routing, Voice dialog. Synthetic tests en 8/8, ru 8/8, uk 12/13. Pending: owner hardware test (accuracy, battery, glasses mic, Hey Meta)|
|10|Visual parts search and shopping|Implemented 2026-12-13: parts_report tool, store, routes, Android dialog. Live Claude/listings unverified; Rust routes at harness parity|
|11|Electrical/electronic diagnostics|Planned|
|12|Universal vehicle/equipment garage|Implemented: profiles, VIN inspection, opt-in vPIC, gateway routes and Android Garage dialog (2026-12-13). Rust routes at harness parity 2026-12-13. Pending: hardware test|
|13|Mechanical service, torque, procedures|Planned|
|14|Vehicle diagnostics (OBD-II + heavy-duty J1939/J1708)|Planned. Owner decided 2026-12-13: writes/resets/actuation in scope (confirmed per action, see docs/mechanical-service-assistant.md); heavy-duty J1939/J1708 required. Adapter choice awaiting owner|
|15|Multilingual documentation/full PDF translation|Document library foundation done 2026-12-13 (upload, extraction, search, page images); translation not started|
|16|Real-time language translation|Feasibility done 2026-12-13 (docs/translation-engine.md): Bergamot builds for arm64-v8a (8.4 MB .so), arm64 output correct under qemu, JNI + pinned ru/uk<->en model install verified on a PC JVM; Kotlin layer compiles, off until CI packages the .so. Conditional go; device latency/memory test next (ML Kit fallback)|
|17|YouTube/Kick/Twitch/custom RTMP streaming|Planned|
|18|3D scanning/reconstruction|Planned|
|19|Final Android UI|Planned|
|20|100 concurrent users/load testing|Planned|
|21|Production security/deployment|Planned|
|22|Thermal imaging|Deferred, strictly last|

Accelerate independent workstreams where contracts permit. Prioritize core AI and Rust parity, then hands-free assistant and technical tools, advanced media, production validation, thermal last. Security applies throughout, not only phase 21. See docs/ for detailed feature specifications.
