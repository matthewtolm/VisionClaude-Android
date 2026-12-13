# Cross-backend contract harness

`run_contract.py` runs one scripted scenario list against the Python reference
backend (`media/app.py` under uvicorn) and the Rust core
(`rust-backend/target/release/visionclaude-core`), both pointed at the same
fake Claude channel (stdlib `http.server` on an ephemeral loopback port). For
every scenario it compares:

- the HTTP status (also checked against the status the contract documents),
- the JSON body (and, where given, the body the contract documents),
- `Cache-Control` and the response media type,
- every request the backend sent to the channel: method, path, whether the
  channel bearer token was sent, and the JSON body (a forwarded image is
  reduced to its JPEG dimensions and a ≤ 1 MiB flag).

The gateway scenarios use only the Python 3.12 standard library. The media
scenarios (`media_contract.py`) also need ffmpeg/ffprobe on PATH and the
`websockets` package, which is already in `media/requirements.txt`; install
that file in the interpreter given by `--python-exe` (default: the interpreter
running the harness). Temporary media directories are created under
`contract/.work` (gitignored, removed afterwards; override with `--work-dir`),
because the recorder refuses to start with less than 1 GiB + 512 MiB free and
`/tmp` is often a small tmpfs.

```
cargo build --locked --release --manifest-path rust-backend/Cargo.toml
python3 contract/run_contract.py                      # both backends (default)
python3 contract/run_contract.py --python             # Python only, checked against documented statuses
python3 contract/run_contract.py --rust PATH          # Rust only
python3 contract/run_contract.py --python --rust PATH # both, explicit
python3 contract/run_contract.py --filter vision      # subset by scenario name
python3 contract/run_contract.py --strict             # known divergences also fail
python3 contract/run_contract.py --dump obs.json      # write every observation
```

Exit status is nonzero on any mismatch, with a unified diff per failing
scenario. Both backends get the same `MEDIA_TOKEN`, `VISIONCLAUDE_CHANNEL_TOKEN`
and `VISIONCLAUDE_CHANNEL_PORT`; Rust gets its listen port via
`VISIONCLAUDE_CORE_PORT`, Python via `uvicorn --port`, and Python gets a
temporary `MEDIA_DIRECTORY`. Proxy variables are removed from the backends'
environment. Scenario groups that need a different channel configuration
(channel down, short token, invalid or non-ASCII port) start a separate backend
process per profile.

Scenario coverage: authentication on every `/claude/*` route, every happy path,
channel 404/422/429 pass-through and 400/401/500/503/3xx → 503, redirects not
followed, dropped connections, channel down, not configured, oversized
(131073 bytes and 4 MiB) and exactly-131072-byte channel responses, invalid and
non-object channel JSON, reply/ack/session/active-session validation, invalid
usage payloads (each 502 rule), message size and validation, vision
content-type, prompt, body size, invalid/truncated JPEGs, pixel limit, resize
and EXIF orientation, unsupported path UUIDs, and unknown route/method.

## Media scenarios (Batch 3)

408 scenarios in total: 225 gateway, 148 media HTTP, 35 media flows, plus 2
cross-backend storage compatibility checks when both backends run (410).

- **HTTP** (fresh media directory per scenario, fixed UUIDs and modification
  times, so bodies, ETags and `Last-Modified` compare exactly): authentication
  on every media route (before any validation), invalid path UUIDs including
  the combined path+query validation body of `DELETE`, trailing-slash 307
  redirects, HEAD → 405, photo upload (content type, 8 MiB limit, enhancement
  range, pydantic float parsing, invalid/truncated/oversized JPEGs, EXIF
  orientation, 12 MP limit), photo/video/manifest downloads with single
  ranges, 416/400 range errors and `If-Range`, symlinked videos, thumbnails,
  listing pagination bounds and ordering with invalid, oversized, mismatched,
  directory and dangling-symlink manifests, merge preconditions (404, 409 not
  finalized, 422 segment count, 409 missing segment, 422 mixed audio, 422
  unreadable segment, 413 sparse 16 GiB segment, 500 corrupt manifest),
  storage totals, cleanup confirmation and every marker rule, delete
  confirmation, shared-segment, symlink, id-mismatch, invalid-neighbour and
  oversized refusals, and a successful delete (remaining files compared).
- **Flows**: merges followed by download and ffprobe (silent and audio), photo
  upload then download, the merge/cleanup/delete lock (409) and the
  two-thumbnail limit (429) using ffmpeg/ffprobe wrappers that start 2 s late
  (`slow-ffmpeg` profile), and 30 WebSocket flows: auth failure, ready/ping,
  13 invalid commands, a second `record.start`, v1 recording, v1 with PCM1
  audio and `record.segment` notices, v2 with PCM2 audio (two segments with
  audio), v2 pacing, v2 duration limit, v2 errors (audio not enabled →
  `partial`, discontinuity, unknown packet, invalid JPEG), oversized frame,
  disconnect mid-recording (`interrupted`), a second concurrent connection,
  and the 30 s idle timeout. Flows compare message sequences, saved
  manifests, ffprobe summaries (codecs, dimensions, decoded video frame count,
  duration to 0.1 s) and leftover files, with generated UUIDs masked; key flows
  also assert the documented contract (`check=`).
