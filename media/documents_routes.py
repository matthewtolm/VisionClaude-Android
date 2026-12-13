"""Document library (PDF manuals) for Phases 11, 13 and 15.

Android-facing routes (media token): upload, list, metadata/status, original download, confirmed delete.
Channel-facing routes under /internal/documents (channel token, loopback peer, no proxy headers):
list, search, page text and lazily rendered page images for the Claude MCP tools.

PDFs are untrusted. All parsing and rendering happens in documents_worker.py child processes with
resource limits; the gateway itself only streams bytes, reads JSON/SQLite written by the worker and
enforces bounds. Originals are never modified.
"""
import asyncio
import hashlib
import json
import os
import re
import secrets
import shutil
import sqlite3
import subprocess
import sys
import threading
import time
import uuid
from pathlib import Path

from fastapi import APIRouter, Depends, HTTPException, Request
from fastapi.responses import FileResponse, JSONResponse, Response

router = APIRouter()

MAX_UPLOAD_BYTES = 200 * 1024 * 1024
MAX_DOCUMENTS = 1000
MAX_ACTIVE_JOBS = 20  # queued + extracting documents; the on-disk extraction queue is bounded by this
DEFAULT_QUOTA_BYTES = 10 * 1024 ** 3
DEFAULT_RESERVE_BYTES = 1024 ** 3
WORKER = Path(__file__).resolve().with_name("documents_worker.py")
STATUSES = ("queued", "extracting", "ready", "failed")
LANGUAGE = re.compile(r"[A-Za-z]{2,3}(-[A-Za-z0-9]{1,8}){0,6}")
CONTROL = re.compile(r"[\x00-\x1f\x7f]")
MAX_ATTEMPTS = 3
MAX_SEARCH_LIMIT = 20
MAX_READ_SPAN = 5
RENDER_DEFAULT_EDGE = 1600
upload_lock = asyncio.Lock()
storage_lock = threading.Lock()
render_slots = threading.BoundedSemaphore(2)


def respond(data, status=200):
    return JSONResponse(data, status_code=status, headers={"Cache-Control": "no-store"})


def auth(request: Request):
    token = os.environ.get("MEDIA_TOKEN", "")
    if len(token) < 32:
        raise HTTPException(503, "Media token not configured")
    if not secrets.compare_digest(request.headers.get("authorization", "").encode(), ("Bearer " + token).encode()):
        raise HTTPException(401, "Unauthorized")


def channel_auth(request: Request):
    """Internal routes for the MCP channel on the same host. Never for Android or the public edge."""
    token = os.environ.get("VISIONCLAUDE_CHANNEL_TOKEN", "")
    if len(token) < 32:
        raise HTTPException(503, "Channel token not configured")
    if not secrets.compare_digest(request.headers.get("authorization", "").encode(), ("Bearer " + token).encode()):
        raise HTTPException(401, "Unauthorized")
    host = request.client.host if request.client else ""
    if host not in ("127.0.0.1", "::1"):
        raise HTTPException(403, "Loopback only")
    # A reverse proxy normally adds these; the channel never does. Refuse proxied internal calls.
    for header in ("forwarded", "x-forwarded-for", "x-real-ip", "x-forwarded-host"):
        if header in request.headers:
            raise HTTPException(403, "Loopback only")


def env_int(name, default, low, high):
    raw = os.environ.get(name)
    if raw is None:
        return default
    if not (raw.isascii() and raw.isdigit()) or not low <= int(raw) <= high:
        raise HTTPException(503, "Invalid " + name)
    return int(raw)


def quota_bytes():
    return env_int("VISIONCLAUDE_DOCUMENTS_QUOTA_BYTES", DEFAULT_QUOTA_BYTES, 1024 ** 2, 1024 ** 5)


def reserve_bytes():
    return env_int("VISIONCLAUDE_DOCUMENTS_RESERVE_BYTES", DEFAULT_RESERVE_BYTES, 0, 1024 ** 5)


