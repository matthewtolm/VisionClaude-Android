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
- Auth via Bearer header. Both refusals happen before the handshake is accepted, so clients see an HTTP 403 handshake response, not a close frame: wrong or missing token (Python calls close(1008) pre-accept; uvicorn turns that into 403), and a second concurrent connection (close(1013) pre-accept, also 403). Rust answers 403 directly; the contract harness checks both.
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

## Batch 2 contract additions (2026-12-12)
All additions are additive; the Android client ignores unknown fields.

### Channel port
Both gateways read `VISIONCLAUDE_CHANNEL_PORT` (integer 1024–65535, default 18790). The host is always `127.0.0.1`. An invalid value makes Claude endpoints return 503 and `/claude/status` report `channel_available:false`.

### Channel `GET /health` new fields
- `usage_suspension_reason`: `null` when not suspended, otherwise one of `"operator"`, `"provider_exhausted"`, `"invalid_state"`. `usage_suspended` stays authoritative and is `true` whenever the reason is non-null.
- `usage_suspension_reset_at`: `null` or an ISO-8601 UTC string recorded with a `provider_exhausted` suspension. It is reported by the operator or launcher, not verified provider telemetry, and never resumes admission automatically.
- `local_budget`: `{"persistent": bool, "windows": [W, W, W]}` with `W = {"window": "minute"|"hour"|"day", "seconds": 60|3600|86400, "requests": int, "request_limit": int, "images": int, "image_limit": int}`, in that order. These are local admission counts only, not provider quota.

### Gateway `GET /claude/usage` (both backends)
```
{"suspended": bool, "suspension_reason": null|"operator"|"provider_exhausted"|"invalid_state",
 "suspension_reset_at": null|string, "billing_verified": false, "remaining_percent": null,
 "reset_at": null, "local_budget": <validated copy of the channel's local_budget, or null if absent>}
```
`reset_at` and `remaining_percent` stay `null`: they are reserved for provider-reported telemetry, and none is available. The gateway returns 502 when `suspended` is not a bool, when the reason is outside the enum, or when the reason is inconsistent with `suspended`, or when `local_budget` is present but malformed (wrong window order or names, negative or non-integer counts, more than 100000, or an image limit above the request limit).

## Batch 3: garage routes (2026-12-13)
Channel (loopback, channel token): `GET /garage` → `{profiles:[summary], active_id}`; `GET /garage/{uuid}` → `{profile, active, vin_inspection}`; `POST /garage/active {"id": uuid|null}` → `{active_id}` (body ≤1 KiB, exactly one key; unknown profile 404); `DELETE /garage/{uuid}?confirm=true` → `{deleted:true}` (no confirm 422, missing 404). `/garage` with a non-GET method → 405. Corrupt or insecure storage → 503. No request budget, available while usage is suspended.

Gateway (media token), implemented in Python and Rust (`rust-backend/src/garage.rs`, compared by the contract harness 2026-12-13):
| Route | Success | Errors |
|---|---|---|
| GET /garage | 200 `{profiles, active_id}`, no-store | channel response ≤1 MiB; >500 profiles, non-UUID ids or active_id → 502 |
| GET /garage/{uuid} | 200 `{profile, active, vin_inspection}`, no-store | invalid UUID 422; profile id mismatch or non-bool active → 502 |
| POST /garage/active | 200 `{active_id}` | body >1 KiB 413; anything but `{"id": uuid|null}` 422 |
| DELETE /garage/{uuid}?confirm=true | 200 `{deleted:true}` | no confirm 422 (channel not called) |
Channel 404/422/429 pass through; other channel failures 503, as for the Claude routes.

## Batch 3: Visual Part Finder routes (2026-12-13)
MCP tool `parts_report {message_id, query, results[], notes}` (channel): stores Claude's web-research result set for a live Android message (unknown/expired message_id → error; one set per message; optional `query.garage_profile_id` must name a saved garage profile). Listing URLs are validated structurally only (https, public DNS hostname, no IP literal/localhost/.local/.internal, no credentials or port, ≤2048 chars) and are never fetched by VisionClaude. Every stored result carries `source:"claude_web_research"`, `verified_by_app:false`. ≤30 results; ≤200 sets in `~/.visionclaude/parts/` (0700 dir, 0600 files, atomic writes), oldest evicted first. See docs/visual-part-finder.md for the full schema.

