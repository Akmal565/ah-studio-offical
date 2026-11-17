#!/usr/bin/env python3
"""Static proof that no drawable trips AGP's Kotlin aaptcompiler inline-outlining bug.

AGP bundles a Kotlin resource compiler (com.android.aaptcompiler). Its
XmlProcessor.outlineAttribute (tools/base, branch mirror-goog-studio-main, line ~318) throws

    java.lang.IllegalStateException: Cannot find attribute <attr>

whenever a XML element carries BOTH a direct `android:<attr>` attribute AND an
`<aapt:attr name="android:<attr>">` inline outline with the SAME attribute name. The error
message is misleading (this is the overwrite case, not a missing attribute), and the failure
red `mergeDebugResources` for EVERY build. Native `aapt2 compile` (the CLI) does NOT have
this check, so the bug only reproduces inside Gradle - which is why a locally green
`aapt2 compile --dir` is not enough.

Concrete case that red the whole pipeline (2026-11-11, main): ic_launcher_foreground.xml
carried `android:strokeColor="#FF38BDF8"` together with `<aapt:attr
name="android:strokeColor">` on the same path - the gradient outlining then failed, no APK
was published, and the device kept running a build without the skin-retouch fixes.

This scanner parses every res/**/*.xml with ElementTree and fails on any element whose
android-namespace attribute is also outlined by an aapt:attr child of the same name.

Usage: python3 toolchain/verify/verify_aapt_attr_outlining.py
"""
import glob
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
RES = REPO / "app/src/main/res"
AAPT_TAG = "{http://schemas.android.com/aapt}attr"
ANDROID_NS = "{http://schemas.android.com/apk/res/android}"


def main() -> int:
    conflicts = []
    scanned = 0
    for path in sorted(RES.glob("**/*.xml")):
        try:
            root = ET.parse(path).getroot()
        except ET.ParseError:
            continue  # malformed XML is caught by the build itself; not this scanner's scope
        scanned += 1
        for element in root.iter():
            for child in element:
                if child.tag != AAPT_TAG:
                    continue
                name = child.get("name", "")
                if not name.startswith("android:"):
                    continue
                attr = name.split(":", 1)[1]
                if ANDROID_NS + attr in element.attrib:
                    conflicts.append(f"{path.relative_to(REPO)}: <{element.tag.split('}')[-1]}> "
                                     f"has android:{attr} AND <aapt:attr name=\"android:{attr}\">")
    if conflicts:
        print(f"FAIL {len(conflicts)} aapt:attr outlining conflict(s):")
        for c in conflicts:
            print("  " + c)
        print("Fix: delete the direct android:<attr> attribute (the aapt:attr outline IS the "
              "effective value) or rename one side. See the scanner docstring.")
        return 1
    print(f"PASS no direct-attribute vs <aapt:attr> conflicts in {scanned} res XML files")
    return 0


if __name__ == "__main__":
    sys.exit(main())