def root():
    return Path(os.environ.get("MEDIA_DIRECTORY", "media-data")) / "documents"


def ensure_root():
    directory = root()
    directory.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    directory.mkdir(exist_ok=True, mode=0o700)
    if directory.is_symlink() or not directory.is_dir():
        raise HTTPException(503, "Document storage unavailable")
    return directory


def document_dir(identifier):
    """Directory of an existing document, refusing symlinks. identifier is already a parsed UUID."""
    directory = root() / str(uuid.UUID(str(identifier)))
    try:
        if directory.is_symlink() or not directory.is_dir():
            raise HTTPException(404, "Document not found")
    except OSError:
        raise HTTPException(404, "Document not found")
    return directory


def read_json(path, max_bytes=65536):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd, "rb") as handle:
        raw = handle.read(max_bytes + 1)
    if len(raw) > max_bytes:
        raise ValueError("Too large")
    value = json.loads(raw)
    if not isinstance(value, dict):
        raise ValueError("Object expected")
    return value


def write_json_atomic(path, data):
    path = str(path)
    temporary = path + ".tmp"
    try:
        os.unlink(temporary)
    except FileNotFoundError:
        pass
    fd = os.open(temporary, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
    with os.fdopen(fd, "wb") as handle:
        handle.write(json.dumps(data, ensure_ascii=False).encode("utf-8"))
        handle.flush()
        os.fsync(handle.fileno())
    os.replace(temporary, path)


def load_document(directory):
    """Metadata plus extraction status, or None when the directory is not a valid document."""
    try:
        meta = read_json(directory / "meta.json")
        if meta.get("id") != directory.name or meta.get("version") != 1:
            return None
        try:
            status = read_json(directory / "status.json")
        except FileNotFoundError:
            status = {"status": "queued"}
    except (OSError, ValueError):
        return None
    state = status.get("status") if status.get("status") in STATUSES else "failed"
    def count(key):
        value = status.get(key)
        return value if type(value) is int and 0 <= value <= 10 ** 6 else None
    reason = status.get("reason") if isinstance(status.get("reason"), str) else None
    if state == "failed" and reason is None:
        reason = "invalid_status"
    return {
        "id": meta["id"], "title": meta.get("title"), "revision": meta.get("revision"),
        "language": meta.get("language"), "garage_profile_id": meta.get("garage_profile_id"),
        "bytes": meta.get("bytes"), "sha256": meta.get("sha256"), "created_at": meta.get("created_at"),
        "translations": meta.get("translations", []),
        "status": state, "reason": reason if state == "failed" else None,
        "pages_total": count("pages_total"), "pages_done": count("pages_done") or 0,
        "pages_needing_ocr": count("pages_needing_ocr") or 0,
    }


def all_documents():
    directory = root()
    if not directory.is_dir() or directory.is_symlink():
        return []
    results = []
    for entry in directory.iterdir():
        try:
            if str(uuid.UUID(entry.name)) != entry.name or entry.is_symlink() or not entry.is_dir():
                continue
        except (ValueError, OSError):
            continue
        document = load_document(entry)
        if document:
            results.append(document)
    results.sort(key=sort_key, reverse=True)
    return results


def sort_key(document):
    # A non-string created_at (hand-edited or corrupt meta.json) sorts as "" instead of raising
    # TypeError when compared with a string.
    created = document["created_at"]
    return (created if isinstance(created, str) else "", document["id"])


def stored_bytes():
    total = 0
    directory = root()
    if not directory.is_dir():
        return 0
    for path in directory.rglob("*"):
        try:
            if path.is_file() and not path.is_symlink():
                total += path.stat().st_size
        except OSError:
            continue
    return total


# ---------------------------------------------------------------------------------------------
# Extraction dispatcher: one worker thread, one resource-limited child process at a time.
# The queue is the on-disk status of each document (bounded by MAX_ACTIVE_JOBS), so queued and
# interrupted extractions resume after a gateway restart.

class Extractor:
    def __init__(self):
        self.wake = threading.Event()
        self.lock = threading.Lock()
        self.thread = None
        self.current = None  # (document id, Popen)

    def ensure_started(self):
        with self.lock:
            if self.thread is None or not self.thread.is_alive():
                self.thread = threading.Thread(target=self.run, name="document-extractor", daemon=True)
                self.thread.start()
        self.wake.set()

    def next_job(self):
        pending = [d for d in all_documents() if d["status"] in ("queued", "extracting")]
        pending.sort(key=sort_key)
        return pending[0]["id"] if pending else None

    def run(self):
        cleanup_orphans()
        while True:
            self.wake.wait(timeout=60)
            self.wake.clear()
            while True:
                try:
                    identifier = self.next_job()
                except OSError:
                    identifier = None
                if identifier is None:
                    break
                self.process(identifier)

    def process(self, identifier):
        directory = root() / identifier
        status_path = directory / "status.json"
        try:
            status = read_json(status_path)
        except (OSError, ValueError):
            status = {"status": "queued", "pages_done": 0, "attempts": 0}
        attempts = status.get("attempts") if type(status.get("attempts")) is int else 0
        if attempts >= MAX_ATTEMPTS:
            self.finish(status_path, status, "interrupted_repeatedly")
            return
        status.update(attempts=attempts + 1, status="extracting", updated_at=now_iso())
        try:
            write_json_atomic(status_path, status)
        except OSError:
            return
        timeout = env_int("VISIONCLAUDE_DOCUMENTS_EXTRACT_SECONDS", 3600, 10, 86400)
        env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"),
               "VC_WORKER_MEMORY_BYTES": str(env_int("VISIONCLAUDE_DOCUMENTS_WORKER_MEMORY", 1536 * 1024 ** 2,
                                                     256 * 1024 ** 2, 16 * 1024 ** 3)),
               "VC_WORKER_CPU_SECONDS": str(timeout), "VC_WORKER_FILE_BYTES": str(1024 ** 3)}
        try:
            # Absolute path: the child runs with cwd="/" and MEDIA_DIRECTORY may be relative.
            child = subprocess.Popen([sys.executable, "-I", str(WORKER), "extract", os.path.abspath(directory)],
                                     stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                     stderr=subprocess.DEVNULL, env=env, cwd="/")
        except OSError:
            self.finish(status_path, None, "worker_error")
            return
        with self.lock:
            self.current = (identifier, child)
        reason = None
        try:
            code = child.wait(timeout=timeout)
            if code == 0:
                return
            if code == 3:
                return  # the worker recorded its own failure reason
            reason = "resource_limit" if code < 0 else "worker_error"
        except subprocess.TimeoutExpired:
            child.kill()
            child.wait()
            reason = "timeout"
        finally:
            with self.lock:
                self.current = None
        if directory.is_dir():
            self.finish(status_path, None, reason)

    def finish(self, status_path, status, reason):
        try:
            if status is None:
                status = read_json(status_path)
            status.update(status="failed", reason=reason, updated_at=now_iso())
            write_json_atomic(status_path, status)
        except (OSError, ValueError):
            pass

    def cancel(self, identifier):
        with self.lock:
            current = self.current
        if current and current[0] == identifier:
            current[1].kill()
            try:
                current[1].wait(timeout=10)
            except subprocess.TimeoutExpired:
                pass


