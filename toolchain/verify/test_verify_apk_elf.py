import struct
from pathlib import Path
import tempfile
import unittest
import zipfile
import verify_apk_elf as check


def elf(klass, machine):
    h = bytearray(20)
    h[:4] = b"\x7fELF"
    h[4:6] = bytes([klass, 1])
    struct.pack_into("<H", h, 18, machine)
    return h


class ElfTest(unittest.TestCase):
    def make_apk(self, bad=None):
        f = tempfile.NamedTemporaryFile(suffix=".apk", delete=False)
        f.close()
        path = Path(f.name)
        self.addCleanup(path.unlink)
        with zipfile.ZipFile(path, "w") as z:
            for abi, (klass, machine) in check.EXPECTED.items():
                h = elf(klass, machine if abi != bad else 999)
                z.writestr(f"lib/{abi}/libfoo.so", h)
        return path

    def test_correct_headers(self):
        check.verify(self.make_apk())

    def test_bad_arm64_header(self):
        with self.assertRaisesRegex(ValueError, "ABI mismatch"):
            check.verify(self.make_apk("arm64-v8a"))

    def test_empty_archive(self):
        with tempfile.NamedTemporaryFile(suffix=".apk") as f:
            with zipfile.ZipFile(f.name, "w"):
                pass
            with self.assertRaisesRegex(ValueError, "Missing"):
                check.verify(Path(f.name))


if __name__ == "__main__":
    unittest.main()
