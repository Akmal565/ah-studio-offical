#!/usr/bin/env python3
"""Fail closed on corrupt, unsigned, misaligned or incompatible CI release APKs.

This verifies the built APK on the build runner, not an end user's downloaded copy or device.
Android build-tools (aapt, apksigner and zipalign) must be supplied explicitly.
"""
import argparse
import hashlib
from pathlib import Path
import re
import subprocess
import sys
import zipfile

PACKAGE = "com.aistudio.videostudio.hkmqzp"
# XC-15 (app/build.gradle.kts): release artifacts ship arm64-v8a + armeabi-v7a only.
# x86_64 is an emulator-only ABI and is intentionally excluded from release builds
# (it would roughly double the native payload with libah_engine + libah_whisper per ABI).
# A release-APK verifier must match the release ABI set, not the debug one.
ABIS = ("arm64-v8a", "armeabi-v7a")
LIBRARIES = ("libah_engine.so", "libah_whisper.so")


def command(*args):
    result = subprocess.run([str(arg) for arg in args], capture_output=True, text=True)
    if result.returncode:
        raise ValueError(f"{' '.join(map(str, args))} failed:\n{result.stdout}{result.stderr}")
    return result.stdout


def verify(apk: Path, tools: Path):
    if not apk.is_file() or apk.stat().st_size == 0:
        raise ValueError(f"Missing or empty APK: {apk}")
    with zipfile.ZipFile(apk) as archive:
        names = archive.namelist()
        if len(names) != len(set(names)):
            raise ValueError("APK contains duplicate ZIP entries")
        for required in ("AndroidManifest.xml", "classes.dex", "resources.arsc"):
            if required not in names:
                raise ValueError(f"Missing APK entry: {required}")
        for abi in ABIS:
            for library in LIBRARIES:
                name = f"lib/{abi}/{library}"
                if name not in names:
                    raise ValueError(f"Missing native library: {name}")
        damaged = archive.testzip()
        if damaged:
            raise ValueError(f"Corrupt ZIP entry: {damaged}")

    badging = command(tools / "aapt", "dump", "badging", apk)
    package = re.search(r"^package: name='([^']+)'", badging, re.M)
    minimum = re.search(r"^sdkVersion:'(\d+)'", badging, re.M)
    native = re.search(r"^native-code:\s*(.*)$", badging, re.M)
    if not package or package.group(1) != PACKAGE:
        raise ValueError("Unexpected or missing package name in APK manifest")
    if not minimum or int(minimum.group(1)) != 24:
        raise ValueError("Unexpected or missing minSdkVersion (expected Android 7/API 24)")
    if not native or not set(ABIS).issubset(set(re.findall(r"'([^']+)'", native.group(1)))):
        raise ValueError("Manifest native ABI list does not include all supported architectures")
    manifest = command(tools / "aapt", "dump", "xmltree", apk, "AndroidManifest.xml")
    test_only = re.search(r"android:testOnly(?:\(0x[0-9a-fA-F]+\))?=(.*)", manifest)
    if test_only and not re.match(r'^(?:\(type 0x12\)0x0+|"false")\s*$', test_only.group(1).strip()):
        raise ValueError("Release APK is marked test-only or its testOnly value could not be verified")

    command(tools / "zipalign", "-c", "-v", "4", apk)
    signature = command(tools / "apksigner", "verify", "--verbose", "--print-certs", apk)
    if "Verified" not in signature:
        raise ValueError("apksigner did not report a verified signature")
    digest = hashlib.sha256()
    with apk.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    print(f"APK verified: {apk} ({apk.stat().st_size} bytes)\nSHA-256: {digest.hexdigest()}")
    print(signature)
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", type=Path)
    parser.add_argument("build_tools", type=Path, help="Android SDK build-tools directory")
    args = parser.parse_args()
    try:
        verify(args.apk, args.build_tools)
    except (ValueError, OSError, zipfile.BadZipFile) as exc:
        print(f"APK verification failed: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
