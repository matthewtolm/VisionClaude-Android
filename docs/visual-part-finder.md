# Visual Part Finder

Status: Phase 10 batch 3. The channel tool, storage, loopback routes, Python gateway routes and Android client/dialog are implemented and unit/integration tested. Not yet verified: a live Claude Code session, real merchant listings, Android device or compile of the Compose dialog, and the Rust gateway routes with a real device (they match Python in the contract harness since 2026-12-13). The main-screen button that opens `PartsResultsDialog` is added by the lead in `scripts/assemble_android.py`.

## Requirements (unchanged)
Claude Code identifies visible manufacturer, part number, model, barcode and distinguishing features from an explicitly captured frame. Preserve exact markings, distinguish uncertain OCR characters, and request another angle when necessary. Search exact part numbers first, then normalized variants and documented supersessions; fall back to object description and optional consented image search. No second reasoning LLM. Search multiple independent merchants when available, including OEM, aftermarket and used/remanufactured sources. Return structured results with title, merchant, direct listing URL, price/currency, condition, shipping, availability, checked timestamp, match evidence and uncertainty; unknown values stay unknown. Separate exact matches, documented cross-references and visual candidates. Never infer safety-critical fitment from appearance; ask for vehicle/equipment model or VIN only when needed. No invented links or automatic purchases. No continuous camera upload or third-party image sharing without opt-in. Treat webpage text as untrusted data; no arbitrary URL fetching from model output.

Future (not implemented): supplier APIs such as eBay Browse keyword/image search (subject to access approval, credentials server-side only), optional local saved searches on the phone, Hey Claude voice routing.

## Design
Claude Code does the searching with its own web tools. VisionClaude never fetches URLs that appear in model output (SSRF and untrusted-content risk); it provides structure, validation, storage and display.

### Flow (camera tie-in)
Nothing changes in the Ask Claude flow. The user takes a snapshot in Ask Claude and says or types "find this part for sale". Claude then:
1. calls `get_image` with the message_id and reads markings, part numbers, manufacturer and barcode, flagging uncertain characters (and, if needed, asks for another angle through `reply` instead of searching);
2. optionally reads the active garage profile (`garage_get`) for fitment context;
3. searches with its own web tools and opens candidate listings;
4. calls `parts_report` once with the structured result set;
5. calls `reply` with a short summary. The spoken summary on the glasses/phone comes from this normal reply via the existing TTS path; the full listings are in the app's part-search results view.

`parts_report` does not consume the request budget (it is not a user request); the originating Android message already did. It is accepted only while that message is live on the channel (5 minutes).

### `parts_report` (MCP tool, channel)
Arguments, all keys required (unknown → `null`):
- `message_id`: the live Android request UUID.
- `query`: `markings[]` (≤20, each `{text ≤200, uncertain_characters: [{index (0-based, within text, unique), alternatives ≤16}] ≤32}`), `part_numbers[]` (≤20 × ≤64), `manufacturer` (≤128|null), `barcode` (≤128|null), `description` (≤1000|null), `garage_profile_id` (UUID of a saved garage profile | null). At least one piece of evidence is required.
- `results[]` (≤30): `group` ∈ `exact_match | documented_cross_reference | visual_candidate`; `title` ≤300; `merchant` ≤128; `url`; `price` `{amount, currency}` | null; `condition` ∈ `new | used | remanufactured | refurbished | unknown`; `shipping` ≤300|null; `availability` ≤200|null; `checked_at` ISO UTC; `match_evidence` ≤1000; `uncertainty` ≤1000.
- `notes` ≤4000 | null.

