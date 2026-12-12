import unittest
from usage_policy import BLOCKED, subscription_environment

class UsagePolicyTests(unittest.TestCase):
    def test_confirmation_required(self):
        for value in ("", "0", "true"):
            with self.assertRaises(ValueError):
                subscription_environment({"VISIONCLAUDE_SUBSCRIPTION_CONFIRMED": value})

    def test_alternate_routes_rejected(self):
        for key in BLOCKED:
            with self.subTest(key=key), self.assertRaises(ValueError):
                subscription_environment({"VISIONCLAUDE_SUBSCRIPTION_CONFIRMED": "1", key: "configured"})

    def test_confirmed_environment(self):
        env = {"VISIONCLAUDE_SUBSCRIPTION_CONFIRMED": "1", "PATH": "/usr/bin"}
        result = subscription_environment(env)
        self.assertEqual(result, env)
        self.assertIsNot(result, env)
