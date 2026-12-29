import hashlib
import importlib.util
import tempfile
import unittest
import zlib
from pathlib import Path

MODULE = Path(__file__).parents[1] / "tools" / "inspect_apk.py"
SPEC = importlib.util.spec_from_file_location("inspect_apk", MODULE)
mod = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(mod)

def make_minimal_dex():
    data = bytearray(112)
    data[0:8] = b"dex" + bytes([10]) + b"035" + bytes([0])
    data[32:36] = (112).to_bytes(4, "little")
    data[36:40] = (112).to_bytes(4, "little")
    data[40:44] = (0x12345678).to_bytes(4, "little")
    data[12:32] = hashlib.sha1(data[32:]).digest()
    data[8:12] = (zlib.adler32(data[12:]) & 0xffffffff).to_bytes(4, "little")
    return bytes(data)

class InspectionUnitTests(unittest.TestCase):
    def test_sha256_is_stable(self):
        with tempfile.TemporaryDirectory() as tmp:
            p = Path(tmp) / "sample.apk"
            p.write_bytes(b"GRS-test")
            self.assertEqual(mod.sha256(p), mod.sha256(p))
            self.assertEqual(len(mod.sha256(p)), 64)

    def test_expected_package_is_samsung_gametools(self):
        self.assertEqual(mod.EXPECTED_PACKAGE, "com.samsung.android.game.gametools")

    def test_valid_dex_header_and_checksums(self):
        result = mod.inspect_dex(make_minimal_dex(), "classes.dex")
        self.assertEqual(result["integrity"], "valid")
        self.assertEqual(result["version"], "035")

    def test_corrupt_dex_checksum_fails_closed(self):
        data = bytearray(make_minimal_dex())
        data[8] ^= 0x01
        with self.assertRaisesRegex(RuntimeError, "Adler-32"):
            mod.inspect_dex(bytes(data), "classes.dex")

    def test_aapt_metadata_extracts_version(self):
        output = "package: name='com.samsung.android.game.gametools' versionCode='70001000' versionName='7.0.01.0'\\n"
        meta = mod.parse_package_metadata(output, mod.EXPECTED_PACKAGE)
        self.assertEqual(meta["version_code"], "70001000")
        self.assertEqual(meta["version_name"], "7.0.01.0")

    def test_aapt_metadata_rejects_wrong_package(self):
        with self.assertRaisesRegex(RuntimeError, "Unexpected package"):
            mod.parse_package_metadata("package: name='other.app' versionCode='1'\\n", mod.EXPECTED_PACKAGE)

    def test_wrong_dex_magic_fails_closed(self):
        with self.assertRaisesRegex(RuntimeError, "invalid DEX"):
            mod.inspect_dex(b"not a dex", "classes.dex")

if __name__ == "__main__":
    unittest.main()
