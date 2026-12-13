import os
import unittest
import uuid
from unittest.mock import patch
from fastapi.testclient import TestClient
from app import app
from parts_routes import is_public_https_url

SET_ID = str(uuid.uuid4())
MESSAGE_ID = str(uuid.uuid4())


def listing(**overrides):
    item = {"group": "exact_match", "title": "Injector", "merchant": "Example Parts",
            "url": "https://shop.example.com/p/1", "price": {"amount": "89.50", "currency": "USD"},
            "condition": "new", "shipping": None, "availability": "In stock",
            "checked_at": "2026-12-13T11:55:00Z", "match_evidence": "Part number matches",
            "uncertainty": "None identified", "source": "claude_web_research", "verified_by_app": False}
    item.update(overrides)
    return item


def full_set(**overrides):
    item = {"id": SET_ID, "message_id": MESSAGE_ID, "garage_profile_id": None, "created_at": "2026-12-13T12:00:00.000Z",
            "query": {"markings": [], "part_numbers": ["0280158117"], "manufacturer": None, "barcode": None,
                      "description": None, "garage_profile_id": None},
            "results": [listing()], "notes": None}
    item.update(overrides)
    return {"set": item}


class PartsRoutesTests(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {"MEDIA_TOKEN": "m" * 32, "VISIONCLAUDE_CHANNEL_TOKEN": ""})
        self.env.start()
        self.addCleanup(self.env.stop)
        self.client = TestClient(app)
        self.headers = {"Authorization": "Bearer " + "m" * 32}

    def test_auth_and_unconfigured(self):
        self.assertEqual(self.client.get("/parts").status_code, 401)
        self.assertEqual(self.client.get("/parts/" + SET_ID).status_code, 401)
        self.assertEqual(self.client.delete("/parts/" + SET_ID + "?confirm=true").status_code, 401)
        self.assertEqual(self.client.get("/parts", headers={"Authorization": "Bearer wrong"}).status_code, 401)
        self.assertEqual(self.client.get("/parts", headers=self.headers).status_code, 503)

    def test_list(self):
        payload = {"sets": [{"id": SET_ID, "message_id": MESSAGE_ID, "label": "0280158117", "result_count": 1}]}
        with patch("app.channel_request", return_value=payload) as channel:
            response = self.client.get("/parts", headers=self.headers)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json(), payload)
        self.assertEqual(response.headers["cache-control"], "no-store")
        self.assertEqual(channel.call_args.args[:2], ("/parts", "GET"))
        self.assertEqual(channel.call_args.kwargs["max_bytes"], 1048576)
        for bad in ({"sets": "x"}, {}, {"sets": [{"id": "nope", "message_id": MESSAGE_ID}]},
                    {"sets": [{"id": SET_ID}]}, {"sets": [{"id": SET_ID, "message_id": MESSAGE_ID}] * 201}):
            with patch("app.channel_request", return_value=bad):
                self.assertEqual(self.client.get("/parts", headers=self.headers).status_code, 502)

    def test_get(self):
        payload = full_set()
        with patch("app.channel_request", return_value=payload) as channel:
            response = self.client.get("/parts/" + SET_ID, headers=self.headers)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json(), payload)
        self.assertEqual(channel.call_args.args[0], "/parts/" + SET_ID)
        self.assertEqual(self.client.get("/parts/not-a-uuid", headers=self.headers).status_code, 422)
        bad_sets = [
            full_set(id=str(uuid.uuid4())), full_set(message_id="x"), full_set(results="x"),
            full_set(results=[listing(url="https://shop.example.com/p/%d" % i) for i in range(31)]),
            full_set(results=[listing(url="http://shop.example.com/")]),
            full_set(results=[listing(url="https://127.0.0.1/")]),
            full_set(results=[listing(verified_by_app=True)]),
            full_set(results=[listing(source="app")]),
            full_set(results=[listing(group="maybe")]),
            {"set": None}, {},
        ]
        for bad in bad_sets:
            with patch("app.channel_request", return_value=bad):
                self.assertEqual(self.client.get("/parts/" + SET_ID, headers=self.headers).status_code, 502)

    def test_channel_errors_pass_through(self):
        from fastapi import HTTPException
        for code in (404, 503):
            with patch("app.channel_request", side_effect=HTTPException(code, "x")):
                self.assertEqual(self.client.get("/parts/" + SET_ID, headers=self.headers).status_code, code)

    def test_delete_requires_confirmation(self):
        with patch("app.channel_request", return_value={"deleted": True}) as channel:
            self.assertEqual(self.client.delete("/parts/" + SET_ID, headers=self.headers).status_code, 422)
            self.assertEqual(self.client.delete("/parts/" + SET_ID + "?confirm=false", headers=self.headers).status_code, 422)
            channel.assert_not_called()
            response = self.client.delete("/parts/" + SET_ID + "?confirm=true", headers=self.headers)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json(), {"deleted": True})
        self.assertEqual(channel.call_args.args[:2], ("/parts/" + SET_ID + "?confirm=true", "DELETE"))
        with patch("app.channel_request", return_value={"deleted": False}):
            self.assertEqual(self.client.delete("/parts/" + SET_ID + "?confirm=true", headers=self.headers).status_code, 502)

    def test_other_methods_rejected(self):
        self.assertEqual(self.client.post("/parts", headers=self.headers).status_code, 405)
        self.assertEqual(self.client.put("/parts/" + SET_ID, headers=self.headers).status_code, 405)

    def test_url_check(self):
        for good in ("https://www.ebay.com/itm/1", "https://shop.example.com/a?b=c#d",
                     "https://shop.example.com/a[1]?b=[2]"):
            self.assertTrue(is_public_https_url(good))
        for bad in ("http://example.com/", "https://user:pw@example.com/", "https://example.com@evil.com/",
                    "https://127.0.0.1/", "https://[::1]/", "https://localhost/", "https://a.local/",
                    "https://metadata.internal/", "https://intranet/", "https://example.com:8443/",
                    "https://example.com/a b", "https://" + "a" * 2048 + ".com/", None, 5, "",
                    "https://[v1.example.com]/", "https://[v7.shop.example]:/p"):
            self.assertFalse(is_public_https_url(bad), bad)


if __name__ == "__main__":
    unittest.main()
