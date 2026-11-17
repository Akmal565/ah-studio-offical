#!/usr/bin/env bash
# Repo cleanup script for Ah-Studio-Official-
#
# Removes:
#   1. Duplicate Arabic fonts (4 .ttf files identical to fonts/urdu/ copies).
#      FontManager.kt is updated to point the 4 "Arabic" entries at the
#      fonts/urdu/ paths so app behaviour is unchanged.
#   2. Placeholder ExampleUnitTest.kt (just asserts 2+2=4, no real coverage).
#      ExampleInstrumentedTest.kt is KEPT — it has a real assertion that
#      catches applicationId rename bugs.
#   3. Adds `skills/` to .gitignore so future agent skill files never get
#      committed again (skills/ already not on remote, this is a guardrail).

set -euo pipefail

REPO_ROOT="/home/z/my-project"
cd "$REPO_ROOT"

echo "=== Step 1: Patch FontManager.kt (redirect Arabic entries to fonts/urdu/) ==="

FONT_MANAGER="app/src/main/java/com/example/util/FontManager.kt"

# Replace the 4 Arabic font path entries with their urdu/ equivalents.
# Content is byte-for-byte identical (verified by md5sum earlier), so this
# is a pure path swap — the rendered glyphs are unchanged.
python3 - <<'PY'
import re
from pathlib import Path

fm = Path("/home/z/my-project/app/src/main/java/com/example/util/FontManager.kt")
text = fm.read_text()

# Replace the 4 Arabic path entries with urdu/ paths.
# We deliberately touch only the path string, not the display name or category.
replacements = [
    ('"fonts/arabic/NotoNaskhArabic-Regular.ttf"', '"fonts/urdu/NotoNaskhArabic-Regular.ttf"'),
    ('"fonts/arabic/ScheherazadeNew-Regular.ttf"',  '"fonts/urdu/ScheherazadeNew-Regular.ttf"'),
    ('"fonts/arabic/MarkaziText-Regular.ttf"',     '"fonts/urdu/MarkaziText-Regular.ttf"'),
    ('"fonts/arabic/ReemKufi-Regular.ttf"',       '"fonts/urdu/ReemKufi-Regular.ttf"'),
]

for old, new in replacements:
    count = text.count(old)
    if count != 1:
        raise SystemExit(f"Expected exactly 1 occurrence of {old}, found {count}")
    text = text.replace(old, new)

# Update the section comment so the next maintainer understands the duplicate
# was deliberately eliminated.
old_comment = "    // ---- Arabic (real Arabic-script fonts reused from the same OFL upstream) ----"
new_comment = (
    "    // ---- Arabic (reuses the same OFL .ttf files shipped under fonts/urdu/; the\n"
    "    //      byte-identical copies that used to live under fonts/arabic/ were\n"
    "    //      removed to deduplicate the APK) ----"
)
if old_comment in text:
    text = text.replace(old_comment, new_comment)
else:
    print(f"WARN: Arabic section comment not found — skipping comment update")

fm.write_text(text)
print("FontManager.kt patched OK")
PY

echo ""
echo "=== Step 2: git rm 4 duplicate Arabic font files ==="
git rm -f \
  app/src/main/assets/fonts/arabic/MarkaziText-Regular.ttf \
  app/src/main/assets/fonts/arabic/NotoNaskhArabic-Regular.ttf \
  app/src/main/assets/fonts/arabic/ReemKufi-Regular.ttf \
  app/src/main/assets/fonts/arabic/ScheherazadeNew-Regular.ttf

# Remove the now-empty arabic/ directory from the asset tree.
if [ -d "app/src/main/assets/fonts/arabic" ] && \
   [ -z "$(ls -A app/src/main/assets/fonts/arabic 2>/dev/null)" ]; then
  rmdir app/src/main/assets/fonts/arabic
  echo "Removed empty directory: app/src/main/assets/fonts/arabic/"
fi

echo ""
echo "=== Step 3: git rm placeholder ExampleUnitTest.kt ==="
git rm -f app/src/test/java/com/example/ExampleUnitTest.kt

# Remove the empty com/example directory under test/ if no siblings remain.
if [ -d "app/src/test/java/com/example" ] && \
   [ -z "$(ls -A app/src/test/java/com/example 2>/dev/null)" ]; then
  rmdir app/src/test/java/com/example
  echo "Removed empty directory: app/src/test/java/com/example/"
fi

echo ""
echo "=== Step 4: Append `skills/` guardrail to .gitignore ==="
if ! grep -qE "^skills/$" .gitignore; then
  printf "\n# Z.ai agent skills directory — must never be committed to the app repo.\nskills/\n" >> .gitignore
  echo "Added 'skills/' to .gitignore"
else
  echo "'skills/' already in .gitignore — no change"
fi

echo ""
echo "=== Step 5: Verify cleanup summary ==="
echo "Files staged for removal:"
git diff --cached --name-status --diff-filter=D | head -20
echo ""
echo "Files staged for modification:"
git diff --cached --name-status --diff-filter=M | head -20
echo ""
echo "Files staged for addition:"
git diff --cached --name-status --diff-filter=A | head -20

echo ""
echo "=== Step 6: Validate FontManager.kt no longer references fonts/arabic/ ==="
if grep -qE "fonts/arabic/" app/src/main/java/com/example/util/FontManager.kt; then
  echo "ERROR: FontManager.kt still references fonts/arabic/" >&2
  grep -nE "fonts/arabic/" app/src/main/java/com/example/util/FontManager.kt
  exit 1
else
  echo "OK: FontManager.kt no longer references fonts/arabic/"
fi

echo ""
echo "=== Step 7: Validate no other source file references fonts/arabic/ ==="
OTHER_REFS=$(grep -rlE "fonts/arabic/" app/src/main/java app/src/main/res app/src/test app/src/androidTest 2>/dev/null || true)
if [ -n "$OTHER_REFS" ]; then
  echo "WARN: Other files still reference fonts/arabic/:"
  echo "$OTHER_REFS"
  echo "Review these before committing."
else
  echo "OK: No other source references fonts/arabic/"
fi

echo ""
echo "=== Step 8: Validate build.gradle.kts still references no deleted test ==="
if grep -qE "ExampleUnitTest" app/build.gradle.kts build.gradle.kts settings.gradle.kts 2>/dev/null; then
  echo "ERROR: Build config still references ExampleUnitTest" >&2
  exit 1
else
  echo "OK: Build config does not reference ExampleUnitTest"
fi

echo ""
echo "=== CLEANUP SCRIPT DONE ==="
