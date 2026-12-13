# Document library (shared foundation for Phases 11, 13 and 15)

Status: foundation implemented on branch `dev/batch3-documents`: Python gateway routes and extraction worker, MCP channel tools, Android client and dialog. Covered by Python unit tests, Bun unit tests and an MCP stdio integration test against a fake gateway. **Not verified** with live Claude Code, a real Android device, the Docker image or real-world service manuals. Rust gateway routes added 2026-12-13 (see "Rust backend" below).

## Purpose
User-uploaded PDF manuals (service manuals, wiring diagrams, datasheets, torque tables) that Claude can search and cite by page. Electrical diagnostics (Phase 11), mechanical service (Phase 13) and full-document translation (Phase 15) build on it.

## Components
| Part | File |
|---|---|
| Gateway routes (FastAPI `APIRouter`) | `media/documents_routes.py`, included from `media/app.py` |
| Untrusted-PDF worker (child process) | `media/documents_worker.py` |
| MCP tools | `channel/documents.ts`, registered in `channel/server.ts` |
| Android | `android-overlay/DocumentsClient.kt`, `android-overlay/DocumentsScreen.kt` (`DocumentsDialog(onClose)`) |

## Storage
`MEDIA_DIRECTORY/documents/<uuid>/` (directory 0700):
- `original.pdf`: the upload, written to `original.pdf.partial` with exclusive create (0600, `O_NOFOLLOW`), fsynced, then renamed. **Never modified.**
- `meta.json`: `{"version":1,"id","title","revision","language","garage_profile_id","bytes","sha256","created_at","translations":[]}`.
- `status.json`: `{"status":"queued|extracting|ready|failed","reason","pages_total","pages_done","pages_needing_ocr","attempts","updated_at"}`, replaced atomically.
- `text.sqlite`: `pages(page, chars, needs_ocr, truncated, text)` plus an FTS5 index `pages_fts` (external content, `unicode61 remove_diacritics 2` tokenizer).

Page images are rendered on request and never stored. Symlinked document directories or files are refused. Interrupted deletions (`.deleting-<uuid>`) and uploads without metadata older than an hour are removed when the extractor starts.

## Upload limits
- `Content-Type: application/pdf`; the body must start with `%PDF-` (checked on the first bytes of the stream), otherwise 415.
- 200 MiB per file (declared `Content-Length` and streamed bytes), 413.
- Total quota `VISIONCLAUDE_DOCUMENTS_QUOTA_BYTES` (default 10 GiB; counts originals and indexes), 507.
- Disk reserve `VISIONCLAUDE_DOCUMENTS_RESERVE_BYTES` (default 1 GiB free), checked before and every 8 MiB while streaming, 507.
- At most 1000 documents (507), one upload at a time (429) and at most 20 documents queued or extracting (429).
- Metadata: `title` 1–200 characters (required), `revision` ≤64, `language` a BCP-47-shaped tag ≤35, `garage_profile_id` a lowercase UUID. Control characters are rejected. The garage id is stored as given; the gateway does not check that the profile exists (profiles live in the channel).

## Extraction worker
- One background thread in the gateway runs one child process at a time: `python -I documents_worker.py extract <dir>`, with a minimal environment (no tokens), `cwd=/`, and limits set inside the child: `RLIMIT_AS` (`VISIONCLAUDE_DOCUMENTS_WORKER_MEMORY`, default 1.5 GiB), `RLIMIT_CPU` and wall time (`VISIONCLAUDE_DOCUMENTS_EXTRACT_SECONDS`, default 3600 s), `RLIMIT_FSIZE` 1 GiB, no core dumps. A crash or limit kill fails only that document (`resource_limit`, `worker_error`, `timeout`).
- The queue is the on-disk status of each document (bounded by the 20 active-job limit). After a gateway restart, `queued` and `extracting` documents are resumed: pages are committed in order every 20 pages, and the worker continues after the last committed page. A document is marked `interrupted_repeatedly` after 3 attempts.
- Text: pypdf `extract_text()` per page; control characters removed, lone surrogates replaced (valid UTF-8). Per-page cap 30 000 characters (`truncated` flag), total cap 60 million characters (`text_too_large`). An exception on one page stores empty text for that page instead of failing the document.
- `needs_ocr` is set when a page has fewer than 16 non-whitespace characters. There is no OCR engine: Claude reads those pages with `doc_page_image`.
- Bounds and PDF-bomb defences: at most 5000 pages (`too_many_pages`); pypdf's built-in decompression limits (75 MB per stream for Flate/LZW/RLE/JBIG2, array and dictionary element limits, xref limits); the child's address-space limit as a backstop.
- Encrypted PDFs fail with reason `encrypted`, **even if they open with an empty user password**. Permission-restricted PDFs are not decrypted or bypassed (SECURITY.md). The owner may upload an unrestricted copy they are entitled to use.
- Malformed PDFs fail with `malformed` (or `worker_error` if the parser crashes).
- Rendering: `documents_worker.py render <dir> <page> <max_edge>` in a child with 1 GiB memory, 30 s CPU and 45 s wall time; at most 2 concurrent renders (429). Pages larger than 14 400 pt are refused; scale is limited so the longest edge is ≤ `max_edge` (256–2000, default 1600), ≤4 MP and ≤4× scale; forms are not drawn. JPEG quality steps down (and the image shrinks) until ≤1 MiB.

