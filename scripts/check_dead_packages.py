#!/usr/bin/env python3
"""DP-02/DP-03/DP-17/UD-01/UD-02 dead-package consumer check.

For each candidate directory, lists every file OUTSIDE the candidate that references its
package path, so deletion decisions are evidence-based (rule: verify Kotlin/JNI/reflection
references first).
"""
import pathlib, re, sys

ROOT = pathlib.Path("app/src")
CANDIDATES = {
    "animation.core": "com.ahstudio.animation.core",
    "animation.camera": "com.ahstudio.animation.camera",
    "animation.diagnostics": "com.ahstudio.animation.diagnostics",
    "animation.easing": "com.ahstudio.animation.easing",
    "animation.keyframes": "com.ahstudio.animation.keyframes",
    "animation.parenting": "com.ahstudio.animation.parenting",
    "animation.particles": "com.ahstudio.animation.particles",
    "animation.procedural": "com.ahstudio.animation.procedural",
    "animation.properties": "com.ahstudio.animation.properties",
    "animation.render": "com.ahstudio.animation.render",
    "animation.shape": "com.ahstudio.animation.shape",
    "animation.time": "com.ahstudio.animation.time",
    "animation.undo": "com.ahstudio.animation.undo",
    "screeneditor": "com.ahstudio.screeneditor",
}

all_files = [p for p in ROOT.rglob("*.kt")]
for name, pkg in CANDIDATES.items():
    pkg_path = ROOT / "main" / "java" / pkg.replace(".", "/")
    if not pkg_path.exists():
        print(f"{name}: PACKAGE MISSING (already deleted)")
        continue
    external = []
    for f in all_files:
        rel = f.as_posix()
        if rel.startswith(f"app/src/main/java/{pkg.replace('.', '/')}"):
            continue
        try:
            src = f.read_text(encoding="utf-8", errors="ignore")
        except Exception:
            continue
        if re.search(rf"com\.ahstudio\.animation\.{name.split('.')[-1]}\b|{re.escape(pkg)}", src):
            external.append(rel.replace("app/src/", ""))
    print(f"{name}: external refs -> {external if external else 'NONE'}")
