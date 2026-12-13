"""Document library scenarios for the cross-backend contract harness.

HTTP scenarios run on a fresh media directory with fixed document
directories (meta.json, status.json, original.pdf with fixed modification
times, and a text.sqlite FTS5 index built here with the worker's schema), so
both backends see identical input. Flows upload real PDFs and wait for the
extraction worker (media/documents_worker.py, which both backends start as a
child process), then search, read, render and delete; generated identifiers
and timestamps are masked.

Needs pypdf, pypdfium2 and Pillow in the interpreter given by --python-exe
(media/requirements.txt), because both backends run the Python worker with it.
"""

from __future__ import annotations

import http.client
import io
import json
import os
import re
import sqlite3
import subprocess
import threading
import time
from pathlib import Path

DOC = "e0000000-0000-4000-8000-000000000001"
DOC2 = "e0000000-0000-4000-8000-000000000002"
DOC3 = "e0000000-0000-4000-8000-000000000003"
DOC4 = "e0000000-0000-4000-8000-000000000004"
MISSING = "e0000000-0000-4000-8000-000000000009"
PROFILE = "f0000000-0000-4000-8000-000000000001"
T0 = 1_765_000_000
UUID_RE = re.compile(r"^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")
UUID_ANY = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
TIME_RE = re.compile(r"^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ$")
FIXED = {DOC, DOC2, DOC3, DOC4, MISSING, PROFILE}
PYTHON_EXE = "python3"  # set by run_contract.main (the interpreter with media/requirements.txt)

PROFILES = {
    "documents": {"env": {"VISIONCLAUDE_DOCUMENTS_RESERVE_BYTES": "0"}},
    "documents-quota": {"env": {"VISIONCLAUDE_DOCUMENTS_RESERVE_BYTES": "0",
                                "VISIONCLAUDE_DOCUMENTS_QUOTA_BYTES": "1048576"}},
    "documents-bad-env": {"env": {"VISIONCLAUDE_DOCUMENTS_QUOTA_BYTES": "12"}},
    "documents-reserve": {"env": {"VISIONCLAUDE_DOCUMENTS_RESERVE_BYTES": "1125899906842624"}},
    "documents-short-token": {"channel_token": "short"},
}


def make_pdf(pages, size=(612, 792)) -> bytes:
    """Tiny hand-written PDF (as media/test_documents.py). Each item is page text or None."""
    objects = [b"<< /Type /Catalog /Pages 2 0 R >>", None,
               b"<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica >>"]
    kids = []
    for text in pages:
        content = b""
        if text is not None:
            escaped = text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)").encode("latin-1")
            content = b"BT /F1 12 Tf 72 720 Td (" + escaped + b") Tj ET"
        objects.append(b"<< /Length " + str(len(content)).encode() + b" >>\nstream\n" + content + b"\nendstream")
        stream_number = len(objects)
        objects.append(("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 %d %d] /Resources << /Font << /F1 3 0 R >> >> "
                        "/Contents %d 0 R >>" % (size[0], size[1], stream_number)).encode())
        kids.append(len(objects))
    objects[1] = ("<< /Type /Pages /Kids [%s] /Count %d >>" % (" ".join("%d 0 R" % k for k in kids),
                                                               len(kids))).encode()
    out = io.BytesIO()
    out.write(b"%PDF-1.4\n")
    offsets = []
    for number, body in enumerate(objects, 1):
        offsets.append(out.tell())
        out.write(b"%d 0 obj\n" % number + body + b"\nendobj\n")
    xref = out.tell()
    out.write(b"xref\n0 %d\n0000000000 65535 f \n" % (len(objects) + 1))
    for offset in offsets:
        out.write(b"%010d 00000 n \n" % offset)
    out.write(b"trailer\n<< /Size %d /Root 1 0 R >>\nstartxref\n%d\n%%%%EOF\n" % (len(objects) + 1, xref))
    return out.getvalue()


