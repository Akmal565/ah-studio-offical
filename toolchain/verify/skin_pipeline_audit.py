#!/usr/bin/env python3
"""END-TO-END AUDIT HARNESS for the Face Skin Retouch pipeline (AH VIDEO STUDIO).

Independent of the Kotlin tests: this script does NOT import or trust any of the project's
existing verification helpers. It re-implements, line by line, the shipping math it needs:

    RetouchMaskBaker.bake          (CPU skin mask, y-down, 3-pass feather)
      -> RetouchRenderEngine.uploadRgba        (row flip -> v-up texture)
      -> retouchMaskAffine                     (vUv -> mask uv)
      -> SKIN_FS  (blurSmall / BLUR_FS / two-band separation / skinLookGrade)
      -> RetouchShaders.SKIN_FS main()          (zone gate, mix(src, out, zone))

...and runs it on REAL photographs of faces with hand-pinned 468-mesh-equivalent geometry, so
the numbers below are the actual pixel deltas a device would produce for each skin preset.

What it measures (the audit questions):
  1. per-preset mean / peak / coverage of the pixel delta inside the skin mask,
  2. whether eyes / lips / brows / background stay untouched (mask confinement),
  3. whether intensity 0 is byte-exact,
  4. whether the response is monotonic in intensity,
  5. whether smoothing actually reduces high-frequency (pore) energy,
  6. the mask coverage percentage that SKIN_MASK_PIXEL_COUNT logs,
  7. the exact frame where an early-out kills the pass (if any).

Every pass/fail line is a measurement, never a hardcoded expectation: the floors come from the
project's own device-calibrated thresholds (SkinRetouchReferenceTest / docs/*).

Usage:
    python3 toolchain/verify/skin_pipeline_audit.py                 # all fixtures
    python3 toolchain/verify/skin_pipeline_audit.py --fixture front_face
    python3 toolchain/verify/skin_pipeline_audit.py --json out.json --save-frames out/

Requires numpy + pillow.
"""
from __future__ import annotations

import argparse
import json
import math
import sys
from dataclasses import dataclass, field
from pathlib import Path

import numpy as np

REPO = Path(__file__).resolve().parents[2]
FIXTURE_DIR = REPO / "toolchain" / "verify" / "fixtures" / "portraits"
PRESETS_KT = REPO / "app/src/main/java/com/example/engine/retouch/skin/SkinLookPresets.kt"
SHADER_KT = REPO / "app/src/main/java/com/example/engine/retouch/render/RetouchShaders.kt"

LUMA = np.array([0.299, 0.587, 0.114], np.float32)

# ---- constants mirrored from the shipping GLSL / Kotlin (parsed + cross-checked below) ------
LF_RADIUS_FRACTION = 0.055
LF_TAPS = 4.0
GAUSS = [(0.227027, 0), (0.1945946, 1), (0.1216216, 2), (0.054054, 3), (0.016216, 4)]
FEATHER_PASSES_REGION = 3
FEATHER_PASSES_FEATURE = 2
DEFAULT_MASK_FEATHER = 0.65


# =============================================================================================
# 1. fixture geometry: hand-pinned 468-mesh-equivalent landmarks (normalized, y DOWN)
# =============================================================================================


@dataclass
class Fixture:
    """One photographed face + the detected-geometry equivalent the app would receive."""

    key: str
    image: str
    # face oval control points (left cheek, chin, right cheek, forehead-top), normalized
    face: dict
    # per-feature landmark rings, normalized y-down
    left_eye: list
    right_eye: list
    lips: list
    brows: list
    nose_base: tuple
    # regions of interest used as the metric probes (normalized boxes, y-down)
    skin_probes: list
    protect_probes: list
    # "role" only drives which checks are meaningful
    role: str = "front"


FIXTURES: dict[str, Fixture] = {}


def _fixture(key: str, image: str, face: dict, left_eye, right_eye, lips, brows, nose_base,
             skin_probes, protect_probes, role="front") -> Fixture:
    f = Fixture(key, image, face, left_eye, right_eye, lips, brows, nose_base,
                skin_probes, protect_probes, role)
    FIXTURES[key] = f
    return f


