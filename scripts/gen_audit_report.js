/**
 * AH Video Studio - Full Project Audit Report (docx generator)
 * Skill compliance: R1 cover recipe (design-system.md), DM-1 palette, Profile A fonts,
 * 3-section architecture (cover / front-matter Roman / body Arabic), TOC + refresh hint,
 * percentage-width tables, tableHeader/cantSplit/keepNext, ShadingType.CLEAR only.
 */
const {
  Document, Packer, Paragraph, TextRun, Table, TableRow, TableCell,
  ImageRun, PageBreak, Header, Footer, PageNumber, NumberFormat,
  AlignmentType, HeadingLevel, WidthType, BorderStyle, ShadingType,
  TableLayoutType, SectionType, TableOfContents, LevelFormat, VerticalAlign,
} = require("docx");
const fs = require("fs");
const path = require("path");

const BASE = __dirname;
const OUT = "/home/z/my-project/download/AH-Studio-Full-Audit-Report.docx";

const findingsData = JSON.parse(fs.readFileSync(path.join(BASE, "audit_findings.json"), "utf8"));
const metaData = JSON.parse(fs.readFileSync(path.join(BASE, "audit_meta.json"), "utf8"));

// ---------- image-size (v1/v2 compatible) ----------
let sizeOfFn;
try {
  const isz = require("image-size");
  sizeOfFn = isz.imageSize || isz.default || isz;
} catch (e) { sizeOfFn = null; }

function readImage(p) {
  const buf = fs.readFileSync(p);
  let w = 100, h = 60;
  if (sizeOfFn) {
    try { const d = sizeOfFn(buf); w = d.width; h = d.height; } catch (e) {}
  }
  return { buf, w, h };
}

// ---------- palette: DM-1 Deep Cyan (AI / tech) ----------
const PAL = {
  bg: "162235", primary: "FFFFFF", accent: "37DCF2",
  cover: { titleColor: "FFFFFF", subtitleColor: "B0B8C0", metaColor: "90989F", footerColor: "687078" },
  table: { headerBg: "1B6B7A", headerText: "FFFFFF", accentLine: "1B6B7A", innerLine: "C8DDE2", surface: "EDF3F5" },
};
const INK = "162235";
const BODY_COLOR = "000000";
const GRAY = "808080";
const SEV_COLORS = { CRITICAL: "B42318", HIGH: "B54708", MEDIUM: "175CD3", LOW: "667085" };

const NB = { style: BorderStyle.NONE, size: 0, color: "FFFFFF" };
const noBorders = { top: NB, bottom: NB, left: NB, right: NB };
const allNoBorders = { top: NB, bottom: NB, left: NB, right: NB, insideHorizontal: NB, insideVertical: NB };

const FONT_BODY = { ascii: "Times New Roman", eastAsia: "SimSun" };
const FONT_HEAD = { ascii: "Times New Roman", eastAsia: "SimHei" };

// ---------- width-aware title layout (Latin-aware, per design-system Rule 3) ----------
function estimateTextWidth(text, pt) {
  let w = 0;
  for (const ch of text) {
    const code = ch.codePointAt(0);
    const isCJK = (code >= 0x4E00 && code <= 0x9FFF) || (code >= 0x3400 && code <= 0x4DBF) ||
      (code >= 0x3000 && code <= 0x303F) || (code >= 0xFF00 && code <= 0xFFEF);
    w += isCJK ? pt * 20 : pt * 11;
  }
  return w;
}
function splitLinesByWidth(title, maxWidthTwips, pt) {
  const words = title.split(" ");
  const lines = [];
  let cur = "";
  for (const word of words) {
    const cand = cur ? cur + " " + word : word;
    if (estimateTextWidth(cand, pt) <= maxWidthTwips || !cur) cur = cand;
    else { lines.push(cur); cur = word; }
  }
  if (cur) lines.push(cur);
  if (lines.length > 1 && lines[lines.length - 1].length <= 2) {
    const last = lines.pop();
    lines[lines.length - 1] += " " + last;
  }
  return lines;
}
function calcTitleLayout(title, maxWidthTwips, preferredPt = 40, minPt = 24) {
  let titlePt = preferredPt, lines;
  while (titlePt >= minPt) {
    lines = splitLinesByWidth(title, maxWidthTwips, titlePt);
    const widest = Math.max(...lines.map(l => estimateTextWidth(l, titlePt)));
    if (lines.length <= 3 && widest <= maxWidthTwips) break;
    titlePt -= 2;
  }
  if (!lines || lines.length > 3) { lines = splitLinesByWidth(title, maxWidthTwips, minPt); titlePt = minPt; }
  return { titlePt, titleLines: lines };
}
function calcCoverSpacing(params) {
  const { titleLineCount = 1, titlePt = 36, hasSubtitle = false, hasEnglishLabel = false,
    metaLineCount = 0, fixedHeight = 800, pageHeight = 16838, marginTop = 0, marginBottom = 0 } = params;
  const SAFETY = 1200;
  const usableHeight = pageHeight - marginTop - marginBottom - SAFETY;
  const titleHeight = titleLineCount * (titlePt * 23 + 200);
  const subtitleHeight = hasSubtitle ? (12 * 23 + 600) : 0;
  const englishLabelHeight = hasEnglishLabel ? (9 * 23 + 600) : 0;
  const metaHeight = metaLineCount * (10 * 23 + 100);
  const implicitParaHeight = 3 * 300;
  const contentHeight = titleHeight + subtitleHeight + englishLabelHeight + metaHeight + fixedHeight + implicitParaHeight;
  const remainingSpace = usableHeight - contentHeight;
  const safeRemaining = Math.max(remainingSpace, 400);
  const FOOTER_MIN = 800;
  const rawTop = Math.floor(safeRemaining * 0.45);
  const rawBottom = Math.floor(safeRemaining * 0.45);
  const bottomSpacing = Math.max(rawBottom, FOOTER_MIN);
  const topSpacing = Math.max(rawTop - Math.max(0, FOOTER_MIN - rawBottom), 400);
  const midSpacing = Math.max(safeRemaining - topSpacing - bottomSpacing, 0);
  return { topSpacing, midSpacing, bottomSpacing };
}

