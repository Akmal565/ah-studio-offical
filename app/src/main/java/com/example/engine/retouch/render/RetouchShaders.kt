package com.example.engine.retouch.render

/**
 * GLSL sources for the Master Retouch passes (GLES20, house style: shaders as Kotlin strings,
 * matching FaceBeautyStage / FaceWarpPass conventions).
 *
 * Texture conventions:
 *  - All content textures are sampled at vUv (v up, frame top = v 1) - identical to the
 *    FaceWarpMapper texture space used by the existing stages.
 *  - Mask/depth textures are uploaded ROW-FLIPPED by RetouchRenderEngine so they sample at vUv
 *    directly (no per-shader flips).
 *  - tex1: R skin, G eye, B lip, A under-eye. tex2: R teeth, G brow, B contour, A foundation.
 *    tex3: R cheek discs, G lid bands, B nose strips, A unused. Brush mask: R painted mask.
 */
object RetouchShaders {

  val VERTEX = """
    attribute vec2 aPos;
    varying vec2 vUv;
    void main() {
      vUv = aPos * 0.5 + 0.5;
      gl_Position = vec4(aPos, 0.0, 1.0);
    }
  """.trimIndent()

  // ------------------------------------------------------------------ skin (frequency separation)

  val SKIN_FS = """
    precision mediump float;
    varying vec2 vUv;
    uniform sampler2D uTex;
    uniform sampler2D uBlurTex;   // LF reference (RetouchStage.renderLfReference, half-res)
    uniform sampler2D uMaskTex;   // tex1: R skin G eye B lip A under-eye
    uniform sampler2D uBrush;
    uniform vec2 uTexel;          // 1/frame - floor for tiny faces + wrinkle offset floor
    uniform vec2 uFaceTexel;      // face width in UV units per axis (pixel-square)
    uniform vec4 uMaskM;          // inverse frame affine (see RetouchStage.maskInverseAffine)
    uniform vec2 uMaskO;
    uniform float uSmooth, uBlemish, uAcne, uPores, uWrinkle, uRestore, uToneEven;
    uniform float uDarkCircle, uAdaptive, uDetail, uLowFreq, uHighFreq, uLocalized, uNatural;
    // Skin-look presets (Natural / Smooth / Soft / Fair / Warm / Golden / Rosy / Bright / Fresh)
    // and their adjustments. uLookAmount is the preset intensity (0 = exact pass-through).
    uniform float uLookAmount, uLookBrightness;
    uniform float uLookExposure, uLookContrast, uLookSaturation;
    uniform float uLookWarmth, uLookTemperature, uLookTint, uLookSkinTone;
    uniform float uUseBrush, uMaster, uFeather;
    const vec3 LUMA = vec3(0.299, 0.587, 0.114);

    vec2 maskUv() {
      vec2 d = vUv - uMaskO;
      return vec2(uMaskM.x * d.x + uMaskM.y * d.y, uMaskM.z * d.x + uMaskM.w * d.y);
    }

    vec3 blurSmall(vec2 uv) {
      // Pore-scale reference: 1% of the face width, floored at 1.25 texels so tiny
      // faces (and small CI render targets) never degenerate to a sub-texel blur.
      vec2 r = max(uFaceTexel * 0.010, uTexel * 1.25);
      vec3 c = texture2D(uTex, uv).rgb;
      c += texture2D(uTex, uv + vec2(r.x, 0.0)).rgb;
      c += texture2D(uTex, uv - vec2(r.x, 0.0)).rgb;
      c += texture2D(uTex, uv + vec2(0.0, r.y)).rgb;
      c += texture2D(uTex, uv - vec2(0.0, r.y)).rgb;
      return c / 5.0;
    }

    /**
     * Skin pass v3 - DEVICE-SCALE FIX (2026-11-11).
     *
     * SECOND root cause of "skin presets produce no visible change on a real phone": the
     * frequency separation computed its references at FIXED frame-texel offsets (+-1 / +-3
     * frame pixels, and the interim 6-texel wide band). Effect strength scales INVERSELY with
     * frame resolution: at the 160px CI gate a ~70px face sees a 4.3%-face radius (visible,
     * the gate passed), but on a 1080p+ preview/export a 300-400px face sees ~0.9-1.7%
     * (previous device gates measured 0.46-0.70/255 mean deltas - invisible).
     *
     * v3 makes every radius FACE-RELATIVE via uFaceTexel (face width in UV units per axis),
     * and decomposes into TWO bands with separate keep factors:
     *   blurS  = pore-scale reference  (max(1% face width, 1.25 texel))
     *   blurL  = broad LF reference    (5.5% face width, 9-tap separable gaussian, half-res)
     *   hfMid  = blurS - blurL         (blemish / wrinkle / blotch band)
     *   hfFine = src   - blurS         (pore / texture band)
     *   out    = blurL + LF corrections + hfMid*kMid + hfFine*kFine
     * Identity at an all-zero plan is exact (kMid = kFine = 1 collapses to src).
     *
     * The response curves were calibrated on a device-scale fixture (540x960, 238px face):
     * smooth 4.8/255 mean over 52% of the face, blemish peak 20.6/255 confined to spots,
     * wrinkle peak 28.3/255 confined to lines, tone_even 17.8, dark_circle peak 21.4 inside
     * the under-eye bands, background corners byte-identical, monotonic 0.15/0.5/0.9 response
     * (SkinRetouchReferenceTest locks these numbers on the JVM; the GPU instrumented tests
     * prove the real driver at 160px AND at device scale 720px).
     */
    /**
     * Skin-look tone grade (all skin looks + their adjustments).
     *
     * MUST be declared BEFORE main(): GLSL ES 1.00 has no forward references, so a call to a
     * function defined further down the translation unit is a COMPILE ERROR ("no matching
     * overloaded function found"). That error used to be silent at runtime (see
     * RetouchRenderEngine.ensurePrograms), which is exactly why every skin preset looked
     * selectable but never changed a pixel: the skin program was never linked.
     *
     * One blend weight - skin mask x uLookAmount - carries the whole grade, so:
     *  - intensity 0 returns the input untouched (the caller also skips the pass entirely);
     *  - every slider (brightness / exposure / contrast / saturation / warmth / temperature /
     *    tint / skin tone) changes REAL face pixels, monotonically with its value;
     *  - nothing outside the baked skin mask can be graded, and eyes/lips/brows/nostrils/hair
     *    stay out of the mask by construction;
     *  - the skin-tone term keeps the ORIGINAL luma (only chroma richness + hue move), so a
     *    fair/warm/tan shift never flattens the face's own lighting or speculars.
     */
    vec3 skinLookGrade(vec3 c, float skinW) {
      if (uLookAmount <= 0.001 || skinW <= 0.001) return c;
      vec3 g = c;
      // Exposure in stops (-1..1 EV), gated to 60% strength: the look grade sits ON TOP of the
      // smoothing stack, and a full-strength EV shift over a uniformly-blended mask interior
      // read as a flat veil on top of the tone grade (the "painted face" class).
      g *= exp2(clamp(uLookExposure, -1.0, 1.0) * 0.6);
      // Contrast around mid-grey.
      g = mix(vec3(0.5), g, clamp(1.0 + uLookContrast * 0.85, 0.1, 2.0));
      // Saturation around the pixel's own luma.
      float gLuma = dot(g, LUMA);
      g = mix(vec3(gLuma), g, clamp(1.0 + uLookSaturation, 0.0, 2.2));
      // Warmth + user temperature: bounded amber <-> cool balance (additive, so a channel can
      // never be inverted or driven negative by a multiplier).
      // Natural-skin fix (2026-11-24): the amber offset is now highlight-protected - on the
      // old flat additive the brightest forehead/specular pixels picked up the FULL amber
      // shift first, which is what read as an "orange overlay" on bright skin. The shift now
      // tapers to 55% strength across the top of the skin's luma range, so mid tones keep
      // their warmth while highlights stay neutral (the same protection the brightness lift
      // already had).
      float warm = clamp(uLookWarmth + uLookTemperature, -1.0, 1.0);
      g += vec3(0.055, 0.016, -0.048) * warm * (1.0 - smoothstep(0.72, 0.97, gLuma) * 0.45);
      // Tint: green <-> magenta (positive = magenta).
      g += vec3(0.026, -0.042, 0.026) * clamp(uLookTint, -1.0, 1.0);
      // Skin tone: chroma richness + hue warmth, luma preserved.
      float toneW = clamp(uLookSkinTone, -1.0, 1.0);
      float tLuma = dot(g, LUMA);
      vec3 tChroma = g - vec3(tLuma);
      g = vec3(tLuma) + tChroma * (1.0 + toneW * 0.22);
      g += vec3(0.030, 0.011, -0.024) * toneW * (1.0 - smoothstep(0.75, 0.98, tLuma));
      // Skin brightness: highlight-protected lift.
      float lift = clamp(uLookBrightness, 0.0, 1.0) * 0.16 * (1.0 - smoothstep(0.70, 0.97, tLuma));
      g += vec3(lift);
      g = clamp(g, 0.0, 1.0);
      return mix(c, g, clamp(skinW * uLookAmount, 0.0, 1.0));
    }

    void main() {
      vec4 src4 = texture2D(uTex, vUv);
      vec3 src = src4.rgb;
      vec2 muv = maskUv();
      float skinRaw = texture2D(uMaskTex, muv).r;
      // Full-face smooth transition band: the baked mask already carries a smooth feathered
      // boundary, so mapping 0.14..0.76 (widened gently by uFeather) keeps forehead, cheeks,
      // nose, chin, and jawline at full strength without shrinking the mask toward the center.
      float edgeLow = clamp(0.14 - uFeather * 0.10, 0.02, 0.30);
      float edgeHigh = clamp(0.76 + uFeather * 0.14, 0.55, 0.95);
      float skin = smoothstep(edgeLow, edgeHigh, skinRaw) * uMaster;
      float brush = texture2D(uBrush, muv).r * uUseBrush;
      float zone = max(skin, brush * uLocalized);
      if (zone < 0.004) { gl_FragColor = src4; return; }

      // --- two-band decomposition (face-relative, resolution independent) ---
      vec3 blurS = blurSmall(vUv);
      vec3 blurL = texture2D(uBlurTex, vUv).rgb;
      vec3 hfMid = blurS - blurL;
      vec3 hfFine = src - blurS;
      vec3 hfAll = hfMid + hfFine;
      float midMag = length(hfMid);
      float fineMag = length(hfFine);
      float hfMag = length(hfAll);

      // --- keep factors: mid band (blemish/wrinkle/blotch) and fine band (pores/texture) ---
      float mid = 1.0 - uSmooth;
      // Adaptive: flat areas smooth more, textured areas keep their detail.
      mid -= uAdaptive * uSmooth * (1.0 - clamp(hfMag * 7.0, 0.12, 1.0)) * 0.6;
      mid = max(mid, 0.0);
      if (uBlemish > 0.0) {
        // Isolated blemish: energy concentrated at spot scale (midMag >> fineMag - uniform
        // noise has fineMag > midMag and never fires) + reddish/brown chroma shift, so
        // freckles/moles with little chroma shift are preserved (spec: no over-removal).
        float ratio = midMag / max(fineMag, 0.02);
        float redness = src.r - (src.g + src.b) * 0.5;
        float blem = smoothstep(0.85, 1.4, ratio) * smoothstep(0.02, 0.08, redness);
        mid *= 1.0 - uBlemish * blem;
      }
      // Pore floor: the fine band always keeps more texture than the mid band - smoothing
      // never goes fully plastic, uPores raises the retained texture.
      float fine = max(mid, 1.0 - uSmooth * (1.0 - uPores * 0.65) * 0.55);
      fine = max(fine, uPores * 0.35);
      // Natural-skin floor (2026-12-28, 20-agent audit): uSmooth can stack past 1.0 (manual
      // slider + preset look are ADDED in SkinRetouchEngine.buildForFace, then multiplied by the
      // Master Strength 0..2), which collapsed the fine band to uPores*0.35 - at uPores ~ 0 the
      // output became the pure low-frequency blur: the exact "solid painted surface" the
      // presets were reported to produce. The fine band now keeps an unconditional texture
      // floor, so no parameter combination can flatten the skin to a colour plate.
      fine = max(fine, 0.18);
      if (uWrinkle > 0.0) {
        // Directional (elongated) HF structures: sample the pore-scale blur at face-relative
        // offsets (>= 2 texels) and attenuate where the horizontal and vertical energies
        // differ - isotropic pores survive, lines do not.
        vec2 wr = max(uFaceTexel * 0.012, uTexel * 2.0);
        float hfDx = length(src - blurSmall(vUv + vec2(wr.x, 0.0)));
        float hfDy = length(src - blurSmall(vUv + vec2(0.0, wr.y)));
        float aniso = clamp(abs(hfDx - hfDy) * 10.0, 0.0, 1.0);
        mid *= 1.0 - uWrinkle * aniso * 0.85;
        fine *= 1.0 - uWrinkle * aniso * 0.45;
      }
      float redBlob = 0.0;
      if (uAcne > 0.0) {
        // Acne: red-dominant blobs above the mid-band noise floor.
        float redness2 = src.r - (src.g + src.b) * 0.5;
        redBlob = smoothstep(0.05, 0.16, redness2) * smoothstep(0.04, 0.18, hfMag);
        mid *= 1.0 - uAcne * 0.5 * redBlob;
      }
      mid = mix(mid, 1.0, uHighFreq * 0.5);            // direct high-frequency preservation
      mid = clamp(mid + uRestore * 0.25, 0.0, 1.0);    // texture restore after smoothing
      mid *= 1.0 - uNatural * 0.45;                    // natural: gentle combined pass
      fine *= 1.0 - uNatural * 0.45;

      // --- low-frequency layer corrections ---
      vec3 lf = blurL;
      // Acne: desaturate the red blob in the LF layer.
      lf = mix(lf, vec3(dot(lf, LUMA)), clamp(uAcne * redBlob * 0.75, 0.0, 1.0));

      vec3 hfRe = hfMid * mid + hfFine * fine;
      if (uToneEven > 0.0) {
        // Even tone: pull the recombined HF chroma toward the LOCAL skin chroma - color
        // blotches even out while the luminance texture (pores, shading) stays untouched.
        // Natural-skin fix (2026-12-28, 20-agent audit, the BUG-A root cause): the previous
        // form ADDED localChroma*w on top of hfRe while `lf` (blurL, above) ALREADY carries
        // that same chroma - the recombined total skin chroma became (1+w) x the local
        // chroma, a flat uniform saturation boost across the whole mask interior. Every
        // shipped preset has toneEven > 0, so every preset flooded colour at its own w
        // (tone_correction x1.45 at defaults). The LF layer already carries the local chroma
        // exactly once, and the HF layer only ever carries the DEVIATION from it - so even
        // tone must only scale that deviation DOWN by (1-w). At w=1 the pixel takes exactly
        // the broad local skin chroma (blotch chroma removed once, never doubled).
        float w = clamp(uToneEven * 0.85, 0.0, 0.95);
        float hfLuma = dot(hfRe, LUMA);
        hfRe = vec3(hfLuma) + (hfRe - vec3(hfLuma)) * (1.0 - w);
      }

      vec3 outColor = lf + hfRe;
      float luma = dot(src, LUMA);
      // Low-frequency control: normalize mid-band luma mottling toward the broad skin mean
      // (compression blotches, pore shadowing); chroma and fine texture preserved.
      if (uLowFreq > 0.001) {
        float lfMean = dot(blurL, LUMA);
        outColor += vec3((lfMean - luma) * clamp(uLowFreq, 0.0, 1.0) * 0.5);
      }
      // Dark circles: lift the under-eye deficit toward the LOCAL skin luma (the 5.5%-face
      // blur around the band is cheek-level skin), capped at 0.14 so bright skin and specular
      // highlights are never clipped; identity at uDarkCircle = 0.
      // Natural-skin fix (2026-11-24): the lift colour used to be a FIXED peach
      // (vec3(1.0, 0.87, 0.68)) - on cool-, fair- or deep-toned skin the corrected crescent
      // read as an orange patch painted under the eye (the reported "orange overlay"). The
      // lift now carries the LOCAL LF skin chroma (blurL normalized to its own luma), so the
      // correction adopts the person's actual skin colour on every tone and the dark-circle
      // fix stops being a tint.
      float underEye = texture2D(uMaskTex, muv).a;
      float deLift = clamp(uDarkCircle * underEye + uDarkCircle * brush * 0.5, 0.0, 1.0);
      if (uDarkCircle > 0.0) {
        float broadLuma = dot(blurL, LUMA);
        float deficit = max(0.0, broadLuma - luma);
        float lift = min(deficit * 0.85, 0.14);
        vec3 liftTint = blurL / max(broadLuma, 0.06);
        outColor += liftTint * lift * deLift;
      }
      // Detail recovery: re-inject fine + mid detail (unsharp of the LF reference).
      outColor += hfAll * uDetail * 1.4 * skin;
      // Natural: re-inject mid-frequency texture so the combined pass never reads plastic.
      outColor += (src - blurL) * uNatural * 0.12 * skin;
      // Localized correction: lift painted zones toward the local mean luminance.
      outColor += vec3(0.028) * uLocalized * brush * (1.0 - smoothstep(0.2, 0.5, luma)) * 2.0;

      // Skin-look preset grade (tone/brightness/warmth/skin tone...) - skin-mask confined, so
      // the preset's own tone never spills onto hair, eyes, lips or the background.
      outColor = skinLookGrade(outColor, skin);

      gl_FragColor = vec4(mix(src, outColor, clamp(zone, 0.0, 1.0)), src4.a);
    }

  """.trimIndent()