def encrypted_pdf() -> bytes:
    """An RC4 PDF with an empty user password, written by pypdf in the backends' interpreter."""
    script = ("import io, sys, pypdf\n"
              "reader = pypdf.PdfReader(io.BytesIO(sys.stdin.buffer.read()))\n"
              "writer = pypdf.PdfWriter()\n"
              "[writer.add_page(p) for p in reader.pages]\n"
              "writer.encrypt('', 'owner', algorithm='RC4-128')\n"
              "out = io.BytesIO()\n"
              "writer.write(out)\n"
              "sys.stdout.buffer.write(out.getvalue())\n")
    return subprocess.run([PYTHON_EXE, "-I", "-c", script], input=make_pdf(["Secret wiring diagram"]),
                          capture_output=True, check=True, timeout=60).stdout


PAGES = ["Introduction to the hydraulic pump", None,
         "Tighten flange bolts M10 to 45 Nm in a cross pattern", "Wiring: circuit 31 ground brown wire, flange"]


# ---------------------------------------------------------------------------
# Fixtures
# ---------------------------------------------------------------------------

def meta(identifier, created="2026-12-13T10:00:00Z", **overrides) -> dict:
    data = {"version": 1, "id": identifier, "title": "Service manual", "revision": "Rev C", "language": "de-DE",
            "garage_profile_id": PROFILE, "bytes": 100, "sha256": "0" * 64, "created_at": created,
            "translations": []}
    data.update(overrides)
    return data


def build_index(directory: Path, pages) -> None:
    connection = sqlite3.connect(directory / "text.sqlite")
    connection.execute("CREATE TABLE pages(page INTEGER PRIMARY KEY, chars INTEGER NOT NULL, "
                       "needs_ocr INTEGER NOT NULL, truncated INTEGER NOT NULL, text TEXT NOT NULL)")
    connection.execute("CREATE VIRTUAL TABLE pages_fts USING fts5(text, content='pages', "
                       "content_rowid='page', tokenize='unicode61 remove_diacritics 2')")
    for number, text in enumerate(pages, 1):
        text = text or ""
        connection.execute("INSERT INTO pages VALUES (?, ?, ?, ?, ?)",
                           (number, len(text), int(len(text.strip()) < 16), int(number == 4), text))
        connection.execute("INSERT INTO pages_fts(rowid, text) VALUES (?, ?)", (number, text))
    connection.commit()
    connection.close()
    os.utime(directory / "text.sqlite", (T0, T0))


def document(media: Path, identifier: str, *, meta_data=None, status=None, pdf: bytes | None = None,
             index=None, name=None) -> Path:
    directory = media / "documents" / (name or identifier)
    directory.mkdir(parents=True, exist_ok=True)
    (directory / "meta.json").write_text(json.dumps(meta(identifier) if meta_data is None else meta_data))
    if status is not None:
        (directory / "status.json").write_text(status if isinstance(status, str) else json.dumps(status))
    if pdf is not None:
        (directory / "original.pdf").write_bytes(pdf)
        os.utime(directory / "original.pdf", (T0, T0))
    if index is not None:
        build_index(directory, index)
    return directory


def ready(pages_total=4, **extra) -> dict:
    return dict({"status": "ready", "reason": None, "pages_total": pages_total, "pages_done": pages_total,
                 "pages_needing_ocr": 1, "attempts": 1, "updated_at": "2026-12-13T10:00:01Z"}, **extra)


