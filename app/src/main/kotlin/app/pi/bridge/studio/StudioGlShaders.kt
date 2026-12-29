package app.pi.bridge.studio

import android.opengl.GLES11Ext
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Hardware OpenGL ES 2.0 / GLSL ES 1.00 shader library and texture allocation helpers
 * used by Pi Studio GPU effects.
 */
@OptIn(UnstableApi::class)
internal object StudioGlShaders {

    internal const val VERTEX_SHADER = """
#version 100
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

    internal const val GAUSS_DOWNSAMPLE_FRAG_SHADER = """
#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec2 uHalfTexel;
varying vec2 vTexSamplingCoord;
void main() {
    vec4 c = texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2(-uHalfTexel.x, -uHalfTexel.y), 0.0, 1.0));
    c += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2( uHalfTexel.x, -uHalfTexel.y), 0.0, 1.0));
    c += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2(-uHalfTexel.x,  uHalfTexel.y), 0.0, 1.0));
    c += texture2D(uTexSampler, clamp(vTexSamplingCoord + vec2( uHalfTexel.x,  uHalfTexel.y), 0.0, 1.0));
    gl_FragColor = c * 0.25;
}
"""

    internal const val GAUSS_SEPARABLE_1D_FRAG_SHADER = """
#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform vec2 uTexelStep;
uniform float uGaussW0;
uniform vec4 uGaussOffsets0;
uniform vec4 uGaussOffsets1;
uniform vec4 uGaussWeights0;
uniform vec4 uGaussWeights1;
varying vec2 vTexSamplingCoord;
void main() {
    vec4 sum = texture2D(uTexSampler, vTexSamplingCoord) * uGaussW0;
    vec2 d;
    if (uGaussWeights0.x > 0.0) {
        d = uTexelStep * uGaussOffsets0.x;
        sum += (texture2D(uTexSampler, clamp(vTexSamplingCoord + d, 0.0, 1.0))
              + texture2D(uTexSampler, clamp(vTexSamplingCoord - d, 0.0, 1.0))) * uGaussWeights0.x;
    }
    if (uGaussWeights0.y > 0.0) {
        d = uTexelStep * uGaussOffsets0.y;
        sum += (texture2D(uTexSampler, clamp(vTexSamplingCoord + d, 0.0, 1.0))
              + texture2D(uTexSampler, clamp(vTexSamplingCoord - d, 0.0, 1.0))) * uGaussWeights0.y;
    }
    if (uGaussWeights0.z > 0.0) {
        d = uTexelStep * uGaussOffsets0.z;
        sum += (texture2D(uTexSampler, clamp(vTexSamplingCoord + d, 0.0, 1.0))
              + texture2D(uTexSampler, clamp(vTexSamplingCoord - d, 0.0, 1.0))) * uGaussWeights0.z;
    }
    if (uGaussWeights0.w > 0.0) {
        d = uTexelStep * uGaussOffsets0.w;
        sum += (texture2D(uTexSampler, clamp(vTexSamplingCoord + d, 0.0, 1.0))
              + texture2D(uTexSampler, clamp(vTexSamplingCoord - d, 0.0, 1.0))) * uGaussWeights0.w;
    }
    if (uGaussWeights1.x > 0.0) {
        d = uTexelStep * uGaussOffsets1.x;
        sum += (texture2D(uTexSampler, clamp(vTexSamplingCoord + d, 0.0, 1.0))
              + texture2D(uTexSampler, clamp(vTexSamplingCoord - d, 0.0, 1.0))) * uGaussWeights1.x;
    }
    if (uGaussWeights1.y > 0.0) {
        d = uTexelStep * uGaussOffsets1.y;
        sum += (texture2D(uTexSampler, clamp(vTexSamplingCoord + d, 0.0, 1.0))
              + texture2D(uTexSampler, clamp(vTexSamplingCoord - d, 0.0, 1.0))) * uGaussWeights1.y;
    }
    gl_FragColor = sum;
}
"""

    /**
     * Lazily allocated GL helper running an exact W3C 2-pass separable Gaussian blur with
     * 2x downsample pyramid for large radii (`blurPx` up to 256px). Allocates zero GL resources
     * unless a frame actually requests `blurPx >= 0.25f`, and always restores caller FBO/viewport/blend.

     */
    internal const val OES_PASSTHROUGH_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform samplerExternalOES uOverlaySampler;
uniform sampler2D uOverlay2dSampler;
uniform mat4 uOverlayMatrix;
uniform float uOverlayAlpha;
uniform float uUse2dOverlay;
uniform float uSkipBaseSample;
uniform float uLayerMode;
uniform vec4 uTileBounds;
varying vec2 vTexSamplingCoord;
void main() {
    vec4 ov;
    if (uUse2dOverlay > 0.5) {
        vec2 ovUv2d = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
        ov = texture2D(uOverlay2dSampler, clamp(ovUv2d, 0.0, 1.0));
    } else {
        vec2 tileUv = mix(uTileBounds.xy, uTileBounds.zw, vTexSamplingCoord);
        vec2 ovUv = (uOverlayMatrix * vec4(tileUv, 0.0, 1.0)).xy;
        ov = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
    }
    if (uLayerMode > 0.5) {
        float layerA = clamp(ov.a * uOverlayAlpha, 0.0, 1.0);
        if (layerA <= 0.004) {
            gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
            return;
        }
        vec3 straightRgb = clamp(ov.rgb / max(ov.a, 0.004), 0.0, 1.0);
        gl_FragColor = vec4(straightRgb, layerA);
        return;
    }
    if (uSkipBaseSample > 0.5) {
        gl_FragColor = vec4(ov.rgb, 1.0);
        return;
    }
    vec4 base = texture2D(uTexSampler, vTexSamplingCoord);
    float a = clamp(ov.a * uOverlayAlpha, 0.0, 1.0);
    vec3 premulOv = ov.rgb * uOverlayAlpha;
    vec3 outRgb = premulOv + base.rgb * (1.0 - a);
    gl_FragColor = vec4(outRgb, max(base.a, a));
}
"""

    /**
     * Tier 1 fast `<video>` FX shader: handles 3x3 projective homography (transform/scale/rotate/
     * translate/perspective/object-fit), opacity, screen-space clipRect + 4-corner border-radius,
     * and 3x4 W3C color filter matrix — without polygon SDF, 12-mode blend, gradient mask, or
     * multi-tap blur register overhead (~3x lower GPR pressure on mobile TBDR GPUs).
     */
    internal const val OES_FAST_VIDFX_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform samplerExternalOES uOverlaySampler;
