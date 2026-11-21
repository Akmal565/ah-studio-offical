package com.example.engine.composition.gpu

/**
 * GLSL Shaders for GPU composition:
 * - Vertex transforms (scaling, rotation, translation, crop)
 * - Color adjustments (brightness, contrast, saturation, exposure, temp, tint, highlights, shadows, vignette, grain, sharpness)
 * - Chroma key in fragment shader
 * - GPU Filter presets via color matrix
 * - Multi-effect transitions
 */
object GpuShaders {

  const val VERTEX_SHADER = """
    uniform mat4 uMVPMatrix;
    uniform mat4 uTexMatrix;
    attribute vec4 aPosition;
    attribute vec4 aTextureCoord;
    varying vec2 vTextureCoord;
    
    void main() {
      gl_Position = uMVPMatrix * aPosition;
      vTextureCoord = (uTexMatrix * aTextureCoord).xy;
    }
  """

  /**
   * Main-video vertex shader with the stabiliser's rolling-shutter row warp. The clip's own transforms and the
   * zoom come in through uMVPMatrix. uWarpMatrix applies the linear skew and perspective; the curved correction (x += qx*y^2, y += qy*y^2 in screen
   * coordinates, i.e. a camera speed that changes inside one frame) is applied per vertex on a subdivided mesh;
   * the stabiliser's shift/rotate (uOuterMatrix) is applied last.
   */
  const val STAB_VERTEX_SHADER = """
    uniform mat4 uMVPMatrix;
    uniform mat4 uOuterMatrix;
    uniform mat4 uWarpMatrix;
    uniform mat4 uTexMatrix;
    uniform vec2 uRowQuad;
    attribute vec4 aPosition;
    attribute vec4 aTextureCoord;
    varying vec2 vTextureCoord;

    void main() {
      vec4 p = uMVPMatrix * aPosition;
      float ys = p.y / p.w;
      // Both terms must use the same input row; do not square an already stretched/projected y.
      vec4 warped = uWarpMatrix * p;
      warped.xy += uRowQuad * ys * ys * p.w;
      gl_Position = uOuterMatrix * warped;
      vTextureCoord = (uTexMatrix * aTextureCoord).xy;
    }
  """