  // ------------------------------------------------------------------ separable LF blur

  /**
   * One direction of the 9-tap gaussian that builds the skin pass's broad LF reference
   * (uBlurTex). The stage runs it twice at HALF resolution (horizontal, then vertical) with
   * uOffset = faceTexel * 0.055 / 4 - a face-relative reach of 5.5% of the face width, which
   * is the blotch/wrinkle scale the frequency separation needs on every device resolution.
   */
  val BLUR_FS = """
    precision mediump float;
    varying vec2 vUv;
    uniform sampler2D uTex;
    uniform vec2 uOffset;
    void main() {
      vec3 c = texture2D(uTex, vUv).rgb * 0.227027;
      c += texture2D(uTex, vUv + uOffset).rgb * 0.1945946;
      c += texture2D(uTex, vUv - uOffset).rgb * 0.1945946;
      c += texture2D(uTex, vUv + uOffset * 2.0).rgb * 0.1216216;
      c += texture2D(uTex, vUv - uOffset * 2.0).rgb * 0.1216216;
      c += texture2D(uTex, vUv + uOffset * 3.0).rgb * 0.054054;
      c += texture2D(uTex, vUv - uOffset * 3.0).rgb * 0.054054;
      c += texture2D(uTex, vUv + uOffset * 4.0).rgb * 0.016216;
      c += texture2D(uTex, vUv - uOffset * 4.0).rgb * 0.016216;
      gl_FragColor = vec4(c, 1.0);
    }
  """.trimIndent()