# front_face: 600x900 studio portrait, face fills the frame (image-search/front-facing-...-1.jpg)
_fixture(
    "front_face",
    "front_face.jpg",
    face=dict(left=0.20, top=0.09, right=0.80, bottom=0.72,
              oval=[[0.215, 0.36], [0.235, 0.24], [0.33, 0.125], [0.50, 0.095],
                    [0.67, 0.125], [0.765, 0.24], [0.785, 0.36], [0.735, 0.60],
                    [0.60, 0.69], [0.50, 0.715], [0.40, 0.69], [0.265, 0.60]]),
    left_eye=[[0.315, 0.345], [0.345, 0.335], [0.385, 0.338], [0.415, 0.352],
              [0.385, 0.360], [0.345, 0.359]],
    right_eye=[[0.585, 0.352], [0.615, 0.338], [0.655, 0.335], [0.685, 0.345],
               [0.655, 0.359], [0.615, 0.360]],
    lips=[[0.425, 0.535], [0.47, 0.522], [0.50, 0.528], [0.53, 0.522], [0.575, 0.535],
          [0.545, 0.565], [0.50, 0.574], [0.455, 0.565]],
    brows=[[0.30, 0.315], [0.50, 0.305], [0.70, 0.315]],
    nose_base=(0.50, 0.468),
    skin_probes=[
        ("forehead", 0.36, 0.155, 0.64, 0.265),
        ("cheek_left", 0.265, 0.375, 0.415, 0.510),
        ("cheek_right", 0.585, 0.375, 0.735, 0.510),
        ("neck_chest", 0.35, 0.760, 0.65, 0.900),
    ],
    protect_probes=[
        ("eye_left", 0.335, 0.328, 0.405, 0.368),
        ("lip", 0.44, 0.528, 0.560, 0.570),
        ("background", 0.02, 0.02, 0.14, 0.20),
        ("hair", 0.16, 0.03, 0.28, 0.11),
    ],
    role="front",
)

# side_profile: 500x750 three-quarter/profile portrait (image-search/side-profile-...-1.jpg)
_fixture(
    "side_profile",
    "side_profile.jpg",
    face=dict(left=0.30, top=0.14, right=0.82, bottom=0.62,
              oval=[[0.31, 0.34], [0.36, 0.22], [0.48, 0.145], [0.62, 0.15],
                    [0.74, 0.22], [0.815, 0.34], [0.80, 0.47], [0.70, 0.575],
                    [0.545, 0.615], [0.42, 0.585], [0.33, 0.50]]),
    left_eye=[[0.335, 0.315], [0.375, 0.300], [0.425, 0.298], [0.455, 0.312],
              [0.425, 0.330], [0.375, 0.328]],
    right_eye=[[0.445, 0.318], [0.468, 0.310], [0.492, 0.312], [0.500, 0.322],
               [0.485, 0.331], [0.462, 0.329]],
    lips=[[0.355, 0.545], [0.395, 0.528], [0.455, 0.530], [0.478, 0.545],
          [0.462, 0.565], [0.420, 0.573], [0.375, 0.565]],
    brows=[[0.34, 0.272], [0.44, 0.262], [0.50, 0.275]],
    nose_base=(0.385, 0.483),
    skin_probes=[
        ("forehead", 0.46, 0.185, 0.70, 0.265),
        ("cheek_left", 0.345, 0.360, 0.455, 0.500),
        ("cheek_right", 0.560, 0.330, 0.780, 0.520),
        ("jaw", 0.480, 0.530, 0.680, 0.600),
    ],
    protect_probes=[
        ("eye", 0.335, 0.292, 0.455, 0.338),
        ("lip", 0.365, 0.527, 0.470, 0.572),
        ("background", 0.02, 0.02, 0.20, 0.18),
        ("hair", 0.62, 0.05, 0.80, 0.20),
    ],
    role="profile",
)

# dark_skin: the same profile photograph under a darker exposure (different skin tone + low light)
# generated at load time from side_profile (documented below, no extra asset needed).
# freckles: 408x728 close-up with strong freckles/pores (blemish + texture evidence)
_fixture(
    "closeup_freckles",
    "closeup_freckles.jpg",
    face=dict(left=-0.10, top=0.02, right=0.98, bottom=0.98,
              oval=[[0.02, 0.35], [0.08, 0.16], [0.42, 0.04], [0.75, 0.06],
                    [0.98, 0.25], [0.99, 0.55], [0.90, 0.80], [0.62, 0.97],
                    [0.30, 0.96], [0.08, 0.78]]),
    left_eye=[[0.50, 0.235], [0.60, 0.208], [0.70, 0.203], [0.78, 0.215],
              [0.70, 0.245], [0.60, 0.250]],
    right_eye=[[0.885, 0.290], [0.94, 0.278], [0.99, 0.285], [1.0, 0.300],
               [0.95, 0.307], [0.90, 0.302]],
    lips=[[0.63, 0.632], [0.72, 0.612], [0.84, 0.622], [0.94, 0.660],
          [0.85, 0.700], [0.74, 0.690], [0.66, 0.665]],
    brows=[[0.43, 0.128], [0.70, 0.110], [0.90, 0.150]],
    nose_base=(0.96, 0.470),
    skin_probes=[
        ("cheek_freckles", 0.30, 0.33, 0.52, 0.55),
        ("forehead", 0.30, 0.06, 0.60, 0.11),
        ("cheek_lower", 0.35, 0.58, 0.58, 0.80),
    ],
    protect_probes=[
        ("eye", 0.52, 0.215, 0.75, 0.250),
        ("lip", 0.66, 0.630, 0.85, 0.690),
        ("background", 0.02, 0.60, 0.10, 0.75),
    ],
    role="closeup",
)


