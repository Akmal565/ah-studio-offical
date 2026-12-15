#!/usr/bin/env python3
"""Post-process audit docx footers for WPS compatibility:
- Section 2 (front matter) footer PAGE field -> PAGE \\* ROMAN \\* MERGEFORMAT
- Section 3 (body) footer PAGE field -> PAGE \\* arabic \\* MERGEFORMAT
- Remove empty <w:pgNumType/> (cover section emits it; confuses WPS)
Footer->section mapping: parse document.xml sectPr order, resolve r:ids via document.xml.rels.
"""
import re
import shutil
import sys
import zipfile

DOCX = "/home/z/my-project/download/AH-Studio-Full-Audit-Report.docx"
TMP = DOCX + ".tmp"

with zipfile.ZipFile(DOCX, "r") as zin:
    names = zin.namelist()
    data = {n: zin.read(n) for n in names}

doc_xml = data["word/document.xml"].decode("utf-8")

# 1) remove empty pgNumType (self-closing, no attributes)
doc_xml, n_removed = re.subn(r"<w:pgNumType/>", "", doc_xml)

# 2) find footerReference r:ids in sectPr order (default type only)
refs = re.findall(r'<w:footerReference w:type="default" r:id="(rId\d+)"/>', doc_xml)
print("footer refs in order:", refs)

rels_xml = data["word/_rels/document.xml.rels"].decode("utf-8")
rid_to_target = dict(re.findall(r'Id="(rId\d+)"[^>]*Target="([^"]+)"', rels_xml))
footer_files = [rid_to_target[r] for r in refs if "footer" in rid_to_target.get(r, "")]
print("footer files in section order:", footer_files)

def patch_footer(xml: str, fmt: str) -> str:
    # fmt = "ROMAN" or "arabic"
    return re.sub(
        r"(<w:instrText[^>]*>)\s*PAGE\s*(</w:instrText>)",
        r"\1 PAGE \\* " + fmt + r" \\* MERGEFORMAT \2",
        xml,
    )

if len(footer_files) >= 2:
    front = "word/" + footer_files[0]
    body = "word/" + footer_files[1]
    data[front] = patch_footer(data[front].decode("utf-8"), "ROMAN").encode("utf-8")
    data[body] = patch_footer(data[body].decode("utf-8"), "arabic").encode("utf-8")
    print("patched:", front, "-> ROMAN;", body, "-> arabic")
elif len(footer_files) == 1:
    only = "word/" + footer_files[0]
    data[only] = patch_footer(data[only].decode("utf-8"), "arabic").encode("utf-8")
    print("patched single footer -> arabic (WARN: expected 2)")
else:
    print("ERROR: no footers found"); sys.exit(1)

data["word/document.xml"] = doc_xml.encode("utf-8")

with zipfile.ZipFile(TMP, "w", zipfile.ZIP_DEFLATED) as zout:
    for n in names:
        zout.writestr(n, data[n])
shutil.move(TMP, DOCX)
print("OK - pgNumType removed:", n_removed)