extractor = Extractor()


def cleanup_orphans(max_age=3600):
    """Removes interrupted deletions and uploads that never received metadata (crash leftovers)."""
    directory = root()
    if not directory.is_dir() or directory.is_symlink():
        return
    for entry in directory.iterdir():
        try:
            if entry.is_symlink() or not entry.is_dir():
                continue
            if entry.name.startswith(".deleting-"):
                shutil.rmtree(entry, ignore_errors=True)
            elif not (entry / "meta.json").exists() and time.time() - entry.stat().st_mtime > max_age:
                str(uuid.UUID(entry.name))
                shutil.rmtree(entry, ignore_errors=True)
        except (OSError, ValueError):
            continue


@router.on_event("startup")
def resume_extraction():
    extractor.ensure_started()


def now_iso():
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def text_param(value, name, maximum, required=False):
    if value is None:
        if required:
            raise HTTPException(422, "Missing " + name)
        return None
    value = value.strip()
    if not value:
        if required:
            raise HTTPException(422, "Missing " + name)
        return None
    if len(value) > maximum or CONTROL.search(value):
        raise HTTPException(422, "Invalid " + name)
    return value


# ---------------------------------------------------------------------------------------------
# Android-facing routes (media token)

@router.post("/documents", status_code=201, dependencies=[Depends(auth)])
async def upload_document(request: Request, title: str = None, language: str = None,
                          revision: str = None, garage_profile_id: str = None):
    if request.headers.get("content-type", "").split(";")[0].strip().lower() != "application/pdf":
        raise HTTPException(415, "PDF required")
    title = text_param(title, "title", 200, required=True)
    revision = text_param(revision, "revision", 64)
    language = text_param(language, "language", 35)
    if language is not None and not LANGUAGE.fullmatch(language):
        raise HTTPException(422, "Invalid language tag")
    if garage_profile_id is not None:
        try:
            if str(uuid.UUID(garage_profile_id)) != garage_profile_id:
                raise ValueError()
        except ValueError:
            raise HTTPException(422, "Invalid garage profile id")
    declared = request.headers.get("content-length")
    if declared is not None and declared.isdigit() and int(declared) > MAX_UPLOAD_BYTES:
        raise HTTPException(413, "Document too large")
    if upload_lock.locked():
        raise HTTPException(429, "Another upload is in progress")
    async with upload_lock:
        directory = ensure_root()
        documents = all_documents()
        if len(documents) >= MAX_DOCUMENTS:
            raise HTTPException(507, "Document count limit reached")
        if sum(d["status"] in ("queued", "extracting") for d in documents) >= MAX_ACTIVE_JOBS:
            raise HTTPException(429, "Too many documents waiting for extraction")
        quota = quota_bytes()
        reserve = reserve_bytes()
        used = stored_bytes()
        expected = int(declared) if declared is not None and declared.isdigit() else 0
        if used + expected > quota:
            raise HTTPException(507, "Document storage quota exceeded")
        if shutil.disk_usage(directory).free < reserve + expected:
            raise HTTPException(507, "Insufficient storage")
        identifier = str(uuid.uuid4())
        target = directory / identifier
        target.mkdir(mode=0o700)
        partial = target / "original.pdf.partial"
        digest = hashlib.sha256()
        received = 0
        completed = False
        try:
            fd = os.open(partial, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600)
            with os.fdopen(fd, "wb") as handle:
                head = b""
                async for chunk in request.stream():
                    if not chunk:
                        continue
                    received += len(chunk)
                    if received > MAX_UPLOAD_BYTES:
                        raise HTTPException(413, "Document too large")
                    if used + received > quota:
                        raise HTTPException(507, "Document storage quota exceeded")
                    if len(head) < 5:
                        head += chunk[:5 - len(head)]
                        if len(head) >= 5 and head != b"%PDF-":
                            raise HTTPException(415, "Not a PDF")
                    handle.write(chunk)
                    digest.update(chunk)
                    if received % (8 * 1024 * 1024) < len(chunk) and shutil.disk_usage(directory).free < reserve:
                        raise HTTPException(507, "Insufficient storage")
                if head != b"%PDF-":
                    raise HTTPException(415, "Not a PDF")
                handle.flush()
                os.fsync(handle.fileno())
            os.rename(partial, target / "original.pdf")
            meta = {"version": 1, "id": identifier, "title": title, "revision": revision,
                    "language": language, "garage_profile_id": garage_profile_id,
                    "bytes": received, "sha256": digest.hexdigest(), "created_at": now_iso(),
                    # Phase 15: translations are separate outputs; the original is never modified.
                    "translations": []}
            write_json_atomic(target / "status.json", {"status": "queued", "reason": None, "pages_total": None,
                                                       "pages_done": 0, "pages_needing_ocr": 0, "attempts": 0,
                                                       "updated_at": now_iso()})
            write_json_atomic(target / "meta.json", meta)
            completed = True
        finally:
            if not completed:
                shutil.rmtree(target, ignore_errors=True)
    extractor.ensure_started()
    return respond(load_document(target), 201)