def library(media: Path) -> None:
    """A ready manual with an index, a second ready one, a failed one, a non-string created_at and
    several invalid entries that every listing must skip."""
    document(media, DOC, status=ready(), pdf=make_pdf(PAGES), index=PAGES)
    document(media, DOC2, meta_data=meta(DOC2, "2026-12-14T00:00:00Z", garage_profile_id=None, revision=None,
                                          title="Wiring diagrams", language=None),
             status=ready(2), pdf=make_pdf(["Ground strap flange", "Fuse box"]),
             index=["Ground strap flange", "Fuse box"])
    document(media, DOC3, meta_data=meta(DOC3, 5, version=True), status={"status": "weird", "pages_total": 10 ** 7},
             pdf=b"%PDF-1.4 broken")
    document(media, DOC4, meta_data=meta(DOC4, "2026-12-12T00:00:00Z"),
             status={"status": "failed", "reason": "encrypted", "pages_total": None, "pages_done": 0})
    # Invalid entries.
    document(media, "x", meta_data=meta(MISSING), status=ready(), name="e0000000-0000-4000-8000-000000000005")
    document(media, "y", meta_data=meta("E0000000-0000-4000-8000-000000000006"), status=ready(),
             name="E0000000-0000-4000-8000-000000000006")
    document(media, "z", meta_data=meta("e0000000-0000-4000-8000-000000000007", version=2), status=ready(),
             name="e0000000-0000-4000-8000-000000000007")
    document(media, "w", meta_data=meta("e0000000-0000-4000-8000-000000000008"), status="[]",
             name="e0000000-0000-4000-8000-000000000008")
    outside = media / "outside"
    outside.mkdir(exist_ok=True)
    (outside / "meta.json").write_text(json.dumps(meta("e0000000-0000-4000-8000-00000000000a")))
    os.symlink(outside, media / "documents" / "e0000000-0000-4000-8000-00000000000a")
    for path in (media / "documents").rglob("*.json"):
        os.utime(path, (T0, T0))


def listing(media: Path) -> list[str]:
    root = media / "documents"
    if not root.exists():
        return []
    return sorted(str(p.relative_to(root)) + ("/" if p.is_dir() else f" {p.stat().st_mode & 0o777:o}")
                  for p in root.rglob("*"))


# ---------------------------------------------------------------------------
# Observation helpers
# ---------------------------------------------------------------------------

def mask(value, mapping=None):
    """Generated UUIDs become <id1>, <id2>... by first appearance; times become <time>."""
    mapping = {} if mapping is None else mapping
    if isinstance(value, str):
        if UUID_RE.match(value) and value not in FIXED:
            mapping.setdefault(value, f"<id{len(mapping) + 1}>")
            return mapping[value]
        if TIME_RE.match(value):
            return "<time>"
        for generated, placeholder in mapping.items():
            value = value.replace(generated, placeholder)
        return value
    if isinstance(value, list):
        return [mask(v, mapping) for v in value]
    if isinstance(value, dict):
        return {k: mask(v, mapping) for k, v in value.items()}
    return value


def jpeg_dims(data: bytes):
    i = 2
    while i + 4 <= len(data) and data[i] == 0xFF:
        marker = data[i + 1]
        length = int.from_bytes(data[i + 2:i + 4], "big")
        if 0xC0 <= marker <= 0xCF and marker not in (0xC4, 0xC8, 0xCC):
            return [int.from_bytes(data[i + 7:i + 9], "big"), int.from_bytes(data[i + 5:i + 7], "big")]
        i += 2 + length
    return None


def summarize(status, headers, data, kind="json"):
    result = {"status": status, "content_type": headers.get("content-type", "").split(";")[0].strip(),
              "cache_control": headers.get("cache-control")}
    if kind == "jpeg" and status == 200:
        result["jpeg"] = jpeg_dims(data)
        result["max_1mib"] = len(data) <= 1048576
    elif kind == "bytes" and status == 200:
        result["length"] = len(data)
    else:
        try:
            result["body"] = json.loads(data) if data else None
        except ValueError:
            result["body"] = {"non_json": data[:200].decode("latin-1")}
    return result


def channel_headers(token):
    return {"Authorization": "Bearer " + token}


# ---------------------------------------------------------------------------
# Scenarios
# ---------------------------------------------------------------------------

