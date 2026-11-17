#!/usr/bin/env python3
"""Reference port of the CPU skin-mask bake, used to EXECUTE the mask thresholds in a sandbox
that has no JDK/Kotlin compiler.

This is a faithful line-by-line port of
  app/src/main/java/com/example/engine/retouch/core/RetouchMaskBaker.kt
  app/src/main/java/com/example/engine/retouch/mesh/RetouchFallbackMesh.kt   (geometry)
  app/src/main/java/com/example/engine/retouch/mesh/RetouchMeshTypes.kt      (nostril bands)
for the FALLBACK mesh (the mesh the app uses when the 468-point detector is unavailable) and for
a synthetic region-fragmented mesh (the real-mesh defect class).

It is NOT the shipped renderer: the Kotlin tests in app/src/test/.../SkinMaskQualityTest.kt run
against the real baker on a JVM. This script exists so the same numbers can be reproduced and
audited without an Android toolchain, and it re-asserts the same thresholds.

Usage: python3 toolchain/verify/skin_mask_reference.py
Exit code 0 = every threshold matches the shipped JVM test.
"""
import math
import sys

REGION_FACE_BOUNDARY, REGION_FOREHEAD, REGION_EYEBROW, REGION_EYE, REGION_NOSE, \
    REGION_CHEEK, REGION_MOUTH, REGION_JAW, REGION_CHIN, REGION_OTHER = range(10)
SKIN_REGIONS = [REGION_FACE_BOUNDARY, REGION_FOREHEAD, REGION_CHEEK, REGION_NOSE,
                REGION_JAW, REGION_CHIN, REGION_OTHER]

CONTOUR_BAND_PX = 3
FEATHER_PASSES_REGION = 3
FEATHER_PASSES_FEATURE = 2


class Mesh:
    def __init__(self, vertices, regions, triangles, bounds):
        self.v = vertices            # list of (x, y)
        self.r = regions
        self.t = triangles           # list of (a, b, c) index triples
        self.bounds = bounds

    def vx(self, i): return self.v[i][0]
    def vy(self, i): return self.v[i][1]
    def width(self): return max(1e-4, self.bounds[2] - self.bounds[0])
    def height(self): return max(1e-4, self.bounds[3] - self.bounds[1])
    def region_bounds(self, region):
        pts = [p for i, p in enumerate(self.v) if self.r[i] == region]
        if not pts:
            return None
        xs = [p[0] for p in pts]; ys = [p[1] for p in pts]
        return (min(xs), min(ys), max(xs), max(ys))

    def nostril_regions(self):
        nb = self.region_bounds(REGION_NOSE)
        if nb is None:
            return []
        w = max(self.width() * 0.01, nb[2] - nb[0])
        cx = (nb[0] + nb[2]) * 0.5
        rx, ry = w * 0.16, w * 0.26
        cy = nb[3] - ry * 1.1
        return [
            (cx - w * 0.22 - rx, cy - ry, cx - w * 0.22 + rx, cy + ry),
            (cx + w * 0.22 - rx, cy - ry, cx + w * 0.22 + rx, cy + ry),
        ]