// ---------- Cover Recipe R1 (Pure Paragraph Left) ----------
function buildCoverR1(config) {
  const P = config.palette;
  const padL = 1200, padR = 800;
  const availableWidth = 11906 - padL - padR - 300;
  const { titlePt, titleLines } = calcTitleLayout(config.title, availableWidth, 40, 24);
  const titleSize = titlePt * 2;
  const spacing = calcCoverSpacing({
    titleLineCount: titleLines.length, titlePt,
    hasSubtitle: !!config.subtitle, hasEnglishLabel: !!config.englishLabel,
    metaLineCount: (config.metaLines || []).length,
    fixedHeight: 400,
  });
  const accentLeft = { style: BorderStyle.SINGLE, size: 8, color: P.accent, space: 12 };
  const children = [];
  children.push(new Paragraph({ spacing: { before: spacing.topSpacing } }));
  if (config.englishLabel) {
    children.push(new Paragraph({
      indent: { left: padL, right: padR }, spacing: { after: 500 },
      border: { bottom: { style: BorderStyle.SINGLE, size: 6, color: P.accent, space: 8 } },
      children: [new TextRun({ text: config.englishLabel.split("").join("  "),
        size: 18, color: P.accent, font: { ascii: "Calibri", eastAsia: "SimHei" }, characterSpacing: 40 })],
    }));
  }
  for (let i = 0; i < titleLines.length; i++) {
    children.push(new Paragraph({
      indent: { left: padL },
      spacing: { after: i < titleLines.length - 1 ? 100 : 300, line: Math.ceil(titlePt * 23), lineRule: "atLeast" },
      children: [new TextRun({ text: titleLines[i], size: titleSize, bold: true,
        color: P.cover.titleColor, font: { eastAsia: "SimHei", ascii: "Arial" } })],
    }));
  }
  if (config.subtitle) {
    children.push(new Paragraph({
      indent: { left: padL, right: padR }, spacing: { after: 800, line: 340, lineRule: "atLeast" },
      children: [new TextRun({ text: config.subtitle, size: 24, color: P.cover.subtitleColor,
        font: { eastAsia: "Microsoft YaHei", ascii: "Arial" } })],
    }));
  }
  for (const line of (config.metaLines || [])) {
    children.push(new Paragraph({
      indent: { left: padL + 200, right: padR }, spacing: { after: 80 },
      border: { left: accentLeft },
      children: [new TextRun({ text: line, size: 24, color: P.cover.metaColor,
        font: { eastAsia: "Microsoft YaHei", ascii: "Arial" } })],
    }));
  }
  children.push(new Paragraph({ spacing: { before: spacing.bottomSpacing } }));
  children.push(new Paragraph({
    indent: { left: padL, right: padR },
    border: { top: { style: BorderStyle.SINGLE, size: 2, color: P.accent, space: 8 } },
    spacing: { before: 200 },
    children: [
      new TextRun({ text: config.footerLeft || "", size: 16, color: P.cover.footerColor, font: { ascii: "Arial" } }),
      new TextRun({ text: "                                        ", color: P.cover.footerColor }),
      new TextRun({ text: config.footerRight || "", size: 16, color: P.cover.footerColor, font: { ascii: "Arial" } }),
    ],
  }));
  return [new Table({
    width: { size: 100, type: WidthType.PERCENTAGE },
    layout: TableLayoutType.FIXED,
    borders: allNoBorders,
    rows: [new TableRow({
      height: { value: 16838, rule: "exact" },
      children: [new TableCell({
        shading: { type: ShadingType.CLEAR, fill: P.bg }, borders: noBorders,
        verticalAlign: VerticalAlign.TOP,
        children,
      })],
    })],
  })];
}

