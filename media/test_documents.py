import io
import json
import os
import shutil
import tempfile
import time
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch

from fastapi.testclient import TestClient
from PIL import Image

import documents_routes
import documents_worker
from app import app

MEDIA = "m" * 32
CHANNEL = "c" * 40


def make_pdf(pages, size=(612, 792)):
    """Tiny hand-written PDF. Each item is page text (Helvetica) or None for an empty page."""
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
    objects[1] = ("<< /Type /Pages /Kids [%s] /Count %d >>" % (" ".join("%d 0 R" % k for k in kids), len(kids))).encode()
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


def encrypted_pdf():
    import pypdf
    reader = pypdf.PdfReader(io.BytesIO(make_pdf(["Secret wiring diagram"])))
    writer = pypdf.PdfWriter()
    for page in reader.pages:
        writer.add_page(page)
    writer.encrypt("", "owner", algorithm="RC4-128")
    out = io.BytesIO()
    writer.write(out)
    return out.getvalue()


class DocumentTestBase(unittest.TestCase):
    def setUp(self):
        base = os.environ.get("TMPDIR") or None
        self.temp = tempfile.mkdtemp(dir=base)
        self.addCleanup(shutil.rmtree, self.temp, True)
        self.env = patch.dict(os.environ, {"MEDIA_TOKEN": MEDIA, "VISIONCLAUDE_CHANNEL_TOKEN": CHANNEL,
                                           "MEDIA_DIRECTORY": self.temp,
                                           "VISIONCLAUDE_DOCUMENTS_RESERVE_BYTES": "0"})
        self.env.start()
        self.addCleanup(self.env.stop)
        self.client = TestClient(app, client=("127.0.0.1", 50000))
        self.headers = {"Authorization": "Bearer " + MEDIA}
        self.channel = {"Authorization": "Bearer " + CHANNEL}

    def upload(self, data, title="Service manual", **params):
        params = dict(params, title=title)
        return self.client.post("/documents", params=params, content=data,
                                headers=dict(self.headers, **{"Content-Type": "application/pdf"}))

    def wait_status(self, identifier, statuses=("ready", "failed"), timeout=30):
        end = time.time() + timeout
        while time.time() < end:
            document = self.client.get("/documents/" + identifier, headers=self.headers).json()
            if document["status"] in statuses:
                return document
            documents_routes.extractor.wake.set()
            time.sleep(0.1)
        self.fail("extraction did not finish")