def build(scenario, flow, media_auth, channel_token) -> list[dict]:
    S = []
    channel = channel_headers(channel_token)
    pdf = make_pdf(["Torque the head bolts to 45 Nm"])
    pdf_type = {"Content-Type": "application/pdf"}

    def doc(name, method, path, expect, *, profile="documents", internal=False, headers=None, auth=True, **kw):
        merged = dict(channel if internal else {})
        merged.update(headers or {})
        S.append(scenario("documents " + name, method, path, expect, profile=profile, headers=merged,
                          auth=auth and not internal, **kw))

    def masked(obs):
        obs = mask(obs)
        body = obs.get("body")
        # The extractor may already have picked the upload up when the response is built.
        if isinstance(body, dict) and body.get("status") in ("queued", "extracting"):
            body["status"] = "<pending>"
        return obs

    def settled(media):
        """Files of the accepted upload, after its extraction finished (so the next scenario starts
        with an idle extractor)."""
        deadline = time.monotonic() + 60
        while time.monotonic() < deadline:
            states = [json.loads(p.read_text()).get("status") for p in (media / "documents").glob("*/status.json")
                      if p.stat().st_size]
            if states and all(state in ("ready", "failed") for state in states):
                break
            time.sleep(0.1)
        return [UUID_ANY.sub("<id>", line) for line in listing(media)
                if not line.endswith((".tmp 600", ".json-journal 644")) and "status.json" not in line
                and "text.sqlite" not in line]

    # Authentication: media token on Android routes, channel token on internal routes.
    android = [("POST", "/documents?title=x"), ("GET", "/documents"), ("GET", f"/documents/{DOC}"),
               ("GET", f"/documents/{DOC}/original"), ("DELETE", f"/documents/{DOC}?confirm=true")]
    for method, path in android:
        body = pdf if method == "POST" else b""
        doc(f"auth missing {method} {path}", method, path, 401, auth=False, headers=pdf_type, body=body)
        doc(f"auth channel token {method} {path}", method, path, 401, auth=False,
            headers=dict(channel, **pdf_type), body=body)
    internal = ["/internal/documents", "/internal/documents/search?query=x",
                f"/internal/documents/{DOC}/pages?start=1&end=1", f"/internal/documents/{DOC}/pages/1/image"]
    for path in internal:
        doc(f"internal auth missing {path}", "GET", path, 401, auth=False)
        doc(f"internal media token {path}", "GET", path, 401, auth=False, headers=media_auth)
        doc(f"internal short channel token {path}", "GET", path, 503, profile="documents-short-token",
            internal=True)
        for header in ("Forwarded", "X-Forwarded-For", "X-Real-IP", "X-Forwarded-Host"):
            doc(f"internal proxy header {header} {path}", "GET", path, 403, internal=True,
                headers={header: "203.0.113.5"})
    doc("internal auth before validation", "GET", "/internal/documents/search?limit=x", 401, auth=False)
    doc("auth before uuid", "GET", "/documents/nope", 401, auth=False)

    # Upload validation (content type, metadata, magic bytes, size, limits).
    for label, ctype in [("missing", None), ("jpeg", "image/jpeg"), ("pdfx", "application/pdfx")]:
        doc(f"upload content-type {label}", "POST", "/documents?title=x", 415,
            headers={"Content-Type": ctype} if ctype else {}, body=pdf)
    for label, query in [("missing title", ""), ("blank title", "?title=%20%0A"), ("control title", "?title=a%00b"),
                         ("long title", "?title=" + "a" * 201), ("long revision", "?title=x&revision=" + "r" * 65),
                         ("control revision", "?title=x&revision=a%7fb"), ("language", "?title=x&language=english!"),
                         ("long language", "?title=x&language=de-DE-a-b-c-d-e-f"),
                         ("garage id", "?title=x&garage_profile_id=nope"),
                         ("uppercase garage id", "?title=x&garage_profile_id=" + PROFILE.upper())]:
        doc(f"upload invalid {label}", "POST", "/documents" + query, 422, headers=pdf_type, body=pdf,
            after=listing)
    for label, body in [("wrong magic", b"%PDX-1.4 nope"), ("short", b"%PD"), ("empty", b"")]:
        doc(f"upload not a pdf {label}", "POST", "/documents?title=x", 415, headers=pdf_type, body=body,
            after=listing)
    doc("upload declared too large", "POST", "/documents?title=x", 413,
        headers=dict(pdf_type, **{"Content-Length": str(200 * 1024 * 1024 + 1)}), body=b"%PDF-")
    doc("upload over quota", "POST", "/documents?title=x", 507, profile="documents-quota", headers=pdf_type,
        body=b"%PDF-" + b"x" * 1048576, after=listing)
    doc("upload exactly at quota", "POST", "/documents?title=x", 201, profile="documents-quota",
        headers=pdf_type, body=b"%PDF-" + b"x" * 1048571, normalize=masked, after=settled)
    doc("upload invalid quota variable", "POST", "/documents?title=x", 503, profile="documents-bad-env",
        headers=pdf_type, body=pdf)
    doc("list invalid quota variable", "GET", "/documents", 503, profile="documents-bad-env")
    doc("upload disk reserve", "POST", "/documents?title=x", 507, profile="documents-reserve",
        headers=pdf_type, body=pdf, after=listing)
    doc("upload accepted", "POST", f"/documents?title=%20Engine%20manual%20&language=de-DE&revision=Rev%20C"
        f"&garage_profile_id={PROFILE}&title=Last%20title", 201,
        headers={"Content-Type": " Application/PDF ; q=1"}, body=pdf, normalize=masked, after=settled)
    doc("upload too many active jobs", "POST", "/documents?title=x", 429, headers=pdf_type, body=pdf,
        setup=lambda m: [document(m, f"e0000000-0000-4000-8000-1000000000{i:02d}",
                                  meta_data=meta(f"e0000000-0000-4000-8000-1000000000{i:02d}"),
                                  status={"status": "extracting", "attempts": 0}) for i in range(20)])

    # Listing and metadata.
    doc("list empty", "GET", "/documents", 200)
    doc("list library", "GET", "/documents", 200, setup=library)
    doc("list by garage profile", "GET", f"/documents?garage_profile_id={PROFILE.upper()}", 200, setup=library)
    doc("list invalid garage profile", "GET", "/documents?garage_profile_id=nope", 422)
    doc("list empty garage profile", "GET", "/documents?garage_profile_id=", 422)
    for identifier in (DOC, DOC2, DOC3, DOC4):
        doc(f"get {identifier}", "GET", f"/documents/{identifier}", 200, setup=library)
    for label, identifier, expect in [("missing", MISSING, 404), ("invalid", "nope", 422),
                                      ("wrong id inside", "e0000000-0000-4000-8000-000000000005", 404),
                                      ("version 2", "e0000000-0000-4000-8000-000000000007", 404),
                                      ("status list", "e0000000-0000-4000-8000-000000000008", 404),
                                      ("symlink", "e0000000-0000-4000-8000-00000000000a", 404),
                                      ("encoded traversal", "..%2F..%2Fetc", 404)]:
        doc(f"get {label}", "GET", f"/documents/{identifier}", expect, setup=library)
    doc("get uppercase path", "GET", f"/documents/{DOC.upper()}", 200, setup=library)
    doc("unknown route", "GET", f"/documents/{DOC}/nope", 404)
    for method, path in [("PUT", "/documents"), ("HEAD", "/documents"), ("POST", f"/documents/{DOC}"),
                         ("HEAD", f"/documents/{DOC}/original"), ("POST", "/internal/documents"),
                         ("DELETE", f"/internal/documents/{DOC}/pages?start=1&end=1")]:
        doc(f"method {method} {path}", method, path, 405, internal=path.startswith("/internal"))
    doc("trailing slash redirect", "GET", "/documents/", 307, compare_headers=("location",))

    # Original download.
    headers = ("content-length", "etag", "last-modified", "accept-ranges", "content-range")
    doc("original", "GET", f"/documents/{DOC}/original", 200, setup=library, body_kind="bytes",
        compare_headers=headers)
    doc("original range", "GET", f"/documents/{DOC}/original", 206, setup=library, body_kind="bytes",
        headers={"Range": "bytes=0-3"}, compare_headers=headers)
    doc("original unsatisfiable range", "GET", f"/documents/{DOC}/original", 416, setup=library,
        body_kind="bytes", headers={"Range": "bytes=999999-"}, compare_headers=headers)
    doc("original missing file", "GET", f"/documents/{DOC4}/original", 404, setup=library)
    doc("original invalid document", "GET", "/documents/e0000000-0000-4000-8000-000000000007/original", 404,
        setup=library)

    # Delete.
    doc("delete unconfirmed", "DELETE", f"/documents/{DOC}", 422, setup=library, after=listing)
    doc("delete confirm false", "DELETE", f"/documents/{DOC}?confirm=no", 422, setup=library)
    doc("delete invalid uuid and confirm", "DELETE", "/documents/nope?confirm=maybe", 422)
    doc("delete confirmed", "DELETE", f"/documents/{DOC}?confirm=true", 200, setup=library, after=listing)
    doc("delete missing", "DELETE", f"/documents/{MISSING}?confirm=true", 404, setup=library)
    doc("delete symlink", "DELETE", "/documents/e0000000-0000-4000-8000-00000000000a?confirm=1", 404,
        setup=library, after=lambda m: (m / "outside" / "meta.json").exists())

    # Internal list, search, pages, images.
    doc("internal list", "GET", "/internal/documents", 200, internal=True, setup=library)
    doc("internal list by garage", "GET", f"/internal/documents?garage_profile_id={PROFILE}", 200,
        internal=True, setup=library)
    doc("internal list invalid garage", "GET", "/internal/documents?garage_profile_id=x", 422, internal=True)
    for label, query in [("terms", "query=flange%2045"), ("one term all documents", "query=flange"),
                         ("scoped", f"query=flange&document_id={DOC}"), ("limit 1", "query=flange&limit=1"),
                         ("fts syntax is literal", "query=pump%22%20OR%20%22x%20NEAR("),
                         ("no match", "query=zzz"), ("diacritics", "query=fl%C3%A4nge"),
                         ("repeated query keeps last", "query=zzz&query=brown"),
                         ("many terms", "query=" + "+".join(["flange"] * 25)),
                         ("200 chars", "query=" + "a" * 200)]:
        doc(f"internal search {label}", "GET", "/internal/documents/search?" + query, 200, internal=True,
            setup=library)
    for label, query, expect in [("missing query", "", 422), ("blank", "query=%20%1c", 422),
                                 ("control", "query=a%00b", 422), ("too long", "query=" + "a" * 201, 422),
                                 ("limit 0", "query=x&limit=0", 422), ("limit 21", "query=x&limit=21", 422),
                                 ("limit text", "query=x&limit=ten", 422),
                                 ("bad document id", "query=x&document_id=nope&limit=x", 422),
                                 ("missing document", f"query=x&document_id={MISSING}", 404),
                                 ("failed document", f"query=x&document_id={DOC4}", 200)]:
        doc(f"internal search {label}", "GET", "/internal/documents/search?" + query, expect, internal=True,
            setup=library)
    pages = f"/internal/documents/{DOC}/pages"
    for label, query, expect in [("all", "start=1&end=4", 200), ("one", "start=2&end=2", 200),
                                 ("past end", "start=4&end=8", 200), ("span 6", "start=1&end=6", 422),
                                 ("zero", "start=0&end=1", 422), ("reversed", "start=3&end=2", 422),
                                 ("outside", "start=5&end=5", 422), ("missing", "", 422),
                                 ("text", "start=a&end=1.0", 422)]:
        doc(f"internal pages {label}", "GET", f"{pages}?{query}", expect, internal=True, setup=library)
    doc("internal pages invalid uuid and range", "GET", "/internal/documents/nope/pages?end=x", 422,
        internal=True)
    doc("internal pages not extracted", "GET", f"/internal/documents/{DOC3}/pages?start=1&end=1", 409,
        internal=True, setup=library)
    doc("internal pages missing document", "GET", f"/internal/documents/{MISSING}/pages?start=1&end=1", 404,
        internal=True, setup=library)
    image = f"/internal/documents/{DOC}/pages"
    for label, path, expect in [("default edge", "/1/image", 200), ("edge 300", "/3/image?max_edge=300", 200),
                                ("edge 256", "/1/image?max_edge=256", 200), ("page outside", "/5/image", 422),
                                ("page 0", "/0/image", 422), ("page 5001", "/5001/image", 422),
                                ("edge 255", "/1/image?max_edge=255", 422), ("edge 2001", "/1/image?max_edge=2001", 422),
                                ("page text", "/one/image?max_edge=x", 422)]:
        doc(f"internal image {label}", "GET", image + path, expect, internal=True, setup=library,
            body_kind="jpeg" if expect == 200 else "json")
    doc("internal image failed document", "GET", f"/internal/documents/{DOC4}/pages/1/image", 409,
        internal=True, setup=library)
    doc("internal image unknown status", "GET", f"/internal/documents/{DOC3}/pages/1/image", 409,
        internal=True, setup=library)
    doc("internal image unrenderable", "GET", f"/internal/documents/{DOC2}/pages/1/image", 422, internal=True,
        setup=lambda m: (library(m), (m / "documents" / DOC2 / "original.pdf").write_bytes(b"%PDF-1.4 junk")))

    # Flows: real extraction by the worker.
    S.append(flow("documents flow upload extract search read render delete",
                  lambda ctx: library_flow(ctx, channel), profile="documents"))
    S.append(flow("documents flow encrypted and malformed", failure_flow, profile="documents"))
    S.append(flow("documents flow second upload while one streams", concurrent_upload_flow, profile="documents"))
    S.append(flow("documents flow non-loopback peer", lambda ctx: peer_flow(ctx, channel), profile="documents"))
    return S