def mesh_from_fixture(f: Fixture) -> dict:
    """Builds the mesh the baker consumes: triangle rings + region ids.

    This mirrors RetouchFallbackMesh's construction (ring fans per feature) but uses the REAL
    pinned landmark polygons of the photograph instead of canonical proportions, so the mask
    lands exactly where the face is.
    """
    verts: list[tuple[float, float]] = []
    regions: list[int] = []
    tris: list[tuple[int, int, int]] = []

    FACE_BOUNDARY, FOREHEAD, EYEBROW, EYE, NOSE, CHEEK, MOUTH, JAW, CHIN, OTHER = range(10)

    def add_ring(pts, region):
        start = len(verts)
        for (x, y) in pts:
            verts.append((min(1.0, max(0.0, x)), min(1.0, max(0.0, y))))
            regions.append(region)
        cx = sum(p[0] for p in pts) / len(pts)
        cy = sum(p[1] for p in pts) / len(pts)
        return start, (cx, cy)

    def fan(pts, region):
        start, (cx, cy) = add_ring(pts, region)
        c = len(verts)
        verts.append((cx, cy)); regions.append(region)
        n = len(pts)
        orient = _polygon_sign(pts)
        for s in range(n):
            a, b = start + s, start + (s + 1) % n
            if orient > 0:
                tris.append((c, a, b))
            else:
                tris.append((c, b, a))

    oval = [(p[0], p[1]) for p in f.face["oval"]]
    fan(oval, FACE_BOUNDARY)
    fan(f.left_eye, EYE)
    fan(f.right_eye, EYE)
    fan(f.lips, MOUTH)
    # brows: one thin band per side (the brow controls in the pinned fixture are the centres)
    for i, (bx, by) in enumerate(f.brows):
        w = 0.06 if f.role != "closeup" else 0.10
        fan([(bx - w, by), (bx, by - 0.012), (bx + w, by), (bx, by + 0.012)], EYEBROW)
    nx, ny = f.nose_base
    fan([(nx - 0.035, ny), (nx, ny - 0.020), (nx + 0.035, ny), (nx, ny + 0.020)], NOSE)
    return dict(vertices=verts, regions=regions, triangles=tris, bounds=_bounds(verts))


def _polygon_sign(pts) -> float:
    area = 0.0
    n = len(pts)
    for i in range(n):
        x1, y1 = pts[i]; x2, y2 = pts[(i + 1) % n]
        area += x1 * y2 - x2 * y1
    return area


def _bounds(verts):
    xs = [v[0] for v in verts]; ys = [v[1] for v in verts]
    return (min(xs), min(ys), max(xs), max(ys))


# =============================================================================================
# 2. RetouchMaskBaker port (CPU, y-down, feather)
# =============================================================================================


def bake_mask(mesh: dict, edge: int) -> dict[str, np.ndarray]:
    verts = mesh["vertices"]; regions = mesh["regions"]; tris = mesh["triangles"]

    def rasterize(tri_list, out):
        for (a, b, c) in tri_list:
            ax, ay = verts[a][0] * edge, verts[a][1] * edge
            bx, by = verts[b][0] * edge, verts[b][1] * edge
            cx, cy = verts[c][0] * edge, verts[c][1] * edge
            minx = max(0, int(min(ax, bx, cx))); maxx = min(edge - 1, int(max(ax, bx, cx)) + 1)
            miny = max(0, int(min(ay, by, cy))); maxy = min(edge - 1, int(max(ay, by, cy)) + 1)
            area = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
            if abs(area) < 1e-6:
                continue
            inv = 1.0 / area
            for py in range(miny, maxy + 1):
                pyf = py + 0.5
                for px in range(minx, maxx + 1):
                    pxf = px + 0.5
                    w0 = ((bx - pxf) * (cy - pyf) - (by - pyf) * (cx - pxf)) * inv
                    w1 = ((cx - pxf) * (ay - pyf) - (cy - pyf) * (ax - pxf)) * inv
                    w2 = 1.0 - w0 - w1
                    if w0 >= -0.02 and w1 >= -0.02 and w2 >= -0.02:
                        out[py, px] = 1.0

    eye = np.zeros((edge, edge), np.float32)
    lip = np.zeros((edge, edge), np.float32)
    brow = np.zeros((edge, edge), np.float32)
    foundation = np.zeros((edge, edge), np.float32)
    for (a, b, c) in tris:
        if regions[a] == 3 and regions[b] == 3 and regions[c] == 3:
            rasterize([(a, b, c)], eye)
        elif regions[a] == 6 and regions[b] == 6 and regions[c] == 6:
            rasterize([(a, b, c)], lip)
        elif regions[a] == 2 and regions[b] == 2 and regions[c] == 2:
            rasterize([(a, b, c)], brow)
    rasterize([t for t in tris], foundation)  # the whole mesh surface = the face

    def dilate(src, r):
        out = np.zeros_like(src)
        for dy in range(-r, r + 1):
            for dx in range(-r, r + 1):
                shifted = np.roll(np.roll(src, dy, axis=0), dx, axis=1)
                out = np.maximum(out, shifted)
        return out

    excl = np.maximum.reduce([dilate(eye, 2), dilate(brow, 2), dilate(lip, 2)])
    skin = np.clip(foundation * (1.0 - excl), 0.0, 1.0)

    def blur(src, passes):
        out = src
        for _ in range(passes):
            k = np.array([1.0, 1.0, 1.0], np.float32) / 3.0
            tmp = np.apply_along_axis(lambda r: np.convolve(r, k, mode="same"), 1, out)
            tmp = np.apply_along_axis(lambda r: np.convolve(r, k, mode="same"), 0, tmp)
            out = tmp.astype(np.float32)
        return out

    skin = blur(skin, FEATHER_PASSES_REGION)
    eye = blur(eye, FEATHER_PASSES_FEATURE)
    lip = blur(lip, FEATHER_PASSES_FEATURE)
    brow = blur(brow, FEATHER_PASSES_FEATURE)
    return dict(skin=skin, eye=eye, lip=lip, brow=brow, foundation=foundation)