class UploadTests(DocumentTestBase):
    def test_auth_content_type_and_magic(self):
        pdf = make_pdf(["Hello"])
        self.assertEqual(self.client.post("/documents", params={"title": "x"}, content=pdf).status_code, 401)
        self.assertEqual(self.client.post("/documents", params={"title": "x"}, content=pdf,
                                          headers=dict(self.headers, **{"Content-Type": "image/jpeg"})).status_code, 415)
        self.assertEqual(self.upload(b"%PDX-1.4 nope").status_code, 415)
        self.assertEqual(self.upload(b"%PD").status_code, 415)
        self.assertEqual(self.upload(b"").status_code, 415)
        # Channel token is not accepted on Android routes, and media token not on internal routes.
        self.assertEqual(self.client.get("/documents", headers=self.channel).status_code, 401)
        self.assertEqual(self.client.get("/internal/documents", headers=self.headers).status_code, 401)
        # Failed uploads leave nothing behind.
        self.assertEqual(list((Path(self.temp) / "documents").iterdir()), [])

    def test_metadata_validation(self):
        pdf = make_pdf(["Hello"])
        for params in ({"title": ""}, {"title": "a" * 201}, {"title": "bad\x00"}, {"title": "x", "language": "english!"},
                       {"title": "x", "garage_profile_id": "nope"}, {"title": "x", "revision": "r" * 65},
                       {"title": "x", "garage_profile_id": str(uuid.uuid4()).upper()}):
            title = params.pop("title")
            self.assertEqual(self.upload(pdf, title=title, **params).status_code, 422, params)
        self.assertEqual(self.client.post("/documents", content=pdf, headers=dict(
            self.headers, **{"Content-Type": "application/pdf"})).status_code, 422)

    def test_size_limit(self):
        with patch.object(documents_routes, "MAX_UPLOAD_BYTES", 1000):
            # Declared length is checked before streaming.
            self.assertEqual(self.upload(b"%PDF-" + b"x" * 2000).status_code, 413)
            # Chunked bodies without a length are counted while streaming.
            def chunks():
                yield b"%PDF-"
                for _ in range(10):
                    yield b"x" * 300
            response = self.client.post("/documents", params={"title": "x"}, content=chunks(),
                                        headers=dict(self.headers, **{"Content-Type": "application/pdf"}))
            self.assertEqual(response.status_code, 413)
            self.assertEqual(list((Path(self.temp) / "documents").iterdir()), [])
            # Magic bytes are checked on the first chunk of a stream as well.
            def wrong():
                yield b"<html>"
                yield b"x" * 10
            response = self.client.post("/documents", params={"title": "x"}, content=wrong(),
                                        headers=dict(self.headers, **{"Content-Type": "application/pdf"}))
            self.assertEqual(response.status_code, 415)
        self.assertEqual(list((Path(self.temp) / "documents").iterdir()), [])

    def test_quota_and_disk_reserve(self):
        pdf = make_pdf(["Hello"])
        with patch.dict(os.environ, {"VISIONCLAUDE_DOCUMENTS_QUOTA_BYTES": str(1024 ** 2)}):
            with patch.object(documents_routes, "stored_bytes", return_value=1024 ** 2 - 10):
                self.assertEqual(self.upload(pdf).status_code, 507)
        with patch.dict(os.environ, {"VISIONCLAUDE_DOCUMENTS_RESERVE_BYTES": str(1024 ** 5)}):
            self.assertEqual(self.upload(pdf).status_code, 507)
        with patch.dict(os.environ, {"VISIONCLAUDE_DOCUMENTS_QUOTA_BYTES": "12"}):
            self.assertEqual(self.upload(pdf).status_code, 503)
        self.assertEqual(list((Path(self.temp) / "documents").iterdir()), [])

    def test_upload_list_get_download_delete(self):
        pdf = make_pdf(["Torque cylinder head bolts to 45 Nm then 90 degrees"])
        profile = str(uuid.uuid4())
        response = self.upload(pdf, title="Engine manual", language="de-DE", revision="Rev C",
                               garage_profile_id=profile)
        self.assertEqual(response.status_code, 201)
        document = response.json()
        identifier = document["id"]
        self.assertEqual(document["title"], "Engine manual")
        self.assertEqual(document["language"], "de-DE")
        self.assertEqual(document["translations"], [])
        self.assertIn(document["status"], ("queued", "extracting", "ready"))
        original = Path(self.temp) / "documents" / identifier / "original.pdf"
        self.assertEqual(original.stat().st_mode & 0o777, 0o600)
        self.assertEqual((Path(self.temp) / "documents" / identifier).stat().st_mode & 0o777, 0o700)
        self.assertEqual(original.read_bytes(), pdf)

        listed = self.client.get("/documents", headers=self.headers).json()
        self.assertEqual([d["id"] for d in listed["documents"]], [identifier])
        filtered = self.client.get("/documents", params={"garage_profile_id": str(uuid.uuid4())}, headers=self.headers)
        self.assertEqual(filtered.json()["documents"], [])
        self.assertEqual(self.client.get("/documents/" + identifier + "/original", headers=self.headers).content, pdf)
        self.assertEqual(self.client.get("/documents/not-a-uuid", headers=self.headers).status_code, 422)
        self.assertEqual(self.client.get("/documents/" + str(uuid.uuid4()), headers=self.headers).status_code, 404)

        ready = self.wait_status(identifier)
        self.assertEqual(ready["status"], "ready")
        self.assertEqual((ready["pages_total"], ready["pages_done"], ready["pages_needing_ocr"]), (1, 1, 0))
        self.assertEqual(original.read_bytes(), pdf)  # never modified

        self.assertEqual(self.client.delete("/documents/" + identifier, headers=self.headers).status_code, 422)
        self.assertEqual(self.client.delete("/documents/" + identifier, params={"confirm": "true"},
                                            headers=self.headers).json(), {"deleted": True})
        self.assertFalse((Path(self.temp) / "documents" / identifier).exists())
        self.assertEqual(self.client.delete("/documents/" + identifier, params={"confirm": "true"},
                                            headers=self.headers).status_code, 404)

    def test_path_safety(self):
        root = Path(self.temp) / "documents"
        root.mkdir(parents=True)
        outside = Path(self.temp) / "outside"
        outside.mkdir()
        (outside / "meta.json").write_text("{}")
        link = str(uuid.uuid4())
        os.symlink(outside, root / link)
        self.assertEqual(self.client.get("/documents/" + link, headers=self.headers).status_code, 404)
        self.assertEqual(self.client.delete("/documents/" + link, params={"confirm": "true"},
                                            headers=self.headers).status_code, 404)
        self.assertTrue(outside.exists())
        self.assertEqual(self.client.get("/documents/..%2F..%2Fetc", headers=self.headers).status_code, 404)
        self.assertEqual(self.client.get("/documents", headers=self.headers).json()["documents"], [])