@router.get("/documents", dependencies=[Depends(auth)])
def list_documents(garage_profile_id: uuid.UUID = None):
    extractor.ensure_started()
    documents = all_documents()
    if garage_profile_id is not None:
        documents = [d for d in documents if d["garage_profile_id"] == str(garage_profile_id)]
    return respond({"documents": documents, "quota_bytes": quota_bytes(), "used_bytes": stored_bytes()})


@router.get("/documents/{identifier}", dependencies=[Depends(auth)])
def get_document(identifier: uuid.UUID):
    document = load_document(document_dir(identifier))
    if document is None:
        raise HTTPException(404, "Document not found")
    return respond(document)


@router.get("/documents/{identifier}/original", dependencies=[Depends(auth)])
def download_original(identifier: uuid.UUID):
    directory = document_dir(identifier)
    target = directory / "original.pdf"
    if load_document(directory) is None or target.is_symlink() or not target.is_file():
        raise HTTPException(404, "Document not found")
    return FileResponse(target, media_type="application/pdf", headers={"Cache-Control": "no-store"})


@router.delete("/documents/{identifier}", dependencies=[Depends(auth)])
def delete_document(identifier: uuid.UUID, confirm: bool = False):
    if not confirm:
        raise HTTPException(422, "Explicit confirmation required")
    directory = document_dir(identifier)
    with storage_lock:
        trash = directory.parent / (".deleting-" + directory.name)
        try:
            os.rename(directory, trash)
        except OSError:
            raise HTTPException(404, "Document not found")
        extractor.cancel(directory.name)
        shutil.rmtree(trash, ignore_errors=True)
    return respond({"deleted": True})