// ---------- generic builders ----------
function h1(num, text) {
  return new Paragraph({
    heading: HeadingLevel.HEADING_1,
    spacing: { before: 400, after: 180, line: 380, lineRule: "atLeast" },
    children: [new TextRun({ text: num ? num + ". " + text : text, bold: true, size: 32, color: INK, font: FONT_HEAD })],
  });
}
function h2(text) {
  return new Paragraph({
    heading: HeadingLevel.HEADING_2,
    spacing: { before: 280, after: 140, line: 340, lineRule: "atLeast" },
    children: [new TextRun({ text, bold: true, size: 27, color: INK, font: FONT_HEAD })],
  });
}
function body(text, opts = {}) {
  const runs = [];
  if (Array.isArray(text)) {
    for (const part of text) {
      runs.push(new TextRun({ text: part.t, bold: !!part.b, italics: !!part.i, size: 24, color: BODY_COLOR, font: FONT_BODY }));
    }
  } else {
    runs.push(new TextRun({ text, size: 24, color: BODY_COLOR, font: FONT_BODY }));
  }
  return new Paragraph({
    alignment: AlignmentType.JUSTIFIED,
    spacing: { after: 140, line: 312 },
    keepNext: !!opts.keepNext,
    children: runs,
  });
}
function caption(text) {
  return new Paragraph({
    keepNext: true,
    spacing: { before: 160, after: 100, line: 312 },
    children: [new TextRun({ text, bold: true, size: 20, color: INK, font: FONT_HEAD })],
  });
}
function figCaption(text) {
  return new Paragraph({
    alignment: AlignmentType.CENTER,
    spacing: { before: 80, after: 200, line: 312 },
    children: [new TextRun({ text, size: 18, color: GRAY, font: FONT_BODY })],
  });
}
function chartPara(p, displayWidth) {
  const img = readImage(p);
  const height = Math.round(displayWidth * (img.h / img.w));
  return new Paragraph({
    alignment: AlignmentType.CENTER,
    keepNext: true,
    spacing: { before: 120, after: 40 },
    children: [new ImageRun({ data: img.buf, transformation: { width: displayWidth, height }, type: "png" })],
  });
}
function cellPara(text, opts = {}) {
  return new Paragraph({
    alignment: opts.align || AlignmentType.LEFT,
    spacing: { line: 264, after: opts.afterExtra ? 60 : 0 },
    children: [new TextRun({
      text, size: opts.size || 18, bold: !!opts.bold, italics: !!opts.italics,
      color: opts.color || BODY_COLOR, font: FONT_BODY,
    })],
  });
}
function makeCell(paras, widthPct, opts = {}) {
  return new TableCell({
    width: { size: widthPct, type: WidthType.PERCENTAGE },
    margins: { top: 70, bottom: 70, left: 110, right: 110 },
    shading: opts.fill ? { type: ShadingType.CLEAR, fill: opts.fill } : undefined,
    verticalAlign: VerticalAlign.TOP,
    children: paras,
  });
}
const tableBorders = {
  top: { style: BorderStyle.SINGLE, size: 6, color: PAL.table.accentLine },
  bottom: { style: BorderStyle.SINGLE, size: 6, color: PAL.table.accentLine },
  left: NB, right: NB,
  insideHorizontal: { style: BorderStyle.SINGLE, size: 2, color: PAL.table.innerLine },
  insideVertical: NB,
};

// ---------- findings table ----------
function findingsTable(ch) {
  const widths = [8, 13, 56, 23];
  const headers = ["ID", "Severity", "Bug / Issue aur suggested Fix", "Location (file:line)"];
  const rows = [new TableRow({
    tableHeader: true, cantSplit: true,
    children: headers.map((t, i) => makeCell(
      [cellPara(t, { bold: true, size: 18, color: PAL.table.headerText })],
      widths[i], { fill: PAL.table.headerBg })),
  })];
  ch.findings.forEach((f, idx) => {
    const zebra = idx % 2 === 1 ? PAL.table.surface : undefined;
    const sevColor = SEV_COLORS[f.sev] || BODY_COLOR;
    const issueChildren = [
      cellPara(f.issue, { size: 18 }),
      cellPara("Fix: " + f.fix, { size: 18, italics: true, afterExtra: false }),
    ];
    rows.push(new TableRow({
      cantSplit: true,
      children: [
        makeCell([cellPara(f.id, { bold: true, size: 18 })], widths[0], { fill: zebra }),
        makeCell([cellPara(f.sev, { bold: true, size: 18, color: sevColor })], widths[1], { fill: zebra }),
        makeCell(issueChildren, widths[2], { fill: zebra }),
        makeCell([cellPara(f.loc, { size: 16 })], widths[3], { fill: zebra }),
      ],
    }));
  });
  return new Table({
    width: { size: 100, type: WidthType.PERCENTAGE },
    layout: TableLayoutType.FIXED,
    borders: tableBorders,
    rows,
  });
}