class WorkerTests(DocumentTestBase):
    def test_needs_ocr_search_and_pages(self):
        pages = ["Introduction to the hydraulic pump", None,
                 "Tighten flange bolts M10 to 45 Nm in a cross pattern", "Wiring: circuit 31 ground brown wire"]
        identifier = self.upload(make_pdf(pages), revision="2024-03").json()["id"]
        document = self.wait_status(identifier)
        self.assertEqual(document["status"], "ready")
        self.assertEqual(document["pages_total"], 4)
        self.assertEqual(document["pages_needing_ocr"], 1)

        response = self.client.get("/internal/documents/search", params={"query": "flange 45"}, headers=self.channel)
        self.assertEqual(response.status_code, 200)
        results = response.json()["results"]
        self.assertEqual(len(results), 1)
        self.assertEqual(results[0]["page"], 3)
        self.assertEqual(results[0]["revision"], "2024-03")
        self.assertIn("[flange]", results[0]["snippet"])
        scoped = self.client.get("/internal/documents/search", params={"query": "brown", "document_id": identifier},
                                 headers=self.channel).json()["results"]
        self.assertEqual([r["page"] for r in scoped], [4])
        self.assertEqual(self.client.get("/internal/documents/search", params={"query": "x", "limit": 21},
                                         headers=self.channel).status_code, 422)
        quoted = self.client.get("/internal/documents/search", params={"query": 'pump" OR "x NEAR('},
                                 headers=self.channel)
        self.assertEqual(quoted.status_code, 200)

        read = self.client.get("/internal/documents/%s/pages" % identifier, params={"start": 1, "end": 4},
                               headers=self.channel).json()
        self.assertEqual([p["page"] for p in read["pages"]], [1, 2, 3, 4])
        self.assertTrue(read["pages"][1]["needs_ocr"])
        self.assertFalse(read["pages"][2]["needs_ocr"])
        self.assertIn("45 Nm", read["pages"][2]["text"])
        self.assertEqual(read["document"]["title"], "Service manual")
        for params in ({"start": 1, "end": 6}, {"start": 0, "end": 1}, {"start": 3, "end": 2}, {"start": 9, "end": 9}):
            self.assertEqual(self.client.get("/internal/documents/%s/pages" % identifier, params=params,
                                             headers=self.channel).status_code, 422, params)

    def test_page_image_bounds(self):
        identifier = self.upload(make_pdf(["Connector C101 pin view"], size=(14000, 400))).json()["id"]
        self.assertEqual(self.wait_status(identifier)["status"], "ready")
        response = self.client.get("/internal/documents/%s/pages/1/image" % identifier, headers=self.channel)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.headers["content-type"], "image/jpeg")
        self.assertLessEqual(len(response.content), 1048576)
        with Image.open(io.BytesIO(response.content)) as image:
            self.assertLessEqual(max(image.size), 1600)
            self.assertLessEqual(image.width * image.height, 4_000_000)
        small = self.client.get("/internal/documents/%s/pages/1/image" % identifier, params={"max_edge": 300},
                                headers=self.channel)
        with Image.open(io.BytesIO(small.content)) as image:
            self.assertLessEqual(max(image.size), 300)
        for path, params in (("/pages/2/image", {}), ("/pages/0/image", {}), ("/pages/1/image", {"max_edge": 5000}),
                             ("/pages/1/image", {"max_edge": 10})):
            self.assertEqual(self.client.get("/internal/documents/" + identifier + path, params=params,
                                             headers=self.channel).status_code, 422, path)

    def test_encrypted_and_malformed_fail_cleanly(self):
        encrypted = self.upload(encrypted_pdf()).json()["id"]
        self.assertEqual(self.wait_status(encrypted)["reason"], "encrypted")
        malformed = self.upload(b"%PDF-1.4\n" + os.urandom(4000)).json()["id"]
        failed = self.wait_status(malformed)
        self.assertEqual(failed["status"], "failed")
        self.assertIn(failed["reason"], ("malformed", "worker_error"))
        self.assertEqual(self.client.get("/internal/documents/%s/pages/1/image" % encrypted,
                                         headers=self.channel).status_code, 409)
        self.assertEqual(self.client.get("/internal/documents/%s/pages" % malformed, params={"start": 1, "end": 1},
                                         headers=self.channel).status_code, 409)

    def test_too_many_pages(self):
        with patch.object(documents_worker, "MAX_PAGES", 2):
            directory = Path(self.temp) / "doc"
            directory.mkdir()
            (directory / "original.pdf").write_bytes(make_pdf(["a", "b", "c"]))
            self.assertEqual(documents_worker.extract(str(directory)), documents_worker.EXIT_FAILED)
            status = json.loads((directory / "status.json").read_text())
            self.assertEqual((status["status"], status["reason"], status["pages_total"]), ("failed", "too_many_pages", 3))

    def test_resume_after_interruption(self):
        directory = Path(self.temp) / "doc"
        directory.mkdir()
        (directory / "original.pdf").write_bytes(make_pdf(["page %d valve clearance" % i for i in range(1, 46)]))
        with patch.object(documents_worker, "COMMIT_EVERY_PAGES", 20):
            # Simulate a crash after the first committed batch.
            original_update = documents_worker.update_status
            def crash(dir_, **fields):
                original_update(dir_, **fields)
                if fields.get("pages_done") == 20:
                    raise KeyboardInterrupt()
            with patch.object(documents_worker, "update_status", crash):
                with self.assertRaises(KeyboardInterrupt):
                    documents_worker.extract(str(directory))
            self.assertEqual(json.loads((directory / "status.json").read_text())["pages_done"], 20)
            self.assertEqual(documents_worker.extract(str(directory)), 0)
        import sqlite3
        connection = sqlite3.connect(directory / "text.sqlite")
        self.assertEqual(connection.execute("SELECT COUNT(*), MIN(page), MAX(page) FROM pages").fetchone(), (45, 1, 45))
        connection.close()

    def test_text_is_sanitised_and_capped(self):
        self.assertEqual(documents_worker.clean_text("a\x00b\r\nc\x1b"), "a b\nc ")
        self.assertTrue(documents_worker.visible_chars(" \n\t ") < documents_worker.NEAR_EMPTY_CHARS)
        directory = Path(self.temp) / "doc"
        directory.mkdir()
        (directory / "original.pdf").write_bytes(make_pdf(["x" * 200]))
        with patch.object(documents_worker, "MAX_PAGE_CHARS", 50):
            self.assertEqual(documents_worker.extract(str(directory)), 0)
        import sqlite3
        connection = sqlite3.connect(directory / "text.sqlite")
        self.assertEqual(connection.execute("SELECT chars, truncated FROM pages").fetchone(), (50, 1))
        connection.close()