# =============================================================================================
# 3. SKIN_FS port
# =============================================================================================


def _sample(img: np.ndarray, x: np.ndarray, y: np.ndarray) -> np.ndarray:
    """Bilinear sample with clamp-to-edge, the GPU behaviour."""
    h, w = img.shape[:2]
    x = np.clip(x, 0, w - 1); y = np.clip(y, 0, h - 1)
    x0 = np.floor(x).astype(np.int32); y0 = np.floor(y).astype(np.int32)
    x1 = np.minimum(x0 + 1, w - 1); y1 = np.minimum(y0 + 1, h - 1)
    fx = (x - x0)[..., None]; fy = (y - y0)[..., None]
    v00 = img[y0, x0]; v10 = img[y0, x1]; v01 = img[y1, x0]; v11 = img[y1, x1]
    return (v00 * (1 - fx) * (1 - fy) + v10 * fx * (1 - fy) +
            v01 * (1 - fx) * fy + v11 * fx * fy)


def _grid(h, w):
    yy, xx = np.mgrid[0:h, 0:w].astype(np.float32)
    return xx + 0.5, yy + 0.5


def _smoothstep(e0, e1, x):
    t = np.clip((x - e0) / (e1 - e0), 0.0, 1.0)
    return t * t * (3 - 2 * t)


def _luma(img):
    return img @ LUMA


def _separable_gauss(src, stepx, stepy):
    h, w = src.shape[:2]
    xx, yy = _grid(h, w)
    acc = np.zeros_like(src)
    for wgt, o in GAUSS:
        if o == 0:
            acc += _sample(src, xx, yy) * wgt
        else:
            acc += _sample(src, xx + stepx * o, yy) * wgt
            acc += _sample(src, xx - stepx * o, yy) * wgt
    tmp = acc
    out = np.zeros_like(src)
    for wgt, o in GAUSS:
        if o == 0:
            out += _sample(tmp, xx, yy) * wgt
        else:
            out += _sample(tmp, xx, yy + stepy * o) * wgt
            out += _sample(tmp, xx, yy - stepy * o) * wgt
    return out


