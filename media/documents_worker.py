"""Untrusted-PDF worker for the document library.

Run only as a separate, resource-limited child process (never imported for parsing inside the
gateway): `python -I documents_worker.py extract <document_dir>` or
`python -I documents_worker.py render <document_dir> <page> <max_edge>`.

It must stay self-contained (stdlib + pypdf + pypdfium2 + Pillow) because `-I` keeps the script
directory off sys.path. Parsers run under RLIMIT_AS / RLIMIT_CPU / RLIMIT_FSIZE set below, so a
PDF bomb or parser bug kills this child, not the gateway.

Extraction state lives in the document directory:
  status.json  {"status","reason","pages_total","pages_done","pages_needing_ocr","attempts","updated_at"}
  text.sqlite  pages(page, chars, needs_ocr, truncated, text) + pages_fts (FTS5, external content)
Pages are committed in order, so a restarted extraction resumes after the last committed page.
"""
import io
import json
import os
import re
import sqlite3
import sys
import time

MAX_PAGES = 5000
MAX_PAGE_CHARS = 30000
MAX_TOTAL_CHARS = 60_000_000
# A page whose text layer has fewer visible characters than this is flagged for OCR / image reading.
NEAR_EMPTY_CHARS = 16
COMMIT_EVERY_PAGES = 20
MAX_RENDER_EDGE = 2000
MAX_RENDER_PIXELS = 4_000_000
MAX_JPEG_BYTES = 1_048_576
MAX_PAGE_POINTS = 14400  # PDF user-space limit (200 inches)
EXIT_FAILED = 3

CONTROL = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")


def now_iso():
    return time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())


def read_json(path, max_bytes=65536):
    fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    with os.fdopen(fd, "rb") as handle:
        raw = handle.read(max_bytes + 1)
    if len(raw) > max_bytes:
        raise ValueError("JSON file too large")
    value = json.loads(raw)
    if not isinstance(value, dict):
        raise ValueError("JSON object expected")
    return value


def write_json_atomic(path, data):
    directory = os.path.dirname(path)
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
    dir_fd = os.open(directory, os.O_RDONLY)
    try:
        os.fsync(dir_fd)
    finally:
        os.close(dir_fd)


def update_status(directory, **fields):
    path = os.path.join(directory, "status.json")
    try:
        status = read_json(path)
    except (OSError, ValueError):
        status = {"status": "queued", "reason": None, "pages_total": None, "pages_done": 0,
                  "pages_needing_ocr": 0, "attempts": 0}
    status.update(fields)
    status["updated_at"] = now_iso()
    write_json_atomic(path, status)
    return status


def set_limits():
    """Applies limits from the environment set by the gateway. Linux only (the container)."""
    try:
        import resource
    except ImportError:
        return
    memory = int(os.environ.get("VC_WORKER_MEMORY_BYTES", str(1536 * 1024 * 1024)))
    cpu = int(os.environ.get("VC_WORKER_CPU_SECONDS", "3600"))
    fsize = int(os.environ.get("VC_WORKER_FILE_BYTES", str(1024 * 1024 * 1024)))
    resource.setrlimit(resource.RLIMIT_AS, (memory, memory))
    resource.setrlimit(resource.RLIMIT_CPU, (cpu, cpu + 5))
    resource.setrlimit(resource.RLIMIT_FSIZE, (fsize, fsize))
    resource.setrlimit(resource.RLIMIT_CORE, (0, 0))


def clean_text(text):
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = CONTROL.sub(" ", text)
    # Drop lone surrogates so the stored text is valid UTF-8.
    return text.encode("utf-8", "replace").decode("utf-8")


def visible_chars(text):
    return sum(1 for ch in text if not ch.isspace())


def open_index(directory):
    connection = sqlite3.connect(os.path.join(directory, "text.sqlite"))
    connection.execute("PRAGMA journal_mode=DELETE")
    connection.execute("PRAGMA synchronous=FULL")
    connection.execute("CREATE TABLE IF NOT EXISTS pages(page INTEGER PRIMARY KEY, chars INTEGER NOT NULL, "
                       "needs_ocr INTEGER NOT NULL, truncated INTEGER NOT NULL, text TEXT NOT NULL)")
    connection.execute("CREATE VIRTUAL TABLE IF NOT EXISTS pages_fts USING fts5(text, content='pages', "
                       "content_rowid='page', tokenize='unicode61 remove_diacritics 2')")
    connection.commit()
    return connection


def fail(directory, reason):
    update_status(directory, status="failed", reason=reason)
    return EXIT_FAILED