// ---------- stats ----------
const chapters = findingsData.chapters;
const totalFindings = chapters.reduce((a, c) => a + c.findings.length, 0);
const sevCounts = { CRITICAL: 0, HIGH: 0, MEDIUM: 0, LOW: 0 };
for (const ch of chapters) for (const f of ch.findings) sevCounts[f.sev] += 1;
const chName = { CP: "Auto Captions / Whisper", TL: "Timeline / Editing Core", EX: "Export / Render", AU: "Audio Engine", FK: "Fake / Dummy Code", DP: "Duplicate Code", UD: "Unused Code", UA: "Unused Assets", XC: "Threading / Build / Manifest" };

// ---------- chapter 1: executive summary ----------
const ch1 = [];
ch1.push(h1("1", "Khulasa (Executive Summary)"));
ch1.push(body(metaData.verdict[0]));
ch1.push(body(metaData.verdict[1]));
ch1.push(body(metaData.verdict[2]));
ch1.push(body("Pura audit 10 parallel agents ne kiya jo poore project (687 Kotlin files, 190,374 LOC main code, 21 C++ files, 457 assets) ko alag-alag domains mein ghoom kar har finding ko file:line evidence ke sath verify karte hain. Kul " + totalFindings + " concrete findings record hue: " + sevCounts.CRITICAL + " CRITICAL, " + sevCounts.HIGH + " HIGH, " + sevCounts.MEDIUM + " MEDIUM aur " + sevCounts.LOW + " LOW. Inke ilawa CapCut comparison mein 56 features check kiye (26 FULL ya FULL+, 14 PARTIAL, 4 MISSING). Sab se pehle aap ke reported caption bugs ka faisla: 93% par auto-close ka main-panel hissa pichle fixes (commits 89110ee, cf03abb) mein theek ho chuka hai aur yeh code mein verified hai, lekin AI-Suite editor tab ka legacy entry point (CP-01) ab bhi wohi bug reproduce karta hai, aur 80% ke baad ki slowdown ka structural reason (CP-04: native 98% clamp + last-segment timestamp shortfall + 45-second creep) abhi bhi maujood hai."));
ch1.push(caption("Table 1: Kul findings - severity aur area ke hisaab se"));
(function () {
  const widths = [34, 15, 12.75, 12.75, 12.75, 12.75];
  const headers = ["Audit Area", "Findings", "CRITICAL", "HIGH", "MEDIUM", "LOW"];
  const rows = [new TableRow({
    tableHeader: true, cantSplit: true,
    children: headers.map((t, i) => makeCell(
      [cellPara(t, { bold: true, size: 18, color: PAL.table.headerText, align: i === 0 ? AlignmentType.LEFT : AlignmentType.CENTER })],
      widths[i], { fill: PAL.table.headerBg })),
  })];
  chapters.forEach((ch, idx) => {
    const c = { CRITICAL: 0, HIGH: 0, MEDIUM: 0, LOW: 0 };
    for (const f of ch.findings) c[f.sev] += 1;
    const zebra = idx % 2 === 1 ? PAL.table.surface : undefined;
    const cells = [
      makeCell([cellPara(chName[ch.id], { size: 18 })], widths[0], { fill: zebra }),
      makeCell([cellPara(String(ch.findings.length), { size: 18, bold: true, align: AlignmentType.CENTER })], widths[1], { fill: zebra }),
      makeCell([cellPara(String(c.CRITICAL), { size: 18, bold: c.CRITICAL > 0, color: c.CRITICAL > 0 ? SEV_COLORS.CRITICAL : BODY_COLOR, align: AlignmentType.CENTER })], widths[2], { fill: zebra }),
      makeCell([cellPara(String(c.HIGH), { size: 18, bold: c.HIGH > 0, color: c.HIGH > 0 ? SEV_COLORS.HIGH : BODY_COLOR, align: AlignmentType.CENTER })], widths[3], { fill: zebra }),
      makeCell([cellPara(String(c.MEDIUM), { size: 18, align: AlignmentType.CENTER })], widths[4], { fill: zebra }),
      makeCell([cellPara(String(c.LOW), { size: 18, align: AlignmentType.CENTER })], widths[5], { fill: zebra }),
    ];
    rows.push(new TableRow({ cantSplit: true, children: cells }));
  });
  rows.push(new TableRow({
    cantSplit: true,
    children: [
      makeCell([cellPara("Kul (Total)", { bold: true, size: 18 })], widths[0], { fill: "DCE9EA" }),
      makeCell([cellPara(String(totalFindings), { bold: true, size: 18, align: AlignmentType.CENTER })], widths[1], { fill: "DCE9EA" }),
      makeCell([cellPara(String(sevCounts.CRITICAL), { bold: true, size: 18, color: SEV_COLORS.CRITICAL, align: AlignmentType.CENTER })], widths[2], { fill: "DCE9EA" }),
      makeCell([cellPara(String(sevCounts.HIGH), { bold: true, size: 18, color: SEV_COLORS.HIGH, align: AlignmentType.CENTER })], widths[3], { fill: "DCE9EA" }),
      makeCell([cellPara(String(sevCounts.MEDIUM), { bold: true, size: 18, align: AlignmentType.CENTER })], widths[4], { fill: "DCE9EA" }),
      makeCell([cellPara(String(sevCounts.LOW), { bold: true, size: 18, align: AlignmentType.CENTER })], widths[5], { fill: "DCE9EA" }),
    ],
  }));
  ch1.push(new Table({ width: { size: 100, type: WidthType.PERCENTAGE }, layout: TableLayoutType.FIXED, borders: tableBorders, rows }));
})();
ch1.push(chartPara(path.join(BASE, "audit-img", "chart_severity.png"), 470));
ch1.push(figCaption("Figure 1: " + totalFindings + " findings severity ke hisaab se (CRITICAL 2, HIGH 26, MEDIUM 40, LOW 52)"));
ch1.push(body(metaData.verdict[3]));