class RegressionTests(DocumentTestBase):
    def write_document(self, created_at):
        identifier = str(uuid.uuid4())
        directory = Path(self.temp) / "documents" / identifier
        directory.mkdir(parents=True)
        (directory / "meta.json").write_text(json.dumps({"version": 1, "id": identifier, "title": "t",
                                                         "created_at": created_at}))
        (directory / "status.json").write_text(json.dumps({"status": "ready", "pages_total": 1}))
        return identifier

    def test_non_string_created_at_sorts_as_empty(self):
        # Found by the Rust port (2026-12-13): a non-string created_at raised TypeError (500) in the sort.
        newer = self.write_document("2026-12-13T00:00:00Z")
        odd = self.write_document(5)
        response = self.client.get("/documents", headers=self.headers)
        self.assertEqual(response.status_code, 200)
        self.assertEqual([d["id"] for d in response.json()["documents"]], [newer, odd])
        self.assertEqual(self.client.get("/internal/documents", headers=self.channel).status_code, 200)

    def test_worker_gets_absolute_path_with_relative_media_directory(self):
        # Found by the Rust port (2026-12-13): the worker runs with cwd="/", so a relative
        # MEDIA_DIRECTORY made it open the wrong path and every extraction failed.
        calls = []

        class FakeChild:
            def wait(self, timeout=None):
                return 0

        def fake_popen(args, **kwargs):
            calls.append(args)
            return FakeChild()

        identifier = self.write_document("2026-12-13T00:00:00Z")
        previous = os.getcwd()
        os.chdir(self.temp)
        self.addCleanup(os.chdir, previous)
        with patch.dict(os.environ, {"MEDIA_DIRECTORY": "."}), \
                patch.object(documents_routes.subprocess, "Popen", fake_popen):
            documents_routes.Extractor().process(identifier)
        self.assertEqual(calls[0][-1], os.path.join(os.path.realpath(self.temp), "documents", identifier))


class InternalAccessTests(DocumentTestBase):
    def test_internal_routes_require_loopback_and_no_proxy_headers(self):
        self.assertEqual(self.client.get("/internal/documents", headers=self.channel).status_code, 200)
        for header in ("X-Forwarded-For", "Forwarded", "X-Real-IP"):
            self.assertEqual(self.client.get("/internal/documents", headers=dict(self.channel, **{header: "1.2.3.4"})
                                             ).status_code, 403)
        remote = TestClient(app, client=("203.0.113.5", 5000))
        self.assertEqual(remote.get("/internal/documents", headers=self.channel).status_code, 403)
        with patch.dict(os.environ, {"VISIONCLAUDE_CHANNEL_TOKEN": "short"}):
            self.assertEqual(self.client.get("/internal/documents", headers=self.channel).status_code, 503)


if __name__ == "__main__":
    unittest.main()
