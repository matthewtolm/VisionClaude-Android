# Python reference backend contract inventory (Phase 8A step 1)

Source of truth: `media/app.py`, `media/transport.py`, `media/continuous_recorder.py`, `media/recorder.py`, `channel/server.ts` at branch `dev/phase8-rust-parity` (base `35487fd`). The Rust core must reproduce this contract (status codes, JSON shapes, limits, headers) before it can replace the Python backend. Any deliberate deviation must be listed here and covered by a contract test.

## Authentication (media gateway, port 8080)
- `Authorization: Bearer <MEDIA_TOKEN>`, constant-time comparison of the whole header value.
- `MEDIA_TOKEN` shorter than 32 chars → **503** "Media token not configured" (fail closed). Wrong/missing header → **401**.
- Error body is FastAPI's `{"detail": "<message>"}`. Android must not depend on message text; status codes are the contract.
- Only `GET /health` is unauthenticated.

## HTTP endpoints
| Method/path | Success | Limits and errors |
|---|---|---|
| GET /health | 200 `{"ok": true}` | public |
| GET /capabilities | 200 `{"service":"visionclaude-media","api_version":1,"recording_versions":[1,2],"audio":true}` | Rust currently advertises `recording_versions: []`, `audio:false`, `experimental:true` — intentional until parity |
| POST /photos?contrast&brightness | 201 `{"id":uuid,"width","height"}` | content-type exactly `image/jpeg` else 415; body >8 MiB 413; enhancement outside 0.25–3 → 422; non-JPEG / >12 MP / decompression bomb → 400. EXIF transposed, re-encoded q92, stored `ROOT/<uuid>.jpg` (exclusive create) |
| GET /photos/{uuid} | 200 image/jpeg, `Cache-Control: no-store` | invalid UUID 422, missing 404 |
| GET /videos/{uuid} | 200 video/mp4, no-store | `ROOT/videos/<uuid>.mp4`; 404 |
| GET /videos/{uuid}/thumbnail | 200 image/jpeg ≤256 KiB, no-store | max 2 concurrent → 429; ffmpeg 15 s timeout, 320×180 fit; failure 422 |
| GET /recordings?limit&offset | 200 `{"recordings":[{"id","status","updated_ms","segments":[{"id","bytes"}]}],"next_offset":int|null}` | limit 1–100, offset 0–100000 else 422; newest manifest mtime first; manifests >2 MiB or id mismatch skipped; ≤1440 segments; only existing segment files listed |
| GET /recordings/{uuid} | 200 raw manifest JSON, no-store | 404 |
| POST /recordings/{uuid}/merge | 200 `{"id":uuid,"segments":n}` | 404 missing; global merge lock busy 409; status not completed/interrupted/partial 409; 0 or >1440 segments 422; segment missing 409; total > 16 GiB − 64 MiB 413; free < 2×total + 1 GiB 507; mixed audio/silent 422; ffmpeg concat copy failure 422. Writes `<new>.mp4` + `<new>.merged.json {"id","source"}` |
| GET /storage | 200 `{"capacity_bytes","free_bytes","used_bytes","merged_bytes","merged_count"}` | |
| POST /storage/cleanup-merged?confirm=true | 200 `{"removed","reclaimed_bytes","skipped"}` | confirm missing 422; merge lock busy 409; only merged outputs older than 24 h; skips symlinks |
| DELETE /recordings/{uuid}?confirm=true | 200 `{"removed_segments":n}` | confirm 422; lock 409; 404; unfinalized 409; segment shared with another manifest 409; invalid manifest 409; partial unlink 500 |
| GET /claude/status | 200 `{"channel_available":bool,"account_status":"unverified"}` | never claims account verification |
| POST /claude/messages | 202 `{"id":uuid}` | body ≤32 KiB else 413; `text` non-empty ≤8000 UTF-16 units else 422; channel errors mapped below |
| POST /claude/vision?text= | 202 `{"id":uuid}` | content-type `image/jpeg` 415; prompt 1–1000 chars 422; body ≤1 MiB 413; ≤2.1 MP, thumbnail 1280, re-encode q80 ≤1 MiB else 422 |
| GET /claude/replies/{uuid} | 200 `{"status":"pending"}` or `{"status":"completed","text"}` (≤16000), no-store | invalid channel reply 502 |
| POST /claude/replies/{uuid}/ack | 200 `{"acknowledged":true}` | |
| GET /claude/sessions | 200 `{"sessions":[name]}` | names `[A-Za-z0-9_-]{1,64}`, ≤1000, unique, else 502 |
| GET /claude/active-session | 200 `{"ready":bool,"active_session":name|null}` | name only when ready |
| GET /claude/usage | 200 `{"suspended":bool,"billing_verified":false,"remaining_percent":null,"reset_at":null}` | never fabricates allowance |