def fallback_mesh(l=0.28, t=0.18, r=0.72, b=0.82):
    """Port of RetouchFallbackMesh.fromTrackedFace for a face with no extra landmarks."""
    cx, cy = (l + r) * 0.5, (t + b) * 0.5
    w, h = (r - l), (b - t)
    eye_l = (cx - w * 0.22, t + h * 0.40)
    eye_r = (cx + w * 0.22, t + h * 0.40)
    nose = (cx, t + h * 0.62)
    mouth = (cx, t + h * 0.78)
    eye_line = (eye_l[1] + eye_r[1]) * 0.5
    eye_dist = max(w * 0.20, abs(eye_r[0] - eye_l[0]))
    eye_mouth = max(h * 0.16, mouth[1] - eye_line)
    oval_h = min(max(eye_mouth / 0.36, h * 0.65), h * 1.10)
    oval_w = min(max(eye_dist * 1.95, w * 0.35), w * 1.05)
    oval_cx = (eye_l[0] + eye_r[0]) * 0.5
    oval_top = min(max(eye_line - oval_h * 0.40, t - h * 0.05), t + h * 0.12)
    oval_cy = oval_top + oval_h * 0.5
    o_rx, o_ry = oval_w * 0.5, oval_h * 0.5
    eye_rx = oval_w * 0.105

    verts, regions, tris = [], [], []

    def ring_with_centre(cx_, cy_, rx, ry, region, segments):
        start = len(verts)
        for s in range(segments):
            a = (s / segments) * 2 * math.pi
            verts.append((min(max(cx_ + math.cos(a) * rx, 0), 1),
                          min(max(cy_ + math.sin(a) * ry, 0), 1)))
            regions.append(region)
        c_idx = len(verts)
        verts.append((cx_, cy_)); regions.append(region)
        for s in range(segments):
            tris.append((c_idx, start + s, start + (s + 1) % segments))

    ring_with_centre(oval_cx, oval_cy, o_rx, o_ry, REGION_FACE_BOUNDARY, 28)
    ring_with_centre(eye_l[0], eye_l[1], eye_rx, eye_rx * 0.55, REGION_EYE, 14)
    ring_with_centre(eye_r[0], eye_r[1], eye_rx, eye_rx * 0.55, REGION_EYE, 14)
    ring_with_centre(eye_l[0], eye_l[1] - oval_h * 0.055, eye_rx * 1.15, eye_rx * 0.35, REGION_EYEBROW, 12)
    ring_with_centre(eye_r[0], eye_r[1] - oval_h * 0.055, eye_rx * 1.15, eye_rx * 0.35, REGION_EYEBROW, 12)
    ring_with_centre(nose[0], nose[1], oval_w * 0.115, oval_h * 0.045, REGION_NOSE, 12)
    ring_with_centre(oval_cx, (eye_line + nose[1]) * 0.5, oval_w * 0.055, oval_h * 0.11, REGION_NOSE, 10)
    ring_with_centre(mouth[0], mouth[1], oval_w * 0.19, oval_h * 0.05, REGION_MOUTH, 16)
    ring_with_centre(oval_cx - oval_w * 0.28, oval_cy + oval_h * 0.10, oval_w * 0.15, oval_h * 0.14, REGION_CHEEK, 12)
    ring_with_centre(oval_cx + oval_w * 0.28, oval_cy + oval_h * 0.10, oval_w * 0.15, oval_h * 0.14, REGION_CHEEK, 12)
    ring_with_centre(oval_cx, oval_top + oval_h * 0.15, oval_w * 0.35, oval_h * 0.13, REGION_FOREHEAD, 14)
    ring_with_centre(oval_cx, oval_top + oval_h * 0.86, oval_w * 0.27, oval_h * 0.11, REGION_JAW, 14)
    ring_with_centre(oval_cx, oval_top + oval_h * 0.95, oval_w * 0.13, oval_h * 0.06, REGION_CHIN, 10)
    return Mesh(verts, regions, tris, (l, t, r, b))


# ---- rasterization helpers (ports) ------------------------------------------------------------

def rasterize_tris(mesh, edge, tri_list, out):
    for (a, b, c) in tri_list:
        ax, ay = mesh.vx(a) * edge, mesh.vy(a) * edge
        bx, by = mesh.vx(b) * edge, mesh.vy(b) * edge
        cx, cy = mesh.vx(c) * edge, mesh.vy(c) * edge
        min_x = max(0, int(min(ax, bx, cx))); max_x = min(edge - 1, int(max(ax, bx, cx)) + 1)
        min_y = max(0, int(min(ay, by, cy))); max_y = min(edge - 1, int(max(ay, by, cy)) + 1)
        area = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)
        if abs(area) < 1e-6:
            continue
        inv = 1.0 / area
        for py in range(min_y, max_y + 1):
            pyf = py + 0.5
            for px in range(min_x, max_x + 1):
                pxf = px + 0.5
                w0 = ((bx - pxf) * (cy - pyf) - (by - pyf) * (cx - pxf)) * inv
                w1 = ((cx - pxf) * (ay - pyf) - (cy - pyf) * (ax - pxf)) * inv
                w2 = 1.0 - w0 - w1
                if w0 >= -0.02 and w1 >= -0.02 and w2 >= -0.02:
                    out[py * edge + px] = 1.0


def rasterize_region(mesh, region, edge, out):
    tri = [(a, b, c) for (a, b, c) in mesh.t
           if mesh.r[a] == region and mesh.r[b] == region and mesh.r[c] == region]
    rasterize_tris(mesh, edge, tri, out)