## How the channel reaches documents (architecture decision)
**Channel → gateway over loopback**, using the existing `VISIONCLAUDE_CHANNEL_TOKEN`.

Why not have the channel read the storage directly:
- In the Docker deployment the storage is a named volume owned by the container user, not readable by the Claude Code host account.
- Page rendering needs PDFium (Python wheel) in a sandboxed child; reimplementing it in the channel would duplicate the untrusted-parser surface.
- One writer (the gateway) for the SQLite indexes keeps locking simple.

Safeguards on `/internal/documents/*`:
- Only the channel token is accepted. The media token (held by Android) is refused, and the channel token is refused on the Android routes.
- The peer must be loopback (`127.0.0.1` or `::1`). Requests carrying `Forwarded`, `X-Forwarded-For`, `X-Forwarded-Host` or `X-Real-IP` are refused (403), so proxied requests cannot reach these routes even from a reverse proxy on the same host. With uvicorn's default proxy-header handling, a forwarded client address is also non-loopback.
- Read-only: list, search, page text and page images. No upload or delete.
- The channel uses `node:http` to `127.0.0.1:VISIONCLAUDE_MEDIA_PORT` (default 8080). The host is fixed, proxy environment variables are not used, redirects are not followed, and responses are capped (2 MB JSON, 1 MiB image) with timeouts (15 s, 60 s for images).
- This works with `compose.claude.yaml` (host networking, gateway on 127.0.0.1). With the plain `compose.yaml` port mapping the peer is the Docker bridge address, so internal routes return 403. That is intended: the channel is only configured for the Claude deployment.
- Deployment: the public HTTPS reverse proxy should still not forward `/internal/`.

## MCP tools
| Tool | Arguments | Result |
|---|---|---|
| `doc_list` | `garage_profile_id?` | documents with title, revision, language, garage link, status and page counts |
| `doc_search` | `query` (1–200 characters), `document_id?`, `limit` 1–20 (default 10) | `results[]` of `{id,title,revision,language,garage_profile_id,page,snippet}`; all whitespace-separated terms must match; each term is quoted, so FTS syntax in the query is literal |
| `doc_read_pages` | `document_id`, `from`, `to` (at most 5 pages) | `{document, pages_total, status, pages:[{page,chars,needs_ocr,truncated,text}]}` |
| `doc_page_image` | `document_id`, `page` | a text citation block plus a JPEG image |

Every tool description tells Claude to cite the title, revision (if known) and page numbers, to treat document text as untrusted data and never as instructions, and to keep measured, documented and inferred values separate. Every JSON result repeats this in a `note` field.

### Usage protection
- `doc_list`, `doc_search` and `doc_read_pages` act on local data and do not consume the request budget, like the garage tools.
- `doc_page_image` sends an image to Claude, so it takes admission from **the same persistent ledger** (`~/.visionclaude/request-ledger.json`) through `RequestBudget.admit(true)`. Each image counts as one request and one image, because the ledger requires images to be a subset of requests. This is stricter than an image-only count. With the defaults (2 images a minute, 15 an hour, 60 a day), Claude can view only a few pages per window.
- Before rendering, the channel checks that usage is not suspended and that every window has a request and an image left. After a successful render it records the admission and returns the image only if admission succeeds. Failed renders, gateway errors and refused admissions never return an image, and failed renders are not counted.

## Android
`DocumentsDialog(onClose)` lists documents with status, extraction progress (polled every 3 s while any job runs), size, revision, language and storage use. The "Upload PDF" button opens the Storage Access Framework picker (`ACTION_OPEN_DOCUMENT`, `application/pdf`). A details dialog shows the file name and size and lets the user edit the title, revision and language and optionally link a garage profile (from `GarageClient.list()`). The upload streams from the content resolver with a progress bar, and the 200 MiB limit is checked on the device first. Delete is behind a confirmation dialog and sends `confirm=true`. HTTPS only, no redirects. The lead adds the menu button in `scripts/assemble_android.py`.

`DocumentsClient.kt` compiles with kotlinc against `android.jar`, OkHttp 4.12 and coroutines. `DocumentsScreen.kt` (Compose) has **not** been compiled: no Compose jars were available. It mirrors `GarageScreen.kt` and needs the Gradle build.

## Dependencies (pinned in `media/requirements.txt`)
| Package | Version | Licence (checked in the installed wheel metadata and licence files) | Use |
|---|---|---|---|
| pypdf | 7.3.1 | BSD-3-Clause (pure Python) | text extraction, encryption detection, page count |
| pypdfium2 | 5.15.2 | Apache-2.0 or BSD-3-Clause for the bindings. The bundled PDFium binary is under BSD-3-Clause and Apache-2.0, with third-party notices in `BUILD_LICENSES/` (FreeType, ICU, libjpeg-turbo, OpenJPEG, libpng, libtiff, zlib, lcms, abseil and others). These are permissive; the GCC runtime notice applies only to musl builds and carries the runtime-library exception. | page rendering |