# ---------------------------------------------------------------------------------------------
# Channel-facing routes (channel token, loopback only). Read-only.

def ready_document(identifier):
    directory = document_dir(identifier)
    document = load_document(directory)
    if document is None:
        raise HTTPException(404, "Document not found")
    return directory, document


def citation(document):
    return {key: document[key] for key in ("id", "title", "revision", "language", "garage_profile_id")}


def open_index(directory):
    path = directory / "text.sqlite"
    if path.is_symlink() or not path.is_file():
        raise HTTPException(409, "Document text not extracted yet")
    return sqlite3.connect("file:" + str(path) + "?mode=ro", uri=True, timeout=2)


def fts_query(query):
    terms = [t for t in query.split() if t][:20]
    if not terms:
        raise HTTPException(422, "Empty query")
    return " ".join('"' + t.replace('"', '""') + '"' for t in terms)


@router.get("/internal/documents", dependencies=[Depends(channel_auth)])
def internal_list(garage_profile_id: uuid.UUID = None):
    documents = all_documents()
    if garage_profile_id is not None:
        documents = [d for d in documents if d["garage_profile_id"] == str(garage_profile_id)]
    return respond({"documents": [dict(citation(d), status=d["status"], reason=d["reason"],
                                       pages_total=d["pages_total"], pages_done=d["pages_done"],
                                       pages_needing_ocr=d["pages_needing_ocr"]) for d in documents]})