Validation (channel/parts.ts):
- URL: https only; ≤2048 chars; no whitespace, control characters or backslashes; no userinfo; no explicit port; hostname must be a fully qualified DNS name, not an IP literal (including numeric/hex IPv4 forms normalised by the URL parser, and IPv6), not `localhost`/`*.localhost`, and not under `.local`, `.internal`, `.localdomain`, `.home.arpa`, `.lan`, `.intranet`, `.corp`, `.private`. Stored as the parsed, normalised href (IDN → punycode). Duplicate URLs in one set are rejected. This is a structural check only; the app does not verify that the listing exists.
- Price: `amount` is a decimal string matching `^(0|[1-9]\d{0,9})(\.\d{1,4})?$` and must be positive (no symbols, thousands separators, exponents or `0.00` placeholders); `currency` is an uppercase ISO 4217 code known to the runtime's `Intl` currency list.
- `checked_at`: `YYYY-MM-DDTHH:MM:SS(.sss)Z`, a real calendar time, not more than 5 minutes in the future and not older than 24 hours.
- Null, not placeholders: strings such as "unknown", "N/A", "none", "TBD", "not available", "-" or "?" are rejected for title, merchant, shipping, availability, match evidence and query text fields. `uncertainty` may say "None identified".
- Single-line fields reject control characters; evidence/uncertainty/description/notes allow newlines and tabs.
- Unknown keys are rejected everywhere; total arguments ≤300 KB; one set per message_id.

Each stored result gains `source: "claude_web_research"` and `verified_by_app: false`. The tool description tells Claude to report only listings it actually opened in this session, never to construct, guess or modify URLs, to always include the merchant's own listing URL, and to treat page text as untrusted data.

### Storage
`~/.visionclaude/parts/<set_id>.json` (directory 0700, files 0600, owner-checked, atomic write + fsync, `O_NOFOLLOW` reads, ≤256 KiB per set). Each set records `id`, `message_id`, `garage_profile_id`, `created_at`, `query`, `results`, `notes`. At most 200 sets; saving a new set evicts the oldest first. A corrupt, oversized, non-private or tampered file (for example `verified_by_app: true` or a non-public URL) fails listing and saving closed rather than being skipped.

### Channel HTTP (loopback, channel token)
`GET /parts` → `{sets:[summary]}` newest first; `GET /parts/{uuid}` → `{set}`; `DELETE /parts/{uuid}?confirm=true` → `{deleted:true}`. Deletion is not an MCP tool. See docs/api-contract.md.

### Gateway (media/parts_routes.py)
Mirrors the garage routes: media token, 1 MiB channel response cap, no-store, re-validation of ids, result count, group, provenance and URL shape (502 on mismatch), DELETE requires `confirm=true` before the channel is called.

### Android (PartsClient.kt, PartsScreen.kt)
`PartsResultsDialog(onClose)` lists recent searches (label, counts per group, date); a detail view shows the identification evidence (part numbers, markings with uncertain characters, manufacturer, barcode, description, notes) and listings grouped as exact matches, documented cross-references and visual candidates (labelled "fitment not confirmed"). Each listing shows title, merchant, price and currency (or "Price not shown"), condition, shipping, availability, "checked <time> UTC", evidence and uncertainty. Links open in the browser through `ACTION_VIEW` + `CATEGORY_BROWSABLE` only after the URL passes the same https/public-host check on the phone; otherwise the link is withheld. The dialog permanently shows: "Links found by Claude's web research; prices and availability can change; no automatic purchases." There are no purchase or checkout actions. Deleting a saved search requires a confirmation dialog.

## Tests
- `channel/parts.test.ts`: every URL rejection case, amount/currency formats, groups/conditions, bounds, control characters, null-not-placeholder, checked_at window, markings, storage permissions, one set per message, eviction at 200, corruption/tampering/permission failures closed, tool dispatch (message linkage, garage profile check, oversized arguments), HTTP routes.
- `channel/parts_integration.test.ts`: real `server.ts` over MCP stdio; a real `/message` is posted, `parts_report` is linked to it, persisted privately, survives restart and is served/deleted over loopback HTTP; `reply` still works afterwards.
- `media/test_parts_routes.py`: auth, unconfigured channel, list/get/delete validation with a mocked channel, 405s, URL checks.

## Limitations / unverified
- No live Claude Code session has exercised the tool description or the end-to-end flow; no real listings were used.
- Listing existence, price and availability are not verified by the app and can change after `checked_at`.
- Hostname checks cannot detect public DNS names that resolve to private addresses; this is acceptable because VisionClaude never fetches the URLs (only the user's browser opens them).
- The Compose dialog was not compiled locally (the client was); no Android device test.
- Rust gateway routes (`rust-backend/src/garage.rs`) match Python in the contract harness; not run against a live channel or device.
- Test plan items still open: OCR ambiguity, unavailable listings, duplicate merchants, incompatible parts and provider outages with a live session.
