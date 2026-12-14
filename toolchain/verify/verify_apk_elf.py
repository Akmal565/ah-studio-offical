#!/usr/bin/env python3
"""Validate ABI and ELF headers of native libraries in a published APK."""
from pathlib import Path
import struct
import sys
import zipfile

# ABI -> (ELF class, e_machine)
EXPECTED = {"arm64-v8a": (2, 183), "armeabi-v7a": (1, 40), "x86_64": (2, 62)}


def verify(apk):
    with zipfile.ZipFile(apk) as archive:
        seen = {abi: 0 for abi in EXPECTED}
        for entry in archive.infolist():
            parts = entry.filename.split("/")
            if len(parts) != 3 or parts[0] != "lib" or not parts[2].endswith(".so"):
                continue
            abi = parts[1]
            if abi not in EXPECTED:
                raise ValueError(f"Unexpected APK ABI: {abi}")
            with archive.open(entry) as f:
                header = f.read(20)
            if len(header) < 20 or header[:4] != b"\x7fELF" or header[5] not in (1, 2):
                raise ValueError(f"Invalid ELF header: {entry.filename}")
            machine = struct.unpack_from("<H" if header[5] == 1 else ">H", header, 18)[0]
            if (header[4], machine) != EXPECTED[abi]:
                raise ValueError(f"ELF ABI mismatch: {entry.filename}, class={header[4]}, machine={machine}")
            seen[abi] += 1
        if not all(seen.values()):
            raise ValueError(f"Missing native libraries for ABI: {seen}")
        print(f"ELF class and architecture verified: {seen}")


if __name__ == "__main__":
    try:
        verify(Path(sys.argv[1]))
    except (OSError, IndexError, ValueError, zipfile.BadZipFile) as exc:
        print(f"ELF verification failed: {exc}", file=sys.stderr)
        sys.exit(1)