@router.get("/internal/documents/search", dependencies=[Depends(channel_auth)])
def internal_search(query: str, document_id: uuid.UUID = None, limit: int = 10):
    if not 1 <= limit <= MAX_SEARCH_LIMIT:
        raise HTTPException(422, "Invalid limit")
    if not query.strip() or len(query) > 200 or CONTROL.search(query):
        raise HTTPException(422, "Invalid query")
    match = fts_query(query)
    if document_id is not None:
        candidates = [ready_document(document_id)[1]]
    else:
        candidates = all_documents()
    results = []
    searched = 0
    for document in candidates:
        if document["status"] not in ("ready", "extracting"):
            continue
        directory = root() / document["id"]
        try:
            connection = open_index(directory)
        except HTTPException:
            continue
        try:
            rows = connection.execute(
                "SELECT rowid, bm25(pages_fts), snippet(pages_fts, 0, '[', ']', ' … ', 24) "
                "FROM pages_fts WHERE pages_fts MATCH ? ORDER BY bm25(pages_fts) LIMIT ?", (match, limit)).fetchall()
            searched += 1
        except sqlite3.Error:
            continue
        finally:
            connection.close()
        for page, score, snippet in rows:
            results.append((score, dict(citation(document), page=page, snippet=snippet[:600])))
    results.sort(key=lambda item: item[0])
    return respond({"results": [r for _, r in results[:limit]], "documents_searched": searched})


@router.get("/internal/documents/{identifier}/pages", dependencies=[Depends(channel_auth)])
def internal_pages(identifier: uuid.UUID, start: int, end: int):
    if not 1 <= start <= end or end - start + 1 > MAX_READ_SPAN:
        raise HTTPException(422, "Invalid page range")
    directory, document = ready_document(identifier)
    if document["pages_total"] is not None and start > document["pages_total"]:
        raise HTTPException(422, "Page outside document")
    connection = open_index(directory)
    try:
        rows = connection.execute("SELECT page, chars, needs_ocr, truncated, text FROM pages "
                                  "WHERE page BETWEEN ? AND ? ORDER BY page", (start, end)).fetchall()
    except sqlite3.Error:
        raise HTTPException(503, "Document index unavailable")
    finally:
        connection.close()
    pages = [{"page": p, "chars": c, "needs_ocr": bool(o), "truncated": bool(t), "text": x} for p, c, o, t, x in rows]
    return respond({"document": citation(document), "pages_total": document["pages_total"],
                    "status": document["status"], "pages": pages})


@router.get("/internal/documents/{identifier}/pages/{page}/image", dependencies=[Depends(channel_auth)])
def internal_page_image(identifier: uuid.UUID, page: int, max_edge: int = RENDER_DEFAULT_EDGE):
    if not 256 <= max_edge <= 2000 or not 1 <= page <= 5000:
        raise HTTPException(422, "Invalid page image request")
    directory, document = ready_document(identifier)
    if document["status"] not in ("ready", "extracting") or document["pages_total"] is None:
        raise HTTPException(409, "Document not available for rendering")
    if page > document["pages_total"]:
        raise HTTPException(422, "Page outside document")
    if not render_slots.acquire(blocking=False):
        raise HTTPException(429, "Renderer busy")
    try:
        env = {"PATH": os.environ.get("PATH", "/usr/bin:/bin"),
               "VC_WORKER_MEMORY_BYTES": str(1024 ** 3), "VC_WORKER_CPU_SECONDS": "30",
               "VC_WORKER_FILE_BYTES": str(4 * 1024 ** 2)}
        try:
            result = subprocess.run([sys.executable, "-I", str(WORKER), "render", os.path.abspath(directory),
                                     str(page), str(max_edge)],
                                    stdin=subprocess.DEVNULL, capture_output=True, env=env, cwd="/", timeout=45)
        except (subprocess.TimeoutExpired, OSError):
            raise HTTPException(422, "Page could not be rendered")
        data = result.stdout
        if result.returncode != 0 or not 0 < len(data) <= 1048576 or not data.startswith(b"\xff\xd8"):
            raise HTTPException(422, "Page could not be rendered")
    finally:
        render_slots.release()
    return Response(data, media_type="image/jpeg", headers={"Cache-Control": "no-store"})