// ---------- chapter 2: methodology ----------
const ch2 = [];
ch2.push(h1("2", "Audit Scope aur Methodology"));
ch2.push(body("Audit sirf production code par focus karta hai: app/src/main/java (687 files, 190,374 LOC), app/src/main/cpp (21 files), app/src/main/res (79 files) aur app/src/main/assets (457 files, 5.2 MB). Test suites (app/src/test - 357 files) aur toolchain/verify harness ko bugs ke liye count nahi kiya gaya kyunke wahan ke stubs jaan-boojh kar hue hain; haan, agar koi production class sirf tests se use ho to woh production-dead ginay gaye hain. Har agent ko hukam tha ke har finding file:line ke sath verify ho, speculation par 'UNVERIFIED HYPOTHESIS' ka mark lage, aur koi file modify na ho - pura audit read-only raha."));
ch2.push(body("10 agents parallel chale (ek agent timeout par dobara chhota scope de kar dobara chala) aur har agent ka report cross-check kiya gaya: duplicate-code agent ke dead modules ko unused-code agent ne independently spot-check kiye, jis se ek false positive bhi pakra gaya (UD-08: com/ute/animation/Easing.kt actually live hai - delete na karein). Neeche har agent ka domain aur us ke findings ka shumar hai."));
ch2.push(caption("Table 2: 10 audit agents aur unke domains"));
(function () {
  const widths = [7, 26, 53, 14];
  const rows = [new TableRow({
    tableHeader: true, cantSplit: true,
    children: ["#", "Domain", "Kya explore / verify kiya", "Findings"].map((t, i) => makeCell(
      [cellPara(t, { bold: true, size: 18, color: PAL.table.headerText, align: i >= 3 ? AlignmentType.CENTER : AlignmentType.LEFT })],
      widths[i], { fill: PAL.table.headerBg })),
  })];
  metaData.agents.forEach((a, idx) => {
    const zebra = idx % 2 === 1 ? PAL.table.surface : undefined;
    const chMatch = { 1: "CP", 2: "TL", 3: "EX", 4: "AU", 5: "DP", 6: "FK", 7: "UD", 8: "UA", 9: null, 10: "XC" }[a.no];
    const cnt = chMatch ? String(chapters.find(c => c.id === chMatch).findings.length) : "-";
    rows.push(new TableRow({
      cantSplit: true,
      children: [
        makeCell([cellPara("#" + a.no, { bold: true, size: 18, align: AlignmentType.CENTER })], widths[0], { fill: zebra }),
        makeCell([cellPara(a.name, { bold: true, size: 18 })], widths[1], { fill: zebra }),
        makeCell([cellPara(a.mission, { size: 17 })], widths[2], { fill: zebra }),
        makeCell([cellPara(cnt, { size: 18, align: AlignmentType.CENTER })], widths[3], { fill: zebra }),
      ],
    }));
  });
  ch2.push(new Table({ width: { size: 100, type: WidthType.PERCENTAGE }, layout: TableLayoutType.FIXED, borders: tableBorders, rows }));
})();
ch2.push(chartPara(path.join(BASE, "audit-img", "chart_areas.png"), 470));
ch2.push(figCaption("Figure 2: Har audit domain mein findings ki tadaad"));

