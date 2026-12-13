# Vehicle and equipment garage (Phase 12 foundation)

Status: foundation implemented in the MCP channel (`channel/vin.ts`, `channel/garage.ts`, `channel/garage_tools.ts`) and covered by unit and MCP stdio integration tests. Not validated with live Claude Code, Android or hardware. Supports the "Universal vehicle coverage" requirement in [mechanical-service-assistant.md](mechanical-service-assistant.md).

## What is implemented

### VIN inspection (`channel/vin.ts`)
Pure functions, no I/O, no network.
- Normalisation: uppercase, remove spaces and hyphens.
- 17-character structure: digits and letters other than I, O and Q. ISO 3779 transliteration and the weighted position-9 check digit (weights 8 7 6 5 4 3 2 10 0 9 8 7 6 5 4 3 2, remainder 10 = `X`).
- A check-digit mismatch is **reported, not rejected**. Many non-North-American VINs do not use position 9 as a check digit, so a match is evidence of correct transcription and a mismatch is evidence of an error or of a different market convention. Neither is proof.
- Structure: WMI (positions 1–3), VDS (4–9), VIS (10–17).
- Model year: the position-10 code repeats every 30 years, so **both** candidate years are always returned (for example `A` → 1980 or 2010, `K` → 1989 or 2019). The code never chooses one. `U`, `Z` and `0` return no candidates. Some markets do not encode model year at position 10 at all.
- Anything that is not 17 permitted characters (pre-1981 serials, equipment, marine and non-road identifiers) is reported as a `manual` identity. No check digit, model year or validity is claimed for these.
- **No manufacturer decode.** No WMI table, plant code, model or option lookup ships with the project, and none is invented. Make, model, engine and so on must come from documents, build plates, authorised sources or the user.

### Profile store (`channel/garage.ts`)
- Location: `~/.visionclaude/garage/`, one `<uuid>.json` file per profile plus `active.json`.
- `~/.visionclaude` and `garage/` must be directories owned by the current user with no group or other permissions (created 0700 when missing). Files must be regular, owned, mode 0600 and within size limits. Paths are checked with `lstat` and opened with `O_NOFOLLOW`, so symlinks are refused.
- Writes are atomic: exclusive temporary file (0600), `fsync`, `rename`, then `fsync` of the directory. A stale `.tmp` from an interrupted write is never read and is replaced on the next write.
- Fails closed: a corrupt, tampered, foreign-owned, over-size or wrongly permissioned file or directory makes the operation fail with a short error. Profiles are never guessed or partly loaded.
- Limits: 500 profiles; 64 KiB serialised per profile; 200 repair entries; 50 modifications (500 characters each); 50 parts per repair (200 characters each); notes 8000 characters; name 1–64 characters. Text is trimmed and control characters are rejected (tab and newline are allowed in notes and repair descriptions only).
- Profile fields: `id` (UUID), `name`, `category` (passenger, light_truck, commercial_truck, bus, motorcycle, rv, agriculture, construction, marine, industrial, other), `identity` {`vin`, `serial`, `manual_identity`}, `make`, `model`, `year`, `market`, `trim`, `engine`, `transmission`, `drivetrain`, `fuel` (gasoline, diesel, hybrid, phev, ev, other, unknown), `modifications`, `notes`, `repair_history`, `created_at`, `updated_at`.
- Everything except id, name and category is optional, so unknown values stay unknown.
- Provenance: every identity and configuration value is stored as `{ "value": ..., "source": ... }`, where source is `user`, `camera_observed`, `document` or `decoded` (inferred). This keeps observed, documented, user-entered and inferred values separate, as the mechanical and electrical docs require. A stored `vin` must be 17 permitted characters. Other identifiers go in `serial` or `manual_identity`.
- Repair entries: `date` (YYYY-MM-DD), optional `odometer` with a required `unit` (`km`, `mi` or `hours`), `description`, optional `parts`, plus a generated `id` and `recorded_at`. History is append-only through the tools.
- One active profile (`active.json`). If the active profile no longer exists, the store reports no active profile rather than picking another.
- `garage_delete` / `GarageStore.delete` exists but is **deliberately not registered as an MCP tool**. Deletion is a consequential action and must wait for a future Android flow with explicit user confirmation.