- **Storage compatibility**: both backends on one media directory; Python
  records (v2 + audio) and Rust lists, reads, downloads, merges, thumbnails
  and reports storage; then the reverse; each producer deletes its recording.

On the wire, an unauthorized or second `/ws/media` connection is an HTTP 403
handshake response in both backends (uvicorn turns Python's close-before-accept
into 403), not a 1008/1013 close frame as the inventory in
`docs/api-contract.md` suggests.

Timeouts (5 s, 3 s for status) are covered by the Rust unit tests rather than
here, to keep the harness fast.

## Garage, parts and documents scenarios (Batch 4)

134 garage/parts scenarios (profile `main`, fake channel; the fake now answers
DELETE): authentication on every route, listing/record validation (each 502
rule), the 1 MiB response cap for listings and records versus the default
128 KiB cap for `POST /garage/active` and `DELETE /garage/{id}` (Python uses
`GARAGE_MAX_BYTES` only for the GET routes), the exactly-one-key active body
and its 1 KiB limit, confirmation before any channel call, combined path and
query validation, `/garage/active` falling through to the UUID route for GET
and DELETE, 31 listing URLs (accepted and refused) and wrong methods.

151 document scenarios (profiles `documents`, `documents-quota`,
`documents-bad-env`, `documents-reserve`, `documents-short-token`; a fresh
media directory per scenario): token separation (media token on Android
routes, channel token on `/internal/documents/*`), the four proxy headers,
upload rules (content type, metadata, magic bytes, declared size, quota, disk
reserve, invalid configuration, 20 active jobs), listing and metadata over a
fixture library (ready, failed, unknown status, non-string `created_at`,
invalid entries, a symlinked directory), original download with ranges,
confirmed delete, FTS5 search (term quoting, diacritics, ordering, limits),
page text and rendered page images. Four flows run the real worker: upload →
extract → search → read → render → delete; encrypted and malformed PDFs; a
second upload while one streams (429); and a request from `127.0.0.2`
(refused: only `127.0.0.1`/`::1` count as loopback). Rust gets
`VISIONCLAUDE_DOCUMENTS_WORKER=media/documents_worker.py` and the `--python-exe`
interpreter. Two more compatibility checks share one directory: Python uploads
and extracts, Rust (no worker) reads, searches and deletes; Rust uploads,
Python extracts and finds it.

Upload responses and flow observations mask generated ids and timestamps, and
report `queued`/`extracting` as `<pending>` because the extractor may pick the
upload up before the response is built (in both backends).

## Known divergences

A known divergence excuses only the Python reference: Rust must still meet the
documented status (and body, where one is given). When a listed scenario starts
matching, the harness prints a `NOTE` asking for it to be removed.

None in the harness (it must pass with `--strict`). Python bugs found while
porting the media routes, where Rust follows the documented contract instead
and a Rust unit test (`media_tests.rs`) pins the behaviour:

- A manifest segment `id` that is not a string (number, list, object, bool)
  makes `uuid.UUID()` raise `AttributeError`, which no handler catches:
  `GET /recordings` and `DELETE /recordings/{id}` answer **500**. Rust skips the
  manifest in the listing and answers 409 "Unable to validate recording" for
  delete, as for any other invalid manifest.
- A merge marker whose `source` is not a string or null has the same
  `AttributeError` in `POST /storage/cleanup-merged` (**500**); Rust counts it
  as skipped.
- A WebSocket frame whose JPEG header declares more than 24 MP raises Pillow's
  `DecompressionBombError`, which `transport.py` does not catch: uvicorn closes
  with 1011 (found by reading the code; not exercised). Rust closes with 1008
  and finalizes the session, as for any invalid frame.
- Starlette 0.46 aborts multi-range `Range` requests (it miscounts the
  multipart length and the connection is dropped). Rust answers 200 with the
  whole file when ranges remain disjoint after Starlette's merge.

Also fixed in Python 2026-12-13 while porting the garage, parts and document
routes (both backends now behave alike): a bracketed IPvFuture listing host
such as `https://[v1.example.com]/` was accepted by `parts_routes`
(`media/test_parts_routes.py`); a non-string `created_at` in a document's
`meta.json` made the listings answer 500; a relative `MEDIA_DIRECTORY` made
every extraction fail because the worker runs with `cwd=/`
(`media/test_documents.py` `RegressionTests`).