  fun buildFragmentShader(isOes: Boolean): String {
    val extensionHeader = if (isOes) {
      "#extension GL_OES_EGL_image_external : require\nprecision highp float;\n"
    } else {
      "precision highp float;\n"
    }
    val samplerType = if (isOes) "samplerExternalOES" else "sampler2D"

    return """
      $extensionHeader
      varying vec2 vTextureCoord;
      uniform $samplerType uTexture;
      
      // Opacity
      uniform float uOpacity;
      // 1 = texture RGB is already premultiplied (text, stickers). Scale RGB with opacity.
      // 0 = straight alpha (video). SRC_ALPHA blend applies opacity; scaling RGB here darkens twice.
      uniform float uPremultiply;
      // Fix #1 (REMOVE_BG_OVERLAY_AUDIT_2026-11-18.md, defect P1): 1 = the source texture already
      // carries a correct alpha channel produced by the SubjectCutoutStage (an overlay with active
      // Remove BG MODE_TRANSPARENT). The "video frames arrive with A=0" override below would
      // otherwise clamp color.a to 1.0 and composite the overlay as fully opaque, replacing the
      // main track inside the overlay's quad. 0 = the default; the override runs as before.
      uniform float uPreserveAlpha;
      
      // Keyframe Blur & Effect
      uniform float uBlur;
      uniform float uEffectParam;
      // Directional (shutter) motion blur: texture-space displacement over the shutter window
      uniform vec2 uMotionVec;
      
      // Color Adjustments
      uniform float uBrightness;
      uniform float uContrast;
      uniform float uSaturation;
      uniform float uExposure;
      uniform float uTemperature;
      uniform float uTint;
      uniform float uHighlights;
      uniform float uShadows;
      uniform float uWhites;
      uniform float uBlacks;
      uniform float uFade;
      uniform float uAutoEnhance;
      uniform float uHdrBoost;
      uniform float uColorFix;
      uniform float uDenoise;
      uniform float uGlow;
      uniform float uVignette;
      uniform float uGrain;
      uniform float uGrainSeed;
      uniform float uSharpness;
      uniform float uClarity;
      uniform vec2 uTexelSize;
      
      // Filter Color Matrix (4x4) + Offset (vec4)
      uniform mat4 uColorMatrix;
      uniform vec4 uColorOffset;
      uniform int uUseColorMatrix;
      
      // Chroma Key - a line-for-line port of com.example.engine.composition.ChromaKeyMath.
      // Chroma-plane (Rec.709 YCbCr) distance, key-direction spill suppression, foreground opacity and
      // three background modes. toolchain/verify/verify_chroma_key.py checks the two paths agree.
      uniform int uChromaEnabled;
      uniform vec3 uChromaKeyColor;
      #define uKeyColor uChromaKeyColor
      uniform float uChromaSimilarity;
      uniform float uChromaSmoothness;
      uniform float uChromaSpill;
      uniform float uChromaEdge;
      uniform float uChromaFgOpacity;
      uniform int uChromaBgType; // 0=Transparent, 1=SolidColor, 2=Image/Video texture
      uniform vec4 uChromaBgColor;
      uniform sampler2D uChromaBgTex;
      uniform vec2 uChromaBgFit; // cover-fit uv scale: uv = (vTextureCoord - 0.5) * uChromaBgFit + 0.5

      // Shared constants with ChromaKeyMath (see that file for the tuning notes).
      #define CHROMA_LUMA vec3(0.2126, 0.7152, 0.0722)
      #define CHROMA_CB_SCALE 1.8556
      #define CHROMA_CR_SCALE 1.5748
      #define CHROMA_DESATURATED_LUMA_WEIGHT 0.6
      #define CHROMA_MIN_KEY_CHROMA 0.02
      #define CHROMA_SIMILARITY_SCALE 0.45
      #define CHROMA_SOFTNESS_SCALE 0.30
      #define CHROMA_MIN_FEATHER 0.001
      #define CHROMA_MAX_THRESHOLD 0.95

      vec3 chromaOf(vec3 rgb) {
        float y = dot(rgb, CHROMA_LUMA);
        return vec3((rgb.b - y) / CHROMA_CB_SCALE, (rgb.r - y) / CHROMA_CR_SCALE, y);
      }

      float chromaAlpha(vec3 rgb, vec3 key) {
        vec3 px = chromaOf(rgb);
        vec3 kc = chromaOf(key);
        float dcb = px.x - kc.x;
        float dcr = px.y - kc.y;
        float chromaDistance = sqrt(dcb * dcb + dcr * dcr);
        float keyLength = sqrt(kc.x * kc.x + kc.y * kc.y);
        float dist = chromaDistance;
        if (keyLength < CHROMA_MIN_KEY_CHROMA) {
          float dl = (px.z - kc.z) * CHROMA_DESATURATED_LUMA_WEIGHT;
          dist = sqrt(chromaDistance * chromaDistance + dl * dl);
        }
        float threshold = clamp(uChromaSimilarity, 0.0, CHROMA_MAX_THRESHOLD) * CHROMA_SIMILARITY_SCALE;
        float feather = max(CHROMA_MIN_FEATHER, clamp(uChromaSmoothness, 0.0, 1.0) * CHROMA_SOFTNESS_SCALE);
        return smoothstep(threshold, threshold + feather, dist);
      }

      // Spill strength for a pixel that came out of the key with keyedAlpha (see ChromaKeyMath.spillStrength):
      // the global spill slider everywhere, plus the edge-cleanup slider on the soft edge only.
      float chromaSpillStrength(float keyedAlpha) {
        float edge = clamp(uChromaEdge, 0.0, 1.0) * (1.0 - clamp(keyedAlpha, 0.0, 1.0));
        return clamp(clamp(uChromaSpill, 0.0, 1.0) + edge, 0.0, 1.0);
      }

      vec3 chromaSpill(vec3 rgb, vec3 key, float strength) {
        float s = clamp(strength, 0.0, 1.0);
        if (s <= 0.0) return rgb;
        vec3 px = chromaOf(rgb);
        vec3 kc = chromaOf(key);
        float klen = sqrt(kc.x * kc.x + kc.y * kc.y);
        if (klen < 1e-5) return rgb;
        float kx = kc.x / klen;
        float ky = kc.y / klen;
        float projection = px.x * kx + px.y * ky;
        if (projection <= 0.0) return rgb;
        float cb = px.x - kx * projection * s;
        float cr = px.y - ky * projection * s;
        float r = px.z + cr * CHROMA_CR_SCALE;
        float b = px.z + cb * CHROMA_CB_SCALE;
        float g = (px.z - 0.2126 * r - 0.0722 * b) / 0.7152;
        return clamp(vec3(r, g, b), 0.0, 1.0);
      }
      
      // Transitions
      uniform int uTransitionType;
      uniform float uTransitionProgress;
      
      // Blend Mode (0=Normal, 1=Multiply, 2=Screen, 3=Overlay, 4=Darken, 5=Lighten, 6=Color Dodge, 7=Soft Light, 8=Hard Light, 9=Difference, 10=Add)
      uniform int uBlendMode;
      
      // Masking
      uniform int uMaskEnabled;
      uniform int uMaskShape; // 0=None, 1=Rectangle, 2=Circle, 3=Linear, 4=Mirror, 5=Star, 6=Heart
      uniform vec2 uMaskPos;   // (-1f to 1f)
      uniform vec2 uMaskSize;  // (0f to 2f)
      uniform float uMaskRotation; // deg
      uniform float uMaskFeather;  // 0f to 1f
      uniform float uMaskOpacity;  // 0f to 1f
      uniform int uMaskInverted;   // 0 or 1
      
      // Pseudo random generator for grain
      float rand(vec2 co) {
        return fract(sin(dot(co.xy, vec2(12.9898, 78.233))) * 43758.5453);
      }
      
      void main() {
        vec2 clampedCoord = clamp(vTextureCoord, 0.0, 1.0);
        
        vec4 color;
        if (abs(uMotionVec.x) + abs(uMotionVec.y) > 0.0005) {
          vec4 mc = vec4(0.0);
          for (int i = 0; i < 9; i++) {
            float t = float(i) / 8.0 - 0.5;
            mc += texture2D(uTexture, clamp(clampedCoord + uMotionVec * t, 0.0, 1.0));
          }
          color = mc / 9.0;
        } else if (uBlur > 0.005) {
          float bRad = uBlur * 0.02;
          vec4 bc = vec4(0.0);
          bc += texture2D(uTexture, clamp(clampedCoord + vec2(-bRad, -bRad), 0.0, 1.0)) * 0.0625;
          bc += texture2D(uTexture, clamp(clampedCoord + vec2(0.0, -bRad), 0.0, 1.0)) * 0.125;
          bc += texture2D(uTexture, clamp(clampedCoord + vec2(bRad, -bRad), 0.0, 1.0)) * 0.0625;
          bc += texture2D(uTexture, clamp(clampedCoord + vec2(-bRad, 0.0), 0.0, 1.0)) * 0.125;
          bc += texture2D(uTexture, clampedCoord) * 0.25;
          bc += texture2D(uTexture, clamp(clampedCoord + vec2(bRad, 0.0), 0.0, 1.0)) * 0.125;
          bc += texture2D(uTexture, clamp(clampedCoord + vec2(-bRad, bRad), 0.0, 1.0)) * 0.0625;
          bc += texture2D(uTexture, clamp(clampedCoord + vec2(0.0, bRad), 0.0, 1.0)) * 0.125;
          bc += texture2D(uTexture, clamp(clampedCoord + vec2(bRad, bRad), 0.0, 1.0)) * 0.0625;
          color = bc;
        } else if (uSharpness > 0.01) {
          // 4-tap unsharp mask with ColorLookModel.SHARPEN_GAIN (1.5).
          // The old form `c - uSharpness * ((up+down+left+right) - 4.0*c)` is
          // `c + 4.0 * uSharpness * (c - average)`, i.e. 2.67x the preview's gain, which is why
          // exports of sharp projects looked crunchier than the preview.
          vec4 c = texture2D(uTexture, clampedCoord);
          vec4 up = texture2D(uTexture, clamp(clampedCoord + vec2(0.0, uTexelSize.y), 0.0, 1.0));
          vec4 down = texture2D(uTexture, clamp(clampedCoord - vec2(0.0, uTexelSize.y), 0.0, 1.0));
          vec4 left = texture2D(uTexture, clamp(clampedCoord - vec2(uTexelSize.x, 0.0), 0.0, 1.0));
          vec4 right = texture2D(uTexture, clamp(clampedCoord + vec2(uTexelSize.x, 0.0), 0.0, 1.0));
          vec4 average = (up + down + left + right) * 0.25;
          color.rgb = c.rgb + (c.rgb - average.rgb) * (uSharpness * 1.5);
          color.a = c.a;
        } else {
          color = texture2D(uTexture, clampedCoord);
        }

        // Video / OES frames often arrive with A=0. Keep chroma-key free to
        // rewrite alpha; otherwise force opaque so filters cannot export black.
        // Fix #1: skip the override when uPreserveAlpha is set, because the source texture is
        // a SubjectCutoutStage cutout FBO whose alpha channel is a real matte we must keep.
        if (uPremultiply < 0.5 && uChromaEnabled == 0 && uPreserveAlpha < 0.5) {
          color.a = 1.0;
        }

        // Clarity / Super Clarity: mid-tone weighted local contrast (wide-radius unsharp mask)
        if (uClarity > 0.01) {
          vec2 cr = uTexelSize * 3.0;
          vec3 cb = texture2D(uTexture, clamp(clampedCoord + vec2(cr.x, 0.0), 0.0, 1.0)).rgb
                  + texture2D(uTexture, clamp(clampedCoord - vec2(cr.x, 0.0), 0.0, 1.0)).rgb
                  + texture2D(uTexture, clamp(clampedCoord + vec2(0.0, cr.y), 0.0, 1.0)).rgb
                  + texture2D(uTexture, clamp(clampedCoord - vec2(0.0, cr.y), 0.0, 1.0)).rgb
                  + texture2D(uTexture, clamp(clampedCoord + cr, 0.0, 1.0)).rgb
                  + texture2D(uTexture, clamp(clampedCoord - cr, 0.0, 1.0)).rgb
                  + texture2D(uTexture, clamp(clampedCoord + vec2(cr.x, -cr.y), 0.0, 1.0)).rgb
                  + texture2D(uTexture, clamp(clampedCoord + vec2(-cr.x, cr.y), 0.0, 1.0)).rgb;
          cb *= 0.125;
          float cLum = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
          float cMid = 1.0 - abs(cLum * 2.0 - 1.0);
          color.rgb += (color.rgb - cb) * uClarity * 1.5 * (0.35 + 0.65 * cMid);
        }
        
        if (uEffectParam > 0.005) {
          float splitDist = uEffectParam * 0.02;
          float r = texture2D(uTexture, clamp(clampedCoord + vec2(splitDist, 0.0), 0.0, 1.0)).r;
          float g = color.g;
          float b = texture2D(uTexture, clamp(clampedCoord - vec2(splitDist, 0.0), 0.0, 1.0)).b;
          color.rgb = vec3(r, g, b);
        }
        
        // GPU Mask Calculation
        if (uMaskEnabled == 1 && uMaskShape > 0) {
          vec2 centered = vTextureCoord - vec2(0.5) - uMaskPos * vec2(0.5, -0.5);
          float rad = uMaskRotation * 0.0174532925; // deg to rad
          float cosR = cos(rad);
          float sinR = sin(rad);
          vec2 mUv = vec2(cosR * centered.x - sinR * centered.y, sinR * centered.x + cosR * centered.y);
          
          float halfW = max(0.01, uMaskSize.x * 0.5);
          float halfH = max(0.01, uMaskSize.y * 0.5);
          float feather = max(0.001, uMaskFeather * 0.25);
          float maskAlpha = 1.0;
          
          if (uMaskShape == 1) { // RECTANGLE
            float edgeX = smoothstep(halfW + feather, halfW - feather, abs(mUv.x));
            float edgeY = smoothstep(halfH + feather, halfH - feather, abs(mUv.y));
            maskAlpha = edgeX * edgeY;
          } else if (uMaskShape == 2) { // CIRCLE / RADIAL
            float dist = length(mUv / vec2(halfW, halfH));
            maskAlpha = smoothstep(1.0 + feather, 1.0 - feather, dist);
          } else if (uMaskShape == 3) { // LINEAR
            maskAlpha = smoothstep(-feather, feather, mUv.x);
          } else if (uMaskShape == 4) { // MIRROR
            maskAlpha = smoothstep(-feather, feather, abs(mUv.x));
          } else {
            float dist = length(mUv / vec2(halfW, halfH));
            maskAlpha = smoothstep(1.0 + feather, 1.0 - feather, dist);
          }
          
          if (uMaskInverted == 1) {
            maskAlpha = 1.0 - maskAlpha;
          }
          color.a *= maskAlpha * uMaskOpacity;
        }
        
        // 1. Chroma Key removal: chroma-distance key, soft edge, spill suppression, foreground opacity
        //    and the transparent / solid-colour / image-video background modes.
        if (uChromaEnabled == 1) {
          float keyAlpha = chromaAlpha(color.rgb, uKeyColor);
          float subjectAlpha = keyAlpha * clamp(uChromaFgOpacity, 0.0, 1.0);
          vec3 despilled = chromaSpill(color.rgb, uKeyColor, chromaSpillStrength(keyAlpha));
          if (uChromaBgType == 2) {
            vec2 bgUv = clamp((vTextureCoord - 0.5) * uChromaBgFit + 0.5, 0.0, 1.0);
            vec3 bg = texture2D(uChromaBgTex, bgUv).rgb;
            color.rgb = mix(bg, despilled, subjectAlpha);
          } else if (uChromaBgType == 1) {
            color.rgb = mix(uChromaBgColor.rgb, despilled, subjectAlpha);
          } else {
            if (subjectAlpha <= 0.001) {
              discard;
            }
            color.rgb = despilled;
            color.a = color.a * subjectAlpha;
          }
        }
        
        // 2. Exposure & Brightness
        color.rgb = color.rgb * pow(2.0, uExposure) + vec3(uBrightness);
        
        // 3. Contrast
        color.rgb = (color.rgb - 0.5) * uContrast + 0.5;
        
        // 4. Saturation
        float luminance = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
        color.rgb = mix(vec3(luminance), color.rgb, uSaturation);
        
        // 5. Temperature & Tint
        color.r += uTemperature * 0.15;
        color.b -= uTemperature * 0.15;
        color.g -= uTint * 0.12;
        color.r += uTint * 0.08;
        color.b += uTint * 0.08;
        
        // 6. Highlights & Shadows
        // Rec.709 luma and the 0.0/0.6, 0.4/1.0 masks of ColorLookModel, i.e. exactly what the
        // preview shader does. This stage used Rec.601 luma with 0.0/0.5 and 0.5/1.0, which is
        // why graded exports did not match what the editor showed.
        if (abs(uHighlights) > 0.001 || abs(uShadows) > 0.001) {
          float l = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
          float shadowMask = 1.0 - smoothstep(0.0, 0.6, l);
          float highlightMask = smoothstep(0.4, 1.0, l);
          color.rgb += uShadows * shadowMask * 0.2;
          color.rgb += uHighlights * highlightMask * 0.2;
        }

        // 6b. Whites & Blacks
        if (uWhites != 0.0 || uBlacks != 0.0) {
          float l = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
          float whiteW = smoothstep(0.65, 1.0, l);
          float blackW = 1.0 - smoothstep(0.0, 0.35, l);
          color.rgb += vec3(uWhites * whiteW * 0.18 + uBlacks * blackW * 0.18);
        }

        // 6c. Video Quality (same maths as ColorGradingGlEffect / ColorFilterGenerator)
        if (uAutoEnhance > 0.01) {
          float lum = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
          color.rgb = mix(vec3(lum), color.rgb, 1.0 + uAutoEnhance * 0.20);
          color.rgb = (color.rgb - 0.5) * (1.0 + uAutoEnhance * 0.15) + 0.5 + vec3(uAutoEnhance * 0.04);
        }
        if (uHdrBoost > 0.01) {
          float lum = dot(color.rgb, vec3(0.2126, 0.7152, 0.0722));
          color.rgb = mix(vec3(lum), color.rgb, 1.0 + uHdrBoost * 0.25);
          color.rgb = (color.rgb - 0.5) * (1.0 + uHdrBoost * 0.22) + 0.5 + vec3(uHdrBoost * 0.02);
        }
        if (uColorFix > 0.01) {
          color.r *= 1.0 - uColorFix * 0.04;
          color.g *= 1.0 - uColorFix * 0.03;
          color.b *= 1.0 + uColorFix * 0.06;
        }
        if (uDenoise > 0.01) {
          vec3 blur = texture2D(uTexture, clamp(clampedCoord + vec2(uTexelSize.x, 0.0), 0.0, 1.0)).rgb
                    + texture2D(uTexture, clamp(clampedCoord - vec2(uTexelSize.x, 0.0), 0.0, 1.0)).rgb
                    + texture2D(uTexture, clamp(clampedCoord + vec2(0.0, uTexelSize.y), 0.0, 1.0)).rgb
                    + texture2D(uTexture, clamp(clampedCoord - vec2(0.0, uTexelSize.y), 0.0, 1.0)).rgb;
          color.rgb = mix(color.rgb, blur * 0.25, uDenoise * 0.65);
        }
        if (uFade > 0.01) {
          color.rgb = mix(color.rgb, vec3(0.5), uFade * 0.55);
        }

        // 6d. Glow bloom (same taps as ColorGradingGlEffect)
        if (uGlow > 0.01) {
          vec2 gs = uTexelSize * 3.5;
          vec3 blur = texture2D(uTexture, clamp(clampedCoord + vec2(-gs.x, -gs.y), 0.0, 1.0)).rgb * 0.15
                    + texture2D(uTexture, clamp(clampedCoord + vec2( gs.x, -gs.y), 0.0, 1.0)).rgb * 0.15
                    + texture2D(uTexture, clamp(clampedCoord + vec2(-gs.x,  gs.y), 0.0, 1.0)).rgb * 0.15
                    + texture2D(uTexture, clamp(clampedCoord + vec2( gs.x,  gs.y), 0.0, 1.0)).rgb * 0.15
                    + texture2D(uTexture, clampedCoord).rgb * 0.40;
          vec3 bloom = max(blur - 0.35, 0.0) * 1.6;
          color.rgb += bloom * uGlow;
        }
        
        // 7. Color Matrix Filter
        if (uUseColorMatrix == 1) {
          float srcA = color.a;
          color = (uColorMatrix * color) + uColorOffset;
          color.a = srcA;
        }
        
        // 8. Vignette
        if (uVignette > 0.01) {
          vec2 coord = (clampedCoord - 0.5) * 2.0;
          float distFromCenter = length(coord);
          float vig = 1.0 - smoothstep(0.7, 1.4, distFromCenter * (0.8 + uVignette * 0.8));
          color.rgb *= vig;
        }
        
        // 9. Grain
        if (uGrain > 0.01) {
          // Same 0.25 amplitude as the preview and the same seed input, so a frame graded with
          // grain exports the grain pattern the editor showed (preview seeds it from the frame's
          // presentation time; export seeds it from the clip's source time).
          float noise = (rand(clampedCoord + vec2(uGrainSeed * 0.13, uGrainSeed * 0.17)) - 0.5) * uGrain * 0.25;
          color.rgb += vec3(noise);
        }
        
        // 10. Opacity
        color.rgb = clamp(color.rgb, 0.0, 1.0);
        if (uPremultiply > 0.5) {
          color.rgb *= uOpacity;
        }
        color.a *= uOpacity;
        
        gl_FragColor = color;
      }
    """
  }