uniform sampler2D uOverlay2dSampler;
uniform mat4 uOverlayMatrix;
uniform float uOverlayAlpha;
uniform float uUse2dOverlay;
uniform vec4 uTileBounds;
uniform vec4 uVideoInvRow0;
uniform vec4 uVideoInvRow1;
uniform vec4 uVideoInvRow2;
uniform vec4 uVideoClipRect;
uniform vec4 uVideoClipRadii;
uniform vec4 uVideoColorRow0;
uniform vec4 uVideoColorRow1;
uniform vec4 uVideoColorRow2;
uniform vec4 uVideoTexelAndFlags;
uniform vec4 uVideoBgAndMeta;
varying vec2 vTexSamplingCoord;

float sdRoundedBox4(vec2 p, vec2 b, vec4 r) {
    vec2 rr = (p.x > 0.0) ? r.xy : r.zw;
    float rad = (p.y > 0.0) ? rr.y : rr.x;
    rad = min(rad, min(b.x, b.y));
    vec2 q = abs(p) - b + vec2(rad);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - rad;
}

void main() {
    vec4 ov;
    if (uUse2dOverlay > 0.5) {
        vec2 ovUv2d = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
        ov = texture2D(uOverlay2dSampler, clamp(ovUv2d, 0.0, 1.0));
    } else {
        vec2 tileUv = mix(uTileBounds.xy, uTileBounds.zw, vTexSamplingCoord);
        vec2 ovUv = (uOverlayMatrix * vec4(tileUv, 0.0, 1.0)).xy;
        ov = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
    }
    vec2 domUv = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
    vec3 srcH = vec3(
        dot(uVideoInvRow0.xyz, vec3(domUv, 1.0)),
        dot(uVideoInvRow1.xyz, vec3(domUv, 1.0)),
        dot(uVideoInvRow2.xyz, vec3(domUv, 1.0))
    );
    float validW = step(0.0001, srcH.z);
    vec2 srcDom = srcH.xy / max(srcH.z, 0.0001);
    float inBounds = validW * step(0.0, srcDom.x) * step(srcDom.x, 1.0)
                            * step(0.0, srcDom.y) * step(srcDom.y, 1.0);
    float clipMask = 1.0;
    if (uVideoTexelAndFlags.z > 0.5) {
        bool hasClipBox = uVideoClipRect.x > 1e-4 || uVideoClipRect.y > 1e-4 ||
            uVideoClipRect.z < 0.9999 || uVideoClipRect.w < 0.9999 ||
            uVideoClipRadii.x > 1e-4 || uVideoClipRadii.y > 1e-4 ||
            uVideoClipRadii.z > 1e-4 || uVideoClipRadii.w > 1e-4;
        if (hasClipBox) {
            float aa = max(uVideoTexelAndFlags.y, 0.0005);
            float aspect = max(uVideoBgAndMeta.w, 0.05);
            vec2 cCenter = 0.5 * (uVideoClipRect.xy + uVideoClipRect.zw);
            vec2 cHalf = 0.5 * (uVideoClipRect.zw - uVideoClipRect.xy);
            vec2 pScr = vec2((domUv.x - cCenter.x) * aspect, domUv.y - cCenter.y);
            vec2 bScr = vec2(cHalf.x * aspect, cHalf.y);
            float dScr = sdRoundedBox4(pScr, bScr, uVideoClipRadii);
            clipMask = 1.0 - smoothstep(-aa * 0.5, aa * 0.5, dScr);
        }
    }
    float vAlpha = clamp(inBounds * clipMask * uVideoInvRow0.w, 0.0, 1.0);
    vec3 vcol = uVideoBgAndMeta.rgb;
    if (vAlpha > 0.001) {
        vec2 sampleUv = vec2(srcDom.x, 1.0 - srcDom.y);
        vec3 sampled = texture2D(uTexSampler, sampleUv).rgb;
        if (uVideoTexelAndFlags.w > 0.5) {
            sampled = clamp(vec3(
                dot(uVideoColorRow0.xyz, sampled) + uVideoColorRow0.w,
                dot(uVideoColorRow1.xyz, sampled) + uVideoColorRow1.w,
                dot(uVideoColorRow2.xyz, sampled) + uVideoColorRow2.w
            ), 0.0, 1.0);
        }
        vcol = mix(uVideoBgAndMeta.rgb, sampled, vAlpha);
    }
    float a = clamp(ov.a * uOverlayAlpha, 0.0, 1.0);
    vec3 premulOv = ov.rgb * uOverlayAlpha;
    vec3 outRgb = premulOv + vcol * (1.0 - a);
    gl_FragColor = vec4(outRgb, 1.0);
}
"""

    internal const val OES_COMPOSITE_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform samplerExternalOES uOverlaySampler;
uniform sampler2D uOverlay2dSampler;
uniform mat4 uOverlayMatrix;
uniform float uOverlayAlpha;
uniform float uUse2dOverlay;
uniform float uSkipBaseSample;
uniform vec4 uTileBounds;

uniform vec4 uVideoInvRow0;        // (h00, h01, h02, opacity)
uniform vec4 uVideoInvRow1;        // (h10, h11, h12, unused)
uniform vec4 uVideoInvRow2;        // (h20, h21, h22, blendMode)
uniform vec4 uVideoClipRect;       // (clipL, clipT, clipR, clipB) in DOM UV [0..1]
uniform vec4 uVideoClipRadii;      // (rTR, rBR, rTL, rBL) normalized by renderH
uniform vec4 uVideoClipInv0;       // (c00, c01, c02, shapeType)
uniform vec4 uVideoClipInv1;       // (c10, c11, c12, shapeAspect)
uniform vec4 uVideoClipInv2;       // (c20, c21, c22, 0)
uniform vec4 uVideoClipShape;      // rect:(l,t,r,b) | ellipse:(cx,cy,rx,ry) | poly:(n,0,0,0)
uniform vec4 uVideoClipShapeRadii; // local (rTR, rBR, rTL, rBL) normalized by clipBoxH
uniform vec4 uVideoPoly0;          // (v0.xy, v1.xy)
uniform vec4 uVideoPoly1;          // (v2.xy, v3.xy)
uniform vec4 uVideoPoly2;          // (v4.xy, v5.xy)
uniform vec4 uVideoPoly3;          // (v6.xy, v7.xy)
uniform vec4 uVideoPoly4;          // (v8.xy, v9.xy)
uniform vec4 uVideoPoly5;          // (v10.xy, v11.xy)
uniform vec4 uVideoPoly6;          // (v12.xy, v13.xy)
uniform vec4 uVideoPoly7;          // (v14.xy, v15.xy)
uniform vec4 uVideoMask0;          // (maskType, dx/cx, dy/cy, s0/r0)
uniform vec4 uVideoMask1;          // (s1/r1, a0, a1, stopCount)
uniform vec4 uVideoMask2;          // (s2/r2, s3/r3, a2, a3)
uniform vec4 uVideoMaskInv0;       // (m00, m01, m02, extra0: invRx | startRad)
uniform vec4 uVideoMaskInv1;       // (m10, m11, m12, extra1: invRy | aspect)
uniform vec4 uVideoMaskInv2;       // (m20, m21, m22, 0)
uniform vec4 uVideoColorRow0;
uniform vec4 uVideoColorRow1;
uniform vec4 uVideoColorRow2;
uniform vec4 uVideoTexelAndFlags;  // (1/W, 1/H, hasTransformOrClip, hasColorFilter)
uniform vec4 uVideoBgAndMeta;      // (bgR, bgG, bgB, aspectWOverH)
varying vec2 vTexSamplingCoord;

float sdRoundedBox4(vec2 p, vec2 b, vec4 r) {
    vec2 rr = (p.x > 0.0) ? r.xy : r.zw;
    float rad = (p.y > 0.0) ? rr.y : rr.x;
    rad = min(rad, min(b.x, b.y));
    vec2 q = abs(p) - b + vec2(rad);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - rad;
}

void polyEdge(vec2 p, vec2 a, vec2 b, inout float inside, inout float minD2) {
    vec2 e = b - a;
    vec2 w = p - a;
    float e2 = dot(e, e);
    if (e2 > 1e-8) {
        vec2 c = w - e * clamp(dot(w, e) / e2, 0.0, 1.0);
        minD2 = min(minD2, dot(c, c));
        bool cond = ((a.y > p.y) != (b.y > p.y)) &&
            (p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x);
        if (cond) inside = 1.0 - inside;
    }
}

float evalPolygonMask(vec2 p, float aa) {
    float inside = 0.0;
    float minD2 = 1e6;
    polyEdge(p, uVideoPoly0.xy, uVideoPoly0.zw, inside, minD2);
    polyEdge(p, uVideoPoly0.zw, uVideoPoly1.xy, inside, minD2);
    polyEdge(p, uVideoPoly1.xy, uVideoPoly1.zw, inside, minD2);
    polyEdge(p, uVideoPoly1.zw, uVideoPoly2.xy, inside, minD2);
    polyEdge(p, uVideoPoly2.xy, uVideoPoly2.zw, inside, minD2);
    polyEdge(p, uVideoPoly2.zw, uVideoPoly3.xy, inside, minD2);
    polyEdge(p, uVideoPoly3.xy, uVideoPoly3.zw, inside, minD2);
    polyEdge(p, uVideoPoly3.zw, uVideoPoly4.xy, inside, minD2);
    polyEdge(p, uVideoPoly4.xy, uVideoPoly4.zw, inside, minD2);
    polyEdge(p, uVideoPoly4.zw, uVideoPoly5.xy, inside, minD2);
    polyEdge(p, uVideoPoly5.xy, uVideoPoly5.zw, inside, minD2);
    polyEdge(p, uVideoPoly5.zw, uVideoPoly6.xy, inside, minD2);
    polyEdge(p, uVideoPoly6.xy, uVideoPoly6.zw, inside, minD2);
    polyEdge(p, uVideoPoly6.zw, uVideoPoly7.xy, inside, minD2);
    polyEdge(p, uVideoPoly7.xy, uVideoPoly7.zw, inside, minD2);
    polyEdge(p, uVideoPoly7.zw, uVideoPoly0.xy, inside, minD2);
    float sd = sqrt(minD2) * (inside > 0.5 ? -1.0 : 1.0);
    return 1.0 - smoothstep(-aa * 0.5, aa * 0.5, sd);
}

float blendColorDodgeCh(float b, float s) {
    if (b <= 0.0) return 0.0;
    if (s >= 1.0) return 1.0;
    return min(1.0, b / max(1.0 - s, 0.0001));
}

float blendColorBurnCh(float b, float s) {
    if (b >= 1.0) return 1.0;
    if (s <= 0.0) return 0.0;
    return 1.0 - min(1.0, (1.0 - b) / max(s, 0.0001));
}

float blendSoftLightCh(float b, float s) {
    if (s <= 0.5) {
        return b - (1.0 - 2.0 * s) * b * (1.0 - b);
    }
    float d = (b <= 0.25) ? (((16.0 * b - 12.0) * b + 4.0) * b) : sqrt(max(b, 0.0));
    return b + (2.0 * s - 1.0) * (d - b);
}

vec3 applyBlendMode(vec3 b, vec3 s, float mode) {
    if (mode < 1.5) return b * s;
    if (mode < 2.5) return 1.0 - (1.0 - b) * (1.0 - s);
    if (mode < 3.5) return mix(2.0 * b * s, 1.0 - 2.0 * (1.0 - b) * (1.0 - s), step(0.5, b));
    if (mode < 4.5) return min(b, s);
    if (mode < 5.5) return max(b, s);
    if (mode < 6.5) return vec3(blendColorDodgeCh(b.r, s.r), blendColorDodgeCh(b.g, s.g), blendColorDodgeCh(b.b, s.b));
    if (mode < 7.5) return vec3(blendColorBurnCh(b.r, s.r), blendColorBurnCh(b.g, s.g), blendColorBurnCh(b.b, s.b));
    if (mode < 8.5) return mix(2.0 * b * s, 1.0 - 2.0 * (1.0 - b) * (1.0 - s), step(0.5, s));
    if (mode < 9.5) return vec3(blendSoftLightCh(b.r, s.r), blendSoftLightCh(b.g, s.g), blendSoftLightCh(b.b, s.b));
    if (mode < 10.5) return abs(b - s);
    return b + s - 2.0 * b * s;
}

void main() {
    vec4 ov;
    if (uUse2dOverlay > 0.5) {
        vec2 ovUv2d = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
        ov = texture2D(uOverlay2dSampler, clamp(ovUv2d, 0.0, 1.0));
    } else {
        vec2 tileUv = mix(uTileBounds.xy, uTileBounds.zw, vTexSamplingCoord);
        vec2 ovUv = (uOverlayMatrix * vec4(tileUv, 0.0, 1.0)).xy;
        ov = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
    }
    if (uSkipBaseSample > 0.5) {
        gl_FragColor = vec4(ov.rgb, 1.0);
        return;
    }
    vec4 base;
    if (uVideoTexelAndFlags.z < 0.5 && uVideoTexelAndFlags.w < 0.5) {
        base = texture2D(uTexSampler, vTexSamplingCoord);
    } else {
        vec2 domUv = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
        float aa = max(uVideoTexelAndFlags.y, 0.0005);
        vec3 srcH = vec3(
            dot(uVideoInvRow0.xyz, vec3(domUv, 1.0)),
            dot(uVideoInvRow1.xyz, vec3(domUv, 1.0)),
            dot(uVideoInvRow2.xyz, vec3(domUv, 1.0))
        );
        float validW = step(0.0001, srcH.z);
        vec2 srcDom = srcH.xy / max(srcH.z, 0.0001);
        float inBounds = validW * step(0.0, srcDom.x) * step(srcDom.x, 1.0)
                                * step(0.0, srcDom.y) * step(srcDom.y, 1.0);

        float clipMask = 1.0;
        if (uVideoTexelAndFlags.z > 0.5) {
            bool hasClipBox = uVideoClipRect.x > 1e-4 || uVideoClipRect.y > 1e-4 ||
                uVideoClipRect.z < 0.9999 || uVideoClipRect.w < 0.9999 ||
                uVideoClipRadii.x > 1e-4 || uVideoClipRadii.y > 1e-4 ||
                uVideoClipRadii.z > 1e-4 || uVideoClipRadii.w > 1e-4;
            if (hasClipBox) {
                float aspect = max(uVideoBgAndMeta.w, 0.05);
                vec2 cCenter = 0.5 * (uVideoClipRect.xy + uVideoClipRect.zw);
                vec2 cHalf = 0.5 * (uVideoClipRect.zw - uVideoClipRect.xy);
                vec2 pScr = vec2((domUv.x - cCenter.x) * aspect, domUv.y - cCenter.y);
                vec2 bScr = vec2(cHalf.x * aspect, cHalf.y);
                float dScr = sdRoundedBox4(pScr, bScr, uVideoClipRadii);
                clipMask *= (1.0 - smoothstep(-aa * 0.5, aa * 0.5, dScr));
            }

            float shapeType = uVideoClipInv0.w;
            if (shapeType > 0.5) {
                vec3 qlH = vec3(
                    dot(uVideoClipInv0.xyz, vec3(domUv, 1.0)),
                    dot(uVideoClipInv1.xyz, vec3(domUv, 1.0)),
                    dot(uVideoClipInv2.xyz, vec3(domUv, 1.0))
                );
                float qlValid = step(0.0001, qlH.z);
                vec2 ql = qlH.xy / max(qlH.z, 0.0001);
                if (shapeType < 1.5) {
                    float sAsp = max(uVideoClipInv1.w, 0.05);
                    vec2 lc = 0.5 * (uVideoClipShape.xy + uVideoClipShape.zw);
                    vec2 lb = 0.5 * (uVideoClipShape.zw - uVideoClipShape.xy);
                    float dLoc = sdRoundedBox4(vec2((ql.x - lc.x) * sAsp, ql.y - lc.y), vec2(lb.x * sAsp, lb.y), uVideoClipShapeRadii);
                    clipMask *= qlValid * (1.0 - smoothstep(-aa * 0.5, aa * 0.5, dLoc));
                } else if (shapeType < 2.5) {
                    vec2 dd = (ql - uVideoClipShape.xy) / max(uVideoClipShape.zw, vec2(0.0001));
                    float lenD = length(dd);
                    float aaE = max(aa / max(min(uVideoClipShape.z, uVideoClipShape.w), 0.01), 0.002);
                    clipMask *= qlValid * (1.0 - smoothstep(1.0 - aaE, 1.0 + aaE, lenD));
                } else {
                    clipMask *= qlValid * evalPolygonMask(ql, max(aa * 1.2, 0.001));
                }
            }
        }

        float gradMask = 1.0;
        if (uVideoMask0.x > 0.5) {
            vec3 mH = vec3(
                dot(uVideoMaskInv0.xyz, vec3(domUv, 1.0)),
                dot(uVideoMaskInv1.xyz, vec3(domUv, 1.0)),
                dot(uVideoMaskInv2.xyz, vec3(domUv, 1.0))
            );
            float mValid = step(0.0001, mH.z);
            vec2 maskUv = mH.xy / max(mH.z, 0.0001);
            float tVal = 0.0;
            if (uVideoMask0.x < 1.5) {
                tVal = dot(maskUv - vec2(0.5), uVideoMask0.yz) + 0.5;
            } else if (uVideoMask0.x < 2.5) {
                float mAsp = max(uVideoBgAndMeta.w, 0.05);
                vec2 rd = maskUv - uVideoMask0.yz;
                float rNorm = sqrt((mAsp * mAsp + 1.0) * 0.5);
                tVal = length(vec2(rd.x * mAsp, rd.y)) / rNorm;
            } else if (uVideoMask0.x < 3.5) {
                vec2 rd = (maskUv - uVideoMask0.yz) * vec2(uVideoMaskInv0.w, uVideoMaskInv1.w);
                tVal = length(rd);
            } else {
                vec2 cd = maskUv - uVideoMask0.yz;
                float ang = (dot(cd, cd) > 1e-8)
                    ? (atan(cd.x * uVideoMaskInv1.w, -cd.y) - uVideoMaskInv0.w)
                    : 0.0;
                tVal = fract(ang / 6.28318530718);
            }
            float s0 = uVideoMask0.w;
            float s1 = uVideoMask1.x;
            float a0 = uVideoMask1.y;
            float a1 = uVideoMask1.z;
            float stopCount = uVideoMask1.w;
            if (stopCount <= 2.5 || tVal <= s1) {
                float u0 = clamp((tVal - s0) / max(s1 - s0, 0.0001), 0.0, 1.0);
                gradMask = mix(a0, a1, u0);
            } else if (stopCount <= 3.5 || tVal <= uVideoMask2.x) {
                float u1 = clamp((tVal - s1) / max(uVideoMask2.x - s1, 0.0001), 0.0, 1.0);
                gradMask = mix(a1, uVideoMask2.z, u1);
            } else {
                float u2 = clamp((tVal - uVideoMask2.x) / max(uVideoMask2.y - uVideoMask2.x, 0.0001), 0.0, 1.0);
                gradMask = mix(uVideoMask2.z, uVideoMask2.w, u2);
            }
            gradMask *= mValid;
        }

        float vAlpha = clamp(inBounds * clipMask * gradMask * uVideoInvRow0.w, 0.0, 1.0);
        vec3 vcol = uVideoBgAndMeta.rgb;
        if (vAlpha > 0.001) {
            vec2 sampleUv = vec2(srcDom.x, 1.0 - srcDom.y);
            vec3 sampled = texture2D(uTexSampler, sampleUv).rgb;
            if (uVideoTexelAndFlags.w > 0.5) {
                sampled = clamp(vec3(
                    dot(uVideoColorRow0.xyz, sampled) + uVideoColorRow0.w,
                    dot(uVideoColorRow1.xyz, sampled) + uVideoColorRow1.w,
                    dot(uVideoColorRow2.xyz, sampled) + uVideoColorRow2.w
                ), 0.0, 1.0);
            }
            if (uVideoInvRow2.w > 0.5 && dot(uVideoBgAndMeta.rgb, vec3(1.0)) > 0.001) {
                sampled = clamp(applyBlendMode(uVideoBgAndMeta.rgb, sampled, uVideoInvRow2.w), 0.0, 1.0);
            }
            vcol = mix(uVideoBgAndMeta.rgb, sampled, vAlpha);
        }
        base = vec4(vcol, 1.0);
    }
    float a = clamp(ov.a * uOverlayAlpha, 0.0, 1.0);
    vec3 premulOv = ov.rgb * uOverlayAlpha;
    vec3 outRgb = premulOv + base.rgb * (1.0 - a);
    gl_FragColor = vec4(outRgb, max(base.a, a));
}
"""


    /**
     * Standalone per-video DOM CSS FX shader used in Media3 multi-track compositing (2+ overlapping
     * `<video>` clips). Applies the exact same projective homography, 3D-projective screen/local SDF
     * clip-path (up to 16-vertex polygons), element-local multi-stop linear/radial/conic gradient mask,
     * separable Gaussian pre-blur, and 3x4 color filter as [OES_COMPOSITE_FRAG_SHADER], outputting
     * straight RGBA alpha (`vec4(sampled, vAlpha)` / `vec4(0.0)`) for native Media3 alpha compositing.
     */
    internal const val PER_VIDEO_DOM_FX_FRAG_SHADER = """
#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;

uniform vec4 uVideoInvRow0;        // (h00, h01, h02, opacity)
uniform vec4 uVideoInvRow1;        // (h10, h11, h12, unused)
uniform vec4 uVideoInvRow2;        // (h20, h21, h22, unused)
uniform vec4 uVideoClipRect;       // (clipL, clipT, clipR, clipB) in DOM UV [0..1]
uniform vec4 uVideoClipRadii;      // (rTR, rBR, rTL, rBL) normalized by renderH
uniform vec4 uVideoClipInv0;       // (c00, c01, c02, shapeType)
uniform vec4 uVideoClipInv1;       // (c10, c11, c12, shapeAspect)
uniform vec4 uVideoClipInv2;       // (c20, c21, c22, 0)
uniform vec4 uVideoClipShape;      // rect:(l,t,r,b) | ellipse:(cx,cy,rx,ry) | poly:(count,0,0,0)
uniform vec4 uVideoClipShapeRadii; // local rounded-rect 4 corners (rTR, rBR, rTL, rBL)
uniform vec4 uVideoPoly0;          // (x0, y0, x1, y1)
uniform vec4 uVideoPoly1;          // (x2, y2, x3, y3)
uniform vec4 uVideoPoly2;          // (x4, y4, x5, y5)
uniform vec4 uVideoPoly3;          // (x6, y6, x7, y7)
uniform vec4 uVideoPoly4;          // (x8, y8, x9, y9)
uniform vec4 uVideoPoly5;          // (x10, y10, x11, y11)
uniform vec4 uVideoPoly6;          // (x12, y12, x13, y13)
uniform vec4 uVideoPoly7;          // (x14, y14, x15, y15)
uniform vec4 uVideoMask0;          // (maskType, dx/cx, dy/cy, s0/r0)
uniform vec4 uVideoMask1;          // (s1/r1, a0, a1, stopCount)
uniform vec4 uVideoMask2;          // (s2/r2, s3/r3, a2, a3)
uniform vec4 uVideoMaskInv0;       // (m00, m01, m02, extra0: invRx | startRad)
uniform vec4 uVideoMaskInv1;       // (m10, m11, m12, extra1: invRy | aspect)
uniform vec4 uVideoMaskInv2;       // (m20, m21, m22, 0)
uniform vec4 uVideoColorRow0;      // (m00, m01, m02, t0)
uniform vec4 uVideoColorRow1;      // (m10, m11, m12, t1)
uniform vec4 uVideoColorRow2;      // (m20, m21, m22, t2)
uniform vec4 uVideoTexelAndFlags;  // (1/W, 1/H, hasTransformOrClip, hasColorFilter)
uniform vec4 uVideoBgAndMeta;      // (0, 0, 0, W/H)
varying vec2 vTexSamplingCoord;

float sdRoundedBox4(vec2 p, vec2 b, vec4 r) {
    vec2 rr = (p.x > 0.0) ? r.xy : r.zw;
    float rad = (p.y > 0.0) ? rr.y : rr.x;
    rad = min(rad, min(b.x, b.y));
    vec2 q = abs(p) - b + vec2(rad);
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - rad;
}

void polyEdge(vec2 p, vec2 a, vec2 b, inout float inside, inout float minD2) {
    vec2 e = b - a;
    vec2 w = p - a;
    float e2 = dot(e, e);
    if (e2 > 1e-8) {
        vec2 c = w - e * clamp(dot(w, e) / e2, 0.0, 1.0);
        minD2 = min(minD2, dot(c, c));
        bool cond = ((a.y > p.y) != (b.y > p.y)) &&
            (p.x < (b.x - a.x) * (p.y - a.y) / (b.y - a.y) + a.x);
        if (cond) inside = 1.0 - inside;
    }
}

float evalPolygonMask(vec2 p, float aa) {
    float inside = 0.0;
    float minD2 = 1e6;
    polyEdge(p, uVideoPoly0.xy, uVideoPoly0.zw, inside, minD2);
    polyEdge(p, uVideoPoly0.zw, uVideoPoly1.xy, inside, minD2);
    polyEdge(p, uVideoPoly1.xy, uVideoPoly1.zw, inside, minD2);
    polyEdge(p, uVideoPoly1.zw, uVideoPoly2.xy, inside, minD2);
    polyEdge(p, uVideoPoly2.xy, uVideoPoly2.zw, inside, minD2);
    polyEdge(p, uVideoPoly2.zw, uVideoPoly3.xy, inside, minD2);
    polyEdge(p, uVideoPoly3.xy, uVideoPoly3.zw, inside, minD2);
    polyEdge(p, uVideoPoly3.zw, uVideoPoly4.xy, inside, minD2);
    polyEdge(p, uVideoPoly4.xy, uVideoPoly4.zw, inside, minD2);
    polyEdge(p, uVideoPoly4.zw, uVideoPoly5.xy, inside, minD2);
    polyEdge(p, uVideoPoly5.xy, uVideoPoly5.zw, inside, minD2);
    polyEdge(p, uVideoPoly5.zw, uVideoPoly6.xy, inside, minD2);
    polyEdge(p, uVideoPoly6.xy, uVideoPoly6.zw, inside, minD2);
    polyEdge(p, uVideoPoly6.zw, uVideoPoly7.xy, inside, minD2);
    polyEdge(p, uVideoPoly7.xy, uVideoPoly7.zw, inside, minD2);
    polyEdge(p, uVideoPoly7.zw, uVideoPoly0.xy, inside, minD2);
    float sd = sqrt(minD2) * (inside > 0.5 ? -1.0 : 1.0);
    return 1.0 - smoothstep(-aa * 0.5, aa * 0.5, sd);
}

void main() {
    vec2 domUv = vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y);
    float aa = max(uVideoTexelAndFlags.y, 0.0005);
    vec3 srcH = vec3(
        dot(uVideoInvRow0.xyz, vec3(domUv, 1.0)),
        dot(uVideoInvRow1.xyz, vec3(domUv, 1.0)),
        dot(uVideoInvRow2.xyz, vec3(domUv, 1.0))
    );
    float validW = step(0.0001, srcH.z);
    vec2 srcDom = srcH.xy / max(srcH.z, 0.0001);
    float inBounds = validW * step(0.0, srcDom.x) * step(srcDom.x, 1.0)
                            * step(0.0, srcDom.y) * step(srcDom.y, 1.0);

    float clipMask = 1.0;
    if (uVideoTexelAndFlags.z > 0.5) {
        bool hasClipBox = uVideoClipRect.x > 1e-4 || uVideoClipRect.y > 1e-4 ||
            uVideoClipRect.z < 0.9999 || uVideoClipRect.w < 0.9999 ||
            uVideoClipRadii.x > 1e-4 || uVideoClipRadii.y > 1e-4 ||
            uVideoClipRadii.z > 1e-4 || uVideoClipRadii.w > 1e-4;
        if (hasClipBox) {
            float aspect = max(uVideoBgAndMeta.w, 0.05);
            vec2 cCenter = 0.5 * (uVideoClipRect.xy + uVideoClipRect.zw);
            vec2 cHalf = 0.5 * (uVideoClipRect.zw - uVideoClipRect.xy);
            vec2 pScr = vec2((domUv.x - cCenter.x) * aspect, domUv.y - cCenter.y);
            vec2 bScr = vec2(cHalf.x * aspect, cHalf.y);
            float dScr = sdRoundedBox4(pScr, bScr, uVideoClipRadii);
            clipMask *= (1.0 - smoothstep(-aa * 0.5, aa * 0.5, dScr));
        }

        float shapeType = uVideoClipInv0.w;
        if (shapeType > 0.5) {
            vec3 qlH = vec3(
                dot(uVideoClipInv0.xyz, vec3(domUv, 1.0)),
                dot(uVideoClipInv1.xyz, vec3(domUv, 1.0)),
                dot(uVideoClipInv2.xyz, vec3(domUv, 1.0))
            );
            float qlValid = step(0.0001, qlH.z);
            vec2 ql = qlH.xy / max(qlH.z, 0.0001);
            if (shapeType < 1.5) {
                float sAsp = max(uVideoClipInv1.w, 0.05);
                vec2 lc = 0.5 * (uVideoClipShape.xy + uVideoClipShape.zw);
                vec2 lb = 0.5 * (uVideoClipShape.zw - uVideoClipShape.xy);
                float dLoc = sdRoundedBox4(vec2((ql.x - lc.x) * sAsp, ql.y - lc.y), vec2(lb.x * sAsp, lb.y), uVideoClipShapeRadii);
                clipMask *= qlValid * (1.0 - smoothstep(-aa * 0.5, aa * 0.5, dLoc));
            } else if (shapeType < 2.5) {
                vec2 dd = (ql - uVideoClipShape.xy) / max(uVideoClipShape.zw, vec2(0.0001));
                float lenD = length(dd);
                float aaE = max(aa / max(min(uVideoClipShape.z, uVideoClipShape.w), 0.01), 0.002);
                clipMask *= qlValid * (1.0 - smoothstep(1.0 - aaE, 1.0 + aaE, lenD));
            } else {
                clipMask *= qlValid * evalPolygonMask(ql, max(aa * 1.2, 0.001));
            }
        }
    }

    float gradMask = 1.0;
    if (uVideoMask0.x > 0.5) {
        vec3 mH = vec3(
            dot(uVideoMaskInv0.xyz, vec3(domUv, 1.0)),
            dot(uVideoMaskInv1.xyz, vec3(domUv, 1.0)),
            dot(uVideoMaskInv2.xyz, vec3(domUv, 1.0))
        );
        float mValid = step(0.0001, mH.z);
        vec2 maskUv = mH.xy / max(mH.z, 0.0001);
        float tVal = 0.0;
        if (uVideoMask0.x < 1.5) {
            tVal = dot(maskUv - vec2(0.5), uVideoMask0.yz) + 0.5;
        } else if (uVideoMask0.x < 2.5) {
            float mAsp = max(uVideoBgAndMeta.w, 0.05);
            vec2 rd = maskUv - uVideoMask0.yz;
            float rNorm = sqrt((mAsp * mAsp + 1.0) * 0.5);
            tVal = length(vec2(rd.x * mAsp, rd.y)) / rNorm;
        } else if (uVideoMask0.x < 3.5) {
            vec2 rd = (maskUv - uVideoMask0.yz) * vec2(uVideoMaskInv0.w, uVideoMaskInv1.w);
            tVal = length(rd);
        } else {
            vec2 cd = maskUv - uVideoMask0.yz;
            float ang = (dot(cd, cd) > 1e-8)
                ? (atan(cd.x * uVideoMaskInv1.w, -cd.y) - uVideoMaskInv0.w)
                : 0.0;
            tVal = fract(ang / 6.28318530718);
        }
        float s0 = uVideoMask0.w;
        float s1 = uVideoMask1.x;
        float a0 = uVideoMask1.y;
        float a1 = uVideoMask1.z;
        float stopCount = uVideoMask1.w;
        if (stopCount <= 2.5 || tVal <= s1) {
            float u0 = clamp((tVal - s0) / max(s1 - s0, 0.0001), 0.0, 1.0);
            gradMask = mix(a0, a1, u0);
        } else if (stopCount <= 3.5 || tVal <= uVideoMask2.x) {
            float u1 = clamp((tVal - s1) / max(uVideoMask2.x - s1, 0.0001), 0.0, 1.0);
            gradMask = mix(a1, uVideoMask2.z, u1);
        } else {
            float u2 = clamp((tVal - uVideoMask2.x) / max(uVideoMask2.y - uVideoMask2.x, 0.0001), 0.0, 1.0);
            gradMask = mix(uVideoMask2.z, uVideoMask2.w, u2);
        }
        gradMask *= mValid;
    }

    float vAlpha = clamp(inBounds * clipMask * gradMask * uVideoInvRow0.w, 0.0, 1.0);
    if (vAlpha <= 0.001) {
        gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
        return;
    }
    vec2 sampleUv = vec2(srcDom.x, 1.0 - srcDom.y);
    vec3 sampled = texture2D(uTexSampler, sampleUv).rgb;
    if (uVideoTexelAndFlags.w > 0.5) {
        sampled = clamp(vec3(
            dot(uVideoColorRow0.xyz, sampled) + uVideoColorRow0.w,
            dot(uVideoColorRow1.xyz, sampled) + uVideoColorRow1.w,
            dot(uVideoColorRow2.xyz, sampled) + uVideoColorRow2.w
        ), 0.0, 1.0);
    }
    gl_FragColor = vec4(sampled, vAlpha);
}
"""

    internal const val OES_PROBE_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
