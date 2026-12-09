#!/usr/bin/env python3
"""Static integration guard for person-matte-gated body deformation."""
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]

def read(relative: str) -> str:
    return (ROOT / relative).read_text(encoding="utf-8")

body = read("app/src/main/java/com/example/engine/composition/gpu/BodyWarpStage.kt")
shader = read("app/src/main/java/com/ahstudio/face/rendering/FaceWarpPass.kt")
cutout = read("app/src/main/java/com/example/engine/composition/gpu/SubjectCutoutStage.kt")
renderer = read("app/src/main/java/com/example/engine/composition/gpu/GpuCompositionRenderer.kt")
cache_test = read("app/src/test/java/com/example/engine/ai/cutout/SubjectMaskFrameCacheTest.kt")

def check(condition: bool, label: str) -> None:
    if not condition:
        raise SystemExit(f"FAIL  {label}")
    print(f"PASS  {label}")

check("SubjectMaskFrameCache.get(" in body and ") ?: return srcTex" in body,
      "body warp passes through when no nearby segmentation mask exists")
check("pass.render(srcTex, fbo.getFboId(), width, height, mapped, segmentationTex = matteTex)" in body,
      "the person matte is bound to the body-warp render")
check("texture2D(uSegmentation, vUv).r" in shader and "p = mix(vUv, p, person)" in shader,
      "fragment shader gates sampling displacement by per-pixel foreground confidence")
check("glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, segmentationTex)" in shader and
      "glUniform1i(uSegmentation, 1)" in shader,
      "the matte sampler is bound to texture unit one before the warp draw")
check("slot.maskKeyUs" in cutout and "SubjectMaskFrameCache.put(" in cutout,
      "the cutout stage shares the real mask timestamp and pixels")
check("subjectCutoutStage.ensureMask(" in renderer,
      "the main body-warp path requests segmentation even when background removal is off")
check("MASK_REUSE_TOLERANCE_US = 400_000L" in body,
      "mask reuse is bounded so stale/seeked mattes disable body deformation")
check("closestMaskIsReusedOnlyWithinTheRequestedTimeWindow" in cache_test and
      "masksNeverCrossClipBoundariesAndExactLookupHasNoTolerance" in cache_test,
      "cache tests cover stale frames and clip isolation")
print("RESULT: body-warp segmentation integration checks passed")
