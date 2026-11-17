#!/usr/bin/env python3
"""
Static crash guard for Compose resource loading.

Why this exists (both were real production crashes, 2026-11-14 / 2026-11-15 device reports,
Android 15 / SDK 35, Main thread):

  1. The preset-thumbnail loader called painterResource(R.drawable.preset_thumb_*).
  2. The export process page called painterResource(R.mipmap.ic_launcher_round), which on
     API 26+ resolves to res/mipmap-anydpi-v26/ic_launcher_round.xml (an <adaptive-icon>).

  Compose's painterResource (and vectorResource) reject any resolved path ending in ".xml"
  whose root tag is not <vector>, and throw on the calling thread:

      java.lang.IllegalArgumentException:
          Only VectorDrawables and rasterized asset types are supported ex. PNG, JPG, WEBP

  In production this fired during a measure-time subcomposition (BoxWithConstraints in the
  editor), killing the app the moment the export flow composed - BEFORE the export started.
  A silent app update can make this worse: OEMs keep the old process alive across the
  install, and a stale R.drawable constant then resolves to an arbitrary resources.arsc
  entry, e.g. a layer-list XML, so even a normally-safe raster id became a crashing XML id.

This script fails CI when app source calls androidx.compose.ui.res.painterResource or
androidx.compose.ui.res.vectorResource with a literal resource id Compose cannot load:

  * painterResource: the resolved file must be a raster (.png/.jpg/.jpeg/.webp/.bmp/.gif,
    including .9.png) or an XML whose root element is <vector>.
  * vectorResource:  the resolved file must be an XML whose root element is <vector>.

Resolution rule mirrors the platform: a -vNN (e.g. -anydpi-v26) masked variant wins over
plain density variants, so a single non-vector XML masked variant poisons the id for every
API-level bucket that selects it. Calls with non-literal ids cannot be resolved
statically - they are reported as WARN (exit code unaffected), never silently passed.

Pure Python, no dependencies. Exit 1 on any FAIL.
--self-test builds a synthetic fixture tree in a temp dir and asserts the expected
PASS/FAIL verdicts, so the guard itself is tested.
"""
import argparse
import os
import re
import sys
import tempfile

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
SRC_ROOTS = ("app/src",)
RES_ROOT = "app/src/main/res"

RASTER_EXT = (".png", ".jpg", ".jpeg", ".webp", ".bmp", ".gif")

# painterResource(R.drawable.foo) / vectorResource(R.mipmap.bar) / imageResource(...)
CALL = re.compile(
    r"\b(painterResource|vectorResource)\s*\(\s*R\.(drawable|mipmap)\.([A-Za-z0-9_]+)"
)
# painterResource(someVariable) - literal resolution impossible, warn only.
CALL_DYNAMIC = re.compile(r"\b(painterResource|vectorResource)\s*\(\s*(?!R\.)")


def strip_kotlin_comments(src):
    src = re.sub(r"/\*.*?\*/", "", src, flags=re.S)
    src = re.sub(r"//[^\n]*", "", src)
    return src


def find_calls(path):
    with open(path, "r", encoding="utf-8") as f:
        src = strip_kotlin_comments(f.read())
    calls = []
    for m in CALL.finditer(src):
        line = src.count("\n", 0, m.start()) + 1
        calls.append((line, m.group(1), m.group(2), m.group(3)))
    dynamics = [
        src.count("\n", 0, m.start()) + 1
        for m in CALL_DYNAMIC.finditer(src)
        if not CALL.match(src, m.start())
    ]
    return calls, dynamics


def res_variants(res_root, res_type, name):
    """All resource files providing R.<res_type>.<name> (any density/config qualifier)."""
    prefix = res_type + "-"
    out = []
    if not os.path.isdir(res_root):
        return out
    for config in os.listdir(res_root):
        if not (config == res_type or config.startswith(prefix)):
            continue
        d = os.path.join(res_root, config)
        if not os.path.isdir(d):
            continue
        for entry in os.listdir(d):
            if entry.startswith("."):
                continue
            base, ext = os.path.splitext(entry)
            # .9.png and friends: splitext once, name keeps the .9 infix comparison separate
            if base == name or entry == name + ".9.png" or os.path.splitext(base)[0] == name:
                out.append((config, os.path.join(d, entry)))
    return out