def upload(ctx, data, query="title=Service%20manual"):
    return ctx.request("POST", "/documents?" + query, {"Content-Type": "application/pdf"}, data)


def wait_document(ctx, identifier, timeout=60.0) -> dict:
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        status, _, data = ctx.request("GET", f"/documents/{identifier}")
        body = json.loads(data)
        if status != 200 or body.get("status") in ("ready", "failed"):
            return body
        time.sleep(0.1)
    return {"timeout": True}


def library_flow(ctx, channel) -> dict:
    mapping = {}
    obs = {}
    status, headers, data = upload(ctx, make_pdf(PAGES), "title=Pump%20manual&revision=2024-03")
    obs["upload"] = summarize(status, headers, data)
    if obs["upload"]["body"].get("status") in ("queued", "extracting"):
        obs["upload"]["body"]["status"] = "<pending>"  # the extractor may already have started
    identifier = json.loads(data)["id"]
    obs["ready"] = wait_document(ctx, identifier)
    obs["list"] = summarize(*ctx.request("GET", "/documents"))
    for label, path, kind in [("search", "/internal/documents/search?query=flange%2045", "json"),
                              ("scoped", f"/internal/documents/search?query=brown&document_id={identifier}", "json"),
                              ("pages", f"/internal/documents/{identifier}/pages?start=1&end=4", "json"),
                              ("image", f"/internal/documents/{identifier}/pages/3/image?max_edge=400", "jpeg"),
                              ("internal list", "/internal/documents", "json")]:
        obs[label] = summarize(*ctx.request("GET", path, channel, auth=False), kind=kind)
    obs["original"] = summarize(*ctx.request("GET", f"/documents/{identifier}/original"), kind="bytes")
    obs["delete"] = summarize(*ctx.request("DELETE", f"/documents/{identifier}?confirm=true"))
    obs["after"] = listing(ctx.media)
    return mask(obs, mapping)