  const val TRANSITION_FRAGMENT_SHADER = """
    precision highp float;
    varying vec2 vTextureCoord;
    uniform sampler2D uTextureFrom;
    uniform sampler2D uTextureTo;
    uniform float uProgress;
    uniform int uType; // 0=FADE, 1=DISSOLVE, 2=WIPE, 3=SLIDE_LEFT, 4=SLIDE_RIGHT, 5=ZOOM_IN, 6=ZOOM_OUT, 7=SPIN, 8=BLUR, 9=FLASH, 10=GLITCH
    
    float rand(vec2 co) {
      return fract(sin(dot(co.xy, vec2(12.9898, 78.233))) * 43758.5453);
    }
    
    void main() {
      vec2 p = vTextureCoord;
      float pr = clamp(uProgress, 0.0, 1.0);
      
      if (uType == 0) { // FADE
        vec4 from = texture2D(uTextureFrom, p);
        vec4 to = texture2D(uTextureTo, p);
        gl_FragColor = mix(from, to, pr);
      } else if (uType == 1) { // DISSOLVE
        float noise = rand(p);
        if (noise < pr) {
          gl_FragColor = texture2D(uTextureTo, p);
        } else {
          gl_FragColor = texture2D(uTextureFrom, p);
        }
      } else if (uType == 2) { // WIPE
        if (p.x < pr) {
          gl_FragColor = texture2D(uTextureTo, p);
        } else {
          gl_FragColor = texture2D(uTextureFrom, p);
        }
      } else if (uType == 3) { // SLIDE LEFT
        vec2 pTo = p + vec2(1.0 - pr, 0.0);
        vec2 pFrom = p - vec2(pr, 0.0);
        if (p.x < 1.0 - pr) {
          gl_FragColor = texture2D(uTextureFrom, p + vec2(pr, 0.0));
        } else {
          gl_FragColor = texture2D(uTextureTo, p - vec2(1.0 - pr, 0.0));
        }
      } else if (uType == 4) { // SLIDE RIGHT
        if (p.x < pr) {
          gl_FragColor = texture2D(uTextureTo, p + vec2(1.0 - pr, 0.0));
        } else {
          gl_FragColor = texture2D(uTextureFrom, p - vec2(pr, 0.0));
        }
      } else if (uType == 5) { // ZOOM IN
        vec2 center = vec2(0.5, 0.5);
        vec2 pFromZoom = center + (p - center) / (1.0 + pr * 0.8);
        vec2 pToZoom = center + (p - center) * (2.0 - pr);
        vec4 from = texture2D(uTextureFrom, clamp(pFromZoom, 0.0, 1.0));
        vec4 to = texture2D(uTextureTo, clamp(pToZoom, 0.0, 1.0));
        gl_FragColor = mix(from, to, smoothstep(0.3, 0.7, pr));
      } else if (uType == 7) { // SPIN
        float angle = pr * 6.283185;
        float s = sin(angle);
        float c = cos(angle);
        vec2 centered = p - 0.5;
        vec2 rotated = vec2(c * centered.x - s * centered.y, s * centered.x + c * centered.y) + 0.5;
        vec4 from = texture2D(uTextureFrom, clamp(rotated, 0.0, 1.0));
        vec4 to = texture2D(uTextureTo, clamp(p, 0.0, 1.0));
        gl_FragColor = mix(from, to, smoothstep(0.4, 0.6, pr));
      } else if (uType == 8) { // BLUR
        float blurAmt = sin(pr * 3.14159) * 0.04;
        vec4 sumFrom = vec4(0.0);
        vec4 sumTo = vec4(0.0);
        for (int i = -3; i <= 3; i++) {
          vec2 off = vec2(float(i) * blurAmt, 0.0);
          sumFrom += texture2D(uTextureFrom, clamp(p + off, 0.0, 1.0));
          sumTo += texture2D(uTextureTo, clamp(p + off, 0.0, 1.0));
        }
        gl_FragColor = mix(sumFrom / 7.0, sumTo / 7.0, pr);
      } else if (uType == 9) { // FLASH
        vec4 from = texture2D(uTextureFrom, p);
        vec4 to = texture2D(uTextureTo, p);
        float flash = 1.0 - abs(pr - 0.5) * 2.0;
        vec4 blended = mix(from, to, pr);
        gl_FragColor = mix(blended, vec4(1.0), flash * 0.85);
      } else if (uType == 10) { // GLITCH
        float blockY = floor(p.y * 30.0);
        float r = rand(vec2(blockY, pr));
        vec2 offset = vec2(0.0);
        if (r > 0.75) {
          offset.x = (r - 0.75) * 0.15 * sin(pr * 3.14159);
        }
        vec4 from = texture2D(uTextureFrom, clamp(p + offset, 0.0, 1.0));
        vec4 to = texture2D(uTextureTo, clamp(p - offset, 0.0, 1.0));
        gl_FragColor = mix(from, to, pr);
      } else if (uType == 11) { // WHIP PAN
        float blurAmt = sin(pr * 3.14159) * 0.08;
        vec2 pFrom = p - vec2(pr * 1.5, 0.0);
        vec2 pTo = p + vec2((1.0 - pr) * 1.5, 0.0);
        vec4 from = texture2D(uTextureFrom, clamp(pFrom, 0.0, 1.0));
        vec4 to = texture2D(uTextureTo, clamp(pTo, 0.0, 1.0));
        gl_FragColor = mix(from, to, pr);
      } else if (uType == 12) { // ZOOM BLUR
        vec2 center = vec2(0.5);
        float scale = 1.0 + sin(pr * 3.14159) * 0.6;
        vec2 pZoom = center + (p - center) / scale;
        vec4 from = texture2D(uTextureFrom, clamp(pZoom, 0.0, 1.0));
        vec4 to = texture2D(uTextureTo, clamp(p, 0.0, 1.0));
        gl_FragColor = mix(from, to, pr);
      } else if (uType == 13) { // GLITCH WIPE
        float noise = rand(vec2(p.y * 20.0, pr));
        float threshold = pr + (noise - 0.5) * 0.2;
        gl_FragColor = p.x < threshold ? texture2D(uTextureTo, p) : texture2D(uTextureFrom, p);
      } else if (uType == 14) { // LIGHT LEAK
        vec4 from = texture2D(uTextureFrom, p);
        vec4 to = texture2D(uTextureTo, p);
        float leak = sin(pr * 3.14159) * 0.9;
        vec3 leakColor = vec3(1.0, 0.65, 0.3) * leak;
        gl_FragColor = vec4(mix(from.rgb, to.rgb, pr) + leakColor, 1.0);
      } else { // Default blend
        vec4 from = texture2D(uTextureFrom, p);
        vec4 to = texture2D(uTextureTo, p);
        gl_FragColor = mix(from, to, pr);
      }
    }
  """