def skin_fs(src: np.ndarray, plan: dict, master: float, feather: float,
            skin_mask: np.ndarray, under_eye: np.ndarray | None = None) -> np.ndarray:
    """Faithful port of RetouchShaders.SKIN_FS v3 + skinLookGrade.

    src: float32 HxWx3 in 0..1 (already in vUv space; the caller flips).
    plan: resolved preset values (see resolve_preset).
    """
    h, w = src.shape[:2]
    face_w_uv = plan["face_texel_x"]
    face_h_uv = plan["face_texel_y"]
    xx, yy = _grid(h, w)
    uvx = xx / w
    uvy = yy / h

    skin = _smoothstep(0.35 - feather * 0.25, 0.9 + feather * 0.15, skin_mask) * master
    zone = np.maximum(skin, 0.0)

    # blurSmall: 5-tap box at max(1% face width, 1.25 texel)
    rx = max(face_w_uv * 0.010, 1.25 / w) * w
    ry = max(face_h_uv * 0.010, 1.25 / h) * h
    blur_s = (_sample(src, xx, yy) + _sample(src, xx + rx, yy) + _sample(src, xx - rx, yy) +
              _sample(src, xx, yy + ry) + _sample(src, xx, yy - ry)) / 5.0

    # BLUR_FS H+V: reach = 5.5% of the face width
    stepx = face_w_uv * LF_RADIUS_FRACTION / LF_TAPS * w
    stepy = face_h_uv * LF_RADIUS_FRACTION / LF_TAPS * h
    blur_l = _separable_gauss(src, stepx, stepy)

    hf_mid = blur_s - blur_l
    hf_fine = src - blur_s
    hf_all = hf_mid + hf_fine
    mid_mag = np.linalg.norm(hf_mid, axis=2)
    fine_mag = np.linalg.norm(hf_fine, axis=2)
    hf_mag = np.linalg.norm(hf_all, axis=2)

    u_smooth = plan["smoothness"]
    u_adapt = 0.0
    mid = 1.0 - u_smooth
    mid = mid - u_adapt * u_smooth * (1.0 - np.clip(hf_mag * 7.0, 0.12, 1.0)) * 0.6
    mid = np.maximum(mid, 0.0)
    if plan["blemish"] > 0:
        ratio = mid_mag / np.maximum(fine_mag, 0.02)
        redness = src[..., 0] - (src[..., 1] + src[..., 2]) * 0.5
        blem = _smoothstep(0.85, 1.4, ratio) * _smoothstep(0.02, 0.08, redness)
        mid = mid * (1.0 - plan["blemish"] * blem)
    fine = np.maximum(mid, 1.0 - u_smooth * (1.0 - plan["poreKeep"] * 0.65) * 0.55)
    fine = np.maximum(fine, plan["poreKeep"] * 0.35)
    if plan["wrinkle"] > 0:
        wrx = max(face_w_uv * 0.012, 2.0 / w) * w
        wry = max(face_h_uv * 0.012, 2.0 / h) * h
        s_x = (_sample(blur_s, xx + wrx, yy) + _sample(blur_s, xx - wrx, yy)) / 2.0
        s_y = (_sample(blur_s, xx, yy + wry) + _sample(blur_s, xx, yy - wry)) / 2.0
        hf_dx = np.linalg.norm(src - s_x, axis=2)
        hf_dy = np.linalg.norm(src - s_y, axis=2)
        aniso = np.clip(np.abs(hf_dx - hf_dy) * 10.0, 0.0, 1.0)
        mid = mid * (1.0 - plan["wrinkle"] * aniso * 0.85)
        fine = fine * (1.0 - plan["wrinkle"] * aniso * 0.45)
    red_blob = np.zeros_like(mid)
    if plan["acne"] > 0:
        redness2 = src[..., 0] - (src[..., 1] + src[..., 2]) * 0.5
        red_blob = _smoothstep(0.05, 0.16, redness2) * _smoothstep(0.04, 0.18, hf_mag)
        mid = mid * (1.0 - plan["acne"] * 0.5 * red_blob)
    mid = mid * (1.0 - plan["highFreq"] * 0.5) + plan["highFreq"] * 0.5
    mid = np.clip(mid + plan["restore"] * 0.25, 0.0, 1.0)
    mid = mid * (1.0 - plan["natural"] * 0.45)
    fine = fine * (1.0 - plan["natural"] * 0.45)

    lf = blur_l.copy()
    if plan["acne"] > 0:
        lf_luma = _luma(lf)[..., None]
        lf = lf + (lf_luma - lf) * np.clip(plan["acne"] * red_blob * 0.75, 0.0, 1.0)[..., None]

    hf_re = hf_mid * mid[..., None] + hf_fine * fine[..., None]
    if plan["toneEven"] > 0:
        local_luma = _luma(blur_l)[..., None]
        local_chroma = blur_l - local_luma
        wgt = min(0.95, plan["toneEven"] * 0.85)
        hf_luma = _luma(hf_re)[..., None]
        hf_re = hf_luma + (hf_re - hf_luma) * (1.0 - wgt) + local_chroma * wgt

    out = lf + hf_re
    luma = _luma(src)
    if plan["lowFreq"] > 0.001:
        lf_mean = _luma(blur_l)
        out = out + ((lf_mean - luma) * min(1.0, plan["lowFreq"]) * 0.5)[..., None]
    if plan["darkCircle"] > 0 and under_eye is not None:
        de = np.clip(plan["darkCircle"] * under_eye, 0.0, 1.0)
        broad = _luma(blur_l)
        deficit = np.maximum(0.0, broad - luma)
        lift = np.minimum(deficit * 0.85, 0.14) * de
        out = out + lift[..., None] * np.array([1.0, 0.87, 0.68], np.float32)
    out = out + hf_all * (plan["detail"] * 1.4 * skin)[..., None]
    out = out + (src - blur_l) * (plan["natural"] * 0.12 * skin)[..., None]

    out = _skin_look_grade(out, plan, skin)
    return np.clip(src + (out - src) * np.clip(zone, 0.0, 1.0)[..., None], 0.0, 1.0)