precision mediump float;
uniform samplerExternalOES uOverlaySampler;
uniform mat4 uOverlayMatrix;
varying vec2 vTexSamplingCoord;
void main() {
    vec2 ovUv = (uOverlayMatrix * vec4(vTexSamplingCoord, 0.0, 1.0)).xy;
    gl_FragColor = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
}
"""

    internal const val OES_STAMP_READ_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform samplerExternalOES uOverlaySampler;
uniform mat4 uOverlayMatrix;
uniform vec2 uStampUv0;
uniform vec2 uStampUv1;
uniform vec2 uStampUv2;
uniform vec2 uStampUv3;
uniform vec2 uStampUv4;
uniform vec2 uStampUv5;
uniform vec2 uStampUv6;
uniform vec2 uStampUv7;
uniform vec2 uStampUv8;
void main() {
    float fx = gl_FragCoord.x;
    vec2 sampleUv = uStampUv0;
    if (fx < 1.0) {
        sampleUv = uStampUv0;
    } else if (fx < 2.0) {
        sampleUv = uStampUv1;
    } else if (fx < 3.0) {
        sampleUv = uStampUv2;
    } else if (fx < 4.0) {
        sampleUv = uStampUv3;
    } else if (fx < 5.0) {
        sampleUv = uStampUv4;
    } else if (fx < 6.0) {
        sampleUv = uStampUv5;
    } else if (fx < 7.0) {
        sampleUv = uStampUv6;
    } else if (fx < 8.0) {
        sampleUv = uStampUv7;
    } else {
        sampleUv = uStampUv8;
    }
    vec2 ovUv = (uOverlayMatrix * vec4(sampleUv, 0.0, 1.0)).xy;
    gl_FragColor = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
}
"""

    internal const val PASSTHROUGH_FRAG_SHADER = """
#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
varying vec2 vTexSamplingCoord;
void main() {
    gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord);
}
"""

    internal fun createOesTextureId(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
        return texId
    }

    internal fun create2dTextureId(): Int {
        val ids = IntArray(1)
        GLES20.glGenTextures(1, ids, 0)
        val texId = ids[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texId)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        val seed = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder())
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, 1, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, seed)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        return texId
    }

}
