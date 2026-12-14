import contextlib
import io
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch
import zipfile

import verify_release_apk as gate

GOOD_BADGING = """package: name='com.aistudio.videostudio.hkmqzp' versionCode='1'
sdkVersion:'24'
native-code: 'arm64-v8a' 'armeabi-v7a' 'x86_64'
"""


def fake_command(*args):
    if Path(args[0]).name == "aapt":
        return GOOD_BADGING if args[2] == "badging" else "N: android=http://schemas.android.com/apk/res/android\n"
    if Path(args[0]).name == "apksigner":
        return "Verified using v2 scheme: true\n"
    return "ok"


class VerifyReleaseApkTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.apk = Path(self.tmp.name) / "app.apk"

    def create(self, omit=None, duplicate=False):
        entries = ["AndroidManifest.xml", "classes.dex", "resources.arsc"] + [
            f"lib/{abi}/{lib}" for abi in gate.ABIS for lib in gate.LIBRARIES
        ]
        with zipfile.ZipFile(self.apk, "w") as archive:
            for entry in entries:
                if entry != omit:
                    archive.writestr(entry, b"fixture")
            if duplicate:
                with contextlib.redirect_stderr(io.StringIO()):
                    archive.writestr("classes.dex", b"duplicate")

    def verify(self):
        with contextlib.redirect_stdout(io.StringIO()):
            return gate.verify(self.apk, Path("/fake-tools"))

    @patch.object(gate, "command", side_effect=fake_command)
    def test_valid_shape_and_tool_results(self, _):
        self.create()
        self.assertEqual(64, len(self.verify()))

    @patch.object(gate, "command", side_effect=fake_command)
    def test_missing_library_and_duplicate_entries_fail(self, _):
        self.create(omit="lib/arm64-v8a/libah_whisper.so")
        with self.assertRaisesRegex(ValueError, "Missing native library"):
            self.verify()
        self.create(duplicate=True)
        with self.assertRaisesRegex(ValueError, "duplicate"):
            self.verify()

    @patch.object(gate, "command", side_effect=fake_command)
    def test_invalid_zip_is_rejected(self, _):
        self.apk.write_bytes(b"not an apk")
        with self.assertRaises(zipfile.BadZipFile):
            self.verify()

    def test_signing_failure_stops_verification(self):
        self.create()
        def failure(*args):
            if Path(args[0]).name == "apksigner":
                raise ValueError("signature failed")
            return fake_command(*args)
        with patch.object(gate, "command", side_effect=failure):
            with self.assertRaisesRegex(ValueError, "signature failed"):
                self.verify()

    def test_test_only_flag_is_rejected(self):
        self.create()
        def mock(*args):
            if Path(args[0]).name == "aapt" and args[2] == "xmltree":
                return "A: android:testOnly(0x01010272)=(type 0x12)0xffffffff\n"
            return fake_command(*args)
        with patch.object(gate, "command", side_effect=mock):
            with self.assertRaisesRegex(ValueError, "test-only"):
                self.verify()

    def test_wrong_package_or_sdk_or_abi_is_rejected(self):
        self.create()
        for invalid in (
            GOOD_BADGING.replace(gate.PACKAGE, "other.app"),
            GOOD_BADGING.replace("sdkVersion:'24'", "sdkVersion:'30'"),
            GOOD_BADGING.replace(" 'arm64-v8a'", ""),
        ):
            def mock(*args):
                return invalid if Path(args[0]).name == "aapt" and args[2] == "badging" else fake_command(*args)
            with patch.object(gate, "command", side_effect=mock):
                with self.assertRaises(ValueError):
                    self.verify()


if __name__ == "__main__":
    unittest.main()