  // ------------------------------------------------------------------ eyes / lips / teeth

  val BEAUTY_FS = """
    precision mediump float;
    varying vec2 vUv;
    uniform sampler2D uTex;
    uniform sampler2D uMaskTex;   // tex1
    uniform sampler2D uMaskTex2;  // tex2
    uniform sampler2D uSupport;   // tex3 (lid bands)
    uniform vec2 uTexel;
    uniform vec4 uMaskM;
    uniform vec2 uMaskO;
    uniform vec4 uIris0;          // x,y center (vUv space), z radius, w unused
    uniform vec4 uIris1;
    uniform float uFaceCenterX;
    uniform float uEyeBrighten, uEyeSharpen, uIrisEnhance, uIrisDetail, uEyeWhite, uEyeBag;
    uniform float uEyelid, uEyeSymmetry, uEyeGlow, uEyelash;
    uniform float uTeethWhiten, uTeethBrighten, uTeethDetail, uTeethNatural;
    uniform vec3 uLipColor;
    uniform float uLipColorAmount, uLipSmooth, uLipDef, uLipGloss, uLipBright, uLipSym;
    uniform float uMaster, uFeather;
    const vec3 LUMA = vec3(0.299, 0.587, 0.114);

    float discMask(vec2 uv, vec4 disc) {
      // disc.z is a radius in WIDTH-normalized units (see RetouchStage.bindIris); convert the
      // vertical delta from height-normalized vUv units so the iris stays a circle on 9:16.
      vec2 d = (uv - disc.xy) / max(disc.z, 0.004);
      d.y *= uTexel.x / max(uTexel.y, 1e-6);
      return 1.0 - smoothstep(0.75, 1.05, length(d));
    }
    vec2 maskUv() {
      vec2 d = vUv - uMaskO;
      return vec2(uMaskM.x * d.x + uMaskM.y * d.y, uMaskM.z * d.x + uMaskM.w * d.y);
    }
    vec3 blur3(vec2 uv, float s) {
      vec3 c = texture2D(uTex, uv).rgb * 2.0;
      c += texture2D(uTex, uv + vec2(uTexel.x * s, 0.0)).rgb;
      c += texture2D(uTex, uv - vec2(uTexel.x * s, 0.0)).rgb;
      c += texture2D(uTex, uv + vec2(0.0, uTexel.y * s)).rgb;
      c += texture2D(uTex, uv - vec2(0.0, uTexel.y * s)).rgb;
      return c / 6.0;
    }

    void main() {
      vec4 src4 = texture2D(uTex, vUv);
      vec3 src = src4.rgb;
      vec2 muv = maskUv();
      vec4 m1 = texture2D(uMaskTex, muv);
      float eye = smoothstep(0.4 - uFeather * 0.3, 0.7 + uFeather * 0.3, m1.g) * uMaster;
      float lip = smoothstep(0.4 - uFeather * 0.3, 0.7 + uFeather * 0.3, m1.b) * uMaster;
      float teeth = texture2D(uMaskTex2, muv).r * uMaster;
      float underEye = m1.a;
      float lid = texture2D(uSupport, muv).g;

      float iris0 = discMask(vUv, uIris0);
      float iris1 = discMask(vUv, uIris1);
      float iris = max(iris0, iris1);
      float sclera = max(eye - iris, 0.0);

      vec3 outColor = src;
      float srcLuma = dot(src, LUMA);
      vec3 blurS = blur3(vUv, 1.5);
      vec3 hf = src - blurS;

      // Sclera: brighten + whiten + de-yellow.
      float scleraMask = sclera * (1.0 - smoothstep(0.15, 0.55, srcLuma));
      vec3 white = mix(src, vec3(srcLuma), 0.45) + vec3(0.05, 0.05, 0.04);
      white.b += 0.015; white.r *= 0.975;
      outColor = mix(outColor, white, clamp(scleraMask * uEyeBrighten * 1.4, 0.0, 0.85));
      outColor = mix(outColor, white + vec3(0.02), clamp(scleraMask * uEyeWhite * 1.2, 0.0, 0.8));

      // Eye sharpen: unsharp inside the whole eye region.
      outColor += hf * eye * uEyeSharpen * 1.6;

      // Iris: saturation + contrast; detail re-injection.
      float irisM = iris * eye;
      float il = dot(outColor, LUMA);
      vec3 ic = outColor - vec3(il);
      outColor = mix(outColor, vec3(il) * 1.12 + ic * 1.5, clamp(irisM * uIrisEnhance, 0.0, 0.9));
      outColor += hf * irisM * uIrisDetail * 1.5;

      // Eye bags: under-eye low-frequency lift.
      float bagLuma = dot(blurS, LUMA);
      outColor += vec3(0.030, 0.026, 0.020) * underEye * uEyeBag * (1.0 - smoothstep(0.2, 0.5, bagLuma)) * 2.0;

      // Eyelid crease shading (signed).
      outColor *= 1.0 + lid * uEyelid * 0.22 * (1.0 - eye);

      // Eye symmetry: sample both iris luminances, lift the darker side.
      if (uEyeSymmetry > 0.001) {
        float ll = dot(texture2D(uTex, uIris0.xy).rgb, LUMA);
        float lr = dot(texture2D(uTex, uIris1.xy).rgb, LUMA);
        float delta = ll - lr; // + : left darker
        float lift = clamp(abs(delta) * 0.8, 0.0, 0.25) * uEyeSymmetry * sign(delta);
        float side = vUv.x < uFaceCenterX ? 1.0 : 0.0;
        outColor += vec3(lift * side * eye * 0.35);
        outColor += vec3(-min(lift, 0.0) * (1.0 - side) * eye * 0.35);
      }

      // Eye glow: soft screen highlight.
      outColor = 1.0 - (1.0 - outColor) * (1.0 - clamp(uEyeGlow * eye * 0.22, 0.0, 0.5));

      // Eyelash: darken dark HF pixels in the eye region.
      float lash = eye * (1.0 - smoothstep(0.12, 0.42, srcLuma)) * smoothstep(0.012, 0.05, length(hf));
      outColor *= 1.0 - lash * uEyelash * 0.55;

      // Teeth: desaturate + brighten + de-red; natural tone bounds; detail kept.
      float tLuma = dot(src, LUMA);
      vec3 tWhite = mix(src, vec3(tLuma), 0.5) + vec3(0.09, 0.088, 0.06);
      tWhite.r *= 0.955;
      float tAmt = clamp(uTeethWhiten * teeth * smoothstep(0.28, 0.62, tLuma) * (1.0 - uTeethNatural * 0.35), 0.0, 0.9);
      outColor = mix(outColor, tWhite, tAmt);
      outColor += vec3(0.02) * uTeethBrighten * teeth;
      outColor += hf * teeth * uTeethDetail * 1.2;

      // Lips.
      float lLuma = dot(src, LUMA);
      if (uLipColorAmount > 0.001) {
        float ll2 = dot(src, LUMA);
        vec3 lipTarget = uLipColor * (0.35 + 0.65 * ll2); // luminance-preserving recolor
        outColor = mix(outColor, lipTarget, clamp(lip * uLipColorAmount * 0.85, 0.0, 0.9));
      }
      outColor = mix(outColor, blur3(vUv, 1.0), clamp(lip * uLipSmooth * 0.7, 0.0, 0.8));
      outColor += hf * lip * uLipDef * 1.4;
      float gloss = pow(clamp(lLuma, 0.0, 1.0), 6.0) * lip * uLipGloss * 0.5;
      outColor += vec3(gloss);
      outColor *= 1.0 + uLipBright * lip * 0.25;
      if (uLipSym > 0.001) {
        vec3 chromaL = texture2D(uTex, vec2(uFaceCenterX - 0.06, vUv.y)).rgb - vec3(dot(texture2D(uTex, vec2(uFaceCenterX - 0.06, vUv.y)).rgb, LUMA));
        vec3 chromaR = texture2D(uTex, vec2(uFaceCenterX + 0.06, vUv.y)).rgb - vec3(dot(texture2D(uTex, vec2(uFaceCenterX + 0.06, vUv.y)).rgb, LUMA));
        vec3 meanChroma = (chromaL + chromaR) * 0.5;
        float lNow = dot(outColor, LUMA);
        vec3 cNow = outColor - vec3(lNow);
        outColor = mix(outColor, vec3(lNow) + mix(cNow, meanChroma, 0.5 * uLipSym), lip);
      }

      gl_FragColor = vec4(clamp(outColor, 0.0, 1.0), src4.a);
    }
  """.trimIndent()