// ---------- chapters 3..11: findings ----------
function findingsChapter(idx, ch) {
  const els = [];
  els.push(h1(String(idx), ch.title));
  els.push(body(ch.intro));
  els.push(caption("Table " + idx + ": " + ch.title + " ke " + ch.findings.length + " findings (ID, severity, issue + fix, location)"));
  els.push(findingsTable(ch));
  return els;
}

const chCP = findingsChapter(3, chapters.find(c => c.id === "CP"));
const chTL = findingsChapter(4, chapters.find(c => c.id === "TL"));
const chEX = findingsChapter(5, chapters.find(c => c.id === "EX"));
const chAU = findingsChapter(6, chapters.find(c => c.id === "AU"));
const chFK = findingsChapter(7, chapters.find(c => c.id === "FK"));
const chDP = findingsChapter(8, chapters.find(c => c.id === "DP"));
const chUD = findingsChapter(9, chapters.find(c => c.id === "UD"));
const chUA = findingsChapter(10, chapters.find(c => c.id === "UA"));
const chXC = findingsChapter(11, chapters.find(c => c.id === "XC"));

// ---------- chapter 12: CapCut comparison ----------
const ch12 = [];
ch12.push(h1("12", "CapCut se Feature Comparison"));
ch12.push(body("Har feature UI panel se engine tak aur export path tak trace kiya gaya - sirf button ka hona kafi nahi mana gaya. Export pipeline preview ke sath wahi GpuCompositionRenderer share karta hai, is liye jo effects/masks/grades composition mein verify hue woh exports mein bhi real hain. Status code: FULL (engine + UI complete), FULL+ (CapCut se aage), PARTIAL (kam par asal - ya limited vs CapCut), MISSING (CapCut mein hai, AH Studio mein nahi)."));
ch12.push(h2("12.1 Feature-by-feature table (56 features)"));
ch12.push(caption("Table 12: AH Video Studio vs CapCut mobile - feature status"));
(function () {
  const widths = [20, 12, 13, 27, 28];
  const rows = [new TableRow({
    tableHeader: true, cantSplit: true,
    children: ["Feature", "CapCut", "AH Studio", "Evidence (file)", "Gap note"].map((t, i) => makeCell(
      [cellPara(t, { bold: true, size: 17, color: PAL.table.headerText })],
      widths[i], { fill: PAL.table.headerBg })),
  })];
  const sevStatusColor = { "FULL": "175CD3", "FULL+": "0E7A4E", "PARTIAL": "B54708", "MISSING": "B42318" };
  metaData.capcut.forEach((r, idx) => {
    const zebra = idx % 2 === 1 ? PAL.table.surface : undefined;
    rows.push(new TableRow({
      cantSplit: true,
      children: [
        makeCell([cellPara(r[0], { size: 17, bold: true })], widths[0], { fill: zebra }),
        makeCell([cellPara(r[1], { size: 16 })], widths[1], { fill: zebra }),
        makeCell([cellPara(r[2], { size: 17, bold: true, color: sevStatusColor[r[2]] || BODY_COLOR })], widths[2], { fill: zebra }),
        makeCell([cellPara(r[3], { size: 15 })], widths[3], { fill: zebra }),
        makeCell([cellPara(r[4] || "-", { size: 15 })], widths[4], { fill: zebra }),
      ],
    }));
  });
  ch12.push(new Table({ width: { size: 100, type: WidthType.PERCENTAGE }, layout: TableLayoutType.FIXED, borders: tableBorders, rows }));
})();
ch12.push(h2("12.2 CapCut ke muqable top 5 gaps"));
metaData.capcutGaps.forEach((g, i) => {
  ch12.push(new Paragraph({
    alignment: AlignmentType.JUSTIFIED, spacing: { after: 120, line: 312 },
    indent: { left: 340, hanging: 340 },
    children: [
      new TextRun({ text: (i + 1) + ".  ", bold: true, size: 24, color: INK, font: FONT_BODY }),
      new TextRun({ text: g, size: 24, color: BODY_COLOR, font: FONT_BODY }),
    ],
  }));
});
ch12.push(h2("12.3 Jahan AH Studio CapCut se AAGE hai"));
ch12.push(body("Teen areas mein AH Studio genuinely stronger hai - yeh app ke marketing points ban sakte hain:"));
metaData.capcutStrengths.forEach((s, i) => {
  ch12.push(new Paragraph({
    alignment: AlignmentType.JUSTIFIED, spacing: { after: 120, line: 312 },
    indent: { left: 340, hanging: 340 },
    children: [
      new TextRun({ text: (i + 1) + ".  ", bold: true, size: 24, color: INK, font: FONT_BODY }),
      new TextRun({ text: s, size: 24, color: BODY_COLOR, font: FONT_BODY }),
    ],
  }));
});