def extract(directory):
    import pypdf
    from pypdf.errors import PdfReadError, DependencyError, FileNotDecryptedError
    original = os.path.join(directory, "original.pdf")
    update_status(directory, status="extracting", reason=None)
    try:
        fd = os.open(original, os.O_RDONLY | os.O_NOFOLLOW)
        handle = os.fdopen(fd, "rb")
    except OSError:
        return fail(directory, "missing_original")
    with handle:
        try:
            reader = pypdf.PdfReader(handle, strict=False)
            if reader.is_encrypted:
                # Never bypass access controls: encrypted PDFs are refused, even with an empty user password.
                return fail(directory, "encrypted")
            total = len(reader.pages)
        except (FileNotDecryptedError, DependencyError):
            return fail(directory, "encrypted")
        except (PdfReadError, ValueError, KeyError, TypeError, AttributeError, IndexError,
                RecursionError, AssertionError, OSError):
            return fail(directory, "malformed")
        if total < 1:
            return fail(directory, "malformed")
        if total > MAX_PAGES:
            update_status(directory, pages_total=total)
            return fail(directory, "too_many_pages")
        try:
            index = open_index(directory)
        except sqlite3.Error:
            return fail(directory, "search_index_unavailable")
        try:
            done, total_chars, ocr = index.execute(
                "SELECT COALESCE(MAX(page), 0), COALESCE(SUM(chars), 0), COALESCE(SUM(needs_ocr), 0) FROM pages").fetchone()
            update_status(directory, pages_total=total, pages_done=done, pages_needing_ocr=ocr)
            for number in range(done + 1, total + 1):
                try:
                    raw = reader.pages[number - 1].extract_text() or ""
                except (MemoryError, RecursionError):
                    raw = ""
                except Exception:  # A single unreadable page must not lose the document.
                    raw = ""
                text = clean_text(raw)
                truncated = len(text) > MAX_PAGE_CHARS
                text = text[:MAX_PAGE_CHARS]
                needs_ocr = visible_chars(text) < NEAR_EMPTY_CHARS
                total_chars += len(text)
                if total_chars > MAX_TOTAL_CHARS:
                    index.commit()
                    return fail(directory, "text_too_large")
                ocr += int(needs_ocr)
                index.execute("INSERT INTO pages(page, chars, needs_ocr, truncated, text) VALUES (?, ?, ?, ?, ?)",
                              (number, len(text), int(needs_ocr), int(truncated), text))
                index.execute("INSERT INTO pages_fts(rowid, text) VALUES (?, ?)", (number, text))
                if number % COMMIT_EVERY_PAGES == 0 or number == total:
                    index.commit()
                    update_status(directory, pages_done=number, pages_needing_ocr=ocr)
            index.commit()
        finally:
            index.close()
        update_status(directory, status="ready", reason=None, pages_total=total, pages_done=total,
                      pages_needing_ocr=ocr)
    return 0


def render(directory, page_number, max_edge):
    import pypdfium2
    from PIL import Image
    if not 1 <= page_number <= MAX_PAGES or not 256 <= max_edge <= MAX_RENDER_EDGE:
        return 2
    document = pypdfium2.PdfDocument(os.path.join(directory, "original.pdf"))
    try:
        if page_number > len(document):
            return 4
        page = document[page_number - 1]
        width, height = page.get_size()
        if not (0 < width <= MAX_PAGE_POINTS and 0 < height <= MAX_PAGE_POINTS):
            return 5
        scale = min(max_edge / max(width, height), 4.0)
        pixels = width * scale * height * scale
        if pixels > MAX_RENDER_PIXELS:
            scale *= (MAX_RENDER_PIXELS / pixels) ** 0.5
        bitmap = page.render(scale=scale, may_draw_forms=False)
        image = bitmap.to_pil().convert("RGB")
    finally:
        document.close()
    for quality, factor in ((80, 1.0), (65, 1.0), (60, 0.75), (55, 0.5)):
        candidate = image if factor == 1.0 else image.resize(
            (max(1, int(image.width * factor)), max(1, int(image.height * factor))), Image.LANCZOS)
        output = io.BytesIO()
        candidate.save(output, format="JPEG", quality=quality)
        if output.tell() <= MAX_JPEG_BYTES:
            sys.stdout.buffer.write(output.getvalue())
            sys.stdout.buffer.flush()
            return 0
    return 6


def main(argv):
    set_limits()
    if len(argv) == 3 and argv[1] == "extract":
        return extract(argv[2])
    if len(argv) == 5 and argv[1] == "render":
        try:
            return render(argv[2], int(argv[3]), int(argv[4]))
        except Exception:
            return 7
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))