  // ------------------------------------------------------------------ makeup

  val MAKEUP_FS = """
    precision mediump float;
    varying vec2 vUv;
    uniform sampler2D uTex;
    uniform sampler2D uMaskTex;   // tex1
    uniform sampler2D uMaskTex2;  // tex2
    uniform sampler2D uSupport;   // tex3
    uniform sampler2D uBrush;
    uniform vec2 uTexel;
    uniform vec4 uMaskM;
    uniform vec2 uMaskO;
    uniform vec3 uLayerColor[12];
    uniform vec4 uLayerA[12];     // opacity, blendMode, finish, matteHF
    uniform vec4 uLayerB[12];     // channel, chromaTransfer, gradientMode, unused
    uniform int uLayerCount;
    uniform float uMaster, uFeather;
    uniform float uFaceTopY, uFaceH;  // face box top/height, frame-normalized Y-DOWN (mesh bounds)
    uniform vec2 uFaceCenter;         // face center, vUv space
    const vec3 LUMA = vec3(0.299, 0.587, 0.114);

    float channelMask(int ch, vec4 m1, vec4 m2, vec4 sup, float brush) {
      if (ch == 0) return m1.r;
      if (ch == 1) return m1.g;
      if (ch == 2) return m1.b;
      if (ch == 3) return m1.a;
      if (ch == 4) return m2.r;
      if (ch == 5) return m2.g;
      if (ch == 6) return m2.b;
      if (ch == 7) return m2.a;
      if (ch == 8) return sup.r;
      if (ch == 9) return sup.g;
      if (ch == 10) return sup.b;
      return brush;
    }

    vec2 maskUv() {
      vec2 d = vUv - uMaskO;
      return vec2(uMaskM.x * d.x + uMaskM.y * d.y, uMaskM.z * d.x + uMaskM.w * d.y);
    }

    vec3 blend(int mode, vec3 base, vec3 layer) {
      if (mode == 1) return base * layer * 1.35;                       // multiply
      if (mode == 2) {                                                  // overlay
        return mix(2.0 * base * layer, 1.0 - 2.0 * (1.0 - base) * (1.0 - layer), step(0.5, base));
      }
      if (mode == 3) {                                                  // softlight
        return mix(base - (1.0 - 2.0 * layer) * base * (1.0 - base), base, 0.5)
             + (layer - 0.5) * 0.4;
      }
      if (mode == 4) return 1.0 - (1.0 - base) * (1.0 - layer);         // screen
      if (mode == 5) {                                                  // color (chroma replace)
        float l = dot(base, LUMA);
        return vec3(l) + (layer - vec3(dot(layer, LUMA))) * 1.1;
      }
      return layer;                                                     // normal
    }

    void main() {
      vec4 src4 = texture2D(uTex, vUv);
      vec3 src = src4.rgb;
      vec2 muv = maskUv();
      vec4 m1 = texture2D(uMaskTex, muv);
      vec4 m2 = texture2D(uMaskTex2, muv);
      vec4 sup = texture2D(uSupport, muv);
      float brush = texture2D(uBrush, muv).r;
      float luma = dot(src, LUMA);
      vec3 outColor = src;

      for (int i = 0; i < 12; i++) {
        if (i >= uLayerCount) break;
        float op = uLayerA[i].x * uMaster;
        if (op < 0.004) continue;
        int ch = int(uLayerB[i].x + 0.5);
        float m = channelMask(ch, m1, m2, sup, brush);
        m = smoothstep(0.35 - uFeather * 0.3, 0.65 + uFeather * 0.3, m);
        if (m < 0.004) continue;
        // Layer gradient falloff (uLayerB.z = gradient mode from MakeupEngine). t is the
        // face-relative Y (0 = face-box top, 1 = face-box bottom): vUv is v-up while the mesh
        // bounds are Y-DOWN, so t = ((1 - vUv.y) - uFaceTopY) / uFaceH - the same convention
        // the hair root gradient uses. Radial/T-zone distances are scaled by the face height
        // so the falloff tracks the detected face size, not the frame size.
        int gradMode = int(uLayerB[i].z + 0.5);
        if (gradMode == 1) {
          // Radial cheek: full strength around the face center, eased toward the box rim.
          float d = distance(vUv, uFaceCenter) / max(uFaceH, 0.05);
          m *= 1.0 - 0.65 * smoothstep(0.20, 0.60, d);
        } else if (gradMode == 2) {
          // Top-anchored: strongest at the face top (roots/forehead), fading to the jaw.
          float t = clamp(((1.0 - vUv.y) - uFaceTopY) / max(uFaceH, 0.05), 0.0, 1.0);
          m *= mix(1.0, 1.0 - t, 0.85);
        } else if (gradMode == 3) {
          // Lip band: peak in the lower third of the face box (mouth line).
          float t = clamp(((1.0 - vUv.y) - uFaceTopY) / max(uFaceH, 0.05), 0.0, 1.0);
          float q = (t - 0.79) / 0.22;
          m *= mix(1.0, exp(-q * q), 0.75);
        } else if (gradMode == 4) {
          // Lid band: peak at the eye line.
          float t = clamp(((1.0 - vUv.y) - uFaceTopY) / max(uFaceH, 0.05), 0.0, 1.0);
          float q = (t - 0.42) / 0.20;
          m *= mix(1.0, exp(-q * q), 0.75);
        } else if (gradMode == 5) {
          // T-zone: center column + forehead band.
          float t = clamp(((1.0 - vUv.y) - uFaceTopY) / max(uFaceH, 0.05), 0.0, 1.0);
          float cx = 1.0 - smoothstep(0.10, 0.28, abs(vUv.x - uFaceCenter.x) / max(uFaceH, 0.05));
          float forehead = 1.0 - smoothstep(0.0, 0.30, t);
          m *= mix(1.0, max(cx * 0.9, forehead), 0.85);
        }
        vec3 layerCol = uLayerColor[i];
        // Skin-tone matching: transfer underlying chroma into the layer color.
        float ct = uLayerB[i].y;
        if (ct > 0.001) {
          float sl = dot(src, LUMA);
          vec3 sc = src - vec3(sl);
          float ll = dot(layerCol, LUMA);
          vec3 lc = layerCol - vec3(ll);
          layerCol = vec3(ll) + mix(lc, sc * 1.1, ct);
        }
        vec3 blended = blend(int(uLayerA[i].y + 0.5), outColor, layerCol);
        outColor = mix(outColor, blended, clamp(m * op, 0.0, 0.92));
        // Matte finish: flatten micro texture under the layer.
        float hfK = 1.0 - uLayerA[i].w * m * op;
        if (uLayerA[i].w > 0.001) {
          vec3 blur = src * 0.6 + texture2D(uTex, vUv + vec2(uTexel.x, 0.0)).rgb * 0.2
                    + texture2D(uTex, vUv - vec2(uTexel.x, 0.0)).rgb * 0.2;
          outColor = mix(outColor, mix(outColor, blur, (1.0 - hfK) * 0.5), 0.85);
        }
        // Gloss finish: specular sparkle.
        if (uLayerA[i].z > 1.5) {
          float spec = pow(clamp(luma, 0.0, 1.0), 7.0) * m * op;
          outColor += vec3(spec * 0.5);
        }
      }
      gl_FragColor = vec4(clamp(outColor, 0.0, 1.0), src4.a);
    }
  """.trimIndent()

