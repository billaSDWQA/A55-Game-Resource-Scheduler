import importlib.util
import tempfile
import unittest
from pathlib import Path

MODULE = Path(__file__).parents[1] / "tools" / "inspect_apk.py"
SPEC = importlib.util.spec_from_file_location("inspect_apk", MODULE)
mod = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(mod)

class InspectionUnitTests(unittest.TestCase):
    def test_sha256_is_stable(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "sample.apk"
            p.write_bytes(b"GRS-test")
            self.assertEqual(mod.sha256(p), mod.sha256(p))
            self.assertEqual(len(mod.sha256(p)), 64)

    def test_expected_package_is_samsung_gametools(self):
        self.assertEqual(mod.EXPECTED_PACKAGE, "com.samsung.android.game.gametools")

if __name__ == "__main__":
    unittest.main()
