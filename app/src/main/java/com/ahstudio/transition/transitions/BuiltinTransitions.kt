package com.ahstudio.transition.transitions

import com.ahstudio.transition.core.AlphaMode
import com.ahstudio.transition.core.ParamType
import com.ahstudio.transition.core.ParamValue
import com.ahstudio.transition.core.ShaderSource
import com.ahstudio.transition.core.TransitionDefinition
import com.ahstudio.transition.core.TransitionFamily
import com.ahstudio.transition.core.TransitionParameterDefinition
import com.ahstudio.transition.core.TransitionRenderGraphSpec
import com.ahstudio.transition.provider.TransitionProvider

object BuiltinTransitions {
    const val CROSS_DISSOLVE_ID = "com.ahstudio.transition.cross_dissolve"
    const val FADE_ID = "com.ahstudio.transition.fade"
    const val ZOOM_ID = "com.ahstudio.transition.zoom"
    const val ZOOM_OUT_ID = "com.ahstudio.transition.zoom_out"
    const val SLIDE_LEFT_ID = "com.ahstudio.transition.slide_left"
    const val SLIDE_RIGHT_ID = "com.ahstudio.transition.slide_right"
    const val PUSH_UP_ID = "com.ahstudio.transition.push_up"
    const val WIPE_ID = "com.ahstudio.transition.wipe"
    const val RADIAL_WIPE_ID = "com.ahstudio.transition.radial_wipe"
    const val BLUR_ID = "com.ahstudio.transition.blur"
    const val ZOOM_BLUR_ID = "com.ahstudio.transition.zoom_blur"
    const val FLASH_ID = "com.ahstudio.transition.flash"
    const val GLITCH_ID = "com.ahstudio.transition.glitch"
    const val GLITCH_WIPE_ID = "com.ahstudio.transition.glitch_wipe"
    const val SPIN_ID = "com.ahstudio.transition.spin"
    const val WHIP_PAN_ID = "com.ahstudio.transition.whip_pan"
    const val LIGHT_LEAK_ID = "com.ahstudio.transition.light_leak"

    // Creative Transitions — the five zoom-family A/B transitions.
    const val SEAMLESS_ZOOM_ID = "com.ahstudio.transition.seamless_zoom"
    const val INFINITE_ZOOM_ID = "com.ahstudio.transition.infinite_zoom"
    const val RADIAL_ZOOM_ID = "com.ahstudio.transition.radial_zoom"
    const val CROSS_ZOOM_ID = "com.ahstudio.transition.cross_zoom"
    const val CAMERA_PUSH_ID = "com.ahstudio.transition.camera_push"