Fixed in Python 2026-12-13 (media/test_invalid_manifests.py): the three items above about
non-string segment ids, non-string marker sources and oversized frame headers now
behave as Rust does (skip / 409 / skipped / close 1008). The multi-range item is a
Starlette limitation and remains.

Resolved 2026-12-12: the Batch 2 `/claude/usage` shape was
implemented in Python, and the Python channel-port check now accepts ASCII
digits only (`raw.isascii() and raw.isdigit()`); it previously crashed with a
500 on superscript digits and accepted Arabic-Indic digits as a port. The
harness found that bug.

## Python behaviour Rust reproduces deliberately

These are easy to get wrong in a port, so they are pinned by scenarios:

- Channel response that is not valid JSON → **503** "Claude channel
  unavailable" (it raises `ValueError` in Python); valid JSON that is not an
  object → **502**. A UTF-8 byte-order mark is accepted.
- `/claude/status` parses only the first 8193 bytes of `/health`, and compares
  `version == 1` with Python semantics (`1.0` and `true` pass).
- Channel ids are parsed with CPython `uuid.UUID()` rules (braces, `urn:uuid:`,
  missing hyphens, uppercase) and returned in canonical form.
- Path UUIDs follow pydantic (`uuid` crate parsing); invalid ones return
  FastAPI's validation body (`type`, `loc`, `msg`, `input`, `ctx`). An empty
  path segment is unrouted (404, before authentication).
- Message blankness uses Python `str.isspace` (U+001C–U+001F count as
  whitespace); length is counted in UTF-16 code units; prompt and reply lengths
  in code points.
- Vision checks the content type before the prompt and the body size; the
  prompt is the last `text` query value; content type comparison is exact on the
  part before the first `;`.
- Truncated JPEGs and JPEGs with no EOI are rejected (Pillow raises "image file
  is truncated"); Rust decodes with zune-jpeg in strict mode and requires an EOI
  marker after the scan. Bytes after EOI are tolerated by both.

## Residual differences not covered (accepted)

Media (Batch 3):

- Photos and recorder frames are decoded with zune-jpeg and re-encoded with
  `jpeg-encoder` (4:2:0), not libjpeg, so output bytes differ from Pillow.
  `ImageEnhance.Contrast`/`Brightness` are reproduced exactly on the decoded
  pixels (fixed-point luma, `int(mean + 0.5)`, single-precision blend with
  truncation and clipping; unit-tested against Pillow 11.3 values).
  Dimensions, orientation and acceptance match.
- Backpressure: Python writes each frame to FFmpeg's stdin with a blocking
  call; Rust queues at most 4 frames for a dedicated writer task, so a slow
  encoder stalls the session loop (and TCP) instead of a thread. A stalled
  encoder closes the session after 20 s (1008); Python would block forever.
  Encoder shutdown has one 20 s deadline covering the queue drain and exit.
- uvicorn's server keepalive pings (20 s) are not sent by Rust; neither
  backend counts protocol pings toward the 30 s idle timeout. Messages over
  16 MiB: uvicorn closes with 1009, Rust drops the connection.
- `json.loads` accepts `NaN`/`Infinity` in manifests; serde_json rejects them
  (Rust treats such a manifest as invalid). Neither backend writes them.
- Python's range regex `\d` matches non-ASCII digits; Rust accepts ASCII only.
- HEAD on the `/claude/*` GET routes still answers like GET in Rust (405 in
  Python); the media routes answer 405 like Python.

Gateway:

- Python's `json.loads(bytes)` also accepts `NaN`/`Infinity`, UTF-16/UTF-32
  input and lone surrogate escapes; serde_json rejects them (Rust answers 422
  for such a message body and 503 for such a channel response). Neither Android
  nor the Bun channel produces them.
- Listing bodies (garage profiles, part sets, document metadata) are passed
  through as parsed JSON: integers beyond 64 bits and float spellings
  (`1e+16` vs `1e16`) can be re-serialized differently (same values for
  doubles). The Bun channel and the extraction worker do not produce them.
- `is_public_https_url` reproduces `urllib.parse.urlsplit`, `str.isprintable`
  and `str.isdigit` with tables generated from Python 3.12's Unicode 15.0
  database (`rust-backend/tools/gen_unicode_tables.py`); host lowercasing uses
  Rust's Unicode tables. 49,522 generated URLs gave identical results.
- Python's channel timeout is a per-socket-operation timeout (a channel that
  trickles bytes can exceed 5 s); Rust enforces a total deadline.
- Rust and Pillow resample with different bicubic implementations, so the
  forwarded JPEG bytes differ; dimensions and orientation are identical.
- JPEG strictness was compared on baseline, progressive, 4:4:4, 4:2:2,
  grayscale, CMYK, restart-marker, optimized-Huffman, truncated, missing-EOI,
  trailing-garbage and mid-scan-corrupted files (identical results), but the two
  decoders are different code: an exotic file could still be accepted by one
  and rejected by the other.
