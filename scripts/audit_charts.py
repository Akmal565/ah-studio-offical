#!/usr/bin/env python3
"""Audit report charts - severity distribution + findings per area (Roman Urdu labels)."""
import json
import os
import matplotlib
matplotlib.use("Agg")
import matplotlib.pyplot as plt

BASE = os.path.dirname(os.path.abspath(__file__))
OUT_DIR = os.path.join(BASE, "audit-img")
os.makedirs(OUT_DIR, exist_ok=True)

with open(os.path.join(BASE, "audit_findings.json"), encoding="utf-8") as f:
    findings = json.load(f)

# DM-1 derived table palette (darkened accent for white pages)
ACCENT = "#1B6B7A"
INK = "#162235"
GRID = "#C8DDE2"
SURFACE = "#EDF3F5"

SEV_ORDER = ["CRITICAL", "HIGH", "MEDIUM", "LOW"]
SEV_COLORS = {"CRITICAL": "#B42318", "HIGH": "#B54708", "MEDIUM": "#175CD3", "LOW": "#667085"}
SEV_URDU = {"CRITICAL": "CRITICAL", "HIGH": "HIGH", "MEDIUM": "MEDIUM", "LOW": "LOW"}

counts = {s: 0 for s in SEV_ORDER}
for ch in findings["chapters"]:
    for f_ in ch["findings"]:
        counts[f_["sev"]] += 1

total = sum(counts.values())

# ---- Chart 1: severity distribution (vertical bars) ----
fig, ax = plt.subplots(figsize=(7.4, 3.6), dpi=200, constrained_layout=True)
fig.patch.set_facecolor("white")
ax.set_facecolor(SURFACE)
xs = range(len(SEV_ORDER))
ys = [counts[s] for s in SEV_ORDER]
bars = ax.bar(xs, ys, color=[SEV_COLORS[s] for s in SEV_ORDER], width=0.55, zorder=3)
for x, y in zip(xs, ys):
    ax.text(x, y + 1.2, str(y), ha="center", va="bottom", fontsize=13,
            fontweight="bold", color=INK)
ax.set_xticks(list(xs))
ax.set_xticklabels(SEV_ORDER, fontsize=10, color=INK)
ax.set_ylabel("Findings ki tadaad", fontsize=10, color=INK)
ax.set_title(f"Kul {total} findings - severity ke hisaab se", fontsize=12,
             fontweight="bold", color=INK, pad=10)
ax.grid(axis="y", color=GRID, linewidth=0.8, zorder=0)
ax.set_axisbelow(True)
for spine in ["top", "right", "left"]:
    ax.spines[spine].set_visible(False)
ax.spines["bottom"].set_color(GRID)
ax.set_ylim(0, max(ys) * 1.22)
c1 = os.path.join(OUT_DIR, "chart_severity.png")
fig.savefig(c1, facecolor="white")
plt.close(fig)

# ---- Chart 2: findings per area (horizontal bars) ----
area_labels = {
    "CP": "Auto Captions / Whisper",
    "TL": "Timeline / Editing Core",
    "EX": "Export / Render",
    "AU": "Audio Engine",
    "FK": "Fake / Dummy Code",
    "DP": "Duplicate Code",
    "UD": "Unused Code",
    "UA": "Unused Assets",
    "XC": "Threading / Build / Manifest",
}
per_area = []
for ch in findings["chapters"]:
    per_area.append((area_labels.get(ch["id"], ch["id"]), len(ch["findings"])))
per_area.sort(key=lambda t: t[1])

fig, ax = plt.subplots(figsize=(7.4, 4.2), dpi=200, constrained_layout=True)
fig.patch.set_facecolor("white")
ax.set_facecolor("white")
labels = [t[0] for t in per_area]
vals = [t[1] for t in per_area]
colors = [ACCENT if v < 18 else INK for v in vals]
bars = ax.barh(range(len(vals)), vals, color=colors, height=0.6, zorder=3)
for i, v in enumerate(vals):
    ax.text(v + 0.35, i, str(v), va="center", fontsize=11, fontweight="bold", color=INK)
ax.set_yticks(range(len(labels)))
ax.set_yticklabels(labels, fontsize=9.5, color=INK)
ax.set_xlabel("Findings ki tadaad", fontsize=10, color=INK)
ax.set_title("Findings per audit area (9 agents ke domains)", fontsize=12,
             fontweight="bold", color=INK, pad=10)
ax.grid(axis="x", color=GRID, linewidth=0.8, zorder=0)
ax.set_axisbelow(True)
for spine in ["top", "right"]:
    ax.spines[spine].set_visible(False)
ax.spines["left"].set_color(GRID)
ax.spines["bottom"].set_color(GRID)
ax.set_xlim(0, max(vals) * 1.14)
c2 = os.path.join(OUT_DIR, "chart_areas.png")
fig.savefig(c2, facecolor="white")
plt.close(fig)

print("saved:", c1)
print("saved:", c2)
print("severity:", counts, "total:", total)