def failure_flow(ctx) -> dict:
    obs = {}
    for label, data in [("encrypted", encrypted_pdf()), ("malformed", b"%PDF-1.4\n" + bytes(range(256)) * 16)]:
        status, _, body = upload(ctx, data)
        identifier = json.loads(body)["id"]
        document = wait_document(ctx, identifier)
        obs[label] = {"upload": status, "status": document.get("status"), "reason": document.get("reason")}
    return obs


def concurrent_upload_flow(ctx) -> dict:
    """A second upload while the first is still streaming gets 429; the first then completes."""
    connection = http.client.HTTPConnection("127.0.0.1", ctx.port, timeout=30)
    body = make_pdf(["slow upload"])
    connection.putrequest("POST", "/documents?title=slow")
    for name, value in dict(ctx.auth, **{"Content-Type": "application/pdf",
                                         "Content-Length": str(len(body))}).items():
        connection.putheader(name, value)
    connection.endheaders()
    connection.send(body[:10])
    time.sleep(0.5)
    second = upload(ctx, make_pdf(["second"]))
    connection.send(body[10:])
    first = connection.getresponse()
    first_body = json.loads(first.read())
    connection.close()
    result = {"second": summarize(*second), "first": first.status, "first_bytes": first_body.get("bytes")}
    wait_document(ctx, first_body["id"])
    return result