  const val EFFECT_BLUR = 0
  const val EFFECT_GLOW = 1
  const val EFFECT_MOTION_BLUR = 2
  const val EFFECT_SHAKE = 3
  const val EFFECT_ZOOM = 4
  const val EFFECT_SPIN = 5
  const val EFFECT_FLASH = 6
  const val EFFECT_GLITCH = 7
  const val EFFECT_RGB_SPLIT = 8
  const val EFFECT_DISTORTION = 9
  const val EFFECT_LENS_FLARE = 10
  const val EFFECT_LIGHT_LEAK = 11
  const val EFFECT_VIGNETTE = 12
  const val EFFECT_NOISE = 13
  const val EFFECT_CRT = 14
  const val EFFECT_VHS = 15
  const val EFFECT_THERMAL = 16
  const val EFFECT_BLUEPRINT = 17
  const val EFFECT_ACID_TRIP = 18
  const val EFFECT_POP_ART = 19
  const val EFFECT_SEPIA = 20
  const val EFFECT_POLAROID = 21
  const val EFFECT_OIL_PAINTING = 22
  const val EFFECT_HALFTONE = 23
  const val EFFECT_COMIC = 24
  const val EFFECT_SOLAR_FLARE = 25
  const val EFFECT_BOKEH = 26
  const val EFFECT_PRISM = 27
  const val EFFECT_MIRROR = 28
  const val EFFECT_RIPPLE = 29
  const val EFFECT_PIXELATE = 30

  /** Romantic soft-focus diffusion — its OWN branch, never the plain blur path (the two
   *  presets used to render pixel-identical cards). Blur = uniform resampling of the source;
   *  Soft Focus = partial blur blended over the SHARP base plus a dreamy highlight lift. */
  const val EFFECT_SOFT_FOCUS = 31

  /** Travelling sine-wave displacement — was welded to EFFECT_DISTORTION, which made
   *  "Wave Ripple" and "Barrel Distortion" render pixel-identical previews, exports and
   *  gallery thumbnails (device-proven: identical mean diff vs source). */
  const val EFFECT_WAVE = 32

  /** Radial fisheye bulge — its OWN branch for the same reason as [EFFECT_WAVE]. */
  const val EFFECT_FISHEYE = 33

  /** Club strobe — its OWN branch, never the flash path: welding Strobe to EFFECT_FLASH made
   *  "White Flash" and "RGB Strobe" render pixel-identical previews AND thumbnails (the
   *  emulator-verified gallery distinctness test correctly rejected that). Flash = smooth
   *  3 Hz exponential decay pulse; Strobe = hard 80 ms on / 80 ms off gate, white in the first
   *  half of the 320 ms cycle and cyan in the second (matches the Canvas renderer exactly). */
  const val EFFECT_STROBE = 34

  // ---- Color & Film: five professional film-emulation looks ---------------------------------
  // Each preset is its OWN branch (the welding of look presets to shared branches was the
  // historic "pixel-identical thumbnails" bug class). The maths mirrors FilmLookMath.kt
  // operation-for-operation — the CPU reference the unit tests pin; change both sides together.
  // All five read uEffectParams (per-preset adjustments persisted on EffectClip.paramsJson):
  //   Kodak      = depth, highlights, shadows, grain
  //   Fujifilm   = saturation, shadow tint, highlight softness, grain
  //   CinePrint  = print intensity, halation, shadows, grain
  //   Vintage    = fading, warmth, saturation, grain
  //   Ektachrome = vibrance, contrast, shadows, grain
  const val EFFECT_KODAK = 35
  const val EFFECT_FUJIFILM = 36
  const val EFFECT_CINEPRINT = 37
  const val EFFECT_VINTAGE_STOCK = 38
  const val EFFECT_EKTACHROME = 39

  /**
   * 3D Camera Orbit — a REAL perspective projection of the frame plane rotated about a virtual
   * camera (x' = x·cosθ, z' = x·sinθ, u = x'/(z'+d) — foreshortening and depth divide, NOT a
   * plain zoom; Motion3DMath.orbitProject is the CPU contract). The overscan pre-zoom keeps the
   * rotated plane covering the frame so no fake borders appear.
   * Params: 0 angle, 1 speed, 2 camera distance, 3 vertical tilt.
   */
  const val EFFECT_3D_ORBIT = 40