### Gateway → channel mapping
Channel at `http://127.0.0.1:18790`, `Authorization: Bearer <VISIONCLAUDE_CHANNEL_TOKEN>` (≥32 chars else 503), no proxy, no redirects, 5 s timeout (status: 3 s), response ≤128 KiB else 502. Channel HTTP 404/422/429 pass through; any other HTTP error or transport failure → **503**. Non-object JSON → 502.

## Channel (Bun, loopback 18790)
- `GET /health` → `{service:"visionclaude-channel",version:1,mcp_initialized,active_session,usage_suspended,draining,pending_requests,retained_replies,unacknowledged_replies}`.
- `POST /message {text, image?}` → 202 `{id}`. 503 when not initialized, draining or suspended (checked before and after body parse); 400 bad JSON; 422 invalid text (>8000) or image (base64 JPEG ≤1.4 MB); 429 when ≥8 retained entries, any unanswered request, or rolling budget exceeded (default 6 requests / 2 images per 60 s; owner may lower only).
- `GET /reply/{id}`, `POST /ack/{id}`, `GET /sessions`, `POST /drain`, `POST /undrain`. Entries expire after 300 s.
- Usage suspension: `~/.visionclaude/usage.suspended` marker; missing/insecure state directory = suspended (fail closed).

## WebSocket `/ws/media`
- Auth via Bearer header; failure → close 1008. Second concurrent connection → close 1013.
- Server first sends `{"type":"ready","version":1,"recording_versions":[1,2]}`.
- 30 s receive idle timeout → close 1008 (client pings `{"type":"ping"}` → `{"type":"pong"}`).
- Text frames ≤1024 chars, JSON object. Unknown command or invalid field → close 1008.
- `record.start {fps 1–30 (default 10), segment_seconds 1–600 (600), duration_seconds null|1–86400, audio bool (false), version 1|2 (1)}` → `{"type":"record.started","id":session_uuid}`. Second start while active → close 1008.
- `record.stop` → `{"type":"record.stopped","id","segments":[{"id","frames","audio"?,"audio_error"?}],"partial":bool}`.
- v1 binary: JPEG ≤2 MiB, ≤2.1 MP (re-encoded q85); `PCM1` + u32be sample offset + s16le 24 kHz mono. Server sends `{"type":"record.segment","index":n}` on rotation when audio is enabled.
- v2 binary: `VID2`/`PCM2` + u64be capture µs + payload; video paced onto fixed fps timeline (gap > 2 s or backwards → close 1008); PCM ≤48000 bytes, even length.
- Frames outside a recording are discarded. Disconnect finalizes as `interrupted`. No automatic restart.

## Storage layout (`MEDIA_DIRECTORY`, default `media-data`, container `/data`)
- `<uuid>.jpg` photos; `videos/<uuid>.mp4` segments and merged outputs; `videos/<uuid>.partial.mp4` in-progress; `videos/<session>.session.json` `{"id","status":"recording|completed|interrupted|partial","segments":[...]}` written via `.tmp` + fsync + rename; `videos/<uuid>.merged.json`; `videos/<uuid>.pcm` temporary audio.
- Recording requires free space ≥ 1 GiB reserve + 512 MiB; segment encoder cap 512 MiB (`-fs`), 18000 frames per segment.

## Known gaps to resolve during migration
- Single-user: one WebSocket per process, global merge lock, no tenant scoping.
- `{"detail"}` error bodies are FastAPI-specific; Rust should emit the same shape for compatibility.
- Channel request budgets are in-memory (reset on restart) — Phase 8 persistent accounting pending.
