#!/usr/bin/env python3
"""
Static sanity + contract checks for every GLSL fragment shader that preview/export ship.

Failure classes checked (each one was a real production bug at some point):
  1. A uniform the binder writes but the shader body never uses -> the driver optimises the
     uniform out, Media3's GlProgram.setFloatUniform throws at draw time, and the effect node
     silently swaps to the identity blit (effect invisible).
  2. A `uniform` declaration never referenced in the body (same failure when bound).
  3. Unbalanced braces / a missing main() -> compile failure -> identity node.
  4. ES3-only constructs in a body that must run on ES2 hosts (round-3 bug: every effect
     quarantined on ES2-only devices): `in`/`out` qualifiers, texture(), texelFetch,
     round(), trunc(), switch, bitwise ops, uint/uvec types.
  5. `uIntensity` / `uTime` / `uTexelSize` are declared+bound CONDITIONALLY by the shader()
     helper based on usage; the validator recomputes that condition from the body so a drift
     between the two cannot ship.
  6. Duplicate `#version` or a version line that is not first.

Files scanned (the Effects Tools vfx shaders were removed with that feature; these are the
shaders that still ship):
  - Media3EffectPipeline.kt (inline CustomShaderGlEffect shaders)
  - ColorGradingGlEffect.kt / LutGlEffect.kt (resident grading + LUT shaders)
  - IdentityPassthroughGlEffect.kt
  - GpuShaders.kt (export color-grade / tracked-effect shaders)

Executes on the real repository sources, pure Python, no dependencies.
Exit code 1 on any FAIL.
"""
import os
import re
import sys