// ---------- chapter 13: roadmap ----------
const ch13 = [];
ch13.push(h1("13", "Fix Roadmap aur Priorities"));
ch13.push(body("Roadmap risk ke hisaab se banaya gaya hai: P0 woh cheezein hain jo user ka data ya core output tor rahi hain (ya device par confirm hua caption bug band karti hain), P1 stability/consistency HIGHs, P2 quality drift aur polish, P3 cleanup jo pure win hai (delete-only). Har tier ke items is report ki chapter IDs se jure hain taake har item ka evidence table mein mojood ho."));
ch13.push(caption("Table 13: Fix priorities (P0 se P3)"));
(function () {
  const widths = [11, 15, 49, 25];
  const rows = [new TableRow({
    tableHeader: true, cantSplit: true,
    children: ["Priority", "Window", "Items (is report ki IDs se)", "Expected impact"].map((t, i) => makeCell(
      [cellPara(t, { bold: true, size: 17, color: PAL.table.headerText })],
      widths[i], { fill: PAL.table.headerBg })),
  })];
  const prColor = { P0: "B42318", P1: "B54708", P2: "175CD3", P3: "667085" };
  metaData.roadmap.forEach((r, idx) => {
    const zebra = idx % 2 === 1 ? PAL.table.surface : undefined;
    rows.push(new TableRow({
      cantSplit: true,
      children: [
        makeCell([cellPara(r.priority, { bold: true, size: 18, color: prColor[r.priority] })], widths[0], { fill: zebra }),
        makeCell([cellPara(r.window, { size: 16 })], widths[1], { fill: zebra }),
        makeCell([cellPara(r.items, { size: 16 })], widths[2], { fill: zebra }),
        makeCell([cellPara(r.impact, { size: 16 })], widths[3], { fill: zebra }),
      ],
    }));
  });
  ch13.push(new Table({ width: { size: 100, type: WidthType.PERCENTAGE }, layout: TableLayoutType.FIXED, borders: tableBorders, rows }));
})();
ch13.push(body("Ek practical note: P0 mein sab se sasta aur sab se zyada asar wala fix TL-01 hai - loadProject/createNewProject/restoreCrashRecoverySession teeno jagah timelineEngine.clearHistory() (aur selection/playhead reset) add karna ek chhota patch hai lekin permanent cross-project corruption rok deta hai. Isi tarah CP-01 ka fix ek routing change hai (AiSuiteToolPanel ko viewModel.startOfflineAutoCaptions par le jana) jo pichle fix ke pattern ko dobara use karta hai - naya engine code likhne ki zaroorat nahi."));
ch13.push(body("Cleanup tier (P3) ka bara hissa delete-only hai: ~5,800 dead Kotlin LOC (DP-01/02/03/17) + 595 dead C++ LOC (DP-16) + ~360 naye confirmed dead LOC (UD-*) + unused assets (~95KB APK). Koi behavior change nahi hona chahiye - deletion ke baad build + caption/export regression tests chalana kafi hai."));

// ---------- chapter 14: verdict ----------
const ch14 = [];
ch14.push(h1("14", "Overall Verdict (Natija)"));
ch14.push(body("Audit ka faisla: app ka engine core (export watchdogs, audio parity, caption inference, GL composition) surprisingly solid hai aur historical bugs genuinely fix hue hain - lekin bookkeeping layers (selection, undo history, shape clips, source windows) mein 2 CRITICAL data-corruption bugs hain, aur 5 HIGH user-facing failures hain jin mein sab se bara Android 7-9 par export save ka bilkul tootna hai. Caption pipeline ke liye: aap ke device wala 93% auto-close ab current code mein sirf AI-Suite tab se aa sakta hai (CP-01) aur 80% ke baad ki slowdown CP-04 ka final-slice blind spot hai - dono ke concrete fixes is report mein diye gaye hain."));
ch14.push(body(metaData.gitNote));
ch14.push(body("Agla step: P0 tier ka patch branch banayen (estimate: 3-5 din ka focused kaam), phir release APK bana kar wahi physical device test repeat karein - specially caption run AI-Suite tab se aur main panel dono jagah se. Uske baad P1 batch aur consolidation sprint ki taraf barhein. Har fix ke sath is report ka ID reference rakhein taake verification seedhi rahe."));

// ---------- appendix A ----------
const appA = [];
appA.push(h1(null, "Appendix A: Verified-Healthy Areas (jo cheezain sahi hain)"));
appA.push(body("Audit sirf bugs nahi dhoondta - yeh bhi record kiya gaya ke kya cheezain verify ho kar sahi nikleengi, taake future changes in ko na toren:"));
metaData.healthy.forEach((s) => {
  appA.push(new Paragraph({
    numbering: { reference: "list-healthy", level: 0 },
    alignment: AlignmentType.JUSTIFIED,
    spacing: { after: 100, line: 312 },
    children: [new TextRun({ text: s, size: 24, color: BODY_COLOR, font: FONT_BODY })],
  }));
});