  // ------------------------------------------------------------------ hair

  val HAIR_FS = """
    precision mediump float;
    varying vec2 vUv;
    uniform sampler2D uTex;
    uniform sampler2D uBrush;
    uniform vec2 uTexel;
    uniform vec4 uMaskM;
    uniform vec2 uMaskO;
    uniform vec3 uSeedColor;      // sampled hair color inside the strokes
    uniform vec3 uTargetColor;
    uniform vec3 uRootColor;
    uniform float uColorAmount, uSmooth, uFlyaway, uShine, uGrey, uRoot, uHighlight;
    uniform float uDensity, uFrizz, uDetail, uVolume, uFaceTopY, uFaceH;
    uniform float uMaster, uFeather;
    const vec3 LUMA = vec3(0.299, 0.587, 0.114);

    vec2 maskUv() {
      vec2 d = vUv - uMaskO;
      return vec2(uMaskM.x * d.x + uMaskM.y * d.y, uMaskM.z * d.x + uMaskM.w * d.y);
    }

    void main() {
      vec4 src4 = texture2D(uTex, vUv);
      vec3 src = src4.rgb;
      float painted = texture2D(uBrush, maskUv()).r;
      // Chroma keying seeded with the real sampled hair color: keeps the mask on hair strands.
      vec3 diff = src - uSeedColor;
      float chromaDist = length(diff - vec3(dot(diff, LUMA)));
      float key = 1.0 - smoothstep(0.06, 0.16, chromaDist);
      float hair = smoothstep(0.4 - uFeather * 0.3, 0.7 + uFeather * 0.3, painted * key) * uMaster;
      if (hair < 0.004) { gl_FragColor = src4; return; }

      vec3 blurS = (texture2D(uTex, vUv).rgb * 2.0
        + texture2D(uTex, vUv + vec2(uTexel.x, 0.0)).rgb + texture2D(uTex, vUv - vec2(uTexel.x, 0.0)).rgb
        + texture2D(uTex, vUv + vec2(0.0, uTexel.y)).rgb + texture2D(uTex, vUv - vec2(0.0, uTexel.y)).rgb) / 6.0;
      vec3 hf = src - blurS;
      float luma = dot(src, LUMA);
      vec3 outColor = src;

      // Smooth + frizz: micro-texture suppression (flyaway targets the small strands).
      float micro = clamp(length(hf) * 9.0, 0.0, 1.0);
      outColor = mix(outColor, blurS, clamp(hair * (uSmooth * 0.7 + uFrizz * 0.5 + uFlyaway * micro * 0.8), 0.0, 0.85));

      // Color: luminance-preserving recolor (never a flat overlay).
      if (uColorAmount > 0.001) {
        vec3 target = uTargetColor * (0.35 + 0.65 * luma);
        float ll = dot(outColor, LUMA);
        vec3 lc = uTargetColor - vec3(dot(uTargetColor, LUMA));
        vec3 keepLuma = vec3(ll) + lc * 1.15;
        outColor = mix(outColor, keepLuma, clamp(hair * uColorAmount * 0.9, 0.0, 0.92));
      }
      // Grey coverage: low-chroma strands pulled toward the target chroma.
      float luma2 = dot(outColor, LUMA);
      vec3 chroma = outColor - vec3(luma2);
      float grey = 1.0 - clamp(length(chroma) * 5.0, 0.0, 1.0);
      float ll3 = dot(uTargetColor, LUMA);
      vec3 tc = uTargetColor - vec3(ll3);
      outColor = mix(outColor, vec3(luma2) + tc * 1.1, clamp(hair * uGrey * grey * 0.8, 0.0, 0.9));
      // Root color: top-anchored gradient inside the face's top band. uFaceTopY/uFaceH are in
      // frame-normalized Y-DOWN units (RetouchFaceMesh.bounds) while vUv.y is v-up - compare
      // them in the same space or the root gradient lands on the mirrored band.
      float topW = 1.0 - clamp(((1.0 - vUv.y) - uFaceTopY) / max(uFaceH, 0.05), 0.0, 1.0);
      outColor = mix(outColor, uRootColor * (0.3 + 0.7 * luma), clamp(hair * uRoot * topW * 0.85, 0.0, 0.9));
      // Shine: specular band boost.
      outColor += vec3(pow(clamp(luma, 0.0, 1.0), 5.0) * hair * uShine * 0.45);
      // Highlight streaks from the luminance field.
      float streak = smoothstep(0.55, 0.85, luma) * hair * uHighlight * 0.35;
      outColor += vec3(streak);
      // Density: darken near the mask rim (thicker look).
      float rim = clamp(hair * (1.0 - smoothstep(0.0, 0.35, hair)), 0.0, 1.0);
      outColor *= 1.0 - rim * uDensity * 0.3;
      // Volume: root-anchored strand fullness. Strand pixels sit below the local mean
      // luminance - darkening them relative to that mean thickens the hair body, and a
      // small lift of the brighter gaps adds body without flattening. Weighted toward
      // the roots with the same top band (topW) the root color uses.
      if (uVolume > 0.001) {
        float meanL = dot(blurS, LUMA);
        float strand = smoothstep(0.0, 0.12, meanL - luma);
        float gaps = smoothstep(0.015, 0.10, luma - meanL);
        float grad = 0.45 + 0.55 * topW;
        outColor *= 1.0 - clamp(hair * uVolume * grad * strand * 0.38, 0.0, 0.45);
        outColor += vec3(clamp(hair * uVolume * grad * gaps * 0.06, 0.0, 0.06));
      }
      // Detail recovery.
      outColor += hf * hair * uDetail * 1.3;

      gl_FragColor = vec4(clamp(outColor, 0.0, 1.0), src4.a);
    }
  """.trimIndent()

