#!/usr/bin/env python3
"""TL-03: route every direct _selectedElement.value write through the selection manager so the
focused element and the selected id-set can never diverge (wrong-clip-delete bug)."""
import re, pathlib

p = pathlib.Path("app/src/main/java/com/example/engine/TimelineEngine.kt")
src = p.read_text()

# 1) `_selectedElement.value = SelectedTrackElement.X(...)` -> `selection.select(SelectedTrackElement.X(...))`
pat = re.compile(r"^(\s*)_selectedElement\.value = (SelectedTrackElement\..+)$", re.M)
n1 = len(pat.findall(src))
src = pat.sub(r"\1selection.select(\2)", src)

# 2) bulk duplicate/paste sites: ids already assigned, then element focus -> selection.replace(ids)
bulk = re.compile(
    r"    _selectedClipIds\.value = newSelected\n    if \(newSelected\.isNotEmpty\(\)\) \{\n"
    r"      _selectedElement\.value = findTrackElementForClip\(newSelected\.first\(\)\)\n    \}"
)
n2 = len(bulk.findall(src))
src = bulk.sub(
    "    // TL-03: single source of truth - replace() sets the id-set AND focuses the first clip,\n"
    "    // so the focused element can never point at a clip outside the id-set.\n"
    "    selection.replace(newSelected)",
    src,
)

p.write_text(src)
print(f"select() rewrites: {n1}, bulk replace() rewrites: {n2}")
leftover = len(re.findall(r"^(\s*)_selectedElement\.value = ", src, re.M))
print(f"leftover direct writes: {leftover}")