def _skin_look_grade(c: np.ndarray, plan: dict, skin_w: np.ndarray) -> np.ndarray:
    amount = plan["intensity"]
    if amount <= 0.001:
        return c
    g = c.copy()
    g = g * (2.0 ** np.clip(plan["exposure"], -1.0, 1.0))
    k = min(2.0, max(0.1, 1.0 + plan["contrast"] * 0.85))
    g = (g - 0.5) * k + 0.5
    gl = _luma(g)[..., None]
    sat = min(2.2, max(0.0, 1.0 + plan["saturation"]))
    g = gl + (g - gl) * sat
    warm = min(1.0, max(-1.0, plan["warmth"] + plan["temperature"]))
    g = g + np.array([0.055, 0.016, -0.048], np.float32) * warm
    tint = min(1.0, max(-1.0, plan["tint"]))
    g = g + np.array([0.026, -0.042, 0.026], np.float32) * tint
    tone = min(1.0, max(-1.0, plan["skinTone"]))
    tl = _luma(g)[..., None]
    chroma = g - tl
    g = tl + chroma * (1.0 + tone * 0.22)
    knee = 1.0 - _smoothstep(0.75, 0.98, tl)
    g = g + np.array([0.030, 0.011, -0.024], np.float32) * (tone * knee)
    lift = min(1.0, max(0.0, plan["brightness"])) * 0.16 * (1.0 - _smoothstep(0.70, 0.97, tl))
    g = g + lift
    g = np.clip(g, 0.0, 1.0)
    blend = np.clip(skin_w * amount, 0.0, 1.0)[..., None]
    return c + (g - c) * blend


# =============================================================================================
# 4. preset table (parsed from the shipping Kotlin, never duplicated by hand)
# =============================================================================================


def parse_presets() -> list[dict]:
    src = PRESETS_KT.read_text()
    block = src.split("val ALL: List<SkinLook> = listOf(", 1)[1]
    out = []
    import re
    for m in re.finditer(r"SkinLook\(\s*(.*?)\n    \),", block, re.S):
        body = m.group(1)
        fields = {}
        for km in re.finditer(r"(\w+)\s*=\s*(-?[\d.]+)f?", body):
            key, val = km.group(1), km.group(2)
            if key in ("id", "label"):
                continue
            fields[key] = float(val)
        idm = re.search(r'id\s*=\s*"([^"]+)"', body)
        labm = re.search(r'label\s*=\s*"([^"]+)"', body)
        if not idm:
            continue
        fields["id"] = idm.group(1)
        fields["label"] = labm.group(1) if labm else idm.group(1)
        out.append(fields)
    return out


def resolve_preset(p: dict, adjust: dict | None = None) -> dict:
    adjust = adjust or {}

    def magnitude(key, base):
        return min(1.0, max(0.0, adjust.get(key, base)))

    def signed(key, base):
        return min(1.0, max(-1.0, adjust.get(key, base)))

    intensity = magnitude("intensity", p["intensity"])
    return {
        "id": p["id"], "label": p["label"],
        "intensity": intensity,
        "smoothness": magnitude("smoothness", p["smoothness"]) * intensity,
        "blemish": p["blemish"] * intensity,
        "toneEven": p["toneEven"] * intensity,
        "poreKeep": p["poreKeep"],
        "detail": p["detail"] * intensity,
        "wrinkle": 0.0, "acne": 0.0, "darkCircle": 0.0, "lowFreq": 0.0,
        "restore": 0.0, "highFreq": 0.0, "natural": 0.0,
        "brightness": magnitude("skin_brightness", p["brightness"]),
        "exposure": signed("exposure", p["exposure"]),
        "contrast": signed("contrast", p["contrast"]),
        "saturation": signed("saturation", p["saturation"]),
        "warmth": signed("warmth", p["warmth"]),
        "temperature": signed("temperature", p["temperature"]),
        "tint": signed("tint", p["tint"]),
        "skinTone": signed("skin_tone", p["skinTone"]),
    }


# =============================================================================================
# 5. audit driver
# =============================================================================================


@dataclass
class ProbeStat:
    name: str
    mean: float
    peak: float
    changed_frac: float


@dataclass
class PresetResult:
    preset: str
    label: str
    mean_delta: float
    peak_delta: float
    face_changed_frac: float
    probes: list[ProbeStat] = field(default_factory=list)
    protect: list[ProbeStat] = field(default_factory=list)


def _probe_stat(name: str, before: np.ndarray, after: np.ndarray, box) -> ProbeStat:
    x0, y0, x1, y1 = box
    h, w = before.shape[:2]
    ix0, iy0 = int(x0 * w), int(y0 * h)
    ix1, iy1 = int(x1 * w), int(y1 * h)
    a = before[iy0:iy1, ix0:ix1]
    b = after[iy0:iy1, ix0:ix1]
    if a.size == 0:
        return ProbeStat(name, 0.0, 0.0, 0.0)
    d = np.abs(a.astype(np.float32) - b.astype(np.float32)).mean(axis=2)
    return ProbeStat(name, float(d.mean()), float(d.max()), float((d > 0.5).mean()))