def qualifier_rank(config):
    """Higher wins: -anydpi/-nodpi -vNN masked variants are what modern API levels load."""
    rank = 1
    m = re.search(r"-v(\d+)\b", config)
    if m:
        rank = 2 + int(m.group(1)) / 1000.0  # v26 > v23, all > unmasked
    elif "anydpi" in config:
        rank = 1.5
    return rank


def pick_effective(variants):
    top = max(qualifier_rank(c) for c, _ in variants)
    return [(c, p) for c, p in variants if qualifier_rank(c) == top]


def xml_root_tag(path):
    """Root element local name of an XML drawable, or None when it cannot be parsed."""
    try:
        with open(path, "r", encoding="utf-8") as f:
            head = f.read(8192)
    except (OSError, UnicodeDecodeError):
        return None
    head = re.sub(r"<!--.*?-->", "", head, flags=re.S)
    head = re.sub(r"<\?xml[^>]*\?>", "", head)
    head = re.sub(r"<!DOCTYPE[^>]*>", "", head, flags=re.S)
    m = re.search(r"<([A-Za-z_][\w.-]*)", head)
    return m.group(1).split(":")[-1] if m else None


def check_tree(root):
    """Verify one repository layout rooted at `root`. Returns (fails, warns, n_checks)."""
    res_root = os.path.join(root, RES_ROOT)
    fails, warns = [], []
    n_checks = 0

    def fail(msg):
        fails.append(msg)
        print(f"  FAIL  {msg}")

    def warn(msg):
        warns.append(msg)
        print(f"  WARN  {msg}")

    for rel_src in SRC_ROOTS:
        src_dir = os.path.join(root, rel_src)
        if not os.path.isdir(src_dir):
            continue
        for dirpath, _dirs, files in os.walk(src_dir):
            for fname in files:
                if not fname.endswith(".kt"):
                    continue
                path = os.path.join(dirpath, fname)
                rel = os.path.relpath(path, root)
                calls, dynamics = find_calls(path)
                n_checks += len(calls) + len(dynamics)
                for line in dynamics:
                    warn(f"{rel}:{line}  resource id is not a literal R.* - cannot resolve statically")
                for line, api, res_type, name in calls:
                    variants = res_variants(res_root, res_type, name)
                    if not variants:
                        fail(f"{rel}:{line}  {api}(R.{res_type}.{name}) :: no matching resource under {RES_ROOT}")
                        continue
                    effective = pick_effective(variants)
                    for config, fpath in effective:
                        ext = os.path.splitext(fpath)[1].lower()
                        is_nine = fpath.endswith(".9.png")
                        if ext == ".xml":
                            tag = xml_root_tag(fpath)
                            if tag == "vector":
                                continue
                            kind = f"<{tag}>" if tag else "unparseable XML"
                            fail(
                                f"{rel}:{line}  {api}(R.{res_type}.{name}) :: resolves to "
                                f"{os.path.relpath(fpath, root)} ({kind} in {config}) - Compose supports "
                                f"only <vector> XML and raster drawables (the adaptive-icon/layer-list crash). "
                                f"Load it through ContextCompat.getDrawable + a Canvas bitmap instead"
                            )
                        elif ext in RASTER_EXT or is_nine:
                            if api == "vectorResource":
                                fail(
                                    f"{rel}:{line}  vectorResource(R.{res_type}.{name}) :: resolves to "
                                    f"{os.path.relpath(fpath, root)} ({ext} in {config}) - vectorResource requires a <vector> XML"
                                )
                        else:
                            fail(
                                f"{rel}:{line}  {api}(R.{res_type}.{name}) :: resolves to "
                                f"{os.path.relpath(fpath, root)} ({ext} in {config}) - unsupported drawable type for Compose"
                            )
    return fails, warns, n_checks


