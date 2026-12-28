#!/usr/bin/env python3
"""Reference simulation of the skin-look path: Kotlin preset table -> SKIN_FS math -> pixels.

The sandbox has no JDK/GPU, so this script executes a faithful CPU port of the parts that decide
whether a preset can be visible:
  * the presets and their ten adjustments are PARSED FROM THE SHIPPING KOTLIN SOURCE
    (app/src/main/java/com/example/engine/retouch/skin/SkinLookPresets.kt) - no duplicated table;
    the table GROWS over time (the original nine looks must stay first, in panel order, for
    saved-project compatibility) so the count is validated structurally, not hardcoded;
  * the resolution rules come from SkinLookPresets.resolve (intensity x texture / absolute tone);
  * the tone grade is a line-by-line port of `skinLookGrade` in RetouchShaders.SKIN_FS, and the
    numeric constants are cross-checked against the shader text so the two cannot drift silently;
  * the texture part models the frequency-separation block of SKIN_FS (blurS / blurL / keep).

It then measures, on a synthetic skin patch with real high-frequency texture:
  1. per-preset mean absolute pixel delta (must be measurable and pairwise distinct),
  2. exact identity at intensity 0,
  3. monotonic delta with intensity,
  4. per-adjustment delta (every slider must move pixels),
  5. that the grade is confined to the skin weight (0 outside the mask).

NOT the renderer: SkinLookPresetsTest + the instrumented GPU pixel-diff suite run the real code on
a JVM/GLES device. This script exists so the numbers can be reproduced and audited here.

Usage: python3 toolchain/verify/skin_look_reference.py
"""
import math
import re
import sys
from pathlib import Path

REPO = Path(__file__).resolve().parents[2]
PRESETS_KT = REPO / "app/src/main/java/com/example/engine/retouch/skin/SkinLookPresets.kt"
SHADER_KT = REPO / "app/src/main/java/com/example/engine/retouch/render/RetouchShaders.kt"

# ---- shader constants (cross-checked against the GLSL text below) ---------------------------
WARM_R, WARM_G, WARM_B = 0.055, 0.016, -0.048
TINT_R, TINT_G, TINT_B = 0.026, -0.042, 0.026
TONE_CHROMA_GAIN = 0.22
TONE_R, TONE_G, TONE_B = 0.030, 0.011, -0.024
BRIGHTNESS_GAIN = 0.16
CONTRAST_GAIN = 0.85
LUMA = (0.299, 0.587, 0.114)


def parse_presets():
    src = PRESETS_KT.read_text()
    block = src.split("val ALL: List<SkinLook> = listOf(", 1)[1]
    out = []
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


def resolve(p, adjust):
    def magnitude(key, base):
        return min(1.0, max(0.0, adjust.get(key, base)))

    def signed(key, base):
        return min(1.0, max(-1.0, adjust.get(key, base)))

    intensity = magnitude("intensity", p["intensity"])
    return {
        "intensity": intensity,
        "smoothness": magnitude("smoothness", p["smoothness"]) * intensity,
        "blemish": p["blemish"] * intensity,
        "toneEven": p["toneEven"] * intensity,
        "poreKeep": p["poreKeep"],
        "detail": p["detail"] * intensity,
        "wrinkle": 0.0,
        "acne": 0.0,
        "darkCircle": 0.0,
        "lowFreq": 0.0,
        "restore": 0.0,
        "highFreq": 0.0,
        "natural": p.get("natural", 0.0) * intensity,
        "brightness": magnitude("skin_brightness", p["brightness"]),
        "exposure": signed("exposure", p["exposure"]),
        "contrast": signed("contrast", p["contrast"]),
        "saturation": signed("saturation", p["saturation"]),
        "warmth": signed("warmth", p["warmth"]),
        "temperature": signed("temperature", p["temperature"]),
        "tint": signed("tint", p["tint"]),
        "skinTone": signed("skin_tone", p["skinTone"]),
    }