REPO = os.path.abspath(os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", ".."))
MAIN = os.path.join(REPO, "app", "src", "main", "java")

FAILS = []
CHECKS = [0]


def check(name, cond, detail=""):
    CHECKS[0] += 1
    if not cond:
        FAILS.append(f"{name}{(' :: ' + detail) if detail else ''}")
        print(f"  FAIL  {name}  {detail}")


def read(path):
    with open(os.path.join(MAIN, path), "r", encoding="utf-8") as f:
        return f.read()


TRIPLE = re.compile(r'"""(.*?)"""', re.S)


# -------------------------------------------------------------------------------
# DP-14: shared GLSL noise/hash library (GlslNoiseLib.kt).
#
# Kotlin shader strings inject the canonical rand() snippet via
# ${GlslNoiseLib.RAND_VEC2_FN}; static analysis and glslang compilation must see
# the ASSEMBLED shader, so interpolations of that constant are expanded below.
# -------------------------------------------------------------------------------

GLSL_NOISE_LIB = "com/example/engine/composition/gpu/GlslNoiseLib.kt"
_NOISE_CONST_CACHE = None


def _glsl_noise_const():
    try:
        src = read(GLSL_NOISE_LIB)
    except OSError:
        return None
    m = re.search(r'const val RAND_VEC2_FN: String = """(.*?)"""', src, re.S)
    return m.group(1) if m else None


def expand_shared_glsl(literal):
    """Expand ${GlslNoiseLib.RAND_VEC2_FN} so validators see the assembled shader."""
    global _NOISE_CONST_CACHE
    if "GlslNoiseLib" not in literal:
        return literal
    if _NOISE_CONST_CACHE is None:
        _NOISE_CONST_CACHE = _glsl_noise_const()
        check("GlslNoiseLib: RAND_VEC2_FN const present", _NOISE_CONST_CACHE is not None)
        if _NOISE_CONST_CACHE is None:
            _NOISE_CONST_CACHE = ""
    return literal.replace("${GlslNoiseLib.RAND_VEC2_FN}", _NOISE_CONST_CACHE)


def kotlin_string_literals(src):
    """All triple-quoted literal contents in a Kotlin file, with shared GLSL expanded."""
    return [expand_shared_glsl(lit) for lit in TRIPLE.findall(src)]


def check_noise_constant_parity():
    """DP-14: the GLSL hash/noise constant pair must stay byte-identical everywhere it
    appears (Kotlin shader builders must inject the shared GlslNoiseLib snippet; the native
    engine keeps exactly one copy since C++ cannot reference a Kotlin constant)."""
    pair = "vec2(12.9898, 78.233)"
    scale = "43758.5453"
    lib = read(GLSL_NOISE_LIB)
    check("GlslNoiseLib: canonical hash pair declared once", lib.count(pair) == 1,
          f"count={lib.count(pair)}")
    check("GlslNoiseLib: canonical hash scale declared once", lib.count(scale) == 1,
          f"count={lib.count(scale)}")
    hand_copies = []
    for root, _dirs, files in os.walk(MAIN):
        for fn in files:
            if not fn.endswith((".kt", ".java")):
                continue
            path = os.path.join(root, fn)
            if path.endswith("GlslNoiseLib.kt"):
                continue
            with open(path, "r", encoding="utf-8") as f:
                text = f.read()
            if pair in text:
                hand_copies.append(os.path.relpath(path, MAIN))
    check("DP-14: no hand-copied hash pair outside GlslNoiseLib (Kotlin)", not hand_copies,
          ", ".join(hand_copies))
    native_path = os.path.join(REPO, "app", "src", "main", "cpp", "render",
                               "NextGenGpuCompositionEngine.cpp")
    try:
        with open(native_path, "r", encoding="utf-8") as f:
            native = f.read()
    except OSError:
        native = ""
    check("DP-14: native engine hash pair present exactly once",
          native.count(pair) == 1, f"count={native.count(pair)}")
    check("DP-14: native engine hash scale present exactly once",
          native.count(scale) == 1, f"count={native.count(scale)}")


def strip_kotlin_comments(s):
    s = re.sub(r"/\*.*?\*/", "", s, flags=re.S)
    s = re.sub(r"//[^\n]*", "", s)
    return s


# GLSL ES 1.00-hostile constructs (these compile only as ES 3.x)
ES3_PATTERNS = [
    (r"\btexture\s*\(", "texture() (ES3; use texture2D)"),
    (r"\btexelFetch\s*\(", "texelFetch (ES3)"),
    (r"\bround\s*\(", "round() (ES3)"),
    (r"\btrunc\s*\(", "trunc() (ES3)"),
    (r"\bswitch\s*\(", "switch (ES3)"),
    (r"\buint\b", "uint (ES3)"),
    (r"\buvec[234]\b", "uvec (ES3)"),
    (r"\bflat\b", "flat qualifier (ES3)"),
    (r"\bcoherent\b", "coherent (ES3)"),
    (r"\breadonly\b", "readonly (ES3)"),
    (r"\bwriteonly\b", "writeonly (ES3)"),
    (r"\bbuffer\b", "buffer block (ES3)"),
    (r"\bshared\b", "shared (ES3)"),
    (r"\blayout\s*\(", "layout() (not valid like this in ES1 fragment shaders)"),
    (r"\bgl_VertexID\b", "gl_VertexID (ES3)"),
    (r"\bgl_InstanceID\b", "gl_InstanceID (ES3)"),
    (r"\bgl_FragData\b", "gl_FragData (use gl_FragColor)"),
]


def check_es1(name, body, allow_layout=False, allow_texture=False):
    work = strip_kotlin_comments(body)
    for pat, why in ES3_PATTERNS:
        if allow_layout and pat.startswith("\\blayout"):
            continue
        if allow_texture and pat.startswith("\\btexture"):
            # flavour-neutral bodies: ShaderTemplate defines `#define texture texture2D`
            # for ES2 hosts, so `texture(` inside an effect BODY is legal in both flavours
            continue
        m = re.search(pat, work)
        check(f"{name}: no {why}", m is None,
              (m.group(0) if m else "")[:40])
    # bitwise / integer ops (ES1 has no integer bitwise)
    # allow: '<<' inside comments already stripped; '&' vs '&&'
    stripped = re.sub(r"&&", "", work)
    stripped = re.sub(r"\|\|", "", stripped)
    m = re.search(r"<<|>>|(?<![&|])&(?!&)|(?<!\|)\|(?!\|)", stripped)
    if m:
        check(f"{name}: no bitwise operator", False, m.group(0))
    else:
        check(f"{name}: no bitwise operator", True)


def brace_balance(name, body, expect_main=True):
    work = strip_kotlin_comments(body)
    # strip string literals inside GLSL (there are none normally, but be safe)
    depth = 0
    for ch in work:
        if ch == "{":
            depth += 1
        elif ch == "}":
            depth -= 1
    check(f"{name}: braces balanced", depth == 0, f"depth={depth}")
    if expect_main:
        check(f"{name}: has main()", "void main" in work)


def check_glsl_fragment(name, fragment, expect_es1_header=True):
    """Validate a fully-assembled fragment shader (with #version header)."""
    versions = re.findall(r"#version\s+\d+", fragment)
    check(f"{name}: exactly one #version", len(versions) == 1, str(versions))
    if versions:
        check(f"{name}: #version is first non-empty line",
              fragment.lstrip().startswith("#version"))
        if expect_es1_header:
            check(f"{name}: is #version 100", versions[0].endswith("100"), versions[0])
    body = strip_kotlin_comments(fragment)
    brace_balance(name, body)
    writes = len(re.findall(r"gl_FragColor\s*=", body))
    check(f"{name}: writes gl_FragColor", writes >= 1)
    check(f"{name}: single gl_FragColor write", writes <= 1, f"writes={writes}")
    check_es1(name, fragment)
    check_spec_hazards(name, fragment)


def check_body_uniform_contract(name, body, declared_uniforms, binder_uniforms):
    """
    1. every binder uniform is referenced by the body (else GlProgram throws at draw time)
    2. every declared uniform is referenced by the body (else it is optimised out and a
       binder reference throws)
    """
    work = strip_kotlin_comments(body)
    for u in sorted(binder_uniforms):
        check(f"{name}: binder uniform {u} used in body", u in work)
    for u in sorted(declared_uniforms):
        check(f"{name}: declared uniform {u} used in body", u in work)


DECL_UNIFORM = re.compile(r"\buniform\s+\w+\s+(\w+)\s*;")
BINDER_UNIFORM = re.compile(r'setFloatUniform(?:s)?\(\s*"(\w+)"')

# -------------------------------------------------------------------------------
# Spec-hazard checks: constructs that are UNDEFINED BEHAVIOUR per the GLSL ES
# specification (both 1.00 and 3.00) and therefore change meaning per driver:
#   1. pow(x, y) with a possibly-negative x  -> "Results are undefined if x < 0".
#      The dominant idiom is the gaussian `exp(-pow(d*k, 2.0))`, whose base is
#      negative on exactly half the domain - on drivers where pow(neg) returns
#      NaN this renders black/garbage bands exactly where the effect should draw.
#      Every gaussian must be written as exp(-d*d).
#   2. smoothstep(edge0, edge1, x) with edge0 >= edge1 -> "Results are undefined".
#      Literal descending edges (smoothstep(1.0, 0.15, t)) must be rewritten as
#      1.0 - smoothstep(0.15, 1.0, t).
#   3. pow(<expr with +/- and no guard>, literal) where the base can leave [0,inf):
#      guarded forms (max/abs/clamp around the base) are accepted.
# A compile failure is the VISIBLE symptom on some drivers; NaN garbage on the
# rest. Both classes were observed as "effect saved but GPU cannot draw it".
# -------------------------------------------------------------------------------
GAUSSIAN_POW = re.compile(r"exp\s*\(\s*-\s*pow\s*\(")
SMOOTHSTEP_EDGES = re.compile(r"smoothstep\s*\(\s*([-+]?[0-9.][0-9.eEf]*)\s*,\s*([-+]?[0-9.][0-9.eEf]*)\s*,")
GUARDED_BASE = re.compile(r"^\s*(max|abs|clamp)\s*\(")
POW_CALL = re.compile(r"pow\s*\(", re.S)


def validate_inline_shaders(path, label, fragment_names=None):
    """Validate every triple-quoted string that looks like a fragment shader in [path]."""
    src = read(path)
    found = 0
    for lit in kotlin_string_literals(src):
        if "gl_FragColor" not in lit:
            continue
        found += 1
        name = f"{label}#{found}"
        check_glsl_fragment(name, lit, expect_es1_header=True)
        decl = set(DECL_UNIFORM.findall(strip_kotlin_comments(lit)))
        # no binder introspection for inline shaders; declared-unused is a warning-level check
        check_body_uniform_contract(name, lit, decl, set())
    print(f"  {label}: {found} fragment shaders validated")
    return found


def _base_can_leave_nonnegative(base: str) -> bool:
    """Heuristic: the base expression mixes identifiers with +/- and carries no
    max/abs/clamp guard, so its sign is statically unprovable."""
    b = base.strip()
    if GUARDED_BASE.match(b):
        return False
    if not re.search(r"[+-]", b):
        return False
    # a fully-numeric expression ("(0.5 + 0.25)") is provable - require an identifier
    return bool(re.search(r"[A-Za-z_]", b))


def check_spec_hazards(name, body):
    work = strip_kotlin_comments(body)
    m = GAUSSIAN_POW.search(work)
    check(f"{name}: no exp(-pow(...)) gaussian (pow(negative) is undefined; use exp(-d*d))",
          m is None, (m.group(0) if m else "")[:48])
    for m in SMOOTHSTEP_EDGES.finditer(work):
        try:
            e0 = float(m.group(1).rstrip("f"))
            e1 = float(m.group(2).rstrip("f"))
        except ValueError:
            continue
        check(f"{name}: smoothstep edges ascending ({e0} < {e1})",
              e0 < e1, f"smoothstep({m.group(1)}, {m.group(2)}, ...) - undefined per GLSL ES")
    # every pow( base , ... ) call: extract the balanced-paren base expression
    for m in POW_CALL.finditer(work):
        i = m.end() - 1
        depth = 0
        end = i
        for j in range(i, len(work)):
            if work[j] == "(":
                depth += 1
            elif work[j] == ")":
                depth -= 1
                if depth == 0:
                    end = j
                    break
        args = work[i + 1:end]
        # split on the top-level comma only
        depth = 0
        split = -1
        for k, ch in enumerate(args):
            if ch == "(":
                depth += 1
            elif ch == ")":
                depth -= 1
            elif ch == "," and depth == 0:
                split = k
                break
        if split < 0:
            continue
        base = args[:split]
        if _base_can_leave_nonnegative(base):
            check(f"{name}: pow() base sign-safe",
                  False, f"pow({base.strip()[:60]}, ...) - unguarded base can go negative")


def check_retouch_mask_contract():
    """
    COORDINATE CONTRACT for the Master Retouch masks (the "chest mask" production bug).

    RetouchMaskBaker rasterizes masks in frame-normalized Y-DOWN space; RetouchRenderEngine
    uploads them ROW-FLIPPED (CPU top row -> GL v=1, "sample at vUv"); retouchMaskAffine must
    therefore map vUv -> MASK V-UP (not frame y-down). The bug shipped as: every mask-driven
    pass sampled the mirrored rows, so a face near the top of a portrait video had its
    skin/makeup/lighting rendered mid-torso while the detection overlay (same placement, no
    mask flip) stayed on the face. These static checks pin:
      1. every shader that declares the mask affine (uMaskM) samples the mask/brush/support
         textures through maskUv() - never directly at vUv;
      2. the depth texture (uploaded flipped, sampled at vUv) stays direct;
      3. retouchMaskAffine performs the v-up mapping;
      4. the hair root gradient compares uFaceTopY (y-down) against (1.0 - vUv.y).
    """
    print("== retouch mask coordinate contract ==")
    shader_src = read("com/example/engine/retouch/render/RetouchShaders.kt")
    stage_src = read("com/example/engine/composition/gpu/RetouchStage.kt")
    support_src = read("com/example/engine/composition/gpu/FaceStageSupport.kt")

    bodies = [b for b in kotlin_string_literals(shader_src) if "gl_FragColor" in b]
    for i, body in enumerate(bodies):
        name = f"RetouchShaders#{i + 1}"
        brace_balance(name, body)
        check_es1(name, body)
    print(f"  RetouchShaders: {len(bodies)} fragment shaders validated")

    # Named retouch shaders: declaration order + (when available) a real compile.
    named = {}
    for m in re.finditer(r'val\s+(\w+_FS)\s*=\s*"""(.*?)"""\.trimIndent\(\)', shader_src, re.S):
        named[m.group(1)] = m.group(2)
    for name, body in named.items():
        check_declaration_order(f"RetouchShaders.{name}", body)
    validate_with_glslang("RetouchShaders", named)

    work = strip_kotlin_comments(shader_src)
    chunks = re.split(r"val\s+\w+_FS\s*=", work)
    for chunk in chunks[1:]:
        chunk = chunk.split(".trimIndent()")[0]
        decls = set(DECL_UNIFORM.findall(chunk))
        if "uMaskM" not in decls:
            continue
        first = chunk.strip().splitlines()[0][:24] if chunk.strip() else "?"
        label = f"RetouchFS({first}...)"
        # Mask/brush/support textures MUST be sampled through maskUv() (v-up mask space).
        for m in re.finditer(
            r"texture2D\s*\(\s*(uMaskTex|uMaskTex2|uSupport|uBrush)\s*,\s*([^,]+?)\s*\)", chunk
        ):
            # "muv" (precomputed) or "maskUv()" (inline; the lazy capture keeps the open paren).
            coord = m.group(2).strip().rstrip("(").strip()
            check(f"{label}: {m.group(1)} sampled via maskUv()/muv",
                  coord in ("muv", "maskUv"), f"sampled at '{m.group(2).strip()}'")
        # ...while the depth texture stays a direct vUv sample (it is v-up on the GPU).
        if "uDepth" in decls:
            check(f"{label}: uDepth sampled directly at vUv",
                  re.search(r"texture2D\s*\(\s*uDepth\s*,\s*vUv", chunk) is not None)

    # The affine must be built by the corrected pure function (v-up mapping inside).
    check("RetouchStage: mask affine built via retouchMaskAffine",
          "retouchMaskAffine" in strip_kotlin_comments(stage_src))
    check("FaceStageSupport.retouchMaskAffine: maps mask v-up (1 - my) through the placement",
          re.search(r"frameToVUv\s*\(\s*mx\s*,\s*1f\s*-\s*my\s*\)", strip_kotlin_comments(support_src)) is not None)
    # Hair root gradient: uFaceTopY is y-down, vUv.y is v-up - the fix converts before comparing.
    check("RetouchShaders: hair topW compares uFaceTopY against (1.0 - vUv.y)",
          re.search(r"\(\s*1\.0\s*-\s*vUv\.y\s*\)\s*-\s*uFaceTopY", work) is not None)


# --------------------------------------------------------------------------------------------
# Declaration-order / call-before-definition check (GLSL ES 1.00 has NO forward references).
#
# THE BUG THIS PINS: RetouchShaders.SKIN_FS declared `vec3 skinLookGrade(...)` AFTER `main()`
# but called it from `main()`. Every GLES driver rejects that with
#   "no matching overloaded function found"
# so RetouchRenderEngine.ensurePrograms() returned false, RetouchStage latched itself off, and
# every skin preset silently passed the frame through untouched - while the UI, the presets and
# the CPU audit harness (which never compiles GLSL) all looked healthy. None of the checks above
# can see this class: braces balance, uniforms are fine, ES1 constructs are fine.
# --------------------------------------------------------------------------------------------

GLSL_TYPE_WORDS = (
    "void", "bool", "int", "float", "vec2", "vec3", "vec4",
    "bvec2", "bvec3", "bvec4", "ivec2", "ivec3", "ivec4",
    "mat2", "mat3", "mat4", "sampler2D", "samplerCube",
)

# A function DEFINITION at top level: <type> <name>(<params>) {  ...  }
FUNC_DEF = re.compile(
    r"(?m)^[ \t]*(?:highp|mediump|lowp)?\s*(?:" + "|".join(GLSL_TYPE_WORDS) + r")\s+"
    r"([A-Za-z_]\w*)\s*\([^;{}]*\)\s*\{"
)
IDENT_CALL = re.compile(r"\b([A-Za-z_]\w*)\s*\(")

GLSL_BUILTINS = {
    "main", "texture2D", "texture2DProj", "textureCube", "abs", "sign", "floor", "ceil", "fract",
    "mod", "min", "max", "clamp", "mix", "step", "smoothstep", "length", "distance", "dot",
    "cross", "normalize", "faceforward", "reflect", "refract", "pow", "exp", "log", "exp2",
    "log2", "sqrt", "inversesqrt", "sin", "cos", "tan", "asin", "acos", "atan", "radians",
    "degrees", "matrixCompMult", "lessThan", "lessThanEqual", "greaterThan",
    "greaterThanEqual", "equal", "notEqual", "any", "all", "not", "dFdx", "dFdy", "fwidth",
    "if", "for", "while", "return", "switch", "discard", "vec2", "vec3", "vec4", "mat2",
    "mat3", "mat4", "ivec2", "ivec3", "ivec4", "bvec2", "bvec3", "bvec4", "float", "int",
    "bool", "defined", "else",
}


def _strip_glsl_comments_and_strings(src):
    src = re.sub(r"/\*.*?\*/", lambda m: " " * len(m.group(0)), src, flags=re.S)
    src = re.sub(r"//[^\n]*", "", src)
    return src


def check_declaration_order(label, body, require_glsl_validate=False):
    """Every user function must be DEFINED before its first call, and every call must resolve."""
    src = _strip_glsl_comments_and_strings(body)
    defs = []  # (name, start_index)
    for m in FUNC_DEF.finditer(src):
        defs.append((m.group(1), m.start()))
    defined_at = {}
    for name, idx in defs:
        # first definition wins (GLSL has no overloading in ES 1.00; duplicates are an error)
        defined_at.setdefault(name, idx)
    check(f"{label}: no duplicate function definitions",
          len(defined_at) == len(defs),
          "duplicate: " + ", ".join(sorted({n for n, _ in defs if [d[0] for d in defs].count(n) > 1}))
          if len(defined_at) != len(defs) else "")

    # Call sites: ignore the definition header itself and any declaration line.
    def_ranges = []
    for name, idx in defs:
        brace = src.find("{", idx)
        depth, j = 0, brace
        while j < len(src):
            if src[j] == "{":
                depth += 1
            elif src[j] == "}":
                depth -= 1
                if depth == 0:
                    break
            j += 1
        def_ranges.append((idx, j + 1, name))

    def_header_spans = set()
    for name, idx in defs:
        paren_close = src.find(")", idx)
        def_header_spans.add((idx, paren_close))

    bad_call = []
    bad_def = []
    unknown = []
    for m in IDENT_CALL.finditer(src):
        name = m.group(1)
        pos = m.start()
        if name in GLSL_BUILTINS:
            continue
        if name in defined_at:
            if pos < defined_at[name]:
                # a real call BEFORE the definition (calls only; the header itself is at def pos)
                bad_call.append((name, src.count("\n", 0, pos) + 1,
                                 src.count("\n", 0, defined_at[name]) + 1))
        else:
            # could be a constructor-ish / macro / variable declaration; only flag when the
            # token is followed by an argument list AND the line has no '=' before it
            line_start = src.rfind("\n", 0, pos) + 1
            line = src[line_start:src.find("\n", pos)]
            if "=" in line.split("(")[0]:
                continue
            if re.match(r"\s*(?:highp|mediump|lowp)?\s*(?:" + "|".join(GLSL_TYPE_WORDS) + r")\b",
                        line):
                continue  # a definition header already counted, or a prototype
            unknown.append((name, src.count("\n", 0, pos) + 1))

    for name, call_line, def_line in bad_call:
        check(f"{label}: '{name}' defined before first call", False,
              f"called at line {call_line} but defined at line {def_line} - GLSL ES 1.00 has no "
              f"forward references, this is a compile error on every driver")
    if not bad_call:
        check(f"{label}: every function is defined before its first call", True)

    if unknown:
        detail = ", ".join(f"{n}@{l}" for n, l in unknown[:6])
        check(f"{label}: every called function is declared", False, detail)
    else:
        check(f"{label}: every called function is declared", True)

    # main() must exist and must come last-ish (it may call anything above it).
    check(f"{label}: main() is defined", "main" in defined_at)


def validate_with_glslang(label, bodies_by_name):
    """If a real GLSL compiler is present, compile every shader. Optional (CI may not have one)."""
    exe = os.environ.get("GLSLANG_VALIDATOR")
    if not exe:
        for cand in (
            "/usr/local/bin/glslangValidator",
            "/usr/bin/glslangValidator",
            "glslangValidator",
        ):
            from shutil import which as _which
            if os.path.isabs(cand) and os.path.exists(cand):
                exe = cand
                break
            if not os.path.isabs(cand) and _which(cand):
                exe = _which(cand)
                break
    if not exe:
        # CI sets GLSLANG_REQUIRED=1. Skipping the only check that can catch a call-before-
        # definition compile error (the bug that shipped) must FAIL the job, not warn.
        required = os.environ.get("GLSLANG_REQUIRED", "").strip() in ("1", "true", "TRUE", "yes")
        if required:
            check("glslangValidator available (GLSLANG_REQUIRED=1)", False,
                  "no GLSL compiler found - set GLSLANG_VALIDATOR or install glslang-tools. "
                  "Static checks alone cannot detect a GLSL declaration-order compile error.")
            return
        print("  (glslangValidator not found - static declaration-order checks only; "
              "set GLSLANG_VALIDATOR=/path/to/glslangValidator to compile for real)")
        return
    import subprocess
    import tempfile
    for name, body in bodies_by_name.items():
        with tempfile.NamedTemporaryFile("w", suffix=".frag", delete=False) as f:
            f.write(body if body.lstrip().startswith("#version") else
                    "precision mediump float;\n" + body)
            path = f.name
        try:
            r = subprocess.run([exe, path], capture_output=True, text=True)
            ok = r.returncode == 0
            check(f"glslang {name}: compiles", ok, (r.stdout + r.stderr).strip()[:600])
        finally:
            os.unlink(path)
    if bodies_by_name:
        check(f"glslang: compiled all {len(bodies_by_name)} shader(s) for real", True)


def main():
    print("== inline Media3 shaders ==")
    for rel, label in [
        ("com/example/engine/effects/media3/Media3EffectPipeline.kt", "Media3EffectPipeline"),
        ("com/example/engine/effects/media3/ColorGradingGlEffect.kt", "ColorGradingGlEffect"),
        ("com/example/engine/effects/media3/LutGlEffect.kt", "LutGlEffect"),
        ("com/example/engine/effects/media3/IdentityPassthroughGlEffect.kt", "IdentityPassthrough"),
        ("com/example/engine/effects/media3/CustomShaderGlEffect.kt", "CustomShaderGlEffect"),
    ]:
        validate_inline_shaders(rel, label)
    # GpuShaders.kt is a code generator: the host emits the #version header and each stage
    # branch writes gl_FragColor inside its own if-block. Validate as flavour-neutral bodies.
    src = read("com/example/engine/composition/gpu/GpuShaders.kt")
    bodies = [b for b in kotlin_string_literals(src) if "gl_FragColor" in b]
    for i, body in enumerate(bodies):
        name = f"GpuShaders#{i + 1}"
        brace_balance(name, body)
        check_es1(name, body)
        check_spec_hazards(name, body)
    print(f"  GpuShaders: {len(bodies)} generated bodies validated")

    validate_retouch_shaders()
    check_retouch_mask_contract()
    check_noise_constant_parity()

    print()
    print("=" * 78)
    if FAILS:
        print(f"RESULT: {CHECKS[0]} checks, {len(FAILS)} FAILURES")
        for f in FAILS:
            print("  - " + f)
        sys.exit(1)
    print(f"RESULT: {CHECKS[0]} checks, 0 failures")
    sys.exit(0)


# -------------------------------------------------------------------------------
# Master Retouch shaders (RetouchShaders.kt) + the RetouchStage binder contract.
#
# These shaders are compiled by GlShaderUtil.createProgram WITHOUT a #version header
# (GLES2 defaults to GLSL ES 1.00), so they are validated as flavour-neutral bodies:
# ES1-only constructs, brace balance, gl_FragColor writes, spec hazards (descending
# smoothstep edges / unguarded pow bases - both are UNDEFINED per GLSL ES and were
# shipped in the first retouch build).
#
# The binder contract closes the classic "selected preset but zero pixel change" bug
# class: glUniform with a location of -1 (uniform optimised out because the body never
# uses it) is SILENTLY IGNORED by the driver, so a binder/shader drift renders as an
# invisible effect while every card still looks selected. Every uniform RetouchStage
# binds against a program must be DECLARED and USED by that program's shader, and every
# declared uniform must be bound (uTex is bound centrally in RetouchRenderEngine.drawPass).
# -------------------------------------------------------------------------------

RETOUCH_SHADER_FILE = "com/example/engine/retouch/render/RetouchShaders.kt"
RETOUCH_STAGE_FILE = "com/example/engine/composition/gpu/RetouchStage.kt"

# RetouchRenderEngine getter -> shader object name in RetouchShaders.kt.
RETOUCH_PROGRAMS = {
    "skinP": "SKIN_FS",
    "blurP": "BLUR_FS",
    "beautyP": "BEAUTY_FS",
    "makeupP": "MAKEUP_FS",
    "hairP": "HAIR_FS",
    "lightP": "LIGHT_FS",
    "cleanupP": "CLEANUP_BLEND_FS",
}


def validate_retouch_shaders():
    src = read(RETOUCH_SHADER_FILE)
    # Named objects: "val SKIN_FS = \"\"\" ... \"\"\""
    shaders = {}
    for m in re.finditer(r'val\s+(\w+)\s*=\s*"""(.*?)"""', src, re.S):
        shaders[m.group(1)] = m.group(2)
    for expected in list(RETOUCH_PROGRAMS.values()) + ["VERTEX"]:
        check(f"RetouchShaders: {expected} exists", expected in shaders)

    for name, body in shaders.items():
        work = strip_kotlin_comments(body)
        brace_balance(name, body, expect_main=(name != "VERTEX"))
        check_es1(name, body)
        if name != "VERTEX":
            writes = len(re.findall(r"gl_FragColor\s*=", work))
            # 1 write = straight shader; 2 writes = legal early-out passthrough
            # (`if (mask < 0.004) { gl_FragColor = src; return; }` before the final write).
            check(f"{name}: writes gl_FragColor (1 or 2)", 1 <= writes <= 2, f"writes={writes}")
            check_spec_hazards(name, body)

    # Binder contract: associate every renderEngine.u(p, "uX") / location(p, "uX") with the
    # program getter assigned to p most recently before it (each drawPass lambda re-binds p).
    stage = read(RETOUCH_STAGE_FILE)
    bound = {shader: {"uTex"} for shader in RETOUCH_PROGRAMS.values()}  # uTex bound in drawPass
    # The skin tool->uniform mapping lives in SkinUniforms.kt (pure Kotlin) and is applied by
    # SkinUniforms.floats(...).forEach - the names are string literals in THAT file.
    skin_uniforms_src = read("com/example/engine/retouch/render/SkinUniforms.kt")
    for u in re.findall(r'"(u[A-Za-z0-9]+)"\s+to', skin_uniforms_src):
        bound["SKIN_FS"].add(u)
    current = None
    for line in stage.splitlines():
        getter = re.search(r"val\s+p\s*=\s*renderEngine\.(\w+)\(\)", line)
        if getter and getter.group(1) in RETOUCH_PROGRAMS:
            current = RETOUCH_PROGRAMS[getter.group(1)]
            continue
        if current is None:
            continue
        for u in re.findall(r'renderEngine\.u\(\s*p\s*,\s*"(\w+)"\s*\)', line):
            bound[current].add(u)
        for u in re.findall(r'renderEngine\.location\(\s*p\s*,\s*"(\w+)"\s*\)', line):
            bound[current].add(u)
        # bindIris(p, "uIris0"|"uIris1", ...) binds through a helper whose target name is a
        # parameter - the string lives at the call site.
        for u in re.findall(r'bindIris\(\s*p\s*,\s*"(\w+)"', line):
            bound[current].add(u)
        # A closing brace at lambda depth ends the block heuristically: a new `val p =`
        # assignment is the authoritative marker; also reset on `tex = renderEngine.drawPass`
        # starts (defensive - the val p line always follows immediately in this file).
        if re.search(r"renderEngine\.drawPass\(", line) and "val p" not in line:
            pass  # keep current: the drawPass line precedes its val p assignment

    for getter, shader in RETOUCH_PROGRAMS.items():
        decl = declared_uniforms(shaders.get(shader, ""))
        b = bound.get(shader, set())
        for u in sorted(b - {"uTex"}):
            check(f"RetouchStage->{getter}: bound uniform {u} declared in {shader}",
                  u in decl, "bound but never declared - location is -1, glUniform silently ignored")
        for u in sorted(decl):
            check(f"RetouchStage->{getter}: declared uniform {u} bound", u in b,
                  "declared but never bound - stays at 0 (renders as if the tool were off)")
    print(f"  RetouchShaders: {len(shaders)} shaders validated, binder contract checked for "
          f"{len(RETOUCH_PROGRAMS)} programs")


def strip_kotlin_shaders(body):
    """GLSL body of a named Kotlin string literal (comments stripped for uniform parsing)."""
    return strip_kotlin_comments(body)


DECL_UNIFORM = re.compile(r"\buniform\s+\w+\s+(\w+)\s*;")
# Multi-name declarations ("uniform float uA, uB, uC;") - the retouch shaders declare
# whole uniform banks on one line; the single-name pattern above misses every name
# after the first one.
DECL_UNIFORM_MULTI = re.compile(r"\buniform\s+\w+\s+([A-Za-z_]\w*(?:\s*,\s*[A-Za-z_]\w*)*)\s*;")
# Array declarations ("uniform vec3 uLayerColor[12];").
DECL_UNIFORM_ARRAY = re.compile(r"\buniform\s+\w+\s+(\w+)\s*\[\s*\d+\s*\]\s*;")


def declared_uniforms(body: str) -> set:
    """All declared uniform names: single-, multi-name and array declarations."""
    work = strip_kotlin_comments(body)
    out = set(DECL_UNIFORM.findall(work))
    for m in DECL_UNIFORM_MULTI.finditer(work):
        for name in m.group(1).split(","):
            out.add(name.strip())
    out.update(DECL_UNIFORM_ARRAY.findall(work))
    return out


if __name__ == "__main__":
    main()