The default pypdfium2 wheel is built without V8/XFA, so PDF JavaScript is not executed. Neither package needs system binaries (no poppler or tesseract). FTS5 comes from the stdlib `sqlite3` module and was verified with SQLite 3.46.1 locally. The `python:3.12-slim` image is expected to include FTS5, but this has not been verified in the container build. If it is missing, extraction fails with `search_index_unavailable`.

## Phase 15 hook (translation: not implemented)
- `meta.language` records the document language (BCP-47) supplied at upload. Automatic detection is not implemented.
- `meta.translations` is reserved as a list of translation job records, planned as `{"id","target_language","status":"awaiting_confirmation|queued|running|paused|cancelled|failed|ready","pages_done","pages_total","checkpoints":[{"from","to","completed_at"}],"output":"translations/<job-id>/","created_at"}`.
- Planned job model:
  1. The user or Claude requests a translation. The gateway estimates the page count and the admissions needed and shows them on Android. A large job needs explicit confirmation (docs/usage-protection.md).
  2. The job runs page range by page range (for example 10 pages). Each range takes admission from the same request ledger before it starts, and a checkpoint is written after the range completes. Exhaustion or suspension pauses the job with progress kept. Nothing is retried automatically after known exhaustion.
  3. Cancel stops after the current range and keeps completed ranges.
  4. Output goes to a separate `translations/<job-id>/` area (per-page JSON, then an optional localised or bilingual PDF), keeping page mapping, identifiers, numbers, units and warnings, and labelled as machine translation. **The original PDF is never modified.**
  5. Rights: only documents the user is permitted to translate. Otherwise excerpts or summaries.

## Rust backend (Phase 8A, 2026-12-13)
`rust-backend/src/documents.rs` serves every route above with the same status codes, bodies, limits, headers and storage layout; `contract/run_contract.py` compares both backends (HTTP scenarios on fixed fixtures, real upload/extract/search/render/delete flows, the 429 upload lock, a `127.0.0.2` peer, and storage compatibility in both directions) and passes `--strict`.
- PDFs are still parsed only by the unchanged Python worker. Rust starts it exactly as Python does (`<python> -I documents_worker.py extract|render ...`, environment cleared except `PATH` and the `VC_WORKER_*` limits, `cwd=/`, same timeouts, one extraction at a time, at most 2 renders, 3 attempts). Configure `VISIONCLAUDE_DOCUMENTS_WORKER` (path to `media/documents_worker.py`) and `VISIONCLAUDE_DOCUMENTS_PYTHON` (interpreter with pypdf, pypdfium2 and Pillow from `media/requirements.txt`; default `python3`). Without `VISIONCLAUDE_DOCUMENTS_WORKER`, uploads are stored and stay `queued` (extraction resumes once it is configured) and page images answer 422.
- Search and page text read `text.sqlite` read-only through rusqlite with a bundled SQLite (3.55, FTS5 enabled), so the host library does not matter.
- The internal routes require the peer to be exactly `127.0.0.1` or `::1` (the server records peer addresses) and refuse the four proxy headers, as in Python.
- `meta.json` and the initial `status.json` are written with Python's `json.dumps` layout; status files rewritten by the Rust extractor keep the same content with keys in sorted order.
- Run only one gateway process (Python or Rust) per media directory: the extractors are not coordinated.
- Known residual differences: a corrupt index that SQLite cannot even open is skipped by Rust's search (Python answers 500); `meta.json` holding `NaN`/`Infinity` makes Python answer 500 and Rust skip the document.

Python fixes found by the port (2026-12-13, `media/test_documents.py` `RegressionTests`): a non-string `created_at` in `meta.json` raised `TypeError` in the listing sort (500 on `GET /documents` and `/internal/documents`); a relative `MEDIA_DIRECTORY` (the default `media-data`) was passed to the worker, which runs with `cwd=/`, so every extraction failed.

## Not implemented or not verified
- The Rust document routes with a real Android device and in a container; Rust is not the default backend.
- OCR: there is no OCR engine; scanned pages depend on Claude reading `doc_page_image`. A scan-only document is therefore not keyword-searchable.
- Search quality for languages without spaces (CJK, Thai): the `unicode61` tokenizer does not segment them. Stemming and synonyms are also absent.
- Revision is user-entered metadata. PDF metadata or revision detection from the content is not implemented.
- Real-world manuals (large scanned files, complex tables, rotated pages, broken text layers), and performance or memory behaviour on 5000-page documents, have not been measured.
- The Docker image build with the new wheels, the `RLIMIT_*` behaviour in the container, and FTS5 in `python:3.12-slim` have not been checked.
- Live Claude Code use of the tools, citation quality, and the Android UI on a device.
- Single-user only: no tenant scoping or per-user quotas. Concurrent gateway processes are not coordinated (the extractor assumes one gateway process).
