import os
from pathlib import Path
import subprocess
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("install_release_apk.sh")


class InstallReleaseApkTest(unittest.TestCase):
    def run_case(self, install_output, install_code=0, package_output="package:/fake.apk"):
        with tempfile.TemporaryDirectory() as tmp:
            adb = Path(tmp) / "adb"
            adb.write_text("#!/usr/bin/env bash\nif [ \"$1\" = install ]; then echo \"$INSTALL_OUTPUT\"; exit \"$INSTALL_CODE\"; fi\necho \"$PACKAGE_OUTPUT\"\n")
            adb.chmod(0o755)
            env = dict(os.environ, PATH=tmp + os.pathsep + os.environ["PATH"],
                       INSTALL_OUTPUT=install_output, INSTALL_CODE=str(install_code), PACKAGE_OUTPUT=package_output)
            return subprocess.run(["bash", str(SCRIPT), "/fake.apk"], env=env, capture_output=True, text=True)

    def test_success_requires_android_registration(self):
        self.assertEqual(0, self.run_case("Success").returncode)
        self.assertNotEqual(0, self.run_case("Success", package_output="").returncode)

    def test_installer_failure_is_an_error_annotation(self):
        result = self.run_case("Failure [INSTALL_PARSE_FAILED_NO_CERTIFICATES]", 1)
        self.assertNotEqual(0, result.returncode)
        self.assertIn("::error::APK install failed", result.stdout)
        self.assertIn("INSTALL_PARSE_FAILED_NO_CERTIFICATES", result.stdout)

    def test_zero_exit_without_success_is_rejected(self):
        self.assertNotEqual(0, self.run_case("Failure [INSTALL_FAILED_INVALID_APK]").returncode)


if __name__ == "__main__":
    unittest.main()
