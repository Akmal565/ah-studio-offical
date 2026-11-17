#!/usr/bin/env python3
"""Extract the applyEffect uEffectType mapping into a testable companion function.

The mapping `val glEffectType = when (effectType) { ... else -> -1 }` inside
GpuCompositionRenderer.applyEffect is moved verbatim into the companion object as
`fun shaderConstantFor(effectType: EffectType): Int`. applyEffect calls it unchanged.
This lets unit tests prove every registered Master Effect maps to a REAL shader constant
(the -1 path composes an identity pass-through - the historic 'invisible effect' bug class).
"""
import re
import sys

PATH = "app/src/main/java/com/example/engine/composition/gpu/GpuCompositionRenderer.kt"

with open(PATH, "r", encoding="utf-8") as f:
    src = f.read()

start_marker = "    val glEffectType = when (effectType) {"
end_marker = "    if (uEffectTypeHandle >= 0) GLES20.glUniform1i(uEffectTypeHandle, glEffectType)"

start = src.find(start_marker)
if start < 0:
    sys.exit("start marker not found")
end = src.find(end_marker, start)
if end < 0:
    sys.exit("end marker not found")

block = src[start:end]
# The block must end with the closing brace of the when expression.
if not block.rstrip().endswith("}"):
    sys.exit("unexpected block ending: %r" % block[-80:])

# Extract the when body (drop the `val glEffectType = ` prefix, keep `when (effectType) { ... }`).
when_expr = block[len("    val glEffectType = "):].rstrip()

new_call = "    val glEffectType = shaderConstantFor(effectType)\n\n"
src = src[:start] + new_call + src[end:]

companion_fn = (
    "    /**\n"
    "     * The GPU shader constant for [effectType], or -1 when no shader is implemented for it.\n"
    "     * Extracted verbatim from applyEffect so tests can prove that every registered Master\n"
    "     * Effect maps to a real shader: the -1 path would draw an identity pass-through, which is\n"
    "     * exactly the historic 'effect selected but nothing changes' failure mode.\n"
    "     */\n"
    "    fun shaderConstantFor(effectType: EffectType): Int = " + when_expr + "\n\n"
    "    fun isPostProcessShaderEffect(type: EffectType): Boolean {"
)

anchor = "    fun isPostProcessShaderEffect(type: EffectType): Boolean {"
if anchor not in src:
    sys.exit("companion anchor not found")
src = src.replace(anchor, companion_fn, 1)

with open(PATH, "w", encoding="utf-8") as f:
    f.write(src)

print("OK: mapping extracted into shaderConstantFor(); applyEffect now calls it.")
