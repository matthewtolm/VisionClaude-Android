import os
import unittest
import uuid
from unittest.mock import patch
from fastapi.testclient import TestClient
from app import app

PROFILE_ID = str(uuid.uuid4())


class GarageGatewayTests(unittest.TestCase):
    def setUp(self):
        self.env = patch.dict(os.environ, {"MEDIA_TOKEN": "m" * 32, "VISIONCLAUDE_CHANNEL_TOKEN": ""})
        self.env.start()
        self.addCleanup(self.env.stop)
        self.client = TestClient(app)
        self.headers = {"Authorization": "Bearer " + "m" * 32}

    def test_auth_and_unconfigured(self):
        self.assertEqual(self.client.get("/garage").status_code, 401)
        self.assertEqual(self.client.get("/garage", headers=self.headers).status_code, 503)

    def test_list(self):
        payload = {"profiles": [{"id": PROFILE_ID, "name": "Truck", "category": "commercial_truck", "active": True}],
                   "active_id": PROFILE_ID}
        with patch("app.channel_request", return_value=payload) as channel:
            response = self.client.get("/garage", headers=self.headers)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json(), payload)
        self.assertEqual(response.headers["cache-control"], "no-store")
        self.assertEqual(channel.call_args.kwargs["max_bytes"], 1048576)
        for bad in ({"profiles": "x", "active_id": None}, {"profiles": [{"id": "nope"}], "active_id": None},
                    {"profiles": [], "active_id": "nope"}, {"profiles": [{}] * 501, "active_id": None}):
            with patch("app.channel_request", return_value=bad):
                self.assertEqual(self.client.get("/garage", headers=self.headers).status_code, 502)

    def test_get(self):
        payload = {"profile": {"id": PROFILE_ID, "name": "Truck"}, "active": False, "vin_inspection": None}
        with patch("app.channel_request", return_value=payload) as channel:
            response = self.client.get("/garage/" + PROFILE_ID, headers=self.headers)
        self.assertEqual(response.json(), payload)
        self.assertEqual(channel.call_args.args[0], "/garage/" + PROFILE_ID)
        self.assertEqual(self.client.get("/garage/not-a-uuid", headers=self.headers).status_code, 422)
        with patch("app.channel_request", return_value=dict(payload, profile={"id": str(uuid.uuid4())})):
            self.assertEqual(self.client.get("/garage/" + PROFILE_ID, headers=self.headers).status_code, 502)

    def test_set_active(self):
        for value in (PROFILE_ID, None):
            with patch("app.channel_request", return_value={"active_id": value}) as channel:
                response = self.client.post("/garage/active", json={"id": value}, headers=self.headers)
            self.assertEqual(response.status_code, 200)
            self.assertEqual(response.json(), {"active_id": value})
            self.assertEqual(channel.call_args.args[:2], ("/garage/active", "POST"))
        for body in ({}, {"id": "x"}, {"id": 5}, {"id": PROFILE_ID, "extra": 1}, []):
            self.assertEqual(self.client.post("/garage/active", json=body, headers=self.headers).status_code, 422)
        self.assertEqual(self.client.post("/garage/active", content=b"x" * 1025, headers=self.headers).status_code, 413)

    def test_delete_requires_confirmation(self):
        with patch("app.channel_request", return_value={"deleted": True}) as channel:
            self.assertEqual(self.client.delete("/garage/" + PROFILE_ID, headers=self.headers).status_code, 422)
            channel.assert_not_called()
            response = self.client.delete("/garage/" + PROFILE_ID + "?confirm=true", headers=self.headers)
        self.assertEqual(response.status_code, 200)
        self.assertEqual(response.json(), {"deleted": True})
        self.assertEqual(channel.call_args.args, ("/garage/" + PROFILE_ID + "?confirm=true", "DELETE"))


if __name__ == "__main__":
    unittest.main()