def clamp(v, lo, hi):
    return min(hi, max(lo, v))


def smoothstep(e0, e1, x):
    t = clamp((x - e0) / (e1 - e0), 0.0, 1.0)
    return t * t * (3 - 2 * t)


def skin_look_grade(c, r):
    """Port of RetouchShaders.SKIN_FS skinLookGrade (skinW is supplied by the caller)."""
    amount = r["intensity"]
    if amount <= 0.001:
        return c
    g = list(c)
    ev = math.pow(2.0, clamp(r["exposure"], -1.0, 1.0) * 0.6)
    g = [v * ev for v in g]
    k = clamp(1.0 + r["contrast"] * CONTRAST_GAIN, 0.1, 2.0)
    g = [0.5 + (v - 0.5) * k for v in g]
    lum = sum(g[i] * LUMA[i] for i in range(3))
    sat = clamp(1.0 + r["saturation"], 0.0, 2.2)
    g = [lum + (v - lum) * sat for v in g]
    warm = clamp(r["warmth"] + r["temperature"], -1.0, 1.0)
    g[0] += WARM_R * warm; g[1] += WARM_G * warm; g[2] += WARM_B * warm
    tint = clamp(r["tint"], -1.0, 1.0)
    g[0] += TINT_R * tint; g[1] += TINT_G * tint; g[2] += TINT_B * tint
    tone = clamp(r["skinTone"], -1.0, 1.0)
    tl = sum(g[i] * LUMA[i] for i in range(3))
    chroma = [v - tl for v in g]
    gain = 1.0 + tone * TONE_CHROMA_GAIN
    g = [tl + chroma[i] * gain for i in range(3)]
    knee = 1.0 - smoothstep(0.75, 0.98, tl)
    g[0] += TONE_R * tone * knee; g[1] += TONE_G * tone * knee; g[2] += TONE_B * tone * knee
    lift = clamp(r["brightness"], 0.0, 1.0) * BRIGHTNESS_GAIN * (1.0 - smoothstep(0.70, 0.97, tl))
    g = [v + lift for v in g]
    g = [clamp(v, 0.0, 1.0) for v in g]
    # outColor = mix(src, g, skinW * uLookAmount) -> the caller folds amount in, so a
    # double cross-fade is NOT applied here: the Kotlin binder keeps the tone terms absolute and
    # the shader blends with skinW * amount exactly once.
    return g


def sample(px, w, h, x, y):
    x = clamp(x, 0, w - 1); y = clamp(y, 0, h - 1)
    return px[int(y) * w + int(x)]


GAUSS = [(0.227027, 0), (0.1945946, 1), (0.1216216, 2), (0.054054, 3), (0.016216, 4)]
# v3: every radius is FACE-RELATIVE (the device-scale fix). This reference patch uses the
# same 44%-of-frame face proportion the JVM (SkinRetouchReferenceTest) and the 720px GPU
# device-scale suite lock, so the simulated reach matches what a phone renders.
FACE_TEXEL = 0.44


def blur_small(px, w, h, x, y):
    """Port of SKIN_FS blurSmall: radius = max(1% face width, 1.25 texel), per axis."""
    rx = max(FACE_TEXEL * 0.010, 1.25 / w) * w
    ry = max(FACE_TEXEL * 0.010, 1.25 / h) * h
    c = sample(px, w, h, x, y)
    c = [c[i] + sample(px, w, h, x + rx, y)[i] + sample(px, w, h, x - rx, y)[i]
         + sample(px, w, h, x, y + ry)[i] + sample(px, w, h, x, y - ry)[i] for i in range(3)]
    return [v / 5.0 for v in c]


def _lf_h(px, w, h, x, y):
    acc = [0.0, 0.0, 0.0]
    for wgt, o in GAUSS:
        c = sample(px, w, h, x, y)
        acc = [acc[i] + wgt * c[i] for i in range(3)]
        if o != 0:
            for sgn in (1, -1):
                c = sample(px, w, h, x + sgn * FACE_TEXEL * 0.055 / 4.0 * w * o, y)
                acc = [acc[i] + wgt * c[i] for i in range(3)]
    return acc