  // ------------------------------------------------------------------ relighting

  val LIGHT_FS = """
    precision highp float;
    varying vec2 vUv;
    uniform sampler2D uTex;
    uniform sampler2D uDepth;     // R = depth proxy (vUv space)
    uniform sampler2D uMaskTex;   // tex1 (R skin)
    uniform sampler2D uMaskTex2;  // tex2 (A foundation - feathered semantic face region)
    uniform vec2 uTexel;
    uniform vec4 uMaskM;
    uniform vec2 uMaskO;
    uniform vec2 uFaceCenter;     // face center (vUv space) - background-balance reference
    uniform vec3 uLightDir;
    uniform float uIntensity, uSoftness, uTemp, uShadow, uHighlight;
    uniform float uRelight3d, uBgBalance, uExposure, uContrast, uFillLight, uMaster, uFeather;
    // Positional relight sources (RelightLights evaluated them at frame time). They are NOT
    // gated by the face mask: the face-masked block above keeps the legacy directional tools,
    // the lights below illuminate any frame location the user points them at (forehead, neck,
    // shoulders, background). MAX_LIGHTS = 6, arrays sized with it.
    uniform int uLightCount;
    uniform vec3 uLPos[6];        // xy = resolved center (vUv), z unused
    uniform vec4 uLShape[6];      // x radiusFraction, y halfExtentX (uv), z halfExtentY (uv), w rotation (rad)
    uniform vec4 uLLook[6];       // x intensity, y feather, z falloff, w temperature
    uniform vec3 uLColor[6];      // linear rgb (temperature pre-applied by the engine)
    const vec3 LUMA = vec3(0.299, 0.587, 0.114);

    vec2 maskUv() {
      vec2 d = vUv - uMaskO;
      return vec2(uMaskM.x * d.x + uMaskM.y * d.y, uMaskM.z * d.x + uMaskM.w * d.y);
    }

    // Accumulated light of every active positional source at uv. Elliptical, rotatable,
    // feathered rim, interior decay shaped by falloff; screen-blended by the caller so the
    // light never clips highlights to white and the skin texture stays visible.
    vec3 positionalLights(vec2 uv) {
      vec3 acc = vec3(0.0);
      for (int i = 0; i < 6; i++) {
        if (i >= uLightCount) break;
        vec4 shape = uLShape[i];
        vec4 look = uLLook[i];
        float hx = max(shape.y, 0.0001);
        float hy = max(shape.z, 0.0001);
        vec2 d = uv - uLPos[i].xy;
        float cr = cos(shape.w); float sr = sin(shape.w);
        vec2 rd = vec2(d.x * cr + d.y * sr, -d.x * sr + d.y * cr);
        float r = length(vec2(rd.x / hx, rd.y / hy));
        if (r >= 1.15) continue;
        // Feathered outer boundary: fw widens the soft rim band (0.02 = near-hard edge).
        float fw = clamp(look.y, 0.02, 1.0);
        float window = 1.0 - smoothstep(1.0 - fw, 1.0, r);
        // Interior decay: falloff 0 = long gentle gradient, 1 = steep center-weighted light.
        float edge = clamp(1.0 - r, 0.0, 1.0);
        float decay = pow(edge, mix(0.55, 3.0, clamp(look.z, 0.0, 1.0)));
        acc += uLColor[i] * (window * decay * clamp(look.x, 0.0, 1.5));
      }
      return acc;
    }

    void main() {
      vec4 src4 = texture2D(uTex, vUv);
      vec3 src = src4.rgb;
      // Seamless gate: ALL face lighting work is masked by the SEMANTIC face region (the
      // feathered foundation mask baked from the real detected face mesh). The old elliptical
      // disc (uFace radii + a 0.55 floor) painted a visible brightened circle pasted over the
      // head - hair, ears and background inside the disc were brightened with it.
      float foundation = texture2D(uMaskTex2, maskUv()).a;
      float face = smoothstep(0.30 - uFeather * 0.2, 0.85 + uFeather * 0.2, foundation) * uMaster;
      if (face < 0.004 && uBgBalance < 0.004 && uLightCount == 0) { gl_FragColor = src4; return; }

      // Normals from the mesh depth proxy (finite differences, no derivatives needed).
      float e = max(uTexel.x, uTexel.y) * 1.5;
      float dl = texture2D(uDepth, vUv - vec2(e, 0.0)).r;
      float dr = texture2D(uDepth, vUv + vec2(e, 0.0)).r;
      float du = texture2D(uDepth, vUv - vec2(0.0, e)).r;
      float dd = texture2D(uDepth, vUv + vec2(0.0, e)).r;
      float zScale = mix(0.35, 0.9, clamp(uRelight3d, 0.0, 1.0));
      vec3 n = normalize(vec3((dl - dr) * 2.0, (dd - du) * 2.0, zScale));

      // Wrap-diffuse with softness + Blinn specular.
      float ndl = dot(n, normalize(uLightDir));
      float wrap = (ndl + uSoftness) / (1.0 + uSoftness);
      float diff = clamp(wrap, 0.0, 1.0) * uIntensity;
      vec3 h = normalize(normalize(uLightDir) + vec3(0.0, 0.0, 1.0));
      float spec = pow(clamp(dot(n, h), 0.0, 1.0), 24.0) * uIntensity * 0.30;
      vec3 tint = vec3(1.0 + uTemp * 0.22, 1.0, 1.0 - uTemp * 0.22);
      vec3 add = tint * (diff * 0.42 + spec);
      // Frontal fill light (Face Light tool), tinted by light temperature.
      add += tint * clamp(n.z, 0.0, 1.0) * uFillLight * 0.30;

      // Face-masked tone work.
      float luma = dot(src, LUMA);
      vec3 c = src;
      c *= 1.0 + uShadow * (1.0 - smoothstep(0.05, 0.4, luma)) * 0.30 * face;
      c *= 1.0 - uHighlight * smoothstep(0.62, 0.95, luma) * 0.28 * face;
      c += add * face;
      c *= mix(vec3(1.0), vec3(1.0 + uTemp * 0.16, 1.0, 1.0 - uTemp * 0.16), face);
      c = (c - 0.5) * (1.0 + uContrast * 0.45 * face) + 0.5;
      c *= 1.0 + uExposure * 0.28 * face;

      // Background light balance: pull background luminance toward the retouched face luma.
      if (uBgBalance > 0.004) {
        float faceLuma = dot(texture2D(uTex, uFaceCenter).rgb, LUMA);
        float bgLuma = dot(c, LUMA);
        float delta = (faceLuma - bgLuma) * uBgBalance * 0.25;
        c += vec3(delta) * (1.0 - face);
      }

      // Positional relight sources, applied after everything else so no legacy face work can
      // counteract them. Screen blend (1 - (1-c)(1-light)) preserves texture and can never
      // blow a channel out to flat white; a plain additive would clip exactly where the user
      // pushes the intensity up.
      if (uLightCount > 0) {
        vec3 lit = clamp(positionalLights(vUv), 0.0, 1.0);
        c = vec3(1.0) - (vec3(1.0) - c) * (vec3(1.0) - lit);
      }

      gl_FragColor = vec4(clamp(c, 0.0, 1.0), src4.a);
    }
  """.trimIndent()