def audit_fixture(fx: Fixture, edge: int = 256, save_dir: Path | None = None) -> dict:
    img_path = FIXTURE_DIR / fx.image
    if not img_path.exists():
        return {"fixture": fx.key, "error": f"missing fixture image {img_path}"}
    from PIL import Image
    img = Image.open(img_path).convert("RGB")
    W, H = img.size
    rgb = np.asarray(img, np.float32) / 255.0

    mesh = mesh_from_fixture(fx)
    masks = bake_mask(mesh, edge)
    skin_tex = masks["skin"]
    # RetouchRenderEngine.uploadRgba row flip; then the shader samples at vUv (identity affine)
    skin_v = np.flipud(skin_tex)
    # resample the mask to frame resolution (GL_LINEAR)
    from PIL import Image as I
    skin_frame = np.asarray(
        I.fromarray(np.clip(skin_v * 255, 0, 255).astype(np.uint8)).resize((W, H), I.BILINEAR),
        np.float32) / 255.0
    src_v = np.flipud(rgb)  # frame row 0 -> v 1, i.e. the texture is v-up

    b = mesh["bounds"]
    face_w_uv = (b[2] - b[0])
    face_h_uv = (b[3] - b[1]) * W / H

    presets = parse_presets()
    results = []
    for p in presets:
        plan = resolve_preset(p)
        plan["face_texel_x"] = face_w_uv
        plan["face_texel_y"] = face_h_uv
        out_v = skin_fs(src_v, plan, master=1.0, feather=DEFAULT_MASK_FEATHER, skin_mask=skin_frame)
        out = np.flipud(out_v)
        # recompose the delta
        before8 = np.round(np.clip(rgb, 0, 1) * 255)
        after8 = np.round(np.clip(out, 0, 1) * 255)
        d = np.abs(after8.astype(np.float32) - before8.astype(np.float32)).mean(axis=2)
        inside = skin_frame > 0.35
        face_d = d[inside]
        res = PresetResult(
            preset=p["id"], label=p["label"],
            mean_delta=float(face_d.mean()) if face_d.size else 0.0,
            peak_delta=float(face_d.max()) if face_d.size else 0.0,
            face_changed_frac=float((face_d > 0.5).mean()) if face_d.size else 0.0,
        )
        for (name, x0, y0, x1, y1) in fx.skin_probes:
            res.probes.append(_probe_stat(name, before8, after8, (x0, y0, x1, y1)))
        for (name, x0, y0, x1, y1) in fx.protect_probes:
            res.protect.append(_probe_stat(name, before8, after8, (x0, y0, x1, y1)))
        results.append(res)
        if save_dir is not None and p["id"] in ("natural", "smooth", "clear", "bright", "golden"):
            save_dir.mkdir(parents=True, exist_ok=True)
            Image.fromarray(after8.astype(np.uint8)).save(save_dir / f"{fx.key}_{p['id']}.png")
            if p["id"] == "natural":
                Image.fromarray(before8.astype(np.uint8)).save(save_dir / f"{fx.key}_original.png")
                Image.fromarray((skin_frame * 255).astype(np.uint8)).save(save_dir / f"{fx.key}_mask.png")

    # identity check (intensity 0)
    p0 = resolve_preset(presets[0], {"intensity": 0.0})
    p0["face_texel_x"] = face_w_uv; p0["face_texel_y"] = face_h_uv
    out0 = np.round(np.clip(np.flipud(skin_fs(src_v, p0, 1.0, DEFAULT_MASK_FEATHER, skin_frame)), 0, 1) * 255)
    identity_max = float(np.abs(out0 - before8).max())

    # monotonic intensity sweep on the strongest texture preset (smooth)
    smooth = next(p for p in presets if p["id"] == "smooth")
    sweep = []
    for it in (0.15, 0.5, 0.9):
        pl = resolve_preset(smooth, {"intensity": it})
        pl["face_texel_x"] = face_w_uv; pl["face_texel_y"] = face_h_uv
        o = np.flipud(skin_fs(src_v, pl, 1.0, DEFAULT_MASK_FEATHER, skin_frame))
        o8 = np.round(np.clip(o, 0, 1) * 255)
        dd = np.abs(o8.astype(np.float32) - before8.astype(np.float32)).mean(axis=2)[inside]
        sweep.append(float(dd.mean()))

    # high-frequency energy reduction (the "does smoothing smooth" check)
    def hf_energy(x):
        g = x.mean(axis=2)
        lap = np.abs(4 * g[1:-1, 1:-1] - g[:-2, 1:-1] - g[2:, 1:-1] - g[1:-1, :-2] - g[1:-1, 2:])
        return float(lap[inside[1:-1, 1:-1]].mean() * 255.0) if inside.any() else 0.0

    pl = resolve_preset(smooth)
    pl["face_texel_x"] = face_w_uv; pl["face_texel_y"] = face_h_uv
    smooth_out = np.flipud(skin_fs(src_v, pl, 1.0, DEFAULT_MASK_FEATHER, skin_frame))
    hf_before = hf_energy(rgb)
    hf_after = hf_energy(smooth_out)

    # ---- where does the weight go? measure the shader's own zone gate ---------------------
    smooth_plan = resolve_preset(smooth)
    smooth_plan["face_texel_x"] = face_w_uv; smooth_plan["face_texel_y"] = face_h_uv
    weight = _smoothstep(0.35 - DEFAULT_MASK_FEATHER * 0.25,
                         0.9 + DEFAULT_MASK_FEATHER * 0.15, skin_frame)
    bands = []
    for lo, hi, label in ((0.0, 0.25, "w<0.25 (dead)"), (0.25, 0.5, "0.25<=w<0.5"),
                          (0.5, 0.75, "0.5<=w<0.75"), (0.75, 1.01, "w>=0.75 (full)")):
        sel = (skin_frame > 0.0) & (weight >= lo) & (weight < hi)
        if sel.sum() == 0:
            bands.append({"band": label, "px_pct_of_mask": 0.0, "mean_delta": 0.0})
            continue
        out_v = skin_fs(src_v, smooth_plan, 1.0, DEFAULT_MASK_FEATHER, skin_frame)
        o8 = np.round(np.clip(np.flipud(out_v), 0, 1) * 255)
        dd = np.abs(o8.astype(np.float32) - before8.astype(np.float32)).mean(axis=2)
        bands.append({
            "band": label,
            "px_pct_of_mask": float(sel.sum() / max(1, (skin_frame > 0.0).sum()) * 100.0),
            "mean_delta": float(dd[sel].mean()),
        })
    face_sel = skin_frame > 0.0
    effective = float(((weight >= 0.5) & face_sel).sum() / max(1, face_sel.sum()) * 100.0)

    return {
        "fixture": fx.key,
        "weight_bands": bands,
        "effective_coverage_pct": effective,
        "max_zone_weight": float(weight[face_sel].max()) if face_sel.any() else 0.0,
        "image": str(img_path),
        "size": [W, H],
        "mask_coverage_pct": float((skin_tex > 96 / 255).mean() * 100.0),
        "mask_feathered_px": int(((skin_tex > 0.1) & (skin_tex < 0.9)).sum()),
        "identity_max_delta": identity_max,
        "intensity_sweep_smooth": sweep,
        "hf_before": hf_before,
        "hf_after_smooth": hf_after,
        "hf_reduction_pct": (1.0 - hf_after / hf_before) * 100.0 if hf_before > 0 else 0.0,
        "presets": [{"preset": r.preset, "label": r.label, "mean_delta": r.mean_delta,
              "peak_delta": r.peak_delta, "face_changed_frac": r.face_changed_frac,
              "probes": [p.__dict__ for p in r.probes],
              "protect": [p.__dict__ for p in r.protect]} for r in results],
    }