def self_test():
    """Synthetic fixture: the guard must catch every bad variant and pass the good ones."""
    with tempfile.TemporaryDirectory(prefix="compose_res_guard_") as tmp:
        def put(rel, content):
            p = os.path.join(tmp, rel)
            os.makedirs(os.path.dirname(p), exist_ok=True)
            with open(p, "w", encoding="utf-8") as f:
                f.write(content)

        # --- fixture resources
        put("app/src/main/res/mipmap-anydpi-v26/ic_launcher_round.xml",
            '<?xml version="1.0"?>\n<adaptive-icon><background android:drawable="@color/b"/>'
            '<foreground android:drawable="@drawable/ic_launcher_foreground"/></adaptive-icon>\n')
        put("app/src/main/res/mipmap-hdpi/ic_launcher_round.png", "fake-png")
        put("app/src/main/res/drawable/ok_vector.xml",
            '<?xml version="1.0"?>\n<vector xmlns:android="http://schemas.android.com/apk/res/android" '
            'android:width="24dp" android:height="24dp" android:viewportWidth="24" android:viewportHeight="24">'
            '<path android:fillColor="#FFFFFF" android:pathData="M0,0h24v24H0z"/></vector>\n')
        put("app/src/main/res/drawable-nodpi/thumb.jpg", "fake-jpg")
        put("app/src/main/res/drawable/layer.xml",
            '<?xml version="1.0"?>\n<layer-list><item android:drawable="@color/b"/></layer-list>\n')
        put("app/src/main/res/drawable/shape.xml",
            '<?xml version="1.0"?>\n<shape><solid android:color="#000000"/></shape>\n')

        # --- fixture sources
        put("app/src/main/java/good/Good.kt",
            "package good\n"
            "// painterResource(R.mipmap.ic_launcher_round) in a comment must be ignored\n"
            "fun a() = painterResource(R.drawable.ok_vector)\n"
            "fun b() = painterResource(R.drawable.thumb)\n"
            "fun c() = vectorResource(R.drawable.ok_vector)\n")
        put("app/src/main/java/bad/Bad.kt",
            "package bad\n"
            "fun launcher() = painterResource(R.mipmap.ic_launcher_round)\n"
            "fun layerList() = painterResource(R.drawable.layer)\n"
            "fun shapeXml() = painterResource(R.drawable.shape)\n"
            "fun vecOfRaster() = vectorResource(R.drawable.thumb)\n"
            "fun missing() = painterResource(R.drawable.does_not_exist)\n")

        print("== self-test: bad tree must FAIL with exactly the expected findings")
        fails, warns, _ = check_tree(tmp)
        expected_subs = [
            ("(R.mipmap.ic_launcher_round)", 1),
            ("(R.drawable.layer)", 1),
            ("(R.drawable.shape)", 1),
            ("vectorResource(R.drawable.thumb)", 1),
            ("(R.drawable.does_not_exist)", 1),
        ]
        ok = True
        for sub, want in expected_subs:
            got = sum(1 for f in fails if sub in f)
            status = "ok" if got == want else f"MISMATCH got={got} want={want}"
            if got != want:
                ok = False
            print(f"    [{status}] {sub}")
        if ok:
            print("== self-test: good-file expectations hold (only the 5 intended findings)")
        else:
            print("== self-test: FAILED")
            return 1
        return 0


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--root", default=REPO, help="repository layout root (default: this repo)")
    parser.add_argument("--self-test", action="store_true", help="run the synthetic fixture self-test and exit")
    args = parser.parse_args()

    if args.self_test:
        return self_test()

    print(f"Compose XML resource guard :: root={args.root}")
    fails, warns, n_checks = check_tree(args.root)
    print(f"\n{n_checks} Compose resource call site(s) checked, {len(fails)} failure(s), {len(warns)} warning(s)")
    if fails:
        print("FAIL: Compose cannot load the resource(s) listed above.")
        print("      Use ContextCompat.getDrawable + Canvas rasterization (see ExportScreen.kt EXPORT CRASH FIX),")
        print("      or BitmapFactory.decodeResource with a glyph fallback (see EffectsPanels.kt).")
        return 1
    print("PASS: every Compose resource loader call site resolves to a raster or <vector> XML.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