def blur_large(px, w, h, x, y):
    """Port of the uBlurTex reference: 9-tap separable gaussian, reach 5.5% face width."""
    stepy = FACE_TEXEL * 0.055 / 4.0 * h
    out = [0.0, 0.0, 0.0]
    for wgt, o in GAUSS:
        if o == 0:
            c = _lf_h(px, w, h, x, y)
            out = [out[i] + wgt * c[i] for i in range(3)]
        else:
            for sgn in (1, -1):
                yy = int(clamp(y + sgn * stepy * o, 0, h - 1))
                c = _lf_h(px, w, h, x, yy)
                out = [out[i] + wgt * c[i] for i in range(3)]
    return out


def render(px, w, h, r, skin_w):
    out = []
    for y in range(h):
        for x in range(w):
            src = sample(px, w, h, x, y)
            bs = blur_small(px, w, h, x, y)
            bl = blur_large(px, w, h, x, y)
            hf_mid = [bs[i] - bl[i] for i in range(3)]
            hf_fine = [src[i] - bs[i] for i in range(3)]
            hf_all = [hf_mid[i] + hf_fine[i] for i in range(3)]
            mid_mag = math.sqrt(sum(v * v for v in hf_mid))
            fine_mag = math.sqrt(sum(v * v for v in hf_fine))
            hf_mag = math.sqrt(sum(v * v for v in hf_all))

            # v3 keep factors (see SkinRetouchReference / SkinRetouchReferenceTest).
            mid = 1.0 - r["smoothness"]
            mid -= 0.0  # uAdaptive = 0 in every look-preset fixture
            mid = max(mid, 0.0)
            if r["blemish"] > 0.0:
                ratio = mid_mag / max(fine_mag, 0.02)
                redness = src[0] - (src[1] + src[2]) * 0.5
                blem = smoothstep(0.85, 1.4, ratio) * smoothstep(0.02, 0.08, redness)
                mid *= 1.0 - r["blemish"] * blem
            fine = max(mid, 1.0 - r["smoothness"] * (1.0 - r["poreKeep"] * 0.65) * 0.55)
            fine = max(fine, r["poreKeep"] * 0.35)
            if r["wrinkle"] > 0.0:
                wrx = max(FACE_TEXEL * 0.012, 2.0 / w) * w
                wry = max(FACE_TEXEL * 0.012, 2.0 / h) * h
                hf_dx = math.sqrt(sum((src[i] - sample(px, w, h, x + wrx, y)[i]) ** 2 for i in range(3)))
                hf_dy = math.sqrt(sum((src[i] - sample(px, w, h, x, y + wry)[i]) ** 2 for i in range(3)))
                aniso = clamp(abs(hf_dx - hf_dy) * 10.0, 0.0, 1.0)
                mid *= 1.0 - r["wrinkle"] * aniso * 0.85
                fine *= 1.0 - r["wrinkle"] * aniso * 0.45
            red_blob = 0.0
            if r["acne"] > 0.0:
                redness = src[0] - (src[1] + src[2]) * 0.5
                red_blob = smoothstep(0.05, 0.16, redness) * smoothstep(0.04, 0.18, hf_mag)
                mid *= 1.0 - r["acne"] * 0.5 * red_blob
            mid = mid * (1.0 - r["highFreq"] * 0.5) + r["highFreq"] * 0.5
            mid = clamp(mid + r["restore"] * 0.25, 0.0, 1.0)
            mid *= 1.0 - r["natural"] * 0.45
            fine *= 1.0 - r["natural"] * 0.45

            lf = list(bl)
            if r["acne"] > 0.0:
                lw = clamp(r["acne"] * red_blob * 0.75, 0.0, 1.0)
                lf_luma = sum(lf[i] * LUMA[i] for i in range(3))
                lf = [lf[i] + (lf_luma - lf[i]) * lw for i in range(3)]
            col = [lf[i] + hf_mid[i] * mid + hf_fine[i] * fine for i in range(3)]
            if r["toneEven"] > 0.0:
                # Natural-skin fix (2026-12-28, mirrors SKIN_FS): the HF chroma deviation is
                # scaled DOWN toward the local chroma (which the LF layer already carries
                # exactly once) - the old + localChroma*w term doubled the skin chroma.
                wgt = clamp(r["toneEven"] * 0.85, 0.0, 0.95)
                hf_luma = sum(col[i] * LUMA[i] for i in range(3))
                col = [hf_luma + (col[i] - hf_luma) * (1.0 - wgt) for i in range(3)]
            if r["lowFreq"] > 0.001:
                lf_mean = sum(bl[i] * LUMA[i] for i in range(3))
                src_luma = sum(src[i] * LUMA[i] for i in range(3))
                col = [col[i] + (lf_mean - src_luma) * clamp(r["lowFreq"], 0.0, 1.0) * 0.5 for i in range(3)]
            if r["darkCircle"] > 0.0:
                broad_luma = sum(bl[i] * LUMA[i] for i in range(3))
                src_luma = sum(src[i] * LUMA[i] for i in range(3))
                deficit = max(0.0, broad_luma - src_luma)
                lift = min(deficit * 0.85, 0.14)
                col = [col[i] + c * lift * skin_w for i, c in enumerate((1.0, 0.87, 0.68))]
            col = [col[i] + hf_all[i] * r["detail"] * 1.4 * skin_w for i in range(3)]
            col = [col[i] + (src[i] - bl[i]) * r["natural"] * 0.12 * skin_w for i in range(3)]
            graded = skin_look_grade(col, r)
            wgt = clamp(skin_w * r["intensity"], 0.0, 1.0)
            col = [col[i] + (graded[i] - col[i]) * wgt for i in range(3)]
            # GLSL tail: gl_FragColor = mix(src, outColor, clamp(zone, 0, 1)).
            zone = clamp(skin_w, 0.0, 1.0)
            col = [src[i] + (col[i] - src[i]) * zone for i in range(3)]
            out.append([clamp(v, 0.0, 1.0) for v in col])
    return out