Channel (loopback, channel token): `GET /parts` → `{sets:[summary]}` newest first, summary `{id, message_id, garage_profile_id, created_at, label, result_count, groups:{exact_match, documented_cross_reference, visual_candidate}}`; `GET /parts/{uuid}` → `{set}`; `DELETE /parts/{uuid}?confirm=true` → `{deleted:true}` (no confirm 422, missing 404). Non-UUID id 404; `/parts` with a non-GET method or other methods on `/parts/{uuid}` → 405. Corrupt or insecure storage → 503. No request budget, available while usage is suspended.

Gateway (media token), implemented in Python (`media/parts_routes.py`) and Rust (`rust-backend/src/garage.rs`). Any bracketed URL host (IPv6 or IPvFuture literal) is refused, as in the channel (Python fixed 2026-12-13):
| Route | Success | Errors |
|---|---|---|
| GET /parts | 200 `{sets}`, no-store | channel response ≤1 MiB; >200 sets or non-UUID id/message_id → 502 |
| GET /parts/{uuid} | 200 `{set}`, no-store | invalid UUID 422; id mismatch, >30 results, unknown group, non-public-https URL or wrong provenance → 502 |
| DELETE /parts/{uuid}?confirm=true | 200 `{deleted:true}` | no confirm 422 (channel not called) |
Channel 404/422/429 pass through; other channel failures 503, as for the Claude routes.

## Batch 3: document library (2026-12-13)
Implemented in Python and Rust (`rust-backend/src/documents.rs`; both run the same Python PDF worker). Details: [document-library.md](document-library.md).

Android-facing (media token):
| Route | Success | Errors |
|---|---|---|
| POST /documents?title&language?&revision?&garage_profile_id? (body: PDF) | 201 document object (below), no-store | content-type not `application/pdf` or body not starting `%PDF-` 415; >200 MiB 413; invalid metadata 422; upload already running or ≥20 queued/extracting 429; quota exceeded, disk reserve or 1000 documents 507; invalid quota/reserve configuration 503 |
| GET /documents?garage_profile_id? | 200 `{documents:[document], quota_bytes, used_bytes}`, newest first | invalid UUID 422 |
| GET /documents/{uuid} | 200 document | 404; invalid UUID 422 |
| GET /documents/{uuid}/original | 200 application/pdf (unchanged upload) | 404 |
| DELETE /documents/{uuid}?confirm=true | 200 `{deleted:true}`; stops a running extraction | no confirm 422; 404 |

Document object: `{id, title, revision|null, language|null, garage_profile_id|null, bytes, sha256, created_at, translations:[], status:"queued"|"extracting"|"ready"|"failed", reason:null|"encrypted"|"malformed"|"too_many_pages"|"text_too_large"|"timeout"|"resource_limit"|"worker_error"|"interrupted_repeatedly"|"missing_original"|"search_index_unavailable", pages_total|null, pages_done, pages_needing_ocr}`. Android must tolerate unknown reasons.

Channel-facing (channel token only, loopback peer, refused with any `Forwarded`/`X-Forwarded-*`/`X-Real-IP` header → 403; media token 401; channel token unset 503). Read-only:
| Route | Success | Errors |
|---|---|---|
| GET /internal/documents?garage_profile_id? | `{documents:[{id,title,revision,language,garage_profile_id,status,reason,pages_total,pages_done,pages_needing_ocr}]}` | |
| GET /internal/documents/search?query&document_id?&limit=1..20 | `{results:[{id,title,revision,language,garage_profile_id,page,snippet}], documents_searched}` (best bm25 first) | query empty, >200 characters or containing control characters 422; limit 422; document 404 |
| GET /internal/documents/{uuid}/pages?start&end (≤5 pages) | `{document, pages_total, status, pages:[{page,chars,needs_ocr,truncated,text}]}` | range 422; not extracted 409; 404 |
| GET /internal/documents/{uuid}/pages/{n}/image?max_edge=256..2000 | 200 image/jpeg ≤1 MiB | page or edge out of range 422; render failure 422; not ready 409; 2 renders already running 429 |

The channel reaches these at `http://127.0.0.1:${VISIONCLAUDE_MEDIA_PORT:-8080}`. MCP tools `doc_list`, `doc_search`, `doc_read_pages` and `doc_page_image` are added to the channel tool list (after `vin_decode`). `doc_page_image` records one request plus one image in the persistent ledger per image returned.