def fill_ellipse_band(box, edge, out):
    cx = ((box[0] + box[2]) * 0.5) * edge
    cy = ((box[1] + box[3]) * 0.5) * edge
    rx = max(1.0, (box[2] - box[0]) * 0.5 * edge)
    ry = max(1.0, (box[3] - box[1]) * 0.5 * edge)
    for py in range(max(0, int(cy - ry)), min(edge - 1, int(cy + ry) + 1) + 1):
        for px in range(max(0, int(cx - rx)), min(edge - 1, int(cx + rx) + 1) + 1):
            dx = (px + 0.5 - cx) / rx; dy = (py + 0.5 - cy) / ry
            d = math.sqrt(dx * dx + dy * dy)
            i = py * edge + px
            if d <= 1.0:
                out[i] = max(out[i], 1.0 - abs(d - 0.85) * 1.2)
            if d <= 0.85:
                out[i] = 1.0


def dilate(src, edge, radius):
    out = [0.0] * (edge * edge)
    for y in range(edge):
        for x in range(edge):
            m = 0.0
            for yy in range(max(0, y - radius), min(edge - 1, y + radius) + 1):
                row = yy * edge
                for xx in range(max(0, x - radius), min(edge - 1, x + radius) + 1):
                    v = src[row + xx]
                    if v > m:
                        m = v
            out[y * edge + x] = m
    return out


def blur(src, edge, passes=1):
    tmp = [0.0] * (edge * edge)
    for _ in range(max(1, passes)):
        for y in range(edge):
            for x in range(edge):
                l = src[y * edge + max(0, x - 1)]; c = src[y * edge + x]
                r = src[y * edge + min(edge - 1, x + 1)]
                tmp[y * edge + x] = (l + c + r) / 3.0
        for y in range(edge):
            for x in range(edge):
                u = tmp[max(0, y - 1) * edge + x]; c = tmp[y * edge + x]
                d = tmp[min(edge - 1, y + 1) * edge + x]
                src[y * edge + x] = (u + c + d) / 3.0


def bake(mesh, edge, legacy_region_union=False):
    skin = [0.0] * (edge * edge)
    eye = [0.0] * (edge * edge)
    lip = [0.0] * (edge * edge)
    brow = [0.0] * (edge * edge)
    nostril = [0.0] * (edge * edge)
    foundation = [0.0] * (edge * edge)

    rasterize_region(mesh, REGION_EYE, edge, eye)
    rasterize_region(mesh, REGION_MOUTH, edge, lip)
    rasterize_region(mesh, REGION_EYEBROW, edge, brow)
    if legacy_region_union:
        for r in SKIN_REGIONS:
            rasterize_region(mesh, r, edge, foundation)
    else:
        rasterize_tris(mesh, edge, mesh.t, foundation)
        if max(foundation) <= 0:
            for r in SKIN_REGIONS:
                rasterize_region(mesh, r, edge, foundation)
    for n in mesh.nostril_regions():
        fill_ellipse_band(n, edge, nostril)

    eye_d = dilate(eye, edge, 2); brow_d = dilate(brow, edge, 2)
    lip_d = dilate(lip, edge, 2); nos_d = dilate(nostril, edge, 1)
    for i in range(edge * edge):
        excl = max(eye_d[i], brow_d[i], lip_d[i], nos_d[i])
        skin[i] = min(1.0, max(0.0, foundation[i] * (1.0 - excl)))
    blur(skin, edge, FEATHER_PASSES_REGION)
    blur(eye, edge, FEATHER_PASSES_FEATURE)
    blur(lip, edge, FEATHER_PASSES_FEATURE)
    blur(brow, edge, FEATHER_PASSES_FEATURE)
    return {
        "skin": [int(v * 255 + 0.5) for v in skin],
        "eye": [int(v * 255 + 0.5) for v in eye],
        "lip": [int(v * 255 + 0.5) for v in lip],
        "brow": [int(v * 255 + 0.5) for v in brow],
        "foundation": [int(v * 255 + 0.5) for v in foundation],
    }


def fragmented_mesh(n=12):
    verts, regions, tris = [], [], []
    for y in range(n):
        for x in range(n):
            verts.append((0.3 + x * 0.03, 0.3 + y * 0.03))
            regions.append(REGION_CHEEK if (x + y) % 2 == 0 else REGION_OTHER)
    for y in range(n - 1):
        for x in range(n - 1):
            i = y * n + x
            tris.append((i, i + 1, i + n))
            tris.append((i + 1, i + n + 1, i + n))
    return Mesh(verts, regions, tris, (0.3, 0.3, 0.63, 0.63))


