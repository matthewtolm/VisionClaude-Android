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

The script uses only the Python 3.12 standard library. The Python backend needs
`media/requirements.txt` installed in the interpreter given by `--python-exe`
(default: the interpreter running the harness).

```
cargo build --locked --release --manifest-path rust-backend/Cargo.toml
python3 contract/run_contract.py                      # both backends (default)
python3 contract/run_contract.py --python             # Python only, checked against documented statuses
python3 contract/run_contract.py --rust PATH          # Rust only
python3 contract/run_contract.py --python --rust PATH # both, explicit
python3 contract/run_contract.py --filter vision      # subset by scenario name
python3 contract/run_contract.py --strict             # known divergences also fail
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

Timeouts (5 s, 3 s for status) are covered by the Rust unit tests rather than
here, to keep the harness fast.

## Known divergences

A known divergence excuses only the Python reference: Rust must still meet the
documented status (and body, where one is given). When a listed scenario starts
matching, the harness prints a `NOTE` asking for it to be removed.

1. **`/claude/usage` Batch 2 shape (pending Python update).** At the base
   commit `media/app.py` still returns the pre-Batch-2 shape
   (`suspended`, `billing_verified`, `remaining_percent`, `reset_at`) and does
   not validate `usage_suspension_reason`, `usage_suspension_reset_at` or
   `local_budget`. Rust implements `docs/api-contract.md` "Batch 2 contract
   additions" with the lead's clarifications. All usage 502s use the message
   "Usage protection status unavailable". Scenarios tagged
   `USAGE_PENDING_PYTHON` should be untagged once Python implements the shape.
2. **Non-ASCII digits in `VISIONCLAUDE_CHANNEL_PORT` (Python bug).**
   `channel_base()` checks `raw.isdigit()`, which is true for Unicode digits.
   A superscript such as `²` makes `int()` raise and the request fails with an
   unhandled **500**; Arabic-Indic digits (`١٠٢٤٠`) are converted and used as
   port 10240. The contract specifies an integer 1024–65535; Rust accepts ASCII
   digits only and returns 503 "Claude channel not configured". Python was not
   changed (a fix would be `raw.isascii() and raw.isdigit()`).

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

- Python's `json.loads(bytes)` also accepts `NaN`/`Infinity`, UTF-16/UTF-32
  input and lone surrogate escapes; serde_json rejects them (Rust answers 422
  for such a message body and 503 for such a channel response). Neither Android
  nor the Bun channel produces them.
- Python's channel timeout is a per-socket-operation timeout (a channel that
  trickles bytes can exceed 5 s); Rust enforces a total deadline.
- Rust and Pillow resample with different bicubic implementations, so the
  forwarded JPEG bytes differ; dimensions and orientation are identical.
- JPEG strictness was compared on baseline, progressive, 4:4:4, 4:2:2,
  grayscale, CMYK, restart-marker, optimized-Huffman, truncated, missing-EOI,
  trailing-garbage and mid-scan-corrupted files (identical results), but the two
  decoders are different code: an exotic file could still be accepted by one
  and rejected by the other.