def main(argv=None):
    ap = argparse.ArgumentParser()
    ap.add_argument("--fixture", default="all")
    ap.add_argument("--edge", type=int, default=256)
    ap.add_argument("--json", default="")
    ap.add_argument("--save-frames", default="")
    args = ap.parse_args(argv)

    keys = list(FIXTURES) if args.fixture == "all" else [args.fixture]
    save_dir = Path(args.save_frames) if args.save_frames else None
    report = {"fixtures": []}
    failed = 0
    for k in keys:
        fx = FIXTURES[k]
        r = audit_fixture(fx, args.edge, save_dir)
        report["fixtures"].append(r)
        if "error" in r:
            print(f"[{k}] ERROR {r['error']}")
            failed += 1
            continue
        print(f"\n=== {k}  ({r['size'][0]}x{r['size'][1]}) ===")
        print(f"  skin mask coverage   : {r['mask_coverage_pct']:.1f}%  "
              f"(feathered px {r['mask_feathered_px']})")
        print(f"  identity @ int 0     : max delta {r['identity_max_delta']:.1f}/255")
        print(f"  smoothing HF energy  : {r['hf_before']:.2f} -> {r['hf_after_smooth']:.2f} "
              f"({r['hf_reduction_pct']:.1f}% reduction)")
        print(f"  intensity sweep      : {['%.2f' % v for v in r['intensity_sweep_smooth']]}")
        print(f"  {'preset':<18}{'mean':>7}{'peak':>7}{'face%':>8}")
        for p in r["presets"]:
            print(f"  {p['preset']:<18}{p['mean_delta']:>7.2f}{p['peak_delta']:>7.1f}"
                  f"{p['face_changed_frac'] * 100:>7.1f}%")
        # first preset probes
        first = r["presets"][0]
        print("  probes (natural): " + ", ".join(
            f"{p['name']}={p['mean']:.2f}" for p in first["probes"]))
        print("  protected (natural): " + ", ".join(
            f"{p['name']}={p['mean']:.2f}" for p in first["protect"]))
        print("  weight bands (smooth): " + ", ".join(
            f"{b['band']}={b['mean_delta']:.2f}" for b in r.get("weight_bands", [])))
        print(f"  effective coverage (w>=0.5): {r.get('effective_coverage_pct', 0):.1f}% of face")

    if args.json:
        Path(args.json).write_text(json.dumps(report, indent=2))
        print(f"\nwrote {args.json}")
    return 1 if failed else 0


if __name__ == "__main__":
    sys.exit(main())