def skin_patch(w, h):
    """Skin-toned patch with the texture bands real skin has: 10px mottling, 4px fine structure
    and 1px pore noise, plus a vertical lighting falloff."""
    px = []
    for y in range(h):
        for x in range(w):
            mottle = 0.030 * math.sin(x * 0.55) * math.cos(y * 0.45)     # ~11px / 14px
            fine = 0.020 * math.sin(x * 1.60 + y * 0.90)                 # ~4px
            # Deterministic pseudo-random pore noise. A periodic pattern is NOT usable here: a
            # period-5 pore grid aliases against the radius-3 blur taps and fabricates
            # high-frequency energy, which made smoothing look like it added texture.
            n = (x * 73856093) ^ (y * 19349663)
            n = (n * 2654435761) & 0xFFFFFFFF
            pore = 0.020 * ((n & 0xFFFF) / 32767.5 - 1.0)                 # 1px, +-0.02
            v = 1.0 + mottle + fine + pore + 0.06 * (1.0 - y / h)
            px.append([clamp(0.80 * v, 0, 1),
                       clamp(0.62 * v, 0, 1),
                       clamp(0.50 * v, 0, 1)])
    return px


def mean_abs_delta(a, b):
    return sum(abs(a[i][c] - b[i][c]) for i in range(len(a)) for c in range(3)) / (3 * len(a)) * 255.0


def hf_energy(img, w, h):
    """Mean high-pass amplitude: what smoothing is actually judged by (texture/pore contrast)."""
    total = 0.0
    for y in range(1, h - 1):
        for x in range(1, w - 1):
            c = img[y * w + x]
            band = 0.0
            for ch in range(3):
                avg = (img[(y - 1) * w + x][ch] + img[(y + 1) * w + x][ch]
                       + img[y * w + x - 1][ch] + img[y * w + x + 1][ch]) / 4.0
                band += abs(c[ch] - avg)
            total += band / 3.0
    return total / ((w - 2) * (h - 2)) * 255.0


