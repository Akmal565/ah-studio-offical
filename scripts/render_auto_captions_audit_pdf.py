#!/usr/bin/env python3
"""Render the Auto Captions audit Markdown as a searchable PDF (requires reportlab)."""
from pathlib import Path
import re
import sys

from reportlab.lib import colors
from reportlab.lib.enums import TA_CENTER
from reportlab.lib.pagesizes import A4
from reportlab.lib.styles import getSampleStyleSheet, ParagraphStyle
from reportlab.lib.units import mm
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab.platypus import SimpleDocTemplate, Paragraph, Spacer, Table, TableStyle, KeepTogether

ROOT = Path(__file__).resolve().parents[1]
SOURCE = ROOT / "docs/AUTO_CAPTIONS_URDU_AUDIT_2026-11-24.md"
OUTPUT = ROOT / "docs/AUTO_CAPTIONS_URDU_AUDIT_2026-11-24.pdf"


def inline(text):
    text = text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
    text = re.sub(r"`([^`]+)`", r"<font name='DejaVuMono'>\1</font>", text)
    text = re.sub(r"\*\*(.+?)\*\*", r"<b>\1</b>", text)
    text = re.sub(r"(?<!\*)\*([^*]+)\*(?!\*)", r"<i>\1</i>", text)
    text = re.sub(r"\[([^\]]+)\]\(([^)]+)\)", r"\1 (\2)", text)
    return text


def build():
    source = SOURCE.read_text(encoding="utf-8").splitlines()
    font_dir = Path("/usr/share/fonts/truetype/dejavu")
    pdfmetrics.registerFont(TTFont("DejaVu", str(font_dir / "DejaVuSans.ttf")))
    pdfmetrics.registerFont(TTFont("DejaVu-Bold", str(font_dir / "DejaVuSans-Bold.ttf")))
    pdfmetrics.registerFont(TTFont("DejaVuMono", str(font_dir / "DejaVuSansMono.ttf")))
    styles = getSampleStyleSheet()
    styles.add(ParagraphStyle(name="BodyDV", parent=styles["BodyText"], fontName="DejaVu", fontSize=8.4, leading=11.2, spaceAfter=4, textColor=colors.HexColor("#1f2937")))
    styles.add(ParagraphStyle(name="TitleDV", parent=styles["Title"], fontName="DejaVu-Bold", fontSize=20, leading=24, textColor=colors.HexColor("#0f3b4b"), alignment=TA_CENTER, spaceAfter=10))
    styles.add(ParagraphStyle(name="H1DV", parent=styles["Heading1"], fontName="DejaVu-Bold", fontSize=14, leading=17, textColor=colors.HexColor("#0f3b4b"), spaceBefore=12, spaceAfter=6, keepWithNext=True))
    styles.add(ParagraphStyle(name="H2DV", parent=styles["Heading2"], fontName="DejaVu-Bold", fontSize=10.5, leading=13, textColor=colors.HexColor("#17647a"), spaceBefore=8, spaceAfter=4, keepWithNext=True))
    styles.add(ParagraphStyle(name="SmallDV", parent=styles["BodyDV"], fontSize=7.2, leading=9, textColor=colors.HexColor("#475569")))
    styles.add(ParagraphStyle(name="BulletDV", parent=styles["BodyDV"], leftIndent=12, firstLineIndent=-8, spaceAfter=3))

    doc = SimpleDocTemplate(str(OUTPUT), pagesize=A4, rightMargin=17*mm, leftMargin=17*mm, topMargin=17*mm, bottomMargin=17*mm, title="Auto Captions Urdu Accuracy and Pipeline Audit", author="AH Studio Engineering")
    story = []
    i = 0
    title_used = False
    while i < len(source):
        raw = source[i].rstrip()
        if not raw:
            i += 1
            continue
        if raw.startswith("|"):
            rows = []
            while i < len(source) and source[i].lstrip().startswith("|"):
                cells = [c.strip() for c in source[i].strip().strip("|").split("|")]
                if not all(re.fullmatch(r"[:\- ]+", c or "-") for c in cells):
                    rows.append(cells)
                i += 1
            if rows:
                # Render metric table as a compact two-column set of rows to avoid tiny wide cells.
                if len(rows[0]) >= 3:
                    table_rows = [[Paragraph("<b>Metric / result</b>", styles["SmallDV"]), Paragraph("<b>Evidence</b>", styles["SmallDV"])]]
                    for row in rows[1:]:
                        label = row[0]
                        rest = " — ".join(row[1:])
                        table_rows.append([Paragraph(inline(label), styles["SmallDV"]), Paragraph(inline(rest), styles["SmallDV"])])
                    table = Table(table_rows, colWidths=[42*mm, 128*mm], repeatRows=1, hAlign="LEFT")
                else:
                    table_rows = [[Paragraph(inline(c), styles["SmallDV"]) for c in row] for row in rows]
                    table = Table(table_rows, colWidths=[170*mm / max(1, len(rows[0]))] * len(rows[0]), repeatRows=1, hAlign="LEFT")
                table.setStyle(TableStyle([
                    ("BACKGROUND", (0, 0), (-1, 0), colors.HexColor("#e5f1f4")),
                    ("GRID", (0, 0), (-1, -1), 0.35, colors.HexColor("#cbd5e1")),
                    ("VALIGN", (0, 0), (-1, -1), "TOP"),
                    ("LEFTPADDING", (0, 0), (-1, -1), 5), ("RIGHTPADDING", (0, 0), (-1, -1), 5),
                    ("TOPPADDING", (0, 0), (-1, -1), 4), ("BOTTOMPADDING", (0, 0), (-1, -1), 4),
                ]))
                story.extend([table, Spacer(1, 5)])
            continue
        if raw.startswith("# "):
            text = inline(raw[2:])
            story.append(Paragraph(text, styles["TitleDV"] if not title_used else styles["H1DV"]))
            title_used = True
        elif raw.startswith("## "):
            story.append(Paragraph(inline(raw[3:]), styles["H1DV"]))
        elif raw.startswith("### "):
            story.append(Paragraph(inline(raw[4:]), styles["H2DV"]))
        elif raw.startswith("- "):
            story.append(Paragraph("• " + inline(raw[2:]), styles["BulletDV"]))
        elif re.match(r"\d+\. ", raw):
            story.append(Paragraph(inline(raw), styles["BulletDV"]))
        elif raw.startswith("```"):
            i += 1
            block = []
            while i < len(source) and not source[i].startswith("```"):
                block.append(source[i])
                i += 1
            text = "<br/>".join(inline(line) for line in block)
            story.append(KeepTogether([Paragraph(text, styles["SmallDV"]), Spacer(1, 4)]))
        else:
            story.append(Paragraph(inline(raw), styles["BodyDV"]))
        i += 1

    def page(canvas, document):
        canvas.saveState()
        w, h = A4
        canvas.setStrokeColor(colors.HexColor("#cbd5e1"))
        canvas.line(17*mm, 12*mm, w-17*mm, 12*mm)
        canvas.setFont("DejaVu", 7)
        canvas.setFillColor(colors.HexColor("#64748b"))
        canvas.drawString(17*mm, 8*mm, "Auto Captions · Urdu accuracy and pipeline audit · 24 Nov 2026")
        canvas.drawRightString(w-17*mm, 8*mm, f"Page {document.page}")
        canvas.restoreState()

    doc.build(story, onFirstPage=page, onLaterPages=page)
    print(OUTPUT)


if __name__ == "__main__":
    build()