  // ------------------------------------------------------------------ cleanup composite

  val CLEANUP_BLEND_FS = """
    precision mediump float;
    varying vec2 vUv;
    uniform sampler2D uTex;
    uniform sampler2D uFilled;
    uniform sampler2D uMask;      // R = cleanup mask
    uniform float uIntensity;
    uniform float uDetail;        // Detail Reconstruction: boundary high-frequency re-injection
    void main() {
      vec4 src = texture2D(uTex, vUv);
      float m = texture2D(uMask, vUv).r * uIntensity;
      if (m < 0.004) { gl_FragColor = src; return; }
      vec3 filled = texture2D(uFilled, vUv).rgb;
      if (uDetail > 0.004) {
        vec3 blurS = src.rgb * 2.0;
        blurS += texture2D(uTex, vUv + vec2(0.0015, 0.0)).rgb;
        blurS += texture2D(uTex, vUv - vec2(0.0015, 0.0)).rgb;
        blurS += texture2D(uTex, vUv + vec2(0.0, 0.0015)).rgb;
        blurS += texture2D(uTex, vUv - vec2(0.0, 0.0015)).rgb;
        blurS /= 6.0;
        vec3 hf = src.rgb - blurS;
        // Re-inject the ORIGINAL high-frequency texture inside the filled region (strongest at
        // the boundary band so the fill keeps its structure but regains grain).
        float band = smoothstep(0.05, 0.4, m) * (1.0 - smoothstep(0.55, 0.95, m));
        filled += hf * uDetail * 1.4 * max(band, 0.25) * m;
      }
      gl_FragColor = vec4(mix(src.rgb, filled, clamp(m, 0.0, 1.0)), src.a);
    }
  """.trimIndent()

  // ------------------------------------------------------------------ before/after split preview

  /**
   * Preview-only Before & After split-face composite: left half shows original natural skin
   * (uOrigTex), right half shows skin-enhanced & color-adjusted result (uTex), with a
   * sub-texel anti-aliased vertical divider at uSplitX (0..1 in vUv space).
   */
  val SPLIT_COMPARE_FS = """
    precision mediump float;
    varying vec2 vUv;
    uniform sampler2D uTex;
    uniform sampler2D uOrigTex;
    uniform float uSplitX;
    uniform vec2 uTexel;
    void main() {
      vec4 orig = texture2D(uOrigTex, vUv);
      vec4 proc = texture2D(uTex, vUv);
      float aa = max(uTexel.x * 1.5, 0.0015);
      float w = smoothstep(uSplitX - aa, uSplitX + aa, vUv.x);
      gl_FragColor = mix(orig, proc, w);
    }
  """.trimIndent()
}