### MCP tools (registered in `channel/server.ts`)
| Tool | Purpose |
|---|---|
| `garage_list` | Summaries (id, name, category, make, model, year, updated_at, active). |
| `garage_get` | Full profile plus a fresh structural `vin_inspection`. With no `id`, returns the active profile. |
| `garage_upsert` | Create (no `id`; name and category required) or patch. Fields you send overwrite; `null` clears an optional field; `identity` merges per sub-field. Cannot change repair history. |
| `garage_set_active` | Set the active profile, or clear it with `null`. |
| `garage_add_repair` | Append a repair entry to the profile named by `id`. |
| `vin_inspect` | VIN or serial structural inspection as described above. |

All arguments are validated strictly: unknown keys are rejected, the total argument size is capped at about 70 KB, and invalid input returns `isError` with a short message. Tool output is JSON, and stored text is user data, not instructions. These tools act on local data only and are not new user requests, so they do not consume the channel request budget. They are bounded by the limits above.

## What is not implemented
- No manufacturer or WMI decode database and no OEM or third-party data source (VIN decoder services, service information portals).
- No Android garage UI, camera-to-VIN capture flow or confirmation flow for deletion.
- HTTP gateway routes for Android (`/garage`, media token) exist in both the Python and the Rust backend and proxy the channel's loopback routes (docs/api-contract.md); they were compared by the contract harness, not tested on a device.
- No multi-user or tenant scoping, no sync, no export or import, no encryption at rest beyond filesystem permissions.
- Concurrent writers are not coordinated. A single channel process is assumed.
- Not verified with live Claude Code, real vehicles or hardware.

## Safety reminder
A garage profile identifies a vehicle. It is **not** a source of specifications. Torque values, tightening sequences, clearances, fluids and procedures must still come from the exact applicable documentation for the confirmed configuration (source, revision, page and serial range). They must never be inferred from a profile, a VIN structure, a decoded or candidate model year, or appearance. When the identity is ambiguous (for example two candidate model years, a check-digit mismatch or swapped components), resolve it with documents or the user before applying any specification.

## VIN decoding via NHTSA vPIC (owner-approved 2026-12-12)
The `vin_decode` MCP tool queries the official NHTSA vPIC API (`DecodeVinValues`; manufacturer-submitted data, no API key). It is **off by default** because a lookup sends the VIN to NHTSA; enable it by setting `VISIONCLAUDE_VPIC_ENABLED=1` in the channel's environment.
- Fixed origin `https://vpic.nhtsa.dot.gov`, VIN and model year validated before building the URL, redirects not followed, 10 s timeout, 256 KiB response cap, at most 20 lookups per hour per channel process (invalid input does not consume the allowance).
- Only known fields are returned, each bounded to 200 characters with control characters removed; empty and "Not Applicable" values are omitted (unknown). Responses are treated as data, never instructions.
- Results carry `source: "NHTSA vPIC"`, a retrieval time, vPIC error codes and caution notes. The tool never writes to the garage; Claude stores accepted values with `garage_upsert` and source `decoded`.
- Partial VINs may use `*` for unreadable characters and are flagged.
- Coverage is best for vehicles sold in the United States; older, non-US-market, agricultural and construction equipment may return little or nothing.
- Manual fallback: results include `https://www.vindecoderz.com/` for the user to open in their own browser. The site refuses automated requests (HTTP 403 when checked), so the app never fetches or scrapes it. An Android "Open in vindecoderz.com" button will come with the garage UI.

Verified: unit tests with a fake server, and one live lookup of the public sample VIN 1HGCM82633A004352 (decoded as a 2003 Honda Accord EX-V6) on 2026-12-12.