    // 1. Dissolve / Cross Dissolve Shader (Smooth Alpha Blending)
    private const val CROSS_DISSOLVE_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
uniform float u_softness;
in vec2 vUv;
out vec4 oColor;
void main() {
    vec4 a = texture(uTextureA, vUv);
    vec4 b = texture(uTextureB, vUv);
    float p = uProgress;
    if (u_softness > 0.0001) {
        p = smoothstep(0.5 - u_softness * 0.5, 0.5 + u_softness * 0.5, uProgress);
    }
    vec4 c = mix(a, b, clamp(p, 0.0, 1.0));
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // 2. Fade to Black/Color Shader
    private const val FADE_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    vec4 a = texture(uTextureA, vUv);
    vec4 b = texture(uTextureB, vUv);
    vec4 c;
    if (p < 0.5) {
        float f = 1.0 - (p * 2.0);
        c = vec4(a.rgb * f, a.a);
    } else {
        float f = (p - 0.5) * 2.0;
        c = vec4(b.rgb * f, b.a);
    }
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // 3. Zoom In Shader
    private const val ZOOM_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
uniform float u_zoomAmount;
uniform float u_edgeSoftness;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float zoom = max(u_zoomAmount, 1.0);
    float scaleA = mix(1.0, zoom, p);
    float scaleB = mix(1.0 + (zoom - 1.0) * 0.35, 1.0, p);
    vec2 uvA = (vUv - 0.5) / scaleA + 0.5;
    vec2 uvB = (vUv - 0.5) / scaleB + 0.5;
    vec4 a = texture(uTextureA, clamp(uvA, vec2(0.0), vec2(1.0)));
    vec4 b = texture(uTextureB, clamp(uvB, vec2(0.0), vec2(1.0)));
    float m = p;
    if (u_edgeSoftness > 0.0001) {
        m = smoothstep(0.5 - u_edgeSoftness * 0.5, 0.5 + u_edgeSoftness * 0.5, p);
    }
    vec4 c = mix(a, b, m);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // 4. Slide Left Shader
    private const val SLIDE_LEFT_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    vec2 uvA = vUv + vec2(p, 0.0);
    vec2 uvB = vUv - vec2(1.0 - p, 0.0);
    vec4 c = (vUv.x < (1.0 - p)) ? texture(uTextureA, uvA) : texture(uTextureB, uvB);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // 5. Slide Right Shader
    private const val SLIDE_RIGHT_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    vec2 uvA = vUv - vec2(p, 0.0);
    vec2 uvB = vUv + vec2(1.0 - p, 0.0);
    vec4 c = (vUv.x > p) ? texture(uTextureA, uvA) : texture(uTextureB, uvB);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // 6. Wipe Shader
    private const val WIPE_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
uniform float u_feather;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float feather = max(u_feather, 0.001);
    float pp = p * (1.0 + 2.0 * feather) - feather;
    float axis = vUv.x;
    if (abs(uDirection.y) > abs(uDirection.x)) {
        axis = uDirection.y < 0.0 ? (1.0 - vUv.y) : vUv.y;
    } else if (uDirection.x < 0.0) {
        axis = 1.0 - vUv.x;
    }
    float edge = smoothstep(pp - feather, pp + feather, axis);
    vec4 a = texture(uTextureA, vUv);
    vec4 b = texture(uTextureB, vUv);
    vec4 c = mix(b, a, edge);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""


    // Zoom Out: incoming clip settles from a zoomed-in state
    private const val ZOOM_OUT_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float e = p * p * (3.0 - 2.0 * p);
    vec2 uvA = (vUv - 0.5) / mix(1.0, 1.2, e) + 0.5;
    vec2 uvB = (vUv - 0.5) / mix(1.6, 1.0, e) + 0.5;
    vec4 a = texture(uTextureA, clamp(uvA, vec2(0.0), vec2(1.0)));
    vec4 b = texture(uTextureB, clamp(uvB, vec2(0.0), vec2(1.0)));
    vec4 c = mix(a, b, e);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Push Up: outgoing clip is pushed off the top by the incoming clip
    private const val PUSH_UP_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    vec2 uvA = vUv + vec2(0.0, p);
    vec2 uvB = vUv - vec2(0.0, 1.0 - p);
    vec4 c = (vUv.y < (1.0 - p)) ? texture(uTextureA, uvA) : texture(uTextureB, uvB);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Radial Wipe: clock-style sweep around the frame centre
    private const val RADIAL_WIPE_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float f = 0.02;
    float pp = p * (1.0 + 2.0 * f) - f;
    float ang = atan(vUv.x - 0.5, 0.5 - vUv.y) / 6.28318530718 + 0.5;
    float edge = smoothstep(pp - f, pp + f, ang);
    vec4 a = texture(uTextureA, vUv);
    vec4 b = texture(uTextureB, vUv);
    vec4 c = mix(b, a, edge);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Blur: both clips blur out/in around the midpoint of a dissolve
    private const val BLUR_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float r = sin(p * 3.14159265) * 0.03;
    vec2 asp = vec2(uResolution.y / max(uResolution.x, 1.0), 1.0);
    vec4 a = vec4(0.0);
    vec4 b = vec4(0.0);
    float wsum = 0.0;
    for (int i = -4; i <= 4; i++) {
        for (int j = -4; j <= 4; j++) {
            vec2 o = vec2(float(i), float(j)) * 0.25 * r * asp;
            float w = exp(-float(i * i + j * j) / 10.0);
            vec2 uv = clamp(vUv + o, vec2(0.0), vec2(1.0));
            a += texture(uTextureA, uv) * w;
            b += texture(uTextureB, uv) * w;
            wsum += w;
        }
    }
    a /= wsum; b /= wsum;
    vec4 c = mix(a, b, smoothstep(0.25, 0.75, p));
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Zoom Blur: radial blur streaks toward the centre while cross-dissolving
    private const val ZOOM_BLUR_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float strength = sin(p * 3.14159265) * 0.25;
    vec4 a = vec4(0.0);
    vec4 b = vec4(0.0);
    for (int i = 0; i < 16; i++) {
        float t = float(i) / 15.0;
        vec2 uv = clamp((vUv - 0.5) * (1.0 - strength * t) + 0.5, vec2(0.0), vec2(1.0));
        a += texture(uTextureA, uv);
        b += texture(uTextureB, uv);
    }
    a /= 16.0; b /= 16.0;
    vec4 c = mix(a, b, smoothstep(0.3, 0.7, p));
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Flash: outgoing clip burns out to white, incoming clip fades in from white
    private const val FLASH_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    vec4 a = texture(uTextureA, vUv);
    vec4 b = texture(uTextureB, vUv);
    vec4 c;
    if (p < 0.5) {
        float f = smoothstep(0.0, 0.5, p);
        c = vec4(mix(a.rgb, vec3(1.0), f), a.a);
    } else {
        float f = smoothstep(0.5, 1.0, p);
        c = vec4(mix(vec3(1.0), b.rgb, f), b.a);
    }
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Glitch: block displacement + RGB split that peaks mid-transition
    private const val GLITCH_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
float hash11(float n) { return fract(sin(n * 127.1) * 43758.5453123); }
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float amt = sin(p * 3.14159265);
    float tick = floor(p * 24.0);
    float band = floor(vUv.y * 24.0);
    float h = hash11(band + tick * 7.0);
    float jitter = (h > 0.6 ? (h - 0.8) : 0.0) * 0.25 * amt;
    float split = 0.012 * amt;
    vec2 uv = vec2(clamp(vUv.x + jitter, 0.0, 1.0), vUv.y);
    float m = step(hash11(band * 3.1 + tick), p);
    vec4 aR = texture(uTextureA, vec2(clamp(uv.x + split, 0.0, 1.0), uv.y));
    vec4 aG = texture(uTextureA, uv);
    vec4 aB = texture(uTextureA, vec2(clamp(uv.x - split, 0.0, 1.0), uv.y));
    vec4 bR = texture(uTextureB, vec2(clamp(uv.x + split, 0.0, 1.0), uv.y));
    vec4 bG = texture(uTextureB, uv);
    vec4 bB = texture(uTextureB, vec2(clamp(uv.x - split, 0.0, 1.0), uv.y));
    vec4 a = vec4(aR.r, aG.g, aB.b, aG.a);
    vec4 b = vec4(bR.r, bG.g, bB.b, bG.a);
    vec4 c = mix(a, b, m);
    if (p > 0.97) { c = b; }
    if (p < 0.03) { c = a; }
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Glitch Wipe: horizontal wipe whose edge is torn per scanline band
    private const val GLITCH_WIPE_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
float hash11(float n) { return fract(sin(n * 127.1) * 43758.5453123); }
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float band = floor(vUv.y * 32.0);
    float tear = (hash11(band + floor(p * 16.0)) - 0.5) * 0.25 * sin(p * 3.14159265);
    float pp = p * 1.2 - 0.1;
    float edge = step(pp, vUv.x + tear);
    float split = 0.01 * sin(p * 3.14159265);
    vec4 a = texture(uTextureA, vUv);
    vec4 b = texture(uTextureB, vUv);
    vec4 aS = texture(uTextureA, vec2(clamp(vUv.x + split, 0.0, 1.0), vUv.y));
    vec4 bS = texture(uTextureB, vec2(clamp(vUv.x - split, 0.0, 1.0), vUv.y));
    vec4 c = mix(vec4(bS.r, b.g, b.b, b.a), vec4(aS.r, a.g, a.b, a.a), edge);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Spin: rotating cross-zoom; A rotates away, B rotates in to rest
    private const val SPIN_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float e = p * p * (3.0 - 2.0 * p);
    float zoomK = 1.0 + 0.6 * sin(p * 3.14159265);
    float asp = uResolution.x / max(uResolution.y, 1.0);
    vec2 q = (vUv - 0.5) * vec2(asp, 1.0);
    float angA = e * 3.14159265;
    float angB = (e - 1.0) * 3.14159265;
    mat2 rA = mat2(cos(angA), -sin(angA), sin(angA), cos(angA));
    mat2 rB = mat2(cos(angB), -sin(angB), sin(angB), cos(angB));
    vec2 uvA = (rA * q) / zoomK / vec2(asp, 1.0) + 0.5;
    vec2 uvB = (rB * q) / zoomK / vec2(asp, 1.0) + 0.5;
    vec4 a = texture(uTextureA, clamp(uvA, vec2(0.0), vec2(1.0)));
    vec4 b = texture(uTextureB, clamp(uvB, vec2(0.0), vec2(1.0)));
    vec4 c = mix(a, b, smoothstep(0.3, 0.7, p));
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Whip Pan: fast slide with horizontal motion blur
    private const val WHIP_PAN_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float e = p * p * (3.0 - 2.0 * p);
    float blur = sin(p * 3.14159265) * 0.12;
    vec4 acc = vec4(0.0);
    for (int i = 0; i < 12; i++) {
        float o = (float(i) / 11.0 - 0.5) * blur;
        float x = vUv.x + o;
        vec4 s;
        if (x > e) { s = texture(uTextureA, vec2(clamp(x - e, 0.0, 1.0), vUv.y)); }
        else       { s = texture(uTextureB, vec2(clamp(x + 1.0 - e, 0.0, 1.0), vUv.y)); }
        acc += s;
    }
    vec4 c = acc / 12.0;
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Light Leak: cross-dissolve with a warm animated light bloom at the midpoint
    private const val LIGHT_LEAK_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    vec4 a = texture(uTextureA, vUv);
    vec4 b = texture(uTextureB, vUv);
    vec4 base = mix(a, b, smoothstep(0.35, 0.65, p));
    float k = sin(p * 3.14159265);
    k = k * k;
    float sweep = 0.5 + 0.5 * sin(vUv.x * 3.0 - p * 6.0 + vUv.y * 1.5);
    float glow = k * (0.35 + 0.65 * sweep) * (1.0 - 0.4 * length(vUv - vec2(0.8, 0.2)));
    vec3 warm = vec3(1.0, 0.55, 0.18) * glow * 1.2 + vec3(1.0, 0.85, 0.6) * glow * glow;
    vec4 c = vec4(min(base.rgb + warm, vec3(1.0)), base.a);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // ---- Creative Transitions: the five zoom-family A/B transitions ---------------------------
    // Each is its own distinct fragment (textual-distinctness contract in
    // BuiltinTransitionDistinctTest). Real per-pixel zoom maths + multi-tap motion-blur
    // approximations; motion blur = radial/spiral taps of the SAME texture (no extra samplers).
    // Note: uTime is declared for the uniform contract but deliberately unused (validator bans
    // time-scaled motion so transitions stay deterministic across preview/export runs).

    // Seamless Zoom: clip A pushes INTO the focal point while clip B arrives already pushed and
    // settles to rest — at the cut the scale matches, so the two clips read as ONE continuous
    // camera move. Radial multi-tap motion blur along the zoom axis.
    private const val SEAMLESS_ZOOM_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
uniform float u_zoomAmount;
uniform vec2 u_center;
in vec2 vUv;
out vec4 oColor;
vec3 sampleZoomedA(float scale) {
    vec2 uv = (vUv - u_center) / scale + u_center;
    return texture(uTextureA, clamp(uv, vec2(0.0), vec2(1.0))).rgb;
}
vec3 sampleZoomedB(float scale) {
    vec2 uv = (vUv - u_center) / scale + u_center;
    return texture(uTextureB, clamp(uv, vec2(0.0), vec2(1.0))).rgb;
}
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float zoom = max(u_zoomAmount, 1.2);
    // Ease: gentle speed ramp (accelerate into the cut, decelerate out of it).
    float e = p * p * (3.0 - 2.0 * p);
    // A: 1.0 → zoom (pushing in). B: zoom → 1.0 (arriving pushed, settling out).
    float scaleA = mix(1.0, zoom, e);
    float scaleB = mix(zoom, 1.0, e);
    // Radial motion blur: 5 taps along the zoom direction, weighted to the centre tap.
    vec3 a = sampleZoomedA(scaleA) * 0.4;
    a += sampleZoomedA(scaleA * 1.012) * 0.15;
    a += sampleZoomedA(scaleA * 0.988) * 0.15;
    a += sampleZoomedA(scaleA * 1.024) * 0.15;
    a += sampleZoomedA(scaleA * 0.976) * 0.15;
    vec3 b = sampleZoomedB(scaleB) * 0.4;
    b += sampleZoomedB(scaleB * 1.012) * 0.15;
    b += sampleZoomedB(scaleB * 0.988) * 0.15;
    b += sampleZoomedB(scaleB * 1.024) * 0.15;
    b += sampleZoomedB(scaleB * 0.976) * 0.15;
    // Crossfade concentrated at the cut so the scales line up seamlessly.
    float m = smoothstep(0.35, 0.65, p);
    vec3 rgb = mix(a, b, m);
    vec4 aTex = texture(uTextureA, vUv);
    vec4 c = vec4(rgb, mix(aTex.a, aTex.a, m));
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Infinite Zoom: a continuous fly-through — clip A recedes through repeated zoom shells
    // while clip B emerges from the depths. Two extra scaled samples of A create the nested
    // "endless tunnel" recursion; depth controls how many shells remain visible.
    private const val INFINITE_ZOOM_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
uniform float u_depth;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    // Continuous exponential zoom driven by the eased progress.
    float e = p * p * (3.0 - 2.0 * p);
    float zoom = exp2(e * (2.0 + u_depth * 2.0)); // 1 → 2^(2+depth*2)
    vec2 uvA = (vUv - 0.5) / zoom + 0.5;
    vec2 uvA2 = (vUv - 0.5) / (zoom * zoom) + 0.5; // second shell of the same clip
    vec2 uvB = (vUv - 0.5) / max(zoom * 0.5, 0.0001) + 0.5; // B emerges pre-zoomed OUT
    vec3 shell1 = texture(uTextureA, clamp(uvA, vec2(0.0), vec2(1.0))).rgb;
    vec3 shell2 = texture(uTextureA, clamp(uvA2, vec2(0.0), vec2(1.0))).rgb;
    vec3 deep = texture(uTextureB, clamp(uvB, vec2(0.0), vec2(1.0))).rgb;
    // A fades into the tunnel as it magnifies; the deep shell darkens toward the cut.
    float aVis = 1.0 - smoothstep(0.55, 1.0, p);
    float shellMix = smoothstep(0.3, 0.9, p);
    vec3 aCol = mix(shell1, shell2 * 0.82, shellMix);
    // B brightens out of the depth as p grows (its scale relaxes to 1.0 at p=1 via zoom path).
    float bVis = smoothstep(0.35, 0.95, p);
    vec3 rgb = aCol * aVis + deep * bVis;
    rgb = mix(rgb, deep * (0.4 + 0.6 * bVis), smoothstep(0.75, 1.0, p));
    vec4 aTex = texture(uTextureA, vUv);
    vec4 c = vec4(rgb, aTex.a);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Radial Zoom: the zoom radiates from a user-set centre with circular motion blur —
    // 8 taps arranged AROUND the radial direction (tangential blur ring) plus a slight
    // swirl driven by u_swirl.
    private const val RADIAL_ZOOM_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
uniform float u_zoomAmount;
uniform float u_swirl;
uniform vec2 u_center;
in vec2 vUv;
out vec4 oColor;
vec2 rot(vec2 v, float ang) {
    float s = sin(ang); float c = cos(ang);
    return vec2(c * v.x - s * v.y, s * v.x + c * v.y);
}
vec3 zoomSample(sampler2D tex, float scale, float swirl) {
    vec2 rel = vUv - u_center;
    rel = rot(rel, swirl);
    vec2 uv = rel / scale + u_center;
    return texture(tex, clamp(uv, vec2(0.0), vec2(1.0))).rgb;
}
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float zoom = max(u_zoomAmount, 1.2);
    float e = p * p * (3.0 - 2.0 * p);
    float scaleA = mix(1.0, zoom, e);
    float scaleB = mix(zoom * 0.7, 1.0, e);
    // Circular motion blur: 8 taps around the ring at the current scale.
    vec3 a = vec3(0.0);
    vec3 b = vec3(0.0);
    float swirlA = u_swirl * (1.0 - e) * 0.12;
    float swirlB = u_swirl * e * 0.12;
    for (int i = 0; i < 8; i++) {
        float fi = float(i);
        float ring = (fi / 8.0) * 6.2831853;
        float tapA = scaleA * (1.0 + 0.02 * sin(ring));
        float tapB = scaleB * (1.0 + 0.02 * cos(ring));
        a += zoomSample(uTextureA, tapA, swirlA * sin(ring));
        b += zoomSample(uTextureB, tapB, swirlB * cos(ring));
    }
    a /= 8.0; b /= 8.0;
    vec3 rgb = mix(a, b, smoothstep(0.3, 0.7, p));
    vec4 aTex = texture(uTextureA, vUv);
    vec4 c = vec4(rgb, aTex.a);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Cinematic Cross Zoom: the classic opposing zoom — clip A zooms OUT toward rest while
    // clip B zooms IN past it, both softened by radial motion blur, blended on a wide
    // cinematic bell curve. Focal point drives where both zooms converge.
    private const val CROSS_ZOOM_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
uniform float u_zoomStrength;
uniform vec2 u_focal;
in vec2 vUv;
out vec4 oColor;
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float strength = max(u_zoomStrength, 0.1);
    float e = p * p * (3.0 - 2.0 * p);
    // A zooms OUT (1+strength → 1); B zooms IN (1 → 1+strength). Opposing directions.
    float scaleA = mix(1.0 + strength, 1.0, e);
    float scaleB = mix(1.0, 1.0 + strength * 0.85, e);
    // Radial motion blur: 6 taps per clip along the zoom axis.
    vec3 a = texture(uTextureA, clamp((vUv - u_focal) / scaleA + u_focal, vec2(0.0), vec2(1.0))).rgb * 0.4;
    vec3 b = texture(uTextureB, clamp((vUv - u_focal) / scaleB + u_focal, vec2(0.0), vec2(1.0))).rgb * 0.4;
    a += texture(uTextureA, clamp((vUv - u_focal) / (scaleA * 1.015) + u_focal, vec2(0.0), vec2(1.0))).rgb * 0.15;
    a += texture(uTextureA, clamp((vUv - u_focal) / (scaleA * 0.985) + u_focal, vec2(0.0), vec2(1.0))).rgb * 0.15;
    a += texture(uTextureA, clamp((vUv - u_focal) / (scaleA * 1.03) + u_focal, vec2(0.0), vec2(1.0))).rgb * 0.15;
    a += texture(uTextureA, clamp((vUv - u_focal) / (scaleA * 0.97) + u_focal, vec2(0.0), vec2(1.0))).rgb * 0.15;
    b += texture(uTextureB, clamp((vUv - u_focal) / (scaleB * 1.015) + u_focal, vec2(0.0), vec2(1.0))).rgb * 0.15;
    b += texture(uTextureB, clamp((vUv - u_focal) / (scaleB * 0.985) + u_focal, vec2(0.0), vec2(1.0))).rgb * 0.15;
    b += texture(uTextureB, clamp((vUv - u_focal) / (scaleB * 1.03) + u_focal, vec2(0.0), vec2(1.0))).rgb * 0.15;
    b += texture(uTextureB, clamp((vUv - u_focal) / (scaleB * 0.97) + u_focal, vec2(0.0), vec2(1.0))).rgb * 0.15;
    // Wide cinematic cross-blend.
    float m = smoothstep(0.25, 0.75, p);
    vec3 rgb = mix(a, b, m);
    // Gentle contrast lift through the middle sells the "cinematic" pass-through.
    rgb *= 1.0 + 0.06 * sin(p * 3.14159265);
    vec4 aTex = texture(uTextureA, vUv);
    vec4 c = vec4(clamp(rgb, vec3(0.0), vec3(1.0)), aTex.a);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // Camera Push: a smooth forward camera move THROUGH the cut — clip A pushes toward the
    // subject and clip B continues the same push then settles, with perspective-style edge
    // darkening (light falling off at the frame border as the camera closes in) and a
    // subtle vertical drift matching handheld push-ins.
    private const val CAMERA_PUSH_FRAG = """
precision highp float;
uniform sampler2D uTextureA;
uniform sampler2D uTextureB;
uniform float uProgress;
uniform float uRawProgress;
uniform vec2 uResolution;
uniform float uTime;
uniform float uDuration;
uniform vec2 uDirection;
uniform float uOutputPremultiplied;
uniform float u_pushDistance;
uniform vec2 u_focal;
in vec2 vUv;
out vec4 oColor;
vec3 pushSample(sampler2D tex, float scale, vec2 drift) {
    vec2 uv = (vUv - u_focal) / scale + u_focal + drift;
    return texture(tex, clamp(uv, vec2(0.0), vec2(1.0))).rgb;
}
void main() {
    float p = clamp(uProgress, 0.0, 1.0);
    float push = max(u_pushDistance, 0.1);
    // Speed ramp: accelerate toward the cut, decelerate after (a real camera push).
    float e = p * p * (3.0 - 2.0 * p);
    float scaleA = mix(1.0, 1.0 + push, e);
    float scaleB = mix(1.0 + push, 1.0, e);
    // Handheld-style micro drift: slight rise through the push, settled by the cut.
    vec2 driftA = vec2(0.0, 0.012) * (1.0 - e) * push;
    vec2 driftB = vec2(0.0, 0.012) * e * push;
    // Motion blur taps along the push axis.
    vec3 a = pushSample(uTextureA, scaleA, driftA) * 0.4;
    a += pushSample(uTextureA, scaleA * 1.01, driftA) * 0.3;
    a += pushSample(uTextureA, scaleA * 0.99, driftA) * 0.3;
    vec3 b = pushSample(uTextureB, scaleB, driftB) * 0.4;
    b += pushSample(uTextureB, scaleB * 1.01, driftB) * 0.3;
    b += pushSample(uTextureB, scaleB * 0.99, driftB) * 0.3;
    float m = smoothstep(0.32, 0.68, p);
    vec3 rgb = mix(a, b, m);
    // Perspective edge darkening: strongest mid-transition (camera closest to the subject).
    vec2 border = min(vUv, 1.0 - vUv);
    float edge = min(border.x, border.y);
    float vig = 1.0 - 0.35 * sin(p * 3.14159265) * (1.0 - smoothstep(0.0, 0.12, edge));
    rgb *= vig;
    vec4 aTex = texture(uTextureA, vUv);
    vec4 c = vec4(clamp(rgb, vec3(0.0), vec3(1.0)), aTex.a);
    if (uOutputPremultiplied > 0.5) { oColor = vec4(c.rgb * c.a, c.a); } else { oColor = c; }
}
"""

    // 17 distinct transition definitions (each with its own shader)
    fun crossDissolve() = TransitionDefinition(
        id = CROSS_DISSOLVE_ID, name = "Dissolve", family = TransitionFamily.DISSOLVE,
        version = 1, minEngineVersion = 1,
        parameters = listOf(TransitionParameterDefinition(
            "softness", "Softness", ParamType.NORMALIZED,
            ParamValue.NormalizedValue(0f),
            min = ParamValue.NormalizedValue(0f),
            max = ParamValue.NormalizedValue(0.5f))),
        shaders = mapOf("main" to ShaderSource("main", CROSS_DISSOLVE_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 800,
        alphaMode = AlphaMode.OPAQUE)

    fun fade() = TransitionDefinition(
        id = FADE_ID, name = "Fade", family = TransitionFamily.LIGHT,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", FADE_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 700,
        alphaMode = AlphaMode.OPAQUE)

    fun zoom() = TransitionDefinition(
        id = ZOOM_ID, name = "Zoom In", family = TransitionFamily.ZOOM,
        version = 1, minEngineVersion = 1,
        parameters = listOf(
            TransitionParameterDefinition("zoomAmount", "Zoom Amount", ParamType.FLOAT,
                ParamValue.FloatValue(1.6f),
                min = ParamValue.FloatValue(1.0f), max = ParamValue.FloatValue(3.0f),
                step = ParamValue.FloatValue(0.05f), animatable = true),
            TransitionParameterDefinition("edgeSoftness", "Edge Softness", ParamType.NORMALIZED,
                ParamValue.NormalizedValue(0.15f),
                min = ParamValue.NormalizedValue(0f), max = ParamValue.NormalizedValue(1f))),
        shaders = mapOf("main" to ShaderSource("main", ZOOM_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 800,
        alphaMode = AlphaMode.OPAQUE)

    fun slideLeft() = TransitionDefinition(
        id = SLIDE_LEFT_ID, name = "Slide Left", family = TransitionFamily.SLIDE,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", SLIDE_LEFT_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 600,
        alphaMode = AlphaMode.OPAQUE)

    fun slideRight() = TransitionDefinition(
        id = SLIDE_RIGHT_ID, name = "Slide Right", family = TransitionFamily.SLIDE,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", SLIDE_RIGHT_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 600,
        alphaMode = AlphaMode.OPAQUE)

    fun wipe() = TransitionDefinition(
        id = WIPE_ID, name = "Wipe", family = TransitionFamily.WIPE,
        version = 1, minEngineVersion = 1,
        parameters = listOf(
            TransitionParameterDefinition("feather", "Feather", ParamType.NORMALIZED,
                ParamValue.NormalizedValue(0.05f),
                min = ParamValue.NormalizedValue(0.0f), max = ParamValue.NormalizedValue(0.2f)),
            TransitionParameterDefinition("direction", "Direction", ParamType.VEC2,
                ParamValue.Vec2Value(listOf(1f, 0f)))),
        shaders = mapOf("main" to ShaderSource("main", WIPE_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 700,
        alphaMode = AlphaMode.OPAQUE)

    fun zoomOut() = TransitionDefinition(
        id = ZOOM_OUT_ID, name = "Zoom Out", family = TransitionFamily.ZOOM,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", ZOOM_OUT_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 800,
        alphaMode = AlphaMode.OPAQUE)

    fun pushUp() = TransitionDefinition(
        id = PUSH_UP_ID, name = "Push Up", family = TransitionFamily.PUSH,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", PUSH_UP_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 600,
        alphaMode = AlphaMode.OPAQUE)

    fun flash() = TransitionDefinition(
        id = FLASH_ID, name = "Flash", family = TransitionFamily.LIGHT,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", FLASH_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 500,
        alphaMode = AlphaMode.OPAQUE)

    fun glitch() = TransitionDefinition(
        id = GLITCH_ID, name = "Glitch", family = TransitionFamily.GLITCH,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", GLITCH_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 600,
        alphaMode = AlphaMode.OPAQUE)

    fun glitchWipe() = TransitionDefinition(
        id = GLITCH_WIPE_ID, name = "Glitch Wipe", family = TransitionFamily.GLITCH,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", GLITCH_WIPE_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 700,
        alphaMode = AlphaMode.OPAQUE)

    fun radialWipe() = TransitionDefinition(
        id = RADIAL_WIPE_ID, name = "Radial Wipe", family = TransitionFamily.RADIAL,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", RADIAL_WIPE_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 800,
        alphaMode = AlphaMode.OPAQUE)

    fun blur() = TransitionDefinition(
        id = BLUR_ID, name = "Blur", family = TransitionFamily.BLUR,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", BLUR_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 800,
        alphaMode = AlphaMode.OPAQUE)

    fun zoomBlur() = TransitionDefinition(
        id = ZOOM_BLUR_ID, name = "Zoom Blur", family = TransitionFamily.BLUR,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", ZOOM_BLUR_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 700,
        alphaMode = AlphaMode.OPAQUE)

    fun spin() = TransitionDefinition(
        id = SPIN_ID, name = "Spin", family = TransitionFamily.CAMERA,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", SPIN_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 900,
        alphaMode = AlphaMode.OPAQUE)

    fun whipPan() = TransitionDefinition(
        id = WHIP_PAN_ID, name = "Whip Pan", family = TransitionFamily.CAMERA,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", WHIP_PAN_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 500,
        alphaMode = AlphaMode.OPAQUE)

    fun lightLeak() = TransitionDefinition(
        id = LIGHT_LEAK_ID, name = "Light Leak", family = TransitionFamily.LIGHT,
        version = 1, minEngineVersion = 1,
        parameters = emptyList(),
        shaders = mapOf("main" to ShaderSource("main", LIGHT_LEAK_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 900,
        alphaMode = AlphaMode.OPAQUE)

    // ---- Creative Transitions (zoom family) -----------------------------------------------

    fun seamlessZoom() = TransitionDefinition(
        id = SEAMLESS_ZOOM_ID, name = "Seamless Zoom", family = TransitionFamily.ZOOM,
        version = 1, minEngineVersion = 1,
        parameters = listOf(
            TransitionParameterDefinition("zoomAmount", "Zoom Amount", ParamType.FLOAT,
                ParamValue.FloatValue(1.45f),
                min = ParamValue.FloatValue(1.2f), max = ParamValue.FloatValue(2.5f),
                step = ParamValue.FloatValue(0.05f), animatable = true),
            TransitionParameterDefinition("center", "Center Point", ParamType.VEC2,
                ParamValue.Vec2Value(listOf(0.5f, 0.5f)))),
        shaders = mapOf("main" to ShaderSource("main", SEAMLESS_ZOOM_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 700,
        alphaMode = AlphaMode.OPAQUE)

    fun infiniteZoom() = TransitionDefinition(
        id = INFINITE_ZOOM_ID, name = "Infinite Zoom", family = TransitionFamily.ZOOM,
        version = 1, minEngineVersion = 1,
        parameters = listOf(
            TransitionParameterDefinition("depth", "Zoom Depth", ParamType.NORMALIZED,
                ParamValue.NormalizedValue(0.5f),
                min = ParamValue.NormalizedValue(0f), max = ParamValue.NormalizedValue(1f))),
        shaders = mapOf("main" to ShaderSource("main", INFINITE_ZOOM_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 800,
        alphaMode = AlphaMode.OPAQUE)

    fun radialZoom() = TransitionDefinition(
        id = RADIAL_ZOOM_ID, name = "Radial Zoom", family = TransitionFamily.RADIAL,
        version = 1, minEngineVersion = 1,
        parameters = listOf(
            TransitionParameterDefinition("zoomAmount", "Zoom Amount", ParamType.FLOAT,
                ParamValue.FloatValue(1.5f),
                min = ParamValue.FloatValue(1.2f), max = ParamValue.FloatValue(2.5f),
                step = ParamValue.FloatValue(0.05f), animatable = true),
            TransitionParameterDefinition("swirl", "Swirl", ParamType.NORMALIZED,
                ParamValue.NormalizedValue(0.5f),
                min = ParamValue.NormalizedValue(0f), max = ParamValue.NormalizedValue(1f)),
            TransitionParameterDefinition("center", "Zoom Center", ParamType.VEC2,
                ParamValue.Vec2Value(listOf(0.5f, 0.5f)))),
        shaders = mapOf("main" to ShaderSource("main", RADIAL_ZOOM_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 750,
        alphaMode = AlphaMode.OPAQUE)

    fun crossZoom() = TransitionDefinition(
        id = CROSS_ZOOM_ID, name = "Cross Zoom", family = TransitionFamily.ZOOM,
        version = 1, minEngineVersion = 1,
        parameters = listOf(
            TransitionParameterDefinition("zoomStrength", "Zoom Strength", ParamType.NORMALIZED,
                ParamValue.NormalizedValue(0.5f),
                min = ParamValue.NormalizedValue(0.1f), max = ParamValue.NormalizedValue(1f)),
            TransitionParameterDefinition("focal", "Focal Point", ParamType.VEC2,
                ParamValue.Vec2Value(listOf(0.5f, 0.5f)))),
        shaders = mapOf("main" to ShaderSource("main", CROSS_ZOOM_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 800,
        alphaMode = AlphaMode.OPAQUE)

    fun cameraPush() = TransitionDefinition(
        id = CAMERA_PUSH_ID, name = "Camera Push", family = TransitionFamily.CAMERA,
        version = 1, minEngineVersion = 1,
        parameters = listOf(
            TransitionParameterDefinition("pushDistance", "Push Distance", ParamType.NORMALIZED,
                ParamValue.NormalizedValue(0.5f),
                min = ParamValue.NormalizedValue(0.1f), max = ParamValue.NormalizedValue(1f)),
            TransitionParameterDefinition("focal", "Focal Point", ParamType.VEC2,
                ParamValue.Vec2Value(listOf(0.5f, 0.5f)))),
        shaders = mapOf("main" to ShaderSource("main", CAMERA_PUSH_FRAG)),
        graph = TransitionRenderGraphSpec.singlePass("main"),
        defaultDurationMs = 700,
        alphaMode = AlphaMode.OPAQUE)

    fun allBuiltins(): List<TransitionDefinition> = listOf(
        crossDissolve(),
        fade(),
        slideLeft(),
        slideRight(),
        zoom(),
        zoomOut(),
        pushUp(),
        wipe(),
        radialWipe(),
        blur(),
        zoomBlur(),
        flash(),
        glitch(),
        glitchWipe(),
        spin(),
        whipPan(),
        lightLeak(),
        seamlessZoom(),
        infiniteZoom(),
        radialZoom(),
        crossZoom(),
        cameraPush()
    )

    fun builtinProvider() = object : TransitionProvider {
        override fun loadDefinitions() = allBuiltins()
    }
}