def main():
    edge = 128
    total = edge * edge
    checks = []
    failures = 0

    def check(label, ok, detail=""):
        nonlocal failures
        checks.append((label, ok, detail))
        if not ok:
            failures += 1

    mesh = fallback_mesh()
    newly = bake(mesh, edge)
    legacy = bake(mesh, edge, legacy_region_union=True)

    skin = newly["skin"]
    covered = sum(1 for v in skin if v > 96)
    legacy_covered = sum(1 for v in legacy["skin"] if v > 96)
    print("== fallback mesh skin mask (128x128) ==")
    print(f"  new (mesh-surface foundation) : {covered}/{total} px = {covered * 100 // total}%")
    print(f"  old (region-label foundation) : {legacy_covered}/{total} px = {legacy_covered * 100 // total}%")

    check("skin coverage > 12%", covered > total * 12 // 100, f"covered={covered}")
    check("skin is not full frame", covered < total * 70 // 100, f"covered={covered}")

    # interior holes on the face rows
    holes = 0
    for y in range(edge * 30 // 100, edge * 70 // 100):
        seen, gap = False, False
        for x in range(edge):
            v = skin[y * edge + x]
            if not seen and v > 96:
                if gap:
                    holes += 1
                seen = True
            elif seen and v <= 8:
                gap = True
    check("no interior holes between covered runs", holes == 0, f"holes={holes}")

    leak_eye = sum(1 for i in range(total) if newly["eye"][i] > 200 and skin[i] > 200)
    leak_lip = sum(1 for i in range(total) if newly["lip"][i] > 200 and skin[i] > 200)
    leak_brow = sum(1 for i in range(total) if newly["brow"][i] > 200 and skin[i] > 200)
    check("no eye pixels in skin", leak_eye == 0, f"leak={leak_eye}")
    check("no lip pixels in skin", leak_lip == 0, f"leak={leak_lip}")
    check("no brow pixels in skin", leak_brow == 0, f"leak={leak_brow}")

    gradient = sum(1 for v in skin if 30 <= v <= 225)
    check("feathered boundary band", gradient > 200, f"gradientPx={gradient}")
    check("solid interior present", any(v > 245 for v in skin), "")
    foundation_cov = sum(1 for v in newly["foundation"] if v > 96)
    check("foundation channel populated", foundation_cov > total * 10 // 100, f"foundation={foundation_cov}")

    nostrils = mesh.nostril_regions()
    solid = [v for v in skin if v > 96]
    solid_mean = sum(solid) / max(1, len(solid))
    for box in nostrils:
        x0 = min(edge - 1, int(box[0] * edge)); x1 = min(edge - 1, int(box[2] * edge))
        y0 = min(edge - 1, int(box[1] * edge)); y1 = min(edge - 1, int(box[3] * edge))
        vals = [skin[y * edge + x] for y in range(y0, y1 + 1) for x in range(x0, x1 + 1)]
        mean = sum(vals) / max(1, len(vals))
        check("nostril carve local", mean < solid_mean * 0.80,
              f"nostrilMean={mean:.1f} solidMean={solid_mean:.1f}")

    frag = bake(fragmented_mesh(), edge)
    frag_cov = sum(1 for v in frag["skin"] if v > 96)
    frag_legacy = bake(fragmented_mesh(), edge, legacy_region_union=True)
    frag_legacy_cov = sum(1 for v in frag_legacy["skin"] if v > 96)
    print("== region-fragmented mesh ==")
    print(f"  new : {frag_cov}/{total} px = {frag_cov * 100 // total}%")
    print(f"  old : {frag_legacy_cov}/{total} px = {frag_legacy_cov * 100 // total}%")
    check("fragmented mesh still covers the face", frag_cov > total * 8 // 100, f"covered={frag_cov}")

    print()
    for label, ok, detail in checks:
        print(f"  {'PASS' if ok else 'FAIL'}  {label}" + (f"  ({detail})" if detail else ""))
    print("=" * 78)
    print(f"RESULT: {len(checks)} checks, {failures} failures")
    print("=" * 78)
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