  val EFFECT_FRAGMENT_SHADER = """
    precision mediump float;
    varying vec2 vTextureCoord;
    uniform sampler2D uTexture;
    uniform int uEffectType;
    uniform float uIntensity; // 0.0 to 1.0
    uniform float uTime;      // elapsed time in seconds
    uniform vec2 uTexelSize;  // 1.0 / (width, height)
    uniform vec4 uEffectParams; // per-preset adjustments (defaults when unset)

    // ---- film-emulation helpers (mirror FilmLookMath.kt — keep in lockstep) --------------------
    float filmHash(vec2 p) {
      return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453);
    }

    // Filmic shoulder: soft-clip highlights above the knee, midtones untouched.
    float filmRollOff(float v, float knee) {
      if (v <= knee) return v;
      float over = (v - knee) / max(0.0001, 1.0 - knee);
      return knee + (1.0 - exp(-over)) * (1.0 - knee);
    }

    // Filmic toe: pull shadows toward the floor with a smooth curve.
    float filmToe(float v, float floorVal) {
      return floorVal + (1.0 - floorVal) * v;
    }

    // Lift blacks (faded/aged prints).
    float fadedBlacks(float v, float fade) {
      return fade + v * (1.0 - fade);
    }

    // Gentle S-contrast around the 0.5 pivot (linear mixed with smoothstep).
    float filmContrast(float v, float amount) {
      float x = clamp(v, 0.0, 1.0);
      float smooth = x * x * (3.0 - 2.0 * x);
      return mix(x, smooth, amount);
    }

    // Animated film grain centred on mid-grey (hash noise, time-varying).
    float filmGrain(vec2 uv, float timeSec, float amount) {
      if (amount <= 0.0) return 0.0;
      float n = filmHash(vec2(uv.x * 1542.327 + timeSec * 47.1, uv.y * 982.731 + timeSec * 23.7));
      return (n - 0.5) * amount * 0.55;
    }

    // Halation: bright pixels bleed a red-orange glow outward (light bouncing off the film
    // base back through the emulsion). 8-tap bright-pass neighbourhood, red-weighted.
    // GLSL ES 1.00-safe: constant loop bound, no continue/break; the 9th (centre) tap is
    // zero-weighted instead of skipped.
    vec3 filmHalation(vec2 uv, float radius, float amount) {
      if (amount <= 0.0) return vec3(0.0);
      float acc = 0.0;
      for (int i = 0; i < 9; i++) {
        float fi = float(i);
        vec2 dir = vec2(floor(fi / 3.0) - 1.0, mod(fi, 3.0) - 1.0);
        float centre = step(dir.x * dir.x + dir.y * dir.y, 0.25); // 1 only for the centre tap
        vec3 tap = texture2D(uTexture, clamp(uv + dir * radius, 0.0, 1.0)).rgb;
        float bright = max(max(tap.r, max(tap.g, tap.b)) - 0.55, 0.0);
        acc += bright * (1.0 - centre);
      }
      float avg = acc * 0.125;
      return vec3(avg, avg * 0.5, avg * 0.25) * amount * 1.8;
    }

    // Vintage vignette falloff (aspect-compensated radius², strength 0..1).
    float filmVignette(vec2 uv, float strength) {
      if (strength <= 0.0) return 1.0;
      vec2 d = vec2((uv.x - 0.5) * 1.13, uv.y - 0.5);
      float dist = d.x * d.x + d.y * d.y;
      return clamp(1.0 - strength * 0.85 * dist, 0.0, 1.0);
    }

    void main() {
      vec2 uv = vTextureCoord;
      float intensity = clamp(uIntensity, 0.0, 1.0);
      
      if (uEffectType == $EFFECT_BLUR) {
        float rad = intensity * 14.0 * uTexelSize.x;
        vec4 sum = vec4(0.0);
        sum += texture2D(uTexture, clamp(uv + vec2(-rad * 1.5, -rad * 1.5), 0.0, 1.0)) * 0.05;
        sum += texture2D(uTexture, clamp(uv + vec2(0.0, -rad), 0.0, 1.0)) * 0.12;
        sum += texture2D(uTexture, clamp(uv + vec2(rad * 1.5, -rad * 1.5), 0.0, 1.0)) * 0.05;
        sum += texture2D(uTexture, clamp(uv + vec2(-rad, 0.0), 0.0, 1.0)) * 0.12;
        sum += texture2D(uTexture, uv) * 0.32;
        sum += texture2D(uTexture, clamp(uv + vec2(rad, 0.0), 0.0, 1.0)) * 0.12;
        sum += texture2D(uTexture, clamp(uv + vec2(-rad * 1.5, rad * 1.5), 0.0, 1.0)) * 0.05;
        sum += texture2D(uTexture, clamp(uv + vec2(0.0, rad), 0.0, 1.0)) * 0.12;
        sum += texture2D(uTexture, clamp(uv + vec2(rad * 1.5, rad * 1.5), 0.0, 1.0)) * 0.05;
        gl_FragColor = vec4(clamp(sum.rgb, 0.0, 1.0), sum.a);
        return;
      }

      if (uEffectType == $EFFECT_SOFT_FOCUS) {
        // Diffusion, not blur: keep the sharp base visible, blend a soft gaussian over it and
        // lift the highlights with the blurred halo — the classic romantic soft-focus look.
        float rad = intensity * 9.0 * uTexelSize.x;
        vec4 halo = vec4(0.0);
        halo += texture2D(uTexture, clamp(uv + vec2(-rad, -rad), 0.0, 1.0)) * 0.125;
        halo += texture2D(uTexture, clamp(uv + vec2(0.0, -rad), 0.0, 1.0)) * 0.125;
        halo += texture2D(uTexture, clamp(uv + vec2(rad, -rad), 0.0, 1.0)) * 0.125;
        halo += texture2D(uTexture, clamp(uv + vec2(-rad, 0.0), 0.0, 1.0)) * 0.125;
        halo += texture2D(uTexture, clamp(uv + vec2(rad, 0.0), 0.0, 1.0)) * 0.125;
        halo += texture2D(uTexture, clamp(uv + vec2(-rad, rad), 0.0, 1.0)) * 0.125;
        halo += texture2D(uTexture, clamp(uv + vec2(0.0, rad), 0.0, 1.0)) * 0.125;
        halo += texture2D(uTexture, clamp(uv + vec2(rad, rad), 0.0, 1.0)) * 0.125;
        vec4 base = texture2D(uTexture, uv);
        float mixAmt = clamp(0.2 + intensity * 0.6, 0.0, 0.9);
        vec3 soft = mix(base.rgb, halo.rgb, mixAmt);
        soft += halo.rgb * (0.10 + 0.22 * intensity);
        gl_FragColor = vec4(clamp(soft, 0.0, 1.0), base.a);
        return;
      }
      
      if (uEffectType == $EFFECT_GLOW) {
        vec4 baseColor = texture2D(uTexture, uv);
        float rad = intensity * 12.0 * uTexelSize.x;
        vec4 bloom = vec4(0.0);
        bloom += max(texture2D(uTexture, clamp(uv + vec2(-rad, -rad), 0.0, 1.0)) - 0.45, vec4(0.0)) * 0.125;
        bloom += max(texture2D(uTexture, clamp(uv + vec2(rad, -rad), 0.0, 1.0)) - 0.45, vec4(0.0)) * 0.125;
        bloom += max(texture2D(uTexture, clamp(uv + vec2(-rad, rad), 0.0, 1.0)) - 0.45, vec4(0.0)) * 0.125;
        bloom += max(texture2D(uTexture, clamp(uv + vec2(rad, rad), 0.0, 1.0)) - 0.45, vec4(0.0)) * 0.125;
        bloom += max(texture2D(uTexture, clamp(uv + vec2(0.0, -rad * 1.5), 0.0, 1.0)) - 0.45, vec4(0.0)) * 0.125;
        bloom += max(texture2D(uTexture, clamp(uv + vec2(0.0, rad * 1.5), 0.0, 1.0)) - 0.45, vec4(0.0)) * 0.125;
        bloom += max(texture2D(uTexture, clamp(uv + vec2(-rad * 1.5, 0.0), 0.0, 1.0)) - 0.45, vec4(0.0)) * 0.125;
        bloom += max(texture2D(uTexture, clamp(uv + vec2(rad * 1.5, 0.0), 0.0, 1.0)) - 0.45, vec4(0.0)) * 0.125;
        vec3 glowColor = bloom.rgb * vec3(1.2, 1.1, 1.3) * (intensity * 2.8);
        gl_FragColor = vec4(clamp(baseColor.rgb + glowColor, 0.0, 1.0), baseColor.a);
        return;
      }
      
      if (uEffectType == $EFFECT_MOTION_BLUR) {
        vec2 dir = vec2(cos(uTime * 2.0), sin(uTime * 2.0) * 0.6) * (intensity * 0.035);
        vec4 sum = vec4(0.0);
        for (int i = -4; i <= 4; i++) {
          vec2 offset = dir * (float(i) / 4.0);
          sum += texture2D(uTexture, clamp(uv + offset, 0.0, 1.0));
        }
        vec4 res = sum / 9.0;
        gl_FragColor = vec4(clamp(res.rgb, 0.0, 1.0), res.a);
        return;
      }
      
      if (uEffectType == $EFFECT_SHAKE) {
        vec2 shakeOffset = vec2(
          sin(uTime * 42.0) * 0.6 + sin(uTime * 85.0) * 0.4,
          cos(uTime * 50.0) * 0.6 + cos(uTime * 95.0) * 0.4
        ) * (intensity * 0.04);
        vec4 col = texture2D(uTexture, clamp(uv + shakeOffset, 0.0, 1.0));
        gl_FragColor = vec4(clamp(col.rgb, 0.0, 1.0), col.a);
        return;
      }
      
      if (uEffectType == $EFFECT_ZOOM) {
        float zoom = 1.0 + (sin(uTime * 7.0) * 0.5 + 0.5) * (intensity * 0.35);
        vec2 centered = (uv - 0.5) / zoom + 0.5;
        vec4 col = texture2D(uTexture, clamp(centered, 0.0, 1.0));
        gl_FragColor = vec4(clamp(col.rgb, 0.0, 1.0), col.a);
        return;
      }
      
      if (uEffectType == $EFFECT_SPIN) {
        float angle = sin(uTime * 3.5) * (intensity * 0.4);
        float s = sin(angle);
        float c = cos(angle);
        vec2 centered = uv - 0.5;
        vec2 rotated = vec2(c * centered.x - s * centered.y, s * centered.x + c * centered.y) + 0.5;
        vec4 col = texture2D(uTexture, clamp(rotated, 0.0, 1.0));
        gl_FragColor = vec4(clamp(col.rgb, 0.0, 1.0), col.a);
        return;
      }
      
      if (uEffectType == $EFFECT_FLASH) {
        float flashPhase = fract(uTime * 3.0);
        float flashDecay = 1.0 - flashPhase;
        float flashStrength = flashDecay * flashDecay * flashDecay * intensity;
        vec4 col = texture2D(uTexture, uv);
        gl_FragColor = vec4(clamp(mix(col.rgb, vec3(1.0), flashStrength), 0.0, 1.0), col.a);
        return;
      }

      if (uEffectType == $EFFECT_STROBE) {
        // Same gate/colour schedule as the Canvas VideoEffectRenderer (that one counts
        // milliseconds; this uTime is seconds): on for the first 80 ms of every 160 ms, white in
        // the first half of the 320 ms colour cycle and cyan in the second; on = 90% overlay,
        // off = 20% overlay.
        float strobeOn = step(mod(uTime, 0.16), 0.08);
        vec3 strobeColor = mix(vec3(0.0, 1.0, 1.0), vec3(1.0), step(mod(uTime, 0.32), 0.16));
        float strobeStrength = mix(0.196, 0.902, strobeOn) * intensity;
        vec4 col = texture2D(uTexture, uv);
        gl_FragColor = vec4(clamp(mix(col.rgb, strobeColor, strobeStrength), 0.0, 1.0), col.a);
        return;
      }
      
      if (uEffectType == $EFFECT_GLITCH) {
        float sliceY = floor(uv.y * 32.0);
        float sliceNoise = fract(sin(dot(vec2(sliceY, floor(uTime * 14.0)), vec2(12.9898, 78.233))) * 43758.5453);
        float glitchShift = 0.0;
        if (sliceNoise > 0.62) {
          glitchShift = (sliceNoise - 0.62) * 0.18 * intensity;
        }
        vec2 uvR = clamp(uv + vec2(glitchShift + 0.015 * intensity, 0.0), 0.0, 1.0);
        vec2 uvG = clamp(uv + vec2(glitchShift, 0.0), 0.0, 1.0);
        vec2 uvB = clamp(uv + vec2(glitchShift - 0.015 * intensity, 0.0), 0.0, 1.0);
        float r = texture2D(uTexture, uvR).r;
        float g = texture2D(uTexture, uvG).g;
        float b = texture2D(uTexture, uvB).b;
        float a = texture2D(uTexture, uvG).a;
        gl_FragColor = vec4(clamp(vec3(r, g, b), 0.0, 1.0), a);
        return;
      }
      
      if (uEffectType == $EFFECT_RGB_SPLIT) {
        vec2 offset = vec2(intensity * 0.032, 0.0);
        float r = texture2D(uTexture, clamp(uv + offset, 0.0, 1.0)).r;
        float g = texture2D(uTexture, uv).g;
        float b = texture2D(uTexture, clamp(uv - offset, 0.0, 1.0)).b;
        float a = texture2D(uTexture, uv).a;
        gl_FragColor = vec4(clamp(vec3(r, g, b), 0.0, 1.0), a);
        return;
      }
      
      if (uEffectType == $EFFECT_DISTORTION) {
        // Barrel Distortion: a true radial warp (UVs pushed outward with r^2), breathing with
        // time — NOT the travelling wave below; the two presets must never look identical.
        vec2 dc = uv - vec2(0.5);
        float r2 = dot(dc, dc);
        float barrel = 0.38 * intensity * (0.75 + 0.25 * sin(uTime * 2.0));
        vec2 duv = 0.5 + dc * (1.0 + barrel * r2);
        vec4 col = texture2D(uTexture, clamp(duv, 0.0, 1.0));
        gl_FragColor = vec4(clamp(col.rgb, 0.0, 1.0), col.a);
        return;
      }

      if (uEffectType == $EFFECT_WAVE) {
        // Wave Ripple: a travelling sine displacement over the source (the original
        // EFFECT_DISTORTION math, kept verbatim so the preset keeps its established look).
        vec2 wave = vec2(
          sin(uv.y * 28.0 + uTime * 6.0),
          cos(uv.x * 28.0 + uTime * 6.0)
        ) * (0.028 * intensity);
        vec4 col = texture2D(uTexture, clamp(uv + wave, 0.0, 1.0));
        gl_FragColor = vec4(clamp(col.rgb, 0.0, 1.0), col.a);
        return;
      }

      if (uEffectType == $EFFECT_FISHEYE) {
        // Fisheye: pixels are pulled toward the centre inside a 0.7 radius (a magnifying
        // bulge), falling off smoothly to the untouched frame at the edges.
        vec2 fc = uv - vec2(0.5);
        float fr = length(fc);
        float bulge = 1.0 + intensity * 0.55 * (1.0 - smoothstep(0.0, 0.7, fr));
        vec2 fuv = 0.5 + fc / bulge;
        vec4 col = texture2D(uTexture, clamp(fuv, 0.0, 1.0));
        gl_FragColor = vec4(clamp(col.rgb, 0.0, 1.0), col.a);
        return;
      }

      if (uEffectType == $EFFECT_RIPPLE) {
        vec2 c = uv - vec2(0.5);
        float dist = length(c);
        float rip = sin(dist * 35.0 - uTime * 8.0) * (0.02 * intensity);
        vec2 ripUv = uv + (dist > 0.001 ? (c / dist) * rip : vec2(0.0));
        vec4 col = texture2D(uTexture, clamp(ripUv, 0.0, 1.0));
        gl_FragColor = vec4(clamp(col.rgb, 0.0, 1.0), col.a);
        return;
      }
      
      if (uEffectType == $EFFECT_LENS_FLARE) {
        vec4 base = texture2D(uTexture, uv);
        vec2 flareCenter = vec2(0.42 + sin(uTime * 0.9) * 0.18, 0.36 + cos(uTime * 0.7) * 0.12);
        float dist = distance(uv, flareCenter);
        float star = pow(max(0.0, 1.0 - dist * 3.2), 2.0);
        float streak = pow(max(0.0, 1.0 - abs(uv.y - flareCenter.y) * 28.0), 4.0) *
                       pow(max(0.0, 1.0 - abs(uv.x - flareCenter.x) * 1.6), 1.5);
        // Band-pass halo: ascending edges + 1-minus for the falling side (descending
        // smoothstep edges are undefined per GLSL ES).
        float halo = smoothstep(0.32, 0.36, dist) * (1.0 - smoothstep(0.36, 0.40, dist)) * 0.7;
        vec3 flareCol = (vec3(1.0, 0.88, 0.55) * (star + streak * 1.6) + vec3(0.45, 0.75, 1.0) * halo) * (intensity * 1.4);
        gl_FragColor = vec4(clamp(base.rgb + flareCol, 0.0, 1.0), base.a);
        return;
      }
      
      if (uEffectType == $EFFECT_LIGHT_LEAK) {
        vec4 base = texture2D(uTexture, uv);
        float leak1 = 1.0 - smoothstep(0.05, 0.75, distance(uv, vec2(0.12 + sin(uTime * 0.75) * 0.08, 0.12)));
        float leak2 = 1.0 - smoothstep(0.15, 0.85, distance(uv, vec2(0.88, 0.82 + cos(uTime * 0.85) * 0.08)));
        vec3 leakColor1 = vec3(1.0, 0.62, 0.25) * leak1 * 1.3;
        vec3 leakColor2 = vec3(1.0, 0.25, 0.55) * leak2 * 1.0;
        vec3 totalLeak = (leakColor1 + leakColor2) * intensity;
        gl_FragColor = vec4(clamp(base.rgb + totalLeak, 0.0, 1.0), base.a);
        return;
      }

      if (uEffectType == $EFFECT_VIGNETTE) {
        vec4 col = texture2D(uTexture, uv);
        vec2 d = uv - vec2(0.5);
        float vig = 1.0 - smoothstep(0.25, 0.8, length(d) * (1.2 + intensity * 0.8));
        gl_FragColor = vec4(col.rgb * vig, col.a);
        return;
      }

      if (uEffectType == $EFFECT_NOISE) {
        vec4 col = texture2D(uTexture, uv);
        float n = fract(sin(dot(uv + vec2(fract(uTime * 17.0), fract(uTime * 23.0)), vec2(12.9898, 78.233))) * 43758.5453);
        vec3 noisy = mix(col.rgb, col.rgb + (vec3(n) - 0.5) * 0.35, intensity);
        gl_FragColor = vec4(clamp(noisy, 0.0, 1.0), col.a);
        return;
      }

      if (uEffectType == $EFFECT_CRT) {
        float scanline = sin(uv.y * 360.0 + uTime * 10.0) * 0.12 * intensity;
        vec4 col = texture2D(uTexture, uv);
        vec3 crt = (col.rgb - scanline) * vec3(0.95, 1.05, 0.95);
        gl_FragColor = vec4(clamp(crt, 0.0, 1.0), col.a);
        return;
      }

      if (uEffectType == $EFFECT_VHS) {
        float scanY = floor(uv.y * 120.0);
        float tapeNoise = fract(sin(dot(vec2(scanY, floor(uTime * 8.0)), vec2(12.9898, 78.233))) * 43758.5453);
        float shift = (tapeNoise > 0.85) ? (tapeNoise - 0.85) * 0.05 * intensity : 0.0;
        vec2 vUv = clamp(uv + vec2(shift, 0.0), 0.0, 1.0);
        float r = texture2D(uTexture, clamp(vUv + vec2(0.008 * intensity, 0.0), 0.0, 1.0)).r;
        float g = texture2D(uTexture, vUv).g;
        float b = texture2D(uTexture, clamp(vUv - vec2(0.008 * intensity, 0.0), 0.0, 1.0)).b;
        vec3 vhs = mix(vec3(r, g, b), vec3(r * 1.1, g * 0.95, b * 0.8), 0.4);
        gl_FragColor = vec4(clamp(vhs, 0.0, 1.0), 1.0);
        return;
      }

      if (uEffectType == $EFFECT_THERMAL) {
        vec4 col = texture2D(uTexture, uv);
        float luma = dot(col.rgb, vec3(0.299, 0.587, 0.114));
        vec3 thermal;
        if (luma < 0.33) {
          thermal = mix(vec3(0.0, 0.0, 0.8), vec3(0.0, 0.8, 0.8), luma * 3.0);
        } else if (luma < 0.66) {
          thermal = mix(vec3(0.0, 0.8, 0.8), vec3(1.0, 0.9, 0.0), (luma - 0.33) * 3.0);
        } else {
          thermal = mix(vec3(1.0, 0.9, 0.0), vec3(1.0, 0.1, 0.0), (luma - 0.66) * 3.0);
        }
        gl_FragColor = vec4(mix(col.rgb, thermal, intensity), col.a);
        return;
      }

      if (uEffectType == $EFFECT_BLUEPRINT) {
        vec4 col = texture2D(uTexture, uv);
        float luma = dot(col.rgb, vec3(0.299, 0.587, 0.114));
        vec3 bp = vec3(0.05, 0.25, 0.75) + vec3(luma * 0.8);
        gl_FragColor = vec4(mix(col.rgb, bp, intensity), col.a);
        return;
      }

      if (uEffectType == $EFFECT_ACID_TRIP) {
        vec4 col = texture2D(uTexture, uv);
        float angle = uTime * 3.0 * intensity;
        vec3 rotated = vec3(
          col.r * cos(angle) - col.g * sin(angle),
          col.r * sin(angle) + col.g * cos(angle),
          col.b
        );
        gl_FragColor = vec4(clamp(abs(rotated), 0.0, 1.0), col.a);
        return;
      }

      if (uEffectType == $EFFECT_POP_ART) {
        vec4 col = texture2D(uTexture, uv);
        vec3 pop = vec3(
          step(0.4, col.r),
          step(0.4, col.g),
          step(0.4, col.b)
        );
        gl_FragColor = vec4(mix(col.rgb, pop, intensity), col.a);
        return;
      }

      if (uEffectType == $EFFECT_SEPIA) {
        vec4 col = texture2D(uTexture, uv);
        vec3 sepia = vec3(
          dot(col.rgb, vec3(0.393, 0.769, 0.189)),
          dot(col.rgb, vec3(0.349, 0.686, 0.168)),
          dot(col.rgb, vec3(0.272, 0.534, 0.131))
        );
        gl_FragColor = vec4(mix(col.rgb, sepia, intensity), col.a);
        return;
      }

      if (uEffectType == $EFFECT_POLAROID) {
        vec4 col = texture2D(uTexture, uv);
        vec3 pol = col.rgb * vec3(1.15, 1.05, 0.88) + vec3(0.05, 0.04, 0.01);
        gl_FragColor = vec4(mix(col.rgb, clamp(pol, 0.0, 1.0), intensity), col.a);
        return;
      }

      if (uEffectType == $EFFECT_OIL_PAINTING) {
        vec2 p = floor(uv / (uTexelSize * 3.0)) * (uTexelSize * 3.0);
        vec4 col = texture2D(uTexture, p);
        gl_FragColor = vec4(mix(texture2D(uTexture, uv).rgb, col.rgb, intensity), col.a);
        return;
      }

      if (uEffectType == $EFFECT_HALFTONE) {
        vec4 col = texture2D(uTexture, uv);
        float luma = dot(col.rgb, vec3(0.299, 0.587, 0.114));
        vec2 dotPos = fract(uv / (uTexelSize * 6.0)) - vec2(0.5);
        float circle = length(dotPos);
        float radius = (1.0 - luma) * 0.65;
        float dotCol = step(radius, circle);
        gl_FragColor = vec4(mix(col.rgb, vec3(dotCol), intensity), col.a);
        return;
      }

      if (uEffectType == $EFFECT_COMIC) {
        vec4 col = texture2D(uTexture, uv);
        vec3 q = floor(col.rgb * 4.0) / 4.0;
        gl_FragColor = vec4(mix(col.rgb, q, intensity), col.a);
        return;
      }

      if (uEffectType == $EFFECT_SOLAR_FLARE) {
        vec4 col = texture2D(uTexture, uv);
        vec2 center = vec2(0.5 + sin(uTime * 0.8) * 0.2, 0.5 + cos(uTime * 0.8) * 0.2);
        float d = distance(uv, center);
        vec3 flare = vec3(1.0, 0.5, 0.1) * (1.0 - smoothstep(0.0, 0.6, d)) * intensity * 1.5;
        gl_FragColor = vec4(clamp(col.rgb + flare, 0.0, 1.0), col.a);
        return;
      }

      if (uEffectType == $EFFECT_BOKEH) {
        vec4 col = texture2D(uTexture, uv);
        float d1 = distance(uv, vec2(0.2 + sin(uTime * 0.5) * 0.1, 0.3 + cos(uTime * 0.5) * 0.1));
        float d2 = distance(uv, vec2(0.8 - sin(uTime * 0.4) * 0.1, 0.7 - cos(uTime * 0.4) * 0.1));
        float b1 = 1.0 - smoothstep(0.02, 0.18, d1);
        float b2 = 1.0 - smoothstep(0.03, 0.22, d2);
        vec3 bokeh = (vec3(1.0, 0.8, 0.4) * b1 + vec3(0.4, 0.8, 1.0) * b2) * (intensity * 0.8);
        gl_FragColor = vec4(clamp(col.rgb + bokeh, 0.0, 1.0), col.a);
        return;
      }

      if (uEffectType == $EFFECT_PRISM) {
        vec4 col = texture2D(uTexture, uv);
        float r = texture2D(uTexture, clamp(uv + vec2(0.012 * intensity, 0.008 * intensity), 0.0, 1.0)).r;
        float g = texture2D(uTexture, uv).g;
        float b = texture2D(uTexture, clamp(uv - vec2(0.012 * intensity, 0.008 * intensity), 0.0, 1.0)).b;
        gl_FragColor = vec4(vec3(r, g, b), col.a);
        return;
      }

      if (uEffectType == $EFFECT_MIRROR) {
        vec2 mUv = uv;
        if (mUv.x > 0.5) mUv.x = 1.0 - mUv.x;
        vec4 col = texture2D(uTexture, mUv);
        gl_FragColor = mix(texture2D(uTexture, uv), col, intensity);
        return;
      }

      if (uEffectType == $EFFECT_PIXELATE) {
        // Real mosaic: sample the centre of every block of a grid whose density the intensity
        // drives (low intensity = fine grid, high = chunky). Square blocks regardless of aspect.
        float blocks = mix(180.0, 10.0, clamp(intensity, 0.0, 1.0));
        float countX = max(blocks, 2.0);
        float countY = max(countX * uTexelSize.x / max(uTexelSize.y, 0.0001), 2.0);
        vec2 grid = vec2(countX, countY);
        vec2 cellUv = (floor(uv * grid) + 0.5) / grid;
        vec4 pix = texture2D(uTexture, clamp(cellUv, 0.0, 1.0));
        gl_FragColor = vec4(clamp(pix.rgb, 0.0, 1.0), pix.a);
        return;
      }

      // ---- Color & Film: five film-emulation looks (mirrors FilmLookMath.kt — keep in lockstep)
      if (uEffectType == $EFFECT_KODAK) {
        // Kodak film: warm highlights, natural skin, soft roll-off, rich shadows, halation+grain.
        // Params: 0 depth, 1 highlights, 2 shadows, 3 grain.
        float depth = uEffectParams.x;
        float highs = uEffectParams.y;
        float shadows = uEffectParams.z;
        float grainAmt = uEffectParams.w;
        vec4 base = texture2D(uTexture, uv);
        float r = filmContrast(base.r, 0.35 + shadows * 0.30);
        float g = filmContrast(base.g, 0.30 + shadows * 0.25);
        float b = filmContrast(base.b, 0.30 + shadows * 0.25);
        r = filmToe(r, 0.035 * (0.5 + shadows));
        g = filmToe(g, 0.030 * (0.5 + shadows));
        b = filmToe(b, 0.045 * (0.5 + shadows));
        r = filmRollOff(r, 0.72 + highs * 0.16);
        g = filmRollOff(g, 0.74 + highs * 0.16);
        b = filmRollOff(b, 0.78 + highs * 0.16);
        float d = 0.25 + depth * 0.55;
        b *= 1.0 - d * 0.14;
        g *= 1.0 - d * 0.04;
        r *= 1.0 + d * 0.08;
        vec3 hal = filmHalation(uv, 6.0 * uTexelSize.x, 0.30 + depth * 0.45);
        r += hal.r; g += hal.g; b += hal.b;
        float gr = filmGrain(uv, uTime, grainAmt * 0.9);
        r += gr; g += gr * 0.9; b += gr * 0.8;
        vec3 outc = mix(base.rgb, vec3(r, g, b), intensity);
        gl_FragColor = vec4(clamp(outc, 0.0, 1.0), base.a);
        return;
      }

      if (uEffectType == $EFFECT_FUJIFILM) {
        // Fujifilm film: natural green-cyan rendering, soft highlights, rich separation, fine grain.
        // Params: 0 saturation, 1 shadow tint, 2 highlight softness, 3 grain.
        float sat = uEffectParams.x;
        float tint = uEffectParams.y;
        float soft = uEffectParams.z;
        float grainAmt = uEffectParams.w;
        vec4 base = texture2D(uTexture, uv);
        float r = filmContrast(base.r, 0.30);
        float g = filmContrast(base.g, 0.32);
        float b = filmContrast(base.b, 0.30);
        float knee = 0.68 + soft * 0.20;
        r = filmRollOff(r, knee);
        g = filmRollOff(g, knee + 0.02);
        b = filmRollOff(b, knee + 0.04);
        float t = 0.012 + tint * 0.05;
        r = filmToe(r, t * 0.6);
        g = filmToe(g, t * 1.2);
        b = filmToe(b, t);
        float luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        float s = 0.85 + sat * 0.65;
        r = luma + (r - luma) * s;
        g = luma + (g - luma) * s;
        b = luma + (b - luma) * s;
        float gr = filmGrain(uv, uTime, grainAmt * 0.55);
        vec3 graded = vec3(r + gr, g + gr * 0.9, b + gr * 0.8);
        vec3 outc = mix(base.rgb, graded, intensity);
        gl_FragColor = vec4(clamp(outc, 0.0, 1.0), base.a);
        return;
      }

      if (uEffectType == $EFFECT_CINEPRINT) {
        // CinePrint: film-print contrast, deep cinematic shadows, smooth highlight compression,
        // pronounced halation. Params: 0 print intensity, 1 halation, 2 shadows, 3 grain.
        float print = uEffectParams.x;
        float halAmt = uEffectParams.y;
        float shadows = uEffectParams.z;
        float grainAmt = uEffectParams.w;
        vec4 base = texture2D(uTexture, uv);
        float contrast = 0.45 + print * 0.45;
        float r = filmContrast(base.r, contrast);
        float g = filmContrast(base.g, contrast);
        float b = filmContrast(base.b, contrast);
        float toe = 0.02 + shadows * 0.05;
        r = filmToe(r, toe * 0.8);
        g = filmToe(g, toe);
        b = filmToe(b, toe * 1.15);
        r = filmRollOff(r, 0.70);
        g = filmRollOff(g, 0.72);
        b = filmRollOff(b, 0.74);
        vec3 hal = filmHalation(uv, 7.0 * uTexelSize.x, 0.25 + halAmt * 0.75);
        r += hal.r; g += hal.g; b += hal.b;
        float gr = filmGrain(uv, uTime, grainAmt * 0.7);
        r += gr; g += gr * 0.9; b += gr * 0.8;
        vec3 outc = mix(base.rgb, vec3(r, g, b), intensity);
        gl_FragColor = vec4(clamp(outc, 0.0, 1.0), base.a);
        return;
      }

      if (uEffectType == $EFFECT_VINTAGE_STOCK) {
        // Vintage Film Stock: faded blacks, warm vintage colours, reduced saturation, strong
        // vignette + texture. Params: 0 fading, 1 warmth, 2 saturation, 3 grain.
        float fading = uEffectParams.x;
        float warmth = uEffectParams.y;
        float sat = uEffectParams.z;
        float grainAmt = uEffectParams.w;
        vec4 base = texture2D(uTexture, uv);
        float fade = 0.06 + fading * 0.22;
        float r = fadedBlacks(base.r, fade * 1.05);
        float g = fadedBlacks(base.g, fade);
        float b = fadedBlacks(base.b, fade * 0.85);
        float warm = 0.15 + warmth * 0.55;
        r *= 1.0 + warm * 0.10;
        g *= 1.0 + warm * 0.02;
        b *= 1.0 - warm * 0.12;
        float s = 0.55 + sat * 0.45;
        float luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        r = luma + (r - luma) * s;
        g = luma + (g - luma) * s;
        b = luma + (b - luma) * s;
        r = filmRollOff(r, 0.78);
        g = filmRollOff(g, 0.80);
        b = filmRollOff(b, 0.82);
        float gr = filmGrain(uv, uTime, grainAmt * 0.8);
        r += gr; g += gr * 0.9; b += gr * 0.8;
        // Vintage vignette scales with warmth (aged lenses), always present but gentle.
        float vig = filmVignette(uv, 0.30 + warmth * 0.35);
        r *= vig; g *= vig; b *= vig;
        vec3 outc = mix(base.rgb, vec3(r, g, b), intensity);
        gl_FragColor = vec4(clamp(outc, 0.0, 1.0), base.a);
        return;
      }

      if (uEffectType == $EFFECT_EKTACHROME) {
        // Ektachrome slide film: rich saturation, strong separation, crisp contrast, detailed
        // highlights, deep neutral shadows, subtle grain.
        // Params: 0 vibrance, 1 contrast, 2 shadows, 3 grain.
        float vib = uEffectParams.x;
        float contrast = uEffectParams.y;
        float shadows = uEffectParams.z;
        float grainAmt = uEffectParams.w;
        vec4 base = texture2D(uTexture, uv);
        float c = 0.40 + contrast * 0.35;
        float r = filmContrast(base.r, c);
        float g = filmContrast(base.g, c);
        float b = filmContrast(base.b, c);
        float toe = 0.015 + shadows * 0.04;
        r = filmToe(r, toe);
        g = filmToe(g, toe);
        b = filmToe(b, toe * 1.05);
        float luma = 0.2126 * r + 0.7152 * g + 0.0722 * b;
        float chroma = max(r, max(g, b)) - min(r, min(g, b));
        float v = 0.9 + vib * 0.8;
        // Skin protection: low-chroma warm pixels get a damped saturation boost.
        float skinLike = step(0.5, step(b, g) * step(g, r) * (1.0 - step(0.25, chroma)));
        v = mix(v, 1.0 + (v - 1.0) * 0.55, skinLike);
        r = luma + (r - luma) * v;
        g = luma + (g - luma) * v;
        b = luma + (b - luma) * v;
        r = filmRollOff(r, 0.84);
        g = filmRollOff(g, 0.85);
        b = filmRollOff(b, 0.86);
        float gr = filmGrain(uv, uTime, grainAmt * 0.45);
        r += gr; g += gr * 0.9; b += gr * 0.8;
        vec3 outc = mix(base.rgb, vec3(r, g, b), intensity);
        gl_FragColor = vec4(clamp(outc, 0.0, 1.0), base.a);
        return;
      }

      if (uEffectType == $EFFECT_3D_ORBIT) {
        // 3D Camera Orbit: the frame plane rotates about the virtual camera with a real
        // perspective divide — focal length f = camD so angle 0 is the IDENTITY (no zoom pop
        // at the effect start), and the far side compresses harder than the near side while
        // rotated (genuine foreshortening, not a zoom; Motion3DMath.orbitProject contract).
        // Overscan keeps the rotated plane covering the frame.
        // Params: 0 angle, 1 speed, 2 camera distance, 3 vertical tilt.
        float angleP = uEffectParams.x;
        float speedP = uEffectParams.y;
        float distP = uEffectParams.z;
        float tiltP = uEffectParams.w;
        vec4 base = texture2D(uTexture, uv);
        float rate = 0.18 + speedP * 0.55;
        float ang = uTime * rate * (0.4 + angleP * 0.85);
        float camD = 2.8 - distP * 1.6;
        float tilt = tiltP * 0.5;
        float over = 1.0 + 0.32 * abs(sin(ang)) * (1.0 + (2.8 - camD) * 0.25);
        vec2 rel = (uv - 0.5) * over;
        float yt = rel.y * cos(tilt);
        float zt = rel.y * sin(tilt);
        float xp = rel.x * cos(ang);
        float zp = rel.x * sin(ang) + zt;
        float denom = max(zp + camD, 0.2);
        vec2 src = vec2(camD * xp / denom + 0.5, camD * yt / denom + 0.5);
        vec3 outc = texture2D(uTexture, clamp(src, vec2(0.0), vec2(1.0))).rgb;
        gl_FragColor = vec4(clamp(mix(base.rgb, outc, intensity), 0.0, 1.0), base.a);
        return;
      }
      
      // Clean default passthrough
      vec4 def = texture2D(uTexture, uv);
      gl_FragColor = vec4(clamp(def.rgb, 0.0, 1.0), def.a);
    }
  """

  /**
   * Dedicated Blit Vertex Shader feeding the MediaCodec export encoder surface.
   * Flips Y (vec2(coords.x, 1.0 - coords.y)) when rendering directly from an FBO
   * to MediaCodec input surfaces to prevent inverted Y-axis upside-down video output.
   */
  const val ENCODER_BLIT_VERTEX_SHADER = """
    uniform mat4 uMVPMatrix;
    uniform mat4 uTexMatrix;
    uniform int uFlipY;
    uniform int uFlipX;
    attribute vec4 aPosition;
    attribute vec4 aTextureCoord;
    varying vec2 vTextureCoord;
    
    void main() {
      gl_Position = uMVPMatrix * aPosition;
      vec2 coords = (uTexMatrix * aTextureCoord).xy;
      float x = (uFlipX != 0) ? 1.0 - coords.x : coords.x;
      float y = (uFlipY != 0) ? 1.0 - coords.y : coords.y;
      vTextureCoord = vec2(x, y);
    }
  """

  const val BLIT_FRAGMENT_SHADER = """
    precision mediump float;
    varying vec2 vTextureCoord;
    uniform sampler2D uTexture;
    
    void main() {
      gl_FragColor = texture2D(uTexture, vTextureCoord);
    }
  """
}
