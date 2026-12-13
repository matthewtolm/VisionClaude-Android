# Development roadmap
Status snapshot at handover; see DEVELOPMENT_STATUS.md for evidence. Implemented does not mean production-ready.
| Phase | Scope | Status |
|---|---|---|
|1|A11yGlass Android/Meta SDK foundation|Baseline hardware tested by owner|
|2|Named remote server connectivity|Implemented, CI tested|
|3|Video/audio segmented recording|Implemented, further hardware tests needed|
|4|Gallery/storage/playback/merge|Implemented, further hardware tests needed|
|5|Claude Code MCP gateway|Partial, live runtime unverified|
|6|Camera visual intelligence|Partial, live runtime unverified|
|7|Persistent named conversations|Partial, safe switching unfinished; catalog regex bug fixed 2026-12-12|
|8|Subscription usage/spending protection|Partial|
|8A|Rust backend migration|Initial crate; lockfile/fmt/locked CI and contract inventory added 2026-12-12 (CI pending push)|
|9|Multilingual Hey Claude, coexist Hey Meta|Planned|
|10|Visual parts search and shopping|Planned|
|11|Electrical/electronic diagnostics|Planned|
|12|Universal vehicle/equipment garage|Planned|
|13|Mechanical service, torque, procedures|Planned|
|14|Vehicle diagnostics/read-only adapters|Planned|
|15|Multilingual documentation/full PDF translation|Planned|
|16|Real-time language translation|Planned|
|17|YouTube/Kick/Twitch/custom RTMP streaming|Planned|
|18|3D scanning/reconstruction|Planned|
|19|Final Android UI|Planned|
|20|100 concurrent users/load testing|Planned|
|21|Production security/deployment|Planned|
|22|Thermal imaging|Deferred, strictly last|

Accelerate independent workstreams where contracts permit. Prioritize core AI and Rust parity, then hands-free assistant and technical tools, advanced media, production validation, thermal last. Security applies throughout, not only phase 21. See docs/ for detailed feature specifications.