// ---------- TOC section children ----------
const tocChildren = [
  new Paragraph({
    alignment: AlignmentType.CENTER,
    spacing: { before: 480, after: 360, line: 380, lineRule: "atLeast" },
    children: [new TextRun({ text: "Fahrist (Table of Contents)", bold: true, size: 32, color: INK, font: FONT_HEAD })],
  }),
  new TableOfContents("Table of Contents", { hyperlink: true, headingStyleRange: "1-2" }),
  new Paragraph({
    spacing: { before: 200, line: 312 },
    children: [new TextRun({
      text: "Note: Yeh Table of Contents field codes se banta hai. Editing ke baad page numbers update karne ke liye TOC par right-click karke 'Update Field' select karein.",
      italics: true, size: 18, color: "888888", font: FONT_BODY,
    })],
  }),
];

// ---------- footers / headers ----------
function pageNumFooter() {
  return new Footer({
    children: [new Paragraph({
      alignment: AlignmentType.CENTER,
      children: [new TextRun({ children: [PageNumber.CURRENT], size: 18, color: GRAY, font: FONT_BODY })],
    })],
  });
}
const bodyHeader = new Header({
  children: [new Paragraph({
    alignment: AlignmentType.CENTER,
    border: { bottom: { style: BorderStyle.SINGLE, size: 2, color: PAL.table.innerLine, space: 4 } },
    children: [new TextRun({ text: "AH Video Studio - Full Project Audit Report", size: 18, color: GRAY, font: FONT_BODY })],
  })],
});

// ---------- document ----------
const pgSize = { width: 11906, height: 16838 };
const pgMargin = { top: 1440, bottom: 1440, left: 1701, right: 1417 };

const doc = new Document({
  creator: "AH Studio Audit",
  title: "AH Video Studio - Full Project Audit Report",
  styles: {
    default: {
      document: {
        run: { font: FONT_BODY, size: 24, color: BODY_COLOR },
        paragraph: { spacing: { line: 312 } },
      },
      heading1: {
        run: { font: FONT_HEAD, size: 32, bold: true, color: INK },
        paragraph: { spacing: { before: 400, after: 180, line: 380 } },
      },
      heading2: {
        run: { font: FONT_HEAD, size: 27, bold: true, color: INK },
        paragraph: { spacing: { before: 280, after: 140, line: 340 } },
      },
    },
  },
  numbering: {
    config: [{
      reference: "list-healthy",
      levels: [{
        level: 0, format: LevelFormat.DECIMAL, text: "%1.", alignment: AlignmentType.LEFT,
        style: { paragraph: { indent: { left: 640, hanging: 340 } } },
      }],
    }],
  },
  sections: [
    { // Section 1: Cover - margin 0, no footer, no page numbers
      properties: { page: { size: pgSize, margin: { top: 0, bottom: 0, left: 0, right: 0 } } },
      children: buildCoverR1({
        title: "AH Video Studio - Mukammal Project Audit Report",
        subtitle: "10 parallel audit agents: bugs, duplicate code, fake code, unused assets aur CapCut comparison",
        englishLabel: "FULL PROJECT AUDIT",
        metaLines: [
          "Project: AH Video Studio (Android - Kotlin + Jetpack Compose + C++)",
          "Code Base: 687 Kotlin files - 190,374 LOC - 457 assets - 21 C++ files",
          "Method: 10 parallel read-only audit agents",
          "Findings: " + totalFindings + " bugs / issues - 56 CapCut features compared",
          "Audit Date: 15 December 2026",
        ],
        footerLeft: "AH Video Studio",
        footerRight: "December 2026",
        palette: PAL,
      }),
    },
    { // Section 2: Front matter (TOC) - Roman numerals
      properties: {
        type: SectionType.NEXT_PAGE,
        page: { size: pgSize, margin: pgMargin, pageNumbers: { start: 1, formatType: NumberFormat.UPPER_ROMAN } },
      },
      footers: { default: pageNumFooter() },
      children: tocChildren,
    },
    { // Section 3: Body - Arabic numerals from 1
      properties: {
        type: SectionType.NEXT_PAGE,
        page: { size: pgSize, margin: pgMargin, pageNumbers: { start: 1, formatType: NumberFormat.DECIMAL } },
      },
      headers: { default: bodyHeader },
      footers: { default: pageNumFooter() },
      children: [
        ...ch1, ...ch2, ...chCP, ...chTL, ...chEX, ...chAU,
        ...chFK, ...chDP, ...chUD, ...chUA, ...chXC, ...ch12, ...ch13, ...ch14, ...appA,
      ],
    },
  ],
});

Packer.toBuffer(doc).then(buf => {
  fs.writeFileSync(OUT, buf);
  console.log("WROTE", OUT, buf.length, "bytes");
  console.log("total findings:", totalFindings, JSON.stringify(sevCounts));
}).catch(e => { console.error(e); process.exit(1); });
