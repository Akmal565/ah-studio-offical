#!/usr/bin/env python3
"""Fix duplicate first TOC entry: the TOC field paragraph (begin/instr/separate) also
contains a copy of entry 1 (without page number). Move the field-start runs into the
first script-generated entry paragraph and delete the stray field paragraph."""
import re
import shutil
import zipfile

DOCX = "/home/z/my-project/download/AH-Studio-Full-Audit-Report.docx"
TMP = DOCX + ".tmp"

with zipfile.ZipFile(DOCX, "r") as zin:
    names = zin.namelist()
    data = {n: zin.read(n) for n in names}

xml = data["word/document.xml"].decode("utf-8")

m = re.search(r'<w:instrText[^>]*>\s*TOC [^<]*</w:instrText>', xml)
if not m:
    print("ERROR: TOC instrText not found"); raise SystemExit(1)
sep_idx = xml.find('<w:fldChar w:fldCharType="separate"/>', m.start())
para_start = xml.rfind('<w:p>', 0, sep_idx)
para_end = xml.find('</w:p>', sep_idx) + len('</w:p>')
field_para = xml[para_start:para_end]

# extract the three field-start runs (begin, instrText, separate)
runs_m = re.search(
    r'(<w:r><w:fldChar w:fldCharType="begin"[^/]*/></w:r>'
    r'<w:r><w:instrText[^>]*>\s*TOC [^<]*</w:instrText></w:r>'
    r'<w:r><w:fldChar w:fldCharType="separate"/></w:r>)',
    field_para)
if not runs_m:
    print("ERROR: field-start runs not found in field paragraph"); raise SystemExit(1)
runs_block = runs_m.group(1)

# sanity: the field paragraph must contain a hyperlink (the duplicate entry 1)
if "<w:hyperlink" not in field_para:
    print("Field paragraph has no hyperlink - structure differs, abort"); raise SystemExit(1)

# delete field paragraph, inject runs at start of next paragraph (after its pPr)
next_start = xml.find('<w:p>', para_end)
ppr_end = xml.find('</w:pPr>', next_start)
if next_start == -1 or ppr_end == -1:
    print("ERROR: next TOC entry paragraph not found"); raise SystemExit(1)
insert_at = ppr_end + len('</w:pPr>')
new_xml = xml[:para_start] + xml[para_end:insert_at] + runs_block + xml[insert_at:]

data["word/document.xml"] = new_xml.encode("utf-8")
with zipfile.ZipFile(TMP, "w", zipfile.ZIP_DEFLATED) as zout:
    for n in names:
        zout.writestr(n, data[n])
shutil.move(TMP, DOCX)
print("OK: merged TOC field start into first entry, removed duplicate line")
print("Khulasa occurrences now:", new_xml.count("Khulasa"))
