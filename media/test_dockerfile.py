import re
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent


class DockerfileTests(unittest.TestCase):
    def test_every_runtime_module_is_copied_into_the_image(self):
        copied = set()
        for line in (HERE / "Dockerfile").read_text().splitlines():
            if line.startswith("COPY "):
                copied.update(line.split()[1:-1])
        modules = {p.name for p in HERE.glob("*.py") if not p.name.startswith("test_")}
        self.assertEqual(sorted(modules - copied), [], "add these modules to the Dockerfile COPY line")


if __name__ == "__main__":
    unittest.main()
