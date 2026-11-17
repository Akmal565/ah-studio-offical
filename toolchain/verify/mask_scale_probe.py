#!/usr/bin/env python3
"""Mask-scale probe: how much shader weight survives as the face gets smaller in the frame?

The skin pass's zone gate is

    skin = smoothstep(0.35 - f*0.25, 0.9 + f*0.15, skinRaw) * uMaster
    if (zone < 0.004) { discard }

with `skinRaw` = tex1.R of RetouchMaskBaker.bake(mesh, EDGE), where the mesh vertices are
FRAME-normalized and the bake texture is EDGE x EDGE over the WHOLE FRAME, then row-flipped.

That means the face's mask resolution is `EDGE * faceWidthFraction` pixels wide, while the
bake's feather is a FIXED 3 passes of a 3-tap blur (measured in those same mask pixels).
This script measures the resulting mean weight inside the face for realistic phone footage.

Usage: python3 toolchain/verify/mask_scale_probe.py [--edge 256] [--frame 1080]
"""
import argparse
import sys

import numpy as np

FEATHER_PASSES_REGION = 3


def bake_oval(cx, cy, rx, ry, edge, segments=64):
    """Port of the baker's rasterizeAllTriangles + 3-pass feather for a face oval."""
    m = np.zeros((edge, edge), np.float32)
    # rasterize the oval fan (the baker rasterizes every mesh triangle)
    ys, xs = np.mgrid[0:edge, 0:edge].astype(np.float32)
    px = (xs + 0.5) / edge
    py = (ys + 0.5) / edge
    a, b = (px - cx) / max(rx, 1e-6), (py - cy) / max(ry, 1e-6)
    m[(a * a + b * b) <= 1.0] = 1.0
    # feather (bake)
    for _ in range(FEATHER_PASSES_REGION):
        k = np.array([1.0, 1.0, 1.0], np.float32) / 3.0
        m = np.apply_along_axis(lambda r: np.convolve(r, k, mode="same"), 1, m)
        m = np.apply_along_axis(lambda r: np.convolve(r, k, mode="same"), 0, m)
    return np.clip(m, 0, 1)


def smoothstep(e0, e1, x):
    t = np.clip((x - e0) / (e1 - e0), 0.0, 1.0)
    return t * t * (3 - 2 * t)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--edge", type=int, default=256)
    ap.add_argument("--frame", type=int, default=1080)
    ap.add_argument("--feather", type=float, default=0.65)
    args = ap.parse_args()

    print(f"frame long side {args.frame}px, mask texture {args.edge}x{args.edge} over the FULL frame")
    print(f"{'face%width':>11}{'facePx':>9}{'maskPx':>8}{'maxRaw':>8}{'meanW':>8}"
          f"{'w>=0.5%':>9}{'dead%':>7}   effective")
    failures = 0
    rows = []
    for frac in (0.05, 0.08, 0.12, 0.18, 0.25, 0.35, 0.5, 0.7):
        # face oval: width = frac of frame, height = 1.3x width, centered
        rx = frac * 0.5
        ry = frac * 0.5 * 1.28
        m = bake_oval(0.5, 0.45, rx, ry, args.edge)
        # sample the mask inside the true oval (ground truth: which pixels are face skin)
        ys, xs = np.mgrid[0:args.edge, 0:args.edge].astype(np.float32)
        a = ((xs + 0.5) / args.edge - 0.5) / rx
        b = ((ys + 0.5) / args.edge - 0.45) / ry
        inside = (a * a + b * b) <= 0.9 * 0.9  # conservative interior
        raw = m[inside]
        w = smoothstep(0.35 - args.feather * 0.25, 0.9 + args.feather * 0.15, raw)
        frac_w = float((w >= 0.5).mean() * 100.0)
        dead = float((w < 0.25).mean() * 100.0)
        rows.append((frac, float(raw.mean()), float(w.mean()), frac_w, dead))
        print(f"{frac * 100:>10.0f}%{frac * args.frame:>9.0f}{frac * args.edge:>8.0f}"
              f"{raw.max():>8.2f}{w.mean():>8.2f}{frac_w:>8.1f}%{dead:>6.1f}%"
              f"   {'OK' if frac_w > 50 else 'DEGRADED'}")

    # The floor: a preset must be visible (project device calibration needs >50% of the face
    # at weight >= 0.5, i.e. at least half the delta of the calibrated reference).
    degraded = [r for r in rows if r[3] <= 50.0]
    print(f"\nfaces with mean weight < 0.5 over >=50% of the face: {len(degraded)} of {len(rows)}")
    if degraded:
        print("  " + ", ".join(f"{r[0] * 100:.0f}% face width (mask {r[0] * args.edge:.0f}px)"
                               for r in degraded))
        failures = 1
    print("RESULT:", "FAIL" if failures else "PASS")
    return failures


if __name__ == "__main__":
    sys.exit(main())