def peer_flow(ctx, channel) -> dict:
    """A request from 127.0.0.2 (loopback, but not 127.0.0.1) is refused."""
    connection = http.client.HTTPConnection("127.0.0.1", ctx.port, timeout=30, source_address=("127.0.0.2", 0))
    try:
        connection.request("GET", "/internal/documents", headers=channel)
        response = connection.getresponse()
        return {"status": response.status, "body": json.loads(response.read())}
    except OSError as exc:
        return {"skipped": f"cannot bind 127.0.0.2: {exc}"}
    finally:
        connection.close()


# ---------------------------------------------------------------------------
# Cross-backend storage compatibility
# ---------------------------------------------------------------------------

def compatibility(make_ctx, channel_token) -> list[tuple[str, list[str], dict]]:
    """Python uploads and extracts; Rust (started without a worker) lists, searches, reads and
    deletes. Then Rust uploads; Python extracts it and reads it back."""
    results = []
    with make_ctx() as (python, rust):
        problems = []
        status, _, data = upload(python, make_pdf(PAGES), "title=Shared&language=en")
        identifier = json.loads(data)["id"]
        document = wait_document(python, identifier)
        obs = {"python_upload": status, "python_status": document.get("status")}
        status, _, data = rust.request("GET", f"/documents/{identifier}")
        obs["rust_get"] = status
        if status != 200 or json.loads(data) != document:
            problems.append("Rust metadata differs from Python's")
        channel = channel_headers(channel_token)
        status, _, data = rust.request("GET", "/internal/documents/search?query=flange", channel, auth=False)
        python_search = python.request("GET", "/internal/documents/search?query=flange", channel, auth=False)[2]
        if status != 200 or json.loads(data) != json.loads(python_search):
            problems.append("Rust search differs from Python's")
        status, _, data = rust.request("GET", f"/documents/{identifier}/original")
        if status != 200 or data != make_pdf(PAGES):
            problems.append("Rust original download")
        status, _, _ = rust.request("DELETE", f"/documents/{identifier}?confirm=true")
        obs["rust_delete"] = status
        if status != 200 or python.request("GET", f"/documents/{identifier}")[0] != 404:
            problems.append("Rust delete not seen by Python")
        results.append(("documents compat python uploads, rust reads", problems, mask(obs)))

        problems = []
        status, _, data = upload(rust, make_pdf(["Rust upload torque 12 Nm"]), "title=From%20Rust")
        identifier = json.loads(data)["id"]
        python.request("GET", "/documents")  # wakes Python's extractor
        document = wait_document(python, identifier)
        obs = {"rust_upload": status, "python_status": document.get("status"), "pages": document.get("pages_total")}
        if document.get("status") != "ready" or document.get("title") != "From Rust":
            problems.append(f"Python did not extract the Rust upload: {document}")
        meta_text = (python.media / "documents" / identifier / "meta.json").read_text()
        if not meta_text.startswith('{"version": 1, "id": "'):
            problems.append("meta.json layout differs from Python's json.dumps")
        status, _, data = python.request("GET", "/internal/documents/search?query=torque", channel, auth=False)
        if status != 200 or [r["id"] for r in json.loads(data)["results"]] != [identifier]:
            problems.append("Python search does not find the Rust upload")
        python.request("DELETE", f"/documents/{identifier}?confirm=true")
        results.append(("documents compat rust uploads, python extracts", problems, mask(obs)))
    return results