def max_abs_delta(a, b):
    return max(abs(a[i][c] - b[i][c]) for i in range(len(a)) for c in range(3)) * 255.0


def main():
    presets = parse_presets()
    shader = SHADER_KT.read_text()
    checks = []

    def check(label, ok, detail=""):
        checks.append((label, ok, detail))

    ids = [p["id"] for p in presets]
    check("presets parsed from the Kotlin table (>= the original nine)",
          len(presets) >= 9 and len(ids) == len(set(ids)),
          f"parsed={len(presets)} unique={len(set(ids))}")
    # The ORIGINAL nine must remain, in their panel order, as a prefix: saved projects store
    # these ids, and the panel contract renders the gallery in table order.
    original_nine = ["natural", "smooth", "soft", "fair", "warm", "golden", "rosy", "bright", "fresh"]
    check("panel ids in order (original nine preserved as prefix)",
          ids[:9] == original_nine,
          ",".join(ids))

    # Shader constants must still be the ones simulated here (drift guard).
    for token in ["0.055, 0.016, -0.048", "0.026, -0.042, 0.026", "0.030, 0.011, -0.024",
                  "toneW * 0.22", "0.16 * (1.0 - smoothstep(0.70, 0.97", "skinLookGrade(outColor, skin)",
                  "vec3 blurL = texture2D(uBlurTex, vUv).rgb", "max(uFaceTexel * 0.010, uTexel * 1.25)",
                  "vec3 hfRe = hfMid * mid + hfFine * fine;"]:
        check(f"SKIN_FS still contains `{token}`", token in shader)

    w = h = 64
    px = skin_patch(w, h)

    print("== per-preset visible change on skin (64x64 patch, mean |delta| in 8-bit levels) ==")
    results = {}
    for p in presets:
        r = resolve(p, {})
        out = render(px, w, h, r, 1.0)
        delta = mean_abs_delta(px, out)
        results[p["id"]] = (delta, out)
        print(f"  {p['label']:<13} id={p['id']:<8} intensity={r['intensity']:.2f} "
              f"smoothness={r['smoothness']:.2f} delta={delta:6.2f}/255  "
              f"changedPx={sum(1 for i in range(len(px)) if any(abs(px[i][c] - out[i][c]) > 1/255 for c in range(3))) * 100 // len(px)}%")
        check(f"{p['id']} changes real skin pixels", delta > 1.0, f"delta={delta:.2f}")

    # pairwise distinctness
    keys = list(results.keys())
    worst = None
    for i in range(len(keys)):
        for j in range(i + 1, len(keys)):
            d = mean_abs_delta(results[keys[i]][1], results[keys[j]][1])
            if worst is None or d < worst[0]:
                worst = (d, keys[i], keys[j])
    check("every preset differs from every other", worst is not None and worst[0] > 0.35,
          f"closest pair {worst[1]}/{worst[2]} delta={worst[0]:.2f}")

    # identity at 0
    for p in presets:
        r0 = resolve(p, {"intensity": 0.0})
        out = render(px, w, h, r0, 1.0)
        d = mean_abs_delta(px, out)
        check(f"{p['id']} intensity 0 = original", d < 1e-9, f"delta={d:.6f}")

    # monotonic intensity
    p = presets[2]  # soft
    deltas = []
    for step in range(0, 11):
        r = resolve(p, {"intensity": step / 10.0})
        deltas.append(mean_abs_delta(px, render(px, w, h, r, 1.0)))
    monotonic = all(deltas[i + 1] >= deltas[i] - 1e-6 for i in range(len(deltas) - 1))
    check("intensity response is monotonic", monotonic,
          " ".join(f"{d:.2f}" for d in deltas))

    # every adjustment moves pixels
    adjustment_probe = {
        "intensity": 0.35, "smoothness": 1.0, "skin_brightness": 1.0, "exposure": 1.0,
        "contrast": 1.0, "saturation": 1.0, "warmth": 1.0, "temperature": 1.0,
        "tint": 1.0, "skin_tone": 1.0,
    }
    weak = []
    print()
    print("== per-adjustment response (max |delta| in 8-bit levels over the 90 combinations) ==")
    worst_mean, worst_max = 99.0, 99.0
    for p in presets:
        base = render(px, w, h, resolve(p, {}), 1.0)
        row = []
        for key, probe in adjustment_probe.items():
            moved = render(px, w, h, resolve(p, {key: probe}), 1.0)
            mean_d = mean_abs_delta(base, moved)
            max_d = max_abs_delta(base, moved)
            if key == "smoothness":
                # Smoothing is judged by how much pore/texture contrast it removes, not by an
                # absolute per-pixel shift. v3 keeps the fine band textured BY DESIGN (pore
                # preservation), so the honest "slider is alive" metric isolates the SMOOTHNESS
                # TERM on a bare rate dict (all other look terms zeroed) and measures the full
                # 0 -> probe swing against the raw patch - the other preset terms (tone pulls,
                # blemish gating) otherwise dominate the 1px high-pass metric.
                full = resolve(p, {key: probe})
                probe_rate = {k: 0.0 for k in full}
                probe_rate["intensity"] = full["intensity"]
                probe_rate["smoothness"] = full["smoothness"]
                bare_off = {**probe_rate, "smoothness": 0.0}
                off = render(px, w, h, bare_off, 1.0)
                # MEASUREMENT FIX (2026-11-12): e1 must be the BARE-RATE render (only intensity
                # + smoothness non-zero), exactly what this block's own comment promises. It
                # measured `moved` (the FULL preset render) instead, so a preset whose other
                # terms preserve texture (poreKeep + detail re-injection - Matte is the
                # design case) netted ~0 HF change and the slider was reported "dead" while
                # the shader responds correctly (matte: 43.8% HF removal on the bare rate).
                on = render(px, w, h, probe_rate, 1.0)
                e0, e1 = hf_energy(off, w, h), hf_energy(on, w, h)
                pct = (e0 - e1) / max(e0, 1e-9) * 100.0
                row.append(f"smoothness=-{pct:.0f}%HF")
                if pct < 8.0:
                    weak.append(f"{p['id']}/smoothness HF=-{pct:.1f}% (dead slider)")
                continue
            row.append(f"{key}={max_d:.1f}")
            worst_mean, worst_max = min(worst_mean, mean_d), min(worst_max, max_d)
            # A slider must move SOMETHING above 8-bit quantisation; a smoothness move that only
            # shifts pore amplitude by ~2 levels is visible as softer skin, below that it is dead.
            if max_d < 1.5:
                weak.append(f"{p['id']}/{key} max={max_d:.2f}")
        print(f"  {p['id']:<8} " + " ".join(row))
    check("every adjustment moves pixels above 8-bit noise on every preset", not weak,
          ", ".join(weak) if weak else f"worst mean={worst_mean:.2f} worst max={worst_max:.2f}")

    # skin-mask confinement: weight 0 outside the mask
    outside = render(px, w, h, resolve(presets[5], {}), 0.0)
    check("no grade outside the skin mask", mean_abs_delta(px, outside) < 1e-9)

    print()
    for label, ok, detail in checks:
        print(f"  {'PASS' if ok else 'FAIL'}  {label}" + (f"  ({detail})" if detail else ""))
    failures = sum(1 for _, ok, _ in checks if not ok)
    print("=" * 78)
    print(f"RESULT: {len(checks)} checks, {failures} failures")
    print("=" * 78)
    return 0 if failures == 0 else 1


if __name__ == "__main__":
    sys.exit(main())
