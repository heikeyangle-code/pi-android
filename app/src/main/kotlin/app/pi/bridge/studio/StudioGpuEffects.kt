package app.pi.bridge.studio

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.view.WindowManager
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.OverlaySettings
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.AudioProcessor.StreamMetadata
import androidx.media3.common.audio.AudioProcessor.UnhandledAudioFormatException
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.BitmapOverlay
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.StaticOverlaySettings
import androidx.media3.effect.TextureOverlay
import com.google.common.collect.ImmutableList
import app.pi.PiActivityTracker
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import org.json.JSONTokener
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicIntegerArray
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Pi Media Architecture v4 — Native Hardware GPU Primitives:
 * 1. [WebViewOesCompositeEffect]: Deterministic System WebView overlay with:
 *    - Hardware zero-copy VirtualDisplay OES path for opaque HTML/WebGL compositions.
 *    - Guaranteed true-alpha ARGB_8888 `GL_TEXTURE_2D` path (`GLUtils.texSubImage2D`) for transparent
 *      overlays over `<video>` (immune to SurfaceFlinger opaque VirtualDisplay and OEM `Surface.lockCanvas` RGBX bugs).
 *    - Unchanged-frame skip fast path when overlay DOM/animations are static between frames.
 *    - Main-Looper `Handler` timers (`Message.obtain`) so detached offscreen WebViews NEVER hang.
 * 2. [InPipelineFrameTapEffect]: Zero-extra-pass GPU framebuffer tap for `verifyFrames`.
 * 3. [StudioAudioGainFadeProcessor]: Sample-accurate Media3 PCM audio gain, fade-in/out, and ducking.
 */
@OptIn(UnstableApi::class)
object StudioGpuEffects {

    private const val VERTEX_SHADER = """
#version 100
attribute vec4 aFramePosition;
varying vec2 vTexSamplingCoord;
void main() {
    gl_Position = aFramePosition;
    vTexSamplingCoord = aFramePosition.xy * 0.5 + 0.5;
}
"""

    /**
     * Tier 0 ultra-light shader (~v0.6.0 register footprint): used for pure HTML frames and
     * real-footage frames with no active `<video>` CSS effects. Keeps Adreno/Mali GPU occupancy
     * at maximum and avoids the register pressure of the full video-FX superset shader.
     */
    private const val OES_PASSTHROUGH_FRAG_SHADER = """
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
    private const val OES_FAST_VIDFX_FRAG_SHADER = """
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

    private const val OES_COMPOSITE_FRAG_SHADER = """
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
uniform vec4 uVideoInvRow1;        // (h10, h11, h12, blurPx)
uniform vec4 uVideoInvRow2;        // (h20, h21, h22, blendMode)
uniform vec4 uVideoClipRect;       // (clipL, clipT, clipR, clipB) in DOM UV [0..1]
uniform vec4 uVideoClipRadii;      // (rTR, rBR, rTL, rBL) normalized by renderH
uniform vec4 uVideoClipLocal0;     // (La, Lb, Lc, Ld)
uniform vec4 uVideoClipLocal1;     // (Le, Lf, shapeType, shapeAspect)
uniform vec4 uVideoClipShape;      // rect:(l,t,r,b) | ellipse:(cx,cy,rx,ry) | poly:(n,0,0,0)
uniform vec4 uVideoClipShapeRadii; // local (rTR, rBR, rTL, rBL) normalized by clipBoxH
uniform vec4 uVideoPoly0;          // (v0.xy, v1.xy)
uniform vec4 uVideoPoly1;          // (v2.xy, v3.xy)
uniform vec4 uVideoPoly2;          // (v4.xy, v5.xy)
uniform vec4 uVideoPoly3;          // (v6.xy, v7.xy)
uniform vec4 uVideoMask0;          // (maskType, dx/cx, dy/cy, s0/r0)
uniform vec4 uVideoMask1;          // (s1/r1, a0, a1, 0)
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
    float ee = max(dot(e, e), 1e-8);
    vec2 proj = w - e * clamp(dot(w, e) / ee, 0.0, 1.0);
    minD2 = min(minD2, dot(proj, proj));
    bool condA = a.y > p.y;
    bool condB = b.y > p.y;
    if (condA != condB) {
        float xInt = a.x + (p.y - a.y) * (b.x - a.x) / (b.y - a.y);
        if (p.x < xInt) {
            inside = 1.0 - inside;
        }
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
    polyEdge(p, uVideoPoly3.zw, uVideoPoly0.xy, inside, minD2);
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

vec3 sampleVideoWithBlur(vec2 uv, float blurPx) {
    if (blurPx <= 0.25) {
        return texture2D(uTexSampler, uv).rgb;
    }
    vec2 r = vec2(min(blurPx, 24.0)) * uVideoTexelAndFlags.xy;
    if (blurPx <= 4.0) {
        vec2 rA = r * 0.7;
        vec3 sum = texture2D(uTexSampler, uv).rgb * 0.25;
        sum += texture2D(uTexSampler, clamp(uv + vec2(rA.x, 0.0), 0.0, 1.0)).rgb * 0.125;
        sum += texture2D(uTexSampler, clamp(uv - vec2(rA.x, 0.0), 0.0, 1.0)).rgb * 0.125;
        sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, rA.y), 0.0, 1.0)).rgb * 0.125;
        sum += texture2D(uTexSampler, clamp(uv - vec2(0.0, rA.y), 0.0, 1.0)).rgb * 0.125;
        sum += texture2D(uTexSampler, clamp(uv + vec2(r.x, r.y), 0.0, 1.0)).rgb * 0.0625;
        sum += texture2D(uTexSampler, clamp(uv + vec2(-r.x, r.y), 0.0, 1.0)).rgb * 0.0625;
        sum += texture2D(uTexSampler, clamp(uv + vec2(r.x, -r.y), 0.0, 1.0)).rgb * 0.0625;
        sum += texture2D(uTexSampler, clamp(uv + vec2(-r.x, -r.y), 0.0, 1.0)).rgb * 0.0625;
        return sum;
    }
    vec2 rIn = r * 0.50;
    vec2 rOut = r * 0.90;
    vec3 sum = texture2D(uTexSampler, uv).rgb * 0.20;
    sum += texture2D(uTexSampler, clamp(uv + vec2(rIn.x, 0.0), 0.0, 1.0)).rgb * 0.12;
    sum += texture2D(uTexSampler, clamp(uv - vec2(rIn.x, 0.0), 0.0, 1.0)).rgb * 0.12;
    sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, rIn.y), 0.0, 1.0)).rgb * 0.12;
    sum += texture2D(uTexSampler, clamp(uv - vec2(0.0, rIn.y), 0.0, 1.0)).rgb * 0.12;
    sum += texture2D(uTexSampler, clamp(uv + vec2(rOut.x, rOut.y), 0.0, 1.0)).rgb * 0.08;
    sum += texture2D(uTexSampler, clamp(uv + vec2(-rOut.x, rOut.y), 0.0, 1.0)).rgb * 0.08;
    sum += texture2D(uTexSampler, clamp(uv + vec2(rOut.x, -rOut.y), 0.0, 1.0)).rgb * 0.08;
    sum += texture2D(uTexSampler, clamp(uv + vec2(-rOut.x, -rOut.y), 0.0, 1.0)).rgb * 0.08;
    return sum;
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
    if (uVideoTexelAndFlags.z < 0.5 && uVideoTexelAndFlags.w < 0.5 && uVideoInvRow1.w < 0.25) {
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

            float shapeType = uVideoClipLocal1.z;
            if (shapeType > 0.5) {
                vec2 ql = vec2(
                    uVideoClipLocal0.x * domUv.x + uVideoClipLocal0.z * domUv.y + uVideoClipLocal1.x,
                    uVideoClipLocal0.y * domUv.x + uVideoClipLocal0.w * domUv.y + uVideoClipLocal1.y
                );
                if (shapeType < 1.5) {
                    float sAsp = max(uVideoClipLocal1.w, 0.05);
                    vec2 lc = 0.5 * (uVideoClipShape.xy + uVideoClipShape.zw);
                    vec2 lb = 0.5 * (uVideoClipShape.zw - uVideoClipShape.xy);
                    float dLoc = sdRoundedBox4(vec2((ql.x - lc.x) * sAsp, ql.y - lc.y), vec2(lb.x * sAsp, lb.y), uVideoClipShapeRadii);
                    clipMask *= (1.0 - smoothstep(-aa * 0.5, aa * 0.5, dLoc));
                } else if (shapeType < 2.5) {
                    vec2 dd = (ql - uVideoClipShape.xy) / max(uVideoClipShape.zw, vec2(0.0001));
                    float lenD = length(dd);
                    float aaE = max(aa / max(min(uVideoClipShape.z, uVideoClipShape.w), 0.01), 0.002);
                    clipMask *= (1.0 - smoothstep(1.0 - aaE, 1.0 + aaE, lenD));
                } else {
                    clipMask *= evalPolygonMask(ql, max(aa * 1.2, 0.001));
                }
            }
        }

        float gradMask = 1.0;
        if (uVideoMask0.x > 0.5) {
            float mAsp = max(uVideoBgAndMeta.w, 0.05);
            vec2 rd = domUv - uVideoMask0.yz;
            float rNorm = sqrt((mAsp * mAsp + 1.0) * 0.5);
            float tVal = (uVideoMask0.x < 1.5)
                ? (dot(domUv - vec2(0.5), uVideoMask0.yz) + 0.5)
                : (length(vec2(rd.x * mAsp, rd.y)) / rNorm);
            float u = clamp((tVal - uVideoMask0.w) / max(uVideoMask1.x - uVideoMask0.w, 0.0001), 0.0, 1.0);
            gradMask = mix(uVideoMask1.y, uVideoMask1.z, u);
        }

        float vAlpha = clamp(inBounds * clipMask * gradMask * uVideoInvRow0.w, 0.0, 1.0);
        vec3 vcol = uVideoBgAndMeta.rgb;
        if (vAlpha > 0.001) {
            vec2 sampleUv = vec2(srcDom.x, 1.0 - srcDom.y);
            vec3 sampled = sampleVideoWithBlur(sampleUv, uVideoInvRow1.w);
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
     * `<video>` clips). Applies the exact same projective homography, screen/local SDF clip-path,
     * 2-stop gradient mask, 9-tap blur, and 3x4 color filter as [OES_COMPOSITE_FRAG_SHADER], but
     * outputs straight RGBA alpha (`vec4(sampled, vAlpha)` / `vec4(0.0)`) so Media3's native
     * `DefaultVideoCompositor` (`GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA`) composites upper videos
     * cleanly over lower video tracks with zero dark halo and zero shared WebView contention.
     */
    private const val PER_VIDEO_DOM_FX_FRAG_SHADER = """
#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;

uniform vec4 uVideoInvRow0;        // (h00, h01, h02, opacity)
uniform vec4 uVideoInvRow1;        // (h10, h11, h12, blurPx)
uniform vec4 uVideoInvRow2;        // (h20, h21, h22, unused)
uniform vec4 uVideoClipRect;       // (clipL, clipT, clipR, clipB) in DOM UV [0..1]
uniform vec4 uVideoClipRadii;      // (rTR, rBR, rTL, rBL) normalized by renderH
uniform vec4 uVideoClipLocal0;     // (La, Lb, Lc, Ld) 2x2 local clip inverse
uniform vec4 uVideoClipLocal1;     // (Le, Lf, shapeType, shapeAspect)
uniform vec4 uVideoClipShape;      // rect:(l,t,r,b) | ellipse:(cx,cy,rx,ry) | poly:(count,0,0,0)
uniform vec4 uVideoClipShapeRadii; // local rounded-rect 4 corners (rTR, rBR, rTL, rBL)
uniform vec4 uVideoPoly0;          // (x0, y0, x1, y1)
uniform vec4 uVideoPoly1;          // (x2, y2, x3, y3)
uniform vec4 uVideoPoly2;          // (x4, y4, x5, y5)
uniform vec4 uVideoPoly3;          // (x6, y6, x7, y7)
uniform vec4 uVideoMask0;          // (maskType, dx/cx, dy/cy, s0/r0)
uniform vec4 uVideoMask1;          // (s1/r1, a0, a1, 0)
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
    polyEdge(p, uVideoPoly3.zw, uVideoPoly0.xy, inside, minD2);
    float sd = sqrt(minD2) * (inside > 0.5 ? -1.0 : 1.0);
    return 1.0 - smoothstep(-aa * 0.5, aa * 0.5, sd);
}

vec3 sampleVideoWithBlur(vec2 uv, float blurPx) {
    if (blurPx <= 0.25) {
        return texture2D(uTexSampler, uv).rgb;
    }
    vec2 r = vec2(min(blurPx, 24.0)) * uVideoTexelAndFlags.xy;
    if (blurPx <= 4.0) {
        vec2 rA = r * 0.7;
        vec3 sum = texture2D(uTexSampler, uv).rgb * 0.25;
        sum += texture2D(uTexSampler, clamp(uv + vec2(rA.x, 0.0), 0.0, 1.0)).rgb * 0.125;
        sum += texture2D(uTexSampler, clamp(uv - vec2(rA.x, 0.0), 0.0, 1.0)).rgb * 0.125;
        sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, rA.y), 0.0, 1.0)).rgb * 0.125;
        sum += texture2D(uTexSampler, clamp(uv - vec2(0.0, rA.y), 0.0, 1.0)).rgb * 0.125;
        sum += texture2D(uTexSampler, clamp(uv + vec2(r.x, r.y), 0.0, 1.0)).rgb * 0.0625;
        sum += texture2D(uTexSampler, clamp(uv + vec2(-r.x, r.y), 0.0, 1.0)).rgb * 0.0625;
        sum += texture2D(uTexSampler, clamp(uv + vec2(r.x, -r.y), 0.0, 1.0)).rgb * 0.0625;
        sum += texture2D(uTexSampler, clamp(uv + vec2(-r.x, -r.y), 0.0, 1.0)).rgb * 0.0625;
        return sum;
    }
    vec2 rIn = r * 0.50;
    vec2 rOut = r * 0.90;
    vec3 sum = texture2D(uTexSampler, uv).rgb * 0.20;
    sum += texture2D(uTexSampler, clamp(uv + vec2(rIn.x, 0.0), 0.0, 1.0)).rgb * 0.12;
    sum += texture2D(uTexSampler, clamp(uv - vec2(rIn.x, 0.0), 0.0, 1.0)).rgb * 0.12;
    sum += texture2D(uTexSampler, clamp(uv + vec2(0.0, rIn.y), 0.0, 1.0)).rgb * 0.12;
    sum += texture2D(uTexSampler, clamp(uv - vec2(0.0, rIn.y), 0.0, 1.0)).rgb * 0.12;
    sum += texture2D(uTexSampler, clamp(uv + vec2(rOut.x, rOut.y), 0.0, 1.0)).rgb * 0.08;
    sum += texture2D(uTexSampler, clamp(uv + vec2(-rOut.x, rOut.y), 0.0, 1.0)).rgb * 0.08;
    sum += texture2D(uTexSampler, clamp(uv + vec2(rOut.x, -rOut.y), 0.0, 1.0)).rgb * 0.08;
    sum += texture2D(uTexSampler, clamp(uv + vec2(-rOut.x, -rOut.y), 0.0, 1.0)).rgb * 0.08;
    return sum;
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

        float shapeType = uVideoClipLocal1.z;
        if (shapeType > 0.5) {
            vec2 ql = vec2(
                uVideoClipLocal0.x * domUv.x + uVideoClipLocal0.z * domUv.y + uVideoClipLocal1.x,
                uVideoClipLocal0.y * domUv.x + uVideoClipLocal0.w * domUv.y + uVideoClipLocal1.y
            );
            if (shapeType < 1.5) {
                float sAsp = max(uVideoClipLocal1.w, 0.05);
                vec2 lc = 0.5 * (uVideoClipShape.xy + uVideoClipShape.zw);
                vec2 lb = 0.5 * (uVideoClipShape.zw - uVideoClipShape.xy);
                float dLoc = sdRoundedBox4(vec2((ql.x - lc.x) * sAsp, ql.y - lc.y), vec2(lb.x * sAsp, lb.y), uVideoClipShapeRadii);
                clipMask *= (1.0 - smoothstep(-aa * 0.5, aa * 0.5, dLoc));
            } else if (shapeType < 2.5) {
                vec2 dd = (ql - uVideoClipShape.xy) / max(uVideoClipShape.zw, vec2(0.0001));
                float lenD = length(dd);
                float aaE = max(aa / max(min(uVideoClipShape.z, uVideoClipShape.w), 0.01), 0.002);
                clipMask *= (1.0 - smoothstep(1.0 - aaE, 1.0 + aaE, lenD));
            } else {
                clipMask *= evalPolygonMask(ql, max(aa * 1.2, 0.001));
            }
        }
    }

    float gradMask = 1.0;
    if (uVideoMask0.x > 0.5) {
        float mAsp = max(uVideoBgAndMeta.w, 0.05);
        vec2 rd = domUv - uVideoMask0.yz;
        float rNorm = sqrt((mAsp * mAsp + 1.0) * 0.5);
        float tVal = (uVideoMask0.x < 1.5)
            ? (dot(domUv - vec2(0.5), uVideoMask0.yz) + 0.5)
            : (length(vec2(rd.x * mAsp, rd.y)) / rNorm);
        float u = clamp((tVal - uVideoMask0.w) / max(uVideoMask1.x - uVideoMask0.w, 0.0001), 0.0, 1.0);
        gradMask = mix(uVideoMask1.y, uVideoMask1.z, u);
    }

    float vAlpha = clamp(inBounds * clipMask * gradMask * uVideoInvRow0.w, 0.0, 1.0);
    if (vAlpha <= 0.001) {
        gl_FragColor = vec4(0.0, 0.0, 0.0, 0.0);
        return;
    }
    vec2 sampleUv = vec2(srcDom.x, 1.0 - srcDom.y);
    vec3 sampled = sampleVideoWithBlur(sampleUv, uVideoInvRow1.w);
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

    private const val OES_PROBE_FRAG_SHADER = """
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

    private const val OES_STAMP_READ_FRAG_SHADER = """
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

    // Process-wide cached result of the 1ms GPU FBO alpha self-probe on this device's SurfaceFlinger:
    // true  = VirtualDisplay + translucent Presentation preserves alpha=0 -> 100% zero-copy GPU OES!
    // false = OEM SurfaceFlinger forces opaque VirtualDisplay -> safe Software Bitmap + Dirty-Band path.
    @Volatile
    private var cachedVirtualDisplayPreservesAlpha: Boolean? = null

    // Seed with wall-clock epoch micros so /local/__pi_r<seq>/ never collides with
    // WebView's persistent HTTP disk cache (max-age=3600) across App process restarts.
    private val renderCacheSessionSeq = AtomicLong(System.currentTimeMillis().coerceAtLeast(1L) * 1000L)

    private class PrefetchJob(
        val batchStart: Int,
        val seq: Int,
        val startedAtMs: Long = android.os.SystemClock.uptimeMillis(),
        val latch: CountDownLatch = CountDownLatch(1),
        val error: AtomicReference<Throwable?> = AtomicReference(null),
        val unchanged: AtomicBoolean = AtomicBoolean(false),
        val visualStateTimedOut: AtomicBoolean = AtomicBoolean(false),
        val videoFx: AtomicReference<List<String>> = AtomicReference(emptyList()),
    )

    private fun createOesTextureId(): Int {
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

    private fun create2dTextureId(): Int {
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

    // ----------------------------------------- Zero-Copy WebView OES + True-Alpha 2D Overlay ----

    internal fun create160DpiContext(ctx: Context, display: android.view.Display? = null): Context = runCatching {
        val base = if (display != null) ctx.createDisplayContext(display) else ctx
        val cfg = Configuration(base.resources.configuration).apply {
            densityDpi = DisplayMetrics.DENSITY_MEDIUM
            fontScale = 1.0f
        }
        base.createConfigurationContext(cfg)
    }.getOrDefault(ctx)

    internal fun presentationWebViewContext(pres: android.app.Presentation): Context =
        if (pres.context.resources.displayMetrics.densityDpi == DisplayMetrics.DENSITY_MEDIUM) {
            pres.context
        } else {
            create160DpiContext(pres.context)
        }

    internal fun createRenderVirtualDisplay(
        dm: DisplayManager,
        name: String,
        w: Int,
        h: Int,
        surface: Surface,
    ): VirtualDisplay? = dm.createVirtualDisplay(
        name,
        w,
        h,
        DisplayMetrics.DENSITY_MEDIUM,
        surface,
        DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY or
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION,
    )

    internal fun configurePresentationWindow(
        window: android.view.Window?,
        w: Int,
        h: Int,
        translucent: Boolean,
    ) {
        if (window == null) return
        if (translucent) {
            window.setFormat(android.graphics.PixelFormat.TRANSLUCENT)
            window.decorView.setBackgroundColor(Color.TRANSPARENT)
        }
        window.setBackgroundDrawableResource(android.R.color.transparent)
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        window.setGravity(Gravity.TOP or Gravity.START)
        window.setLayout(w, h)
    }

    /**
     * Resets through 0 before applying 100% scale so Chromium `AwSettings.setInitialPageScale`
     * always recomputes `100 / mDipScale / 100` using the WebView's finalized attached display
     * `dipScale` (working around Chromium `AwSettings.setDipScale` not re-syncing native scale).
     */
    internal fun applyDeterministicScale(wv: WebView) {
        wv.setInitialScale(0)
        wv.setInitialScale(100)
    }

    /**
     * Waits for a Presentation-hosted WebView to finish its async `ViewRootImpl.performTraversals()`
     * attach + layout at `(targetW, targetH)` BEFORE applying initial scale and loading HTML.
     * Prevents scripts from seeing `window.innerWidth === 0` (e.g. falling back to 1920x1080 on 4K)
     * and guarantees `AwContents.onAttachedToWindow` has finalized `mDipScale` before `setInitialScale(100)`.
     */
    internal fun awaitPresentationLayoutThen(
        wv: WebView,
        targetW: Int,
        targetH: Int,
        mainHandler: Handler,
        callbackToken: Any,
        isDisposed: () -> Boolean,
        onReady: () -> Unit,
    ) {
        val fired = AtomicBoolean(false)
        var layoutListener: View.OnLayoutChangeListener? = null
        fun complete(forceMeasure: Boolean) {
            if (!fired.compareAndSet(false, true)) return
            layoutListener?.let { runCatching { wv.removeOnLayoutChangeListener(it) } }
            layoutListener = null
            if (isDisposed()) return
            if (forceMeasure && (wv.width != targetW || wv.height != targetH)) {
                wv.measure(
                    View.MeasureSpec.makeMeasureSpec(targetW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(targetH, View.MeasureSpec.EXACTLY),
                )
                wv.layout(0, 0, targetW, targetH)
            }
            applyDeterministicScale(wv)
            onReady()
        }
        if (wv.isAttachedToWindow && wv.width == targetW && wv.height == targetH) {
            complete(forceMeasure = false)
            return
        }
        layoutListener = View.OnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (v.isAttachedToWindow && v.width == targetW && v.height == targetH) {
                val msg = Message.obtain(mainHandler) { complete(forceMeasure = false) }
                msg.obj = callbackToken
                mainHandler.sendMessage(msg)
            }
        }
        wv.addOnLayoutChangeListener(layoutListener)
        wv.requestLayout()
        val timeoutMsg = Message.obtain(mainHandler) { complete(forceMeasure = true) }
        timeoutMsg.obj = callbackToken
        mainHandler.sendMessageDelayed(timeoutMsg, 400L)
    }

    private val VIEWPORT_META_REGEX = Regex(
        """<meta\b[^>]*\bname\s*=\s*(?:"viewport"|'viewport'|viewport\b)[^>]*>""",
        setOf(RegexOption.IGNORE_CASE),
    )

    internal fun layoutSoftwareWebView(wv: WebView, w: Int, h: Int) {
        val wSpec = View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY)
        val hSpec = View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY)
        wv.measure(wSpec, hSpec)
        wv.layout(0, 0, w, h)
        applyDeterministicScale(wv)
    }

    internal fun stripViewportMetaTags(html: String): String =
        VIEWPORT_META_REGEX.replace(html, "")

    class WebViewOesCompositeEffect(
        private val html: String,
        private val baseDir: File?,
        private val authoredWidth: Int,
        private val authoredHeight: Int,
        private val durationMs: Long,
        private val timeOffsetMs: Long = 0L,
        private val staticSinglePaint: Boolean = false,
        private val staticFadeInMs: Long = 0L,
        private val staticFadeOutMs: Long = 0L,
        private val transparentBackground: Boolean = true,
        private val requestCwd: String? = MediaPathResolver.currentRequestCwd(),
        private val fps: Int = 30,
        private val totalFrames: Int = 0,
        private val bgColorArgb: Int = Color.BLACK,
        private val videoNaturalJson: String = "",
        private val outputWidth: Int = 0,
        private val outputHeight: Int = 0,
        private val applyVideoDomFx: Boolean = true,
    ) : GlEffect {

        private val atlasBatchRetryTimeouts = longArrayOf(2500L, 5000L, 8000L)

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            val appContext = context.applicationContext
            val capturedCwd = requestCwd ?: MediaPathResolver.currentRequestCwd()
            val safeFps = fps.coerceIn(1, 120)
            return object : BaseGlShaderProgram(useHdr, 2) {
                private val mainHandler = Handler(Looper.getMainLooper())
                private val callbackToken = Any()
                private val released = AtomicBoolean(false)
                // Dedicated callback thread prevents SurfaceTexture.onFrameAvailable from stalling
                // on Looper-less GL threads or competing with UI/WebView work on the main Looper.
                private val oesCallbackThread = HandlerThread("PiStudioOesCallback").apply { start() }
                private val oesCallbackHandler = Handler(oesCallbackThread.looper)
                private fun compileCompositeProgram(fragShader: String): GlProgram =
                    GlProgram(VERTEX_SHADER, fragShader).apply {
                        setBufferAttribute(
                            "aFramePosition",
                            GlUtil.getNormalizedCoordinateBounds(),
                            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                        )
                    }

                private val passthroughProgram = compileCompositeProgram(OES_PASSTHROUGH_FRAG_SHADER)
                private var fastVidFxProgram: GlProgram? = null
                private var fullVidFxProgram: GlProgram? = null
                private var passthroughGlChecked = false
                private var fastVidFxGlChecked = false
                private var fullVidFxGlChecked = false
                private val cacheSessionPrefix =
                    "${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}__pi_r${renderCacheSessionSeq.incrementAndGet()}/"
                private val sessionTilePath = "${cacheSessionPrefix}index.html"
                private val sessionHostPath = "${cacheSessionPrefix}__pi_atlas_host.html"
                private val oesTexId = createOesTextureId()
                private val overlay2dTexId = create2dTextureId()
                private val surfaceTexture = SurfaceTexture(oesTexId)
                private val surface = Surface(surfaceTexture)
                private val stMatrix = FloatArray(16).apply {
                    android.opengl.Matrix.setIdentityM(this, 0)
                }
                private val frameAvailable = AtomicBoolean(false)
                private val pendingFrameCount = AtomicInteger(0)
                @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
                private val frameLock = Object()
                private val bitmapLock = Any()
                private var overlayBitmap: Bitmap? = null
                private var overlayBitmapMaxW = 0
                private var overlayBitmapMaxH = 0
                private var overlayTexUploadedW = 0
                private var overlayTexUploadedH = 0
                private var dirtyUploadTop = 0
                private var dirtyUploadHeight = 0
                private var bitmapDirty = false
                private var hasRenderedOverlayFrame = false
                private var lastVisibleBandTop = -1
                private var lastVisibleBandBottom = -1
                private val visualStateSeq = AtomicLong(0L)
                private val renderProcessDead = AtomicBoolean(false)
                private val webViewRef = AtomicReference<WebView?>(null)
                private val virtualDisplayRef = AtomicReference<VirtualDisplay?>(null)
                private val presentationRef = AtomicReference<android.app.Presentation?>(null)
                private var useBitmapAlphaOverlay = false
                private var initialized = false
                private var staticPainted = false
                private var lastSeekMs = Long.MIN_VALUE
                private var renderW = authoredWidth.coerceIn(64, 4096)
                private var renderH = authoredHeight.coerceIn(64, 4096)
                private var atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH)
                private var preparedTileHtml: String = ""
                private var loadedBatchStartFrame: Int = Int.MIN_VALUE
                private var effectiveTotalFrames: Int = 0
                @Volatile
                private var activePrefetch: PrefetchJob? = null
                private var currentVideoFx: String = ""
                private var batchVideoFx: List<String> = emptyList()
                private var atlasBatchSeq: Int = 0
                @Volatile
                private var batchDurationEmaMs: Double = 0.0
                private var stampFboId: Int = 0
                private var stampTexId: Int = 0
                private var stampTexW: Int = 0
                private var stampProgram: GlProgram? = null
                private var stampReadBuf: ByteBuffer? = null
                private var stampReadBytes: ByteArray = ByteArray(0)
                private val stampPrevFbo = IntArray(1)
                private val stampPrevViewport = IntArray(4)
                private val fullTileBounds = floatArrayOf(0f, 0f, 1f, 1f)
                private var currentTileBounds = fullTileBounds
                private var tileUvTable: Array<FloatArray> = arrayOf(fullTileBounds)
                private val texelFlagsBuf = FloatArray(4)
                private val bgMetaBuf = FloatArray(4)
                private val poly0Buf = FloatArray(4)
                private val poly1Buf = FloatArray(4)
                private val poly2Buf = FloatArray(4)
                private val poly3Buf = FloatArray(4)
                // (Per-program first-draw GL checks tracked on passthroughGlChecked/fastVidFxGlChecked/fullVidFxGlChecked)
                private val vidFxState = StudioVideoDomBridge.VideoGpuTransformState.mutableIdentity()
                private var cachedFxPayload: String = ""

                init {
                    surfaceTexture.setOnFrameAvailableListener(
                        {
                            synchronized(frameLock) {
                                pendingFrameCount.incrementAndGet()
                                frameAvailable.set(true)
                                frameLock.notifyAll()
                            }
                        },
                        oesCallbackHandler,
                    )
                }

                // CRITICAL: Always schedule via mainHandler (Message.obtain) instead of View.postDelayed!
                // On Android API 24+, View.postDelayed on a detached WebView (mAttachInfo == null) NEVER
                // executes until dispatchAttachedToWindow(), which deadlocks offscreen software WebViews!
                private fun postMainDelayed(delayMs: Long, block: () -> Unit) {
                    if (released.get()) return
                    val msg = Message.obtain(mainHandler) {
                        if (!released.get()) block()
                    }
                    msg.obj = callbackToken
                    mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
                }

                private fun queryAvailableRamBytes(): Long = runCatching {
                    val am = appContext.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
                    val info = android.app.ActivityManager.MemoryInfo()
                    am?.getMemoryInfo(info)
                    info.availMem
                }.getOrDefault(-1L)

                private fun rebuildTileUvTable() {
                    tileUvTable = if (atlasLayout.isTiled) {
                        Array(atlasLayout.batchSize) { idx ->
                            StudioTileAtlas.computeTileUvBounds(atlasLayout, idx)
                        }
                    } else {
                        arrayOf(fullTileBounds)
                    }
                }

                private fun disableAtlasLayout() {
                    if (atlasLayout.isTiled) {
                        atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH, stampH = 0)
                        surfaceTexture.setDefaultBufferSize(renderW, renderH)
                        loadedBatchStartFrame = Int.MIN_VALUE
                        rebuildTileUvTable()
                        currentTileBounds = fullTileBounds
                        clearPrefetch()
                    }
                }

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    val newW = (if (outputWidth > 0) outputWidth else inputWidth).coerceIn(64, 4096)
                    val newH = (if (outputHeight > 0) outputHeight else inputHeight).coerceIn(64, 4096)
                    val dimsChanged = initialized && (newW != renderW || newH != renderH)
                    renderW = newW
                    renderH = newH
                    if (!initialized) {
                        initialized = true
                        effectiveTotalFrames = if (totalFrames > 0) {
                            totalFrames
                        } else {
                            kotlin.math.max(1, ((durationMs.coerceAtLeast(100L) * safeFps + 500L) / 1000L).toInt())
                        }
                        atlasLayout = StudioTileAtlas.selectAtlasLayout(
                            tileW = renderW,
                            tileH = renderH,
                            html = html,
                            totalFrames = effectiveTotalFrames,
                            staticSinglePaint = staticSinglePaint,
                            transparentBackground = transparentBackground,
                            availableRamBytes = queryAvailableRamBytes(),
                        )
                        rebuildTileUvTable()
                        if (atlasLayout.isTiled) {
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
                            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                        }
                        surfaceTexture.setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                        initOffscreenWebView(appContext, atlasLayout.atlasW, atlasLayout.atlasH)
                    } else {
                        if (dimsChanged) {
                            // Mid-stream resolution switch: rebuild stamp/atlas bounds cleanly so
                            // stale stamp UVs or mismatched tile dimensions never fail verification.
                            releaseStampVerifier()
                            if (atlasLayout.isTiled) {
                                disableAtlasLayout()
                            } else {
                                atlasLayout = StudioTileAtlas.AtlasLayout(1, 1, renderW, renderH, stampH = 0)
                                rebuildTileUvTable()
                            }
                            if (useBitmapAlphaOverlay) {
                                postMainDelayed(0L) {
                                    webViewRef.get()?.let { sw -> layoutSoftwareWebView(sw, renderW, renderH) }
                                }
                            }
                        }
                        surfaceTexture.setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                    }
                    return Size(renderW, renderH)
                }

                private fun ensureOverlayBitmapLocked(maxW: Int, maxH: Int, targetH: Int): Bitmap {
                    val safeH = targetH.coerceIn(1, maxH)
                    val cur = overlayBitmap
                    if (cur != null && !cur.isRecycled && overlayBitmapMaxW == maxW && overlayBitmapMaxH == maxH) {
                        if (cur.width != maxW || cur.height != safeH) {
                            cur.reconfigure(maxW, safeH, Bitmap.Config.ARGB_8888)
                        }
                        return cur
                    }
                    runCatching { cur?.recycle() }
                    val created = Bitmap.createBitmap(maxW, maxH, Bitmap.Config.ARGB_8888)
                    overlayBitmapMaxW = maxW
                    overlayBitmapMaxH = maxH
                    if (safeH != maxH) {
                        created.reconfigure(maxW, safeH, Bitmap.Config.ARGB_8888)
                    }
                    overlayBitmap = created
                    return created
                }

                /**
                 * 1ms GPU FBO self-probe (runs at most ONCE per process on the Media3 GL thread):
                 * renders a blank transparent VirtualDisplay OES frame into a 4×4 RGBA FBO (cleared
                 * to opaque magenta first so any draw failure safely returns false) and reads back 64 bytes.
                 */
                private fun probeOesAlphaTransparent(): Boolean {
                    val prevFbo = IntArray(1)
                    val prevViewport = IntArray(4)
                    val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                    GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)

                    val fboIds = IntArray(1)
                    val texIds = IntArray(1)
                    var probeProgram: GlProgram? = null
                    return try {
                        GLES20.glGenTextures(1, texIds, 0)
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 4, 4, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)

                        GLES20.glGenFramebuffers(1, fboIds, 0)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texIds[0], 0)
                        if (GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                            return false
                        }

                        GLES20.glViewport(0, 0, 4, 4)
                        GLES20.glDisable(GLES20.GL_BLEND)
                        // Clear to opaque magenta (alpha=255) so a missing draw NEVER false-positives!
                        GLES20.glClearColor(1f, 0f, 1f, 1f)
                        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

                        probeProgram = GlProgram(VERTEX_SHADER, OES_PROBE_FRAG_SHADER).apply {
                            setBufferAttribute(
                                "aFramePosition",
                                GlUtil.getNormalizedCoordinateBounds(),
                                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                            )
                        }
                        probeProgram.use()
                        probeProgram.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 0)
                        probeProgram.setFloatsUniform("uOverlayMatrix", stMatrix)
                        probeProgram.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

                        val pixelBuf = ByteBuffer.allocateDirect(4 * 4 * 4).order(ByteOrder.nativeOrder())
                        GLES20.glReadPixels(0, 0, 4, 4, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixelBuf)
                        val bytes = ByteArray(4 * 4 * 4)
                        pixelBuf.rewind()
                        pixelBuf.get(bytes)
                        isAlphaBufferTransparent(bytes)
                    } catch (_: Throwable) {
                        false
                    } finally {
                        runCatching { probeProgram?.delete() }
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                        GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
                        if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND) else GLES20.glDisable(GLES20.GL_BLEND)
                        if (fboIds[0] != 0) runCatching { GLES20.glDeleteFramebuffers(1, fboIds, 0) }
                        if (texIds[0] != 0) runCatching { GLES20.glDeleteTextures(1, texIds, 0) }
                    }
                }

                private fun initOffscreenWebView(ctx: Context, w: Int, h: Int) {
                    // Intentionally do NOT call WebView.enableSlowWholeDocumentDraw(): video overlays
                    // always render a fixed overflow:hidden viewport (atlasW x atlasH). Enabling whole-
                    // document draw disables Chromium viewport tile culling on large world-space DOMs
                    // and triggers cc::TileManager 'tile memory limits exceeded' missing-tile cuts.
                    val readyLatch = CountDownLatch(1)
                    val loadError = AtomicReference<Throwable?>(null)
                    val readySignaled = AtomicBoolean(false)
                    val probePhase = AtomicBoolean(false)
                    val probePageLatch = CountDownLatch(1)
                    val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
                    // Strip <video>/<audio> src & poster when Media3 owns those streams so Chromium never
                    // fetches video bytes or competes for hardware MediaCodec decoder slots!
                    val strippedHtml = StudioTimelineIr.stripManagedMediaSrcForOverlay(
                        html = html,
                        stripVideo = transparentBackground,
                        stripAudio = true,
                    )

                    fun signalReady() {
                        if (readySignaled.compareAndSet(false, true)) {
                            readyLatch.countDown()
                        }
                    }

                    fun waitAssetsReady(targetView: WebView) {
                        if (readySignaled.get() || released.get()) return
                        postMainDelayed(10_000L) {
                            if (!readySignaled.get() && !released.get()) {
                                loadError.compareAndSet(
                                    null,
                                    IllegalStateException("WebView assets/fonts/buildReady timed out after 10s"),
                                )
                                signalReady()
                            }
                        }
                        targetView.evaluateJavascript(
                            "(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){window.__hfStartupError=String(e&&e.message||e);}})();",
                        ) {
                            var tries = 0
                            fun pollOnce() {
                                if (readySignaled.get() || released.get() || renderProcessDead.get()) {
                                    signalReady()
                                    return
                                }
                                if (tries >= 240) {
                                    loadError.compareAndSet(
                                        null,
                                        IllegalStateException("WebView assets/fonts/buildReady did not settle within 10s"),
                                    )
                                    signalReady()
                                    return
                                }
                                tries++
                                targetView.evaluateJavascript(
                                    "(function(){if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';})()",
                                ) { res ->
                                    val cleaned = res?.trim()?.removeSurrounding("\"").orEmpty()
                                    when {
                                        cleaned.startsWith("ERR:") -> {
                                            loadError.compareAndSet(
                                                null,
                                                IllegalStateException("Composition startup error: ${cleaned.removePrefix("ERR:")}"),
                                            )
                                            signalReady()
                                        }
                                        cleaned == "1" -> postMainDelayed(16L) { signalReady() }
                                        else -> postMainDelayed(40L) { pollOnce() }
                                    }
                                }
                            }
                            postMainDelayed(24L) { pollOnce() }
                        }
                    }

                    fun createConfiguredWebView(hostCtx: Context, software: Boolean): WebView =
                        WebView(hostCtx).apply {
                            setBackgroundColor(if (transparentBackground) Color.TRANSPARENT else bgColorArgb)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            // useWideViewPort=false guarantees Chromium's AdjustForAndroidWebViewQuirks
                            // resolves layout viewport identically to (w, h) with 1 CSS px == 1 output px
                            // (no 980px fallback width, no <meta viewport> clamping to 1920x1080).
                            settings.useWideViewPort = false
                            settings.loadWithOverviewMode = false
                            // Tiled atlas loads 4-9 same-origin iframes under a unique per-render
                            // `/local/__pi_r<seq>/` scope: LOAD_DEFAULT lets all tiles share one
                            // Blink MemoryCache entry for images/fonts/CSS/JS while guaranteeing
                            // zero stale asset reuse across separate renders.
                            settings.cacheMode = if (!software && atlasLayout.isTiled) {
                                WebSettings.LOAD_DEFAULT
                            } else {
                                WebSettings.LOAD_NO_CACHE
                            }
                            settings.textZoom = 100
                            settings.offscreenPreRaster = true
                            // LAYER_TYPE_NONE on Presentation renders straight to the VirtualDisplay surface
                            // without an extra 33MB+ 4K HWUI offscreen FBO (which can clip or clear to black).
                            setLayerType(
                                if (software) View.LAYER_TYPE_SOFTWARE else View.LAYER_TYPE_NONE,
                                null,
                            )
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): WebResourceResponse? {
                                    val req = request ?: return null
                                    val reqUrl = req.url
                                    if (
                                        !useBitmapAlphaOverlay &&
                                        atlasLayout.isTiled &&
                                        reqUrl?.host == WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN &&
                                        (reqUrl.path == sessionTilePath || reqUrl.path == StudioTileAtlas.ATLAS_TILE_PATH)
                                    ) {
                                        return WebResourceResponse(
                                            "text/html",
                                            "UTF-8",
                                            200,
                                            "OK",
                                            mapOf("Cache-Control" to "no-store"),
                                            java.io.ByteArrayInputStream(preparedTileHtml.toByteArray(Charsets.UTF_8)),
                                        )
                                    }
                                    return WebViewLocalMediaResponder.intercept(ctx, req, baseDir, allowLocalMedia = true, requestCwd = capturedCwd)
                                }

                                override fun onRenderProcessGone(
                                    view: WebView?,
                                    detail: RenderProcessGoneDetail?,
                                ): Boolean {
                                    renderProcessDead.set(true)
                                    if (view != null && webViewRef.compareAndSet(view, null)) {
                                        runCatching { view.destroy() }
                                    }
                                    loadError.compareAndSet(
                                        null,
                                        IllegalStateException("WebView render process exited (didCrash=${detail?.didCrash() == true})"),
                                    )
                                    probePageLatch.countDown()
                                    synchronized(frameLock) { frameLock.notifyAll() }
                                    signalReady()
                                    return true
                                }

                                override fun onPageCommitVisible(view: WebView?, url: String?) {
                                    if (probePhase.get()) return
                                    val tv = view ?: return
                                    // Safety fallback ONLY if an external subresource stalls onPageFinished;
                                    // 5s avoids racing ahead of stylesheet / @font-face parsing.
                                    postMainDelayed(5000L) { waitAssetsReady(tv) }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    if (probePhase.get()) {
                                        if (view != null) {
                                            postMainDelayed(120L) { probePageLatch.countDown() }
                                            try {
                                                view.invalidate()
                                                view.postVisualStateCallback(
                                                    visualStateSeq.incrementAndGet(),
                                                    object : WebView.VisualStateCallback() {
                                                        override fun onComplete(requestId: Long) {
                                                            probePageLatch.countDown()
                                                        }
                                                    },
                                                )
                                            } catch (_: Throwable) {
                                                probePageLatch.countDown()
                                            }
                                        } else {
                                            probePageLatch.countDown()
                                        }
                                        return
                                    }
                                    val tv = view ?: run {
                                        signalReady()
                                        return
                                    }
                                    waitAssetsReady(tv)
                                }
                            }
                        }

                    // Step 1: Hardware-first VirtualDisplay + Presentation setup on UI thread
                    val setupLatch = CountDownLatch(1)
                    val needsAlphaProbe = AtomicBoolean(false)
                    fun loadInitialDocument(targetWv: WebView) {
                        try {
                            // If first transparent render in process on Hardware VirtualDisplay, run 1ms GPU alpha probe.
                            // A 2x2 corner dot guarantees a non-empty Chromium damage rect (so SurfaceTexture ALWAYS
                            // delivers a frame) while sitting far outside the 4x4 FBO GL_NEAREST sample points (12.5%+).
                            if (transparentBackground && !useBitmapAlphaOverlay && cachedVirtualDisplayPreservesAlpha == null) {
                                needsAlphaProbe.set(true)
                                probePhase.set(true)
                                synchronized(frameLock) { frameAvailable.set(false) }
                                targetWv.loadDataWithBaseURL(
                                    baseUrl,
                                    "<!doctype html><html><head><style>html,body{margin:0;padding:0;width:100%;height:100%;background:transparent!important;}</style></head><body><div style=\"position:fixed;left:0;top:0;width:2px;height:2px;background:#0f0;\"></div></body></html>",
                                    "text/html",
                                    "UTF-8",
                                    null,
                                )
                            } else if (!useBitmapAlphaOverlay && atlasLayout.isTiled) {
                                preparedTileHtml = injectDeterministicClockShim(
                                    html = strippedHtml,
                                    authoredW = authoredWidth,
                                    authoredH = authoredHeight,
                                    renderW = renderW,
                                    renderH = renderH,
                                    transparentBg = transparentBackground,
                                    disableWillChange = true,
                                    reportDirtyBand = false,
                                    videoNaturalJson = videoNaturalJson,
                                    atlasTileStampH = atlasLayout.effectiveStampH,
                                )
                                val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$sessionTilePath"
                                val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$sessionHostPath"
                                val hostHtml = StudioTileAtlas.buildAtlasHostHtml(
                                    layout = atlasLayout,
                                    tileUrl = tileUrl,
                                    bgColorArgb = bgColorArgb,
                                    transparentBackground = transparentBackground,
                                )
                                targetWv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                            } else {
                                val preparedHtml = injectDeterministicClockShim(
                                    html = strippedHtml,
                                    authoredW = authoredWidth,
                                    authoredH = authoredHeight,
                                    renderW = renderW,
                                    renderH = renderH,
                                    transparentBg = transparentBackground,
                                    disableWillChange = true,
                                    reportDirtyBand = useBitmapAlphaOverlay,
                                    videoNaturalJson = videoNaturalJson,
                                )
                                targetWv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
                            }
                        } catch (t: Throwable) {
                            loadError.set(t)
                            signalReady()
                        } finally {
                            setupLatch.countDown()
                        }
                    }

                    postMainDelayed(0L) {
                        var deferredLoad = false
                        try {
                            val preferAlphaBitmap = shouldUseSoftwareAlphaSurface(transparentBackground)
                            val dm = if (preferAlphaBitmap) null else ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                            val vd = if (dm != null) {
                                createRenderVirtualDisplay(dm, "PiStudioOes_${System.nanoTime()}", w, h, surface)
                            } else {
                                null
                            }
                            val activity = PiActivityTracker.currentActivity()
                            val presContext: Context? = when {
                                vd == null -> null
                                activity != null && !activity.isFinishing && !activity.isDestroyed -> activity
                                else -> null
                            }
                            var wv: WebView
                            var usingPresentation = false
                            if (!preferAlphaBitmap && vd != null && presContext != null) {
                                virtualDisplayRef.set(vd)
                                val hwWvHolder = AtomicReference<WebView?>(null)
                                val pres = object : android.app.Presentation(
                                    presContext,
                                    vd.display,
                                    android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
                                ) {
                                    override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                        super.onCreate(savedInstanceState)
                                        val contentWv = hwWvHolder.get() ?: return
                                        setContentView(contentWv, android.view.ViewGroup.LayoutParams(w, h))
                                        configurePresentationWindow(window, w, h, translucent = true)
                                    }
                                }
                                val hwWv = createConfiguredWebView(presentationWebViewContext(pres), software = false)
                                hwWvHolder.set(hwWv)
                                presentationRef.set(pres)
                                wv = try {
                                    pres.show()
                                    usingPresentation = true
                                    hwWv
                                } catch (_: Throwable) {
                                    useBitmapAlphaOverlay = true
                                    runCatching { pres.dismiss() }
                                    presentationRef.set(null)
                                    runCatching { hwWv.destroy() }
                                    runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                                    disableAtlasLayout()
                                    createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                        layoutSoftwareWebView(swWv, renderW, renderH)
                                    }
                                }
                            } else {
                                vd?.release()
                                disableAtlasLayout()
                                useBitmapAlphaOverlay = true
                                wv = createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                    layoutSoftwareWebView(swWv, renderW, renderH)
                                }
                            }
                            webViewRef.set(wv)

                            if (usingPresentation) {
                                deferredLoad = true
                                awaitPresentationLayoutThen(
                                    wv = wv,
                                    targetW = w,
                                    targetH = h,
                                    mainHandler = mainHandler,
                                    callbackToken = callbackToken,
                                    isDisposed = { released.get() },
                                ) {
                                    loadInitialDocument(wv)
                                }
                            } else {
                                loadInitialDocument(wv)
                            }
                        } catch (t: Throwable) {
                            loadError.set(t)
                            signalReady()
                            if (!deferredLoad) setupLatch.countDown()
                        }
                    }

                    setupLatch.await(5, TimeUnit.SECONDS)

                    // Step 2 (one-time per process): Execute 1ms GPU alpha self-probe on the GL thread
                    if (needsAlphaProbe.get() && loadError.get() == null && !released.get()) {
                        probePageLatch.await(1000, TimeUnit.MILLISECONDS)
                        postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                        val probeDeadlineMs = android.os.SystemClock.uptimeMillis() + 800L
                        var nudgedProbe = false
                        synchronized(frameLock) {
                            while (!frameAvailable.get() && !released.get() && !renderProcessDead.get()) {
                                val rem = probeDeadlineMs - android.os.SystemClock.uptimeMillis()
                                if (rem <= 0L) break
                                if (!nudgedProbe && rem <= 700L) {
                                    nudgedProbe = true
                                    postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                                }
                                frameLock.wait(minOf(rem, 50L))
                            }
                        }
                        val gotFrame = frameAvailable.getAndSet(false)
                        val supportsAlpha = if (gotFrame) {
                            runCatching {
                                surfaceTexture.updateTexImage()
                                surfaceTexture.getTransformMatrix(stMatrix)
                                probeOesAlphaTransparent()
                            }.getOrDefault(false)
                        } else {
                            false
                        }
                        // Only permanently cache when a real OES frame arrived; never let a one-off
                        // cold-start timeout lock the entire process onto CPU software bitmaps.
                        if (gotFrame) {
                            cachedVirtualDisplayPreservesAlpha = supportsAlpha
                        }
                        probePhase.set(false)

                        val loadActualLatch = CountDownLatch(1)
                        postMainDelayed(0L) {
                            try {
                                val targetWv = if (!supportsAlpha) {
                                    // OEM SurfaceFlinger forces opaque VirtualDisplay -> safe Software Bitmap fallback
                                    useBitmapAlphaOverlay = true
                                    disableAtlasLayout()
                                    runCatching { presentationRef.getAndSet(null)?.dismiss() }
                                    runCatching { webViewRef.getAndSet(null)?.let { it.stopLoading(); it.onPause(); it.destroy() } }
                                    runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                                    createConfiguredWebView(create160DpiContext(ctx), software = true).also { swWv ->
                                        layoutSoftwareWebView(swWv, renderW, renderH)
                                        webViewRef.set(swWv)
                                    }
                                } else {
                                    webViewRef.get()
                                }
                                if (targetWv != null) {
                                    if (!useBitmapAlphaOverlay && atlasLayout.isTiled) {
                                        preparedTileHtml = injectDeterministicClockShim(
                                            html = strippedHtml,
                                            authoredW = authoredWidth,
                                            authoredH = authoredHeight,
                                            renderW = renderW,
                                            renderH = renderH,
                                            transparentBg = transparentBackground,
                                            disableWillChange = true,
                                            reportDirtyBand = false,
                                            videoNaturalJson = videoNaturalJson,
                                            atlasTileStampH = atlasLayout.effectiveStampH,
                                        )
                                        val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$sessionTilePath"
                                        val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}$sessionHostPath"
                                        val hostHtml = StudioTileAtlas.buildAtlasHostHtml(
                                            layout = atlasLayout,
                                            tileUrl = tileUrl,
                                            bgColorArgb = bgColorArgb,
                                            transparentBackground = transparentBackground,
                                        )
                                        targetWv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                                    } else {
                                        val preparedHtml = injectDeterministicClockShim(
                                            html = strippedHtml,
                                            authoredW = authoredWidth,
                                            authoredH = authoredHeight,
                                            renderW = renderW,
                                            renderH = renderH,
                                            transparentBg = transparentBackground,
                                            disableWillChange = true,
                                            reportDirtyBand = useBitmapAlphaOverlay,
                                            videoNaturalJson = videoNaturalJson,
                                        )
                                        targetWv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
                                    }
                                } else {
                                    signalReady()
                                }
                            } catch (t: Throwable) {
                                loadError.set(t)
                                signalReady()
                            } finally {
                                loadActualLatch.countDown()
                            }
                        }
                        loadActualLatch.await(5, TimeUnit.SECONDS)
                    }

                    val loaded = readyLatch.await(15, TimeUnit.SECONDS)
                    if (!loaded) {
                        releaseWebViewOnMain()
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect init timed out (15s)")
                    }
                    loadError.get()?.let { err ->
                        releaseWebViewOnMain()
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect init failed: ${err.message}", err)
                    }
                    if (!atlasLayout.isTiled) {
                        waitJsFrame(timeOffsetMs)
                        lastSeekMs = timeOffsetMs
                        if (staticSinglePaint) {
                            staticPainted = true
                        }
                    }
                }

                private fun releaseWebViewOnMain() {
                    released.set(true)
                    synchronized(frameLock) { frameLock.notifyAll() }
                    mainHandler.removeCallbacksAndMessages(callbackToken)
                    val releaseLatch = CountDownLatch(1)
                    mainHandler.post {
                        runCatching { presentationRef.getAndSet(null)?.dismiss() }
                        runCatching {
                            webViewRef.getAndSet(null)?.let { wv ->
                                wv.stopLoading()
                                wv.onPause()
                                wv.destroy()
                            }
                        }
                        runCatching { virtualDisplayRef.getAndSet(null)?.release() }
                        synchronized(bitmapLock) {
                            runCatching { overlayBitmap?.recycle() }
                            overlayBitmap = null
                            overlayBitmapMaxW = 0
                            overlayBitmapMaxH = 0
                        }
                        releaseLatch.countDown()
                    }
                    releaseLatch.await(1500, TimeUnit.MILLISECONDS)
                }

                private fun paintWebViewToBitmap(wv: WebView, bandTop: Int, bandBottom: Int) {
                    val safeTop = bandTop.coerceIn(0, (renderH - 1).coerceAtLeast(0))
                    val safeBottom = bandBottom.coerceIn(safeTop + 1, renderH)
                    val bandH = safeBottom - safeTop
                    synchronized(bitmapLock) {
                        val bmp = ensureOverlayBitmapLocked(renderW, renderH, bandH)
                        if (transparentBackground) {
                            bmp.eraseColor(Color.TRANSPARENT)
                        } else {
                            bmp.eraseColor(bgColorArgb)
                        }
                        val canvas = Canvas(bmp)
                        if (safeTop > 0) {
                            canvas.translate(0f, -safeTop.toFloat())
                        }
                        wv.draw(canvas)
                        dirtyUploadTop = safeTop
                        dirtyUploadHeight = bandH
                        bitmapDirty = true
                    }
                }

                private fun uploadBitmapTo2dTextureIfDirty() {
                    synchronized(bitmapLock) {
                        if (!bitmapDirty) return
                        val bmp = overlayBitmap ?: return
                        if (bmp.isRecycled) return
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, overlay2dTexId)
                        if (overlayTexUploadedW == renderW && overlayTexUploadedH == renderH) {
                            GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, dirtyUploadTop, bmp)
                        } else {
                            GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, bmp, 0)
                            overlayTexUploadedW = bmp.width
                            overlayTexUploadedH = bmp.height
                        }
                        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                        bitmapDirty = false
                    }
                }

                private fun nextAtlasBatchSeq(): Int {
                    atlasBatchSeq = (atlasBatchSeq + 1) and 0xFFFFFF
                    if (atlasBatchSeq == 0) atlasBatchSeq = 1
                    return atlasBatchSeq
                }

                private fun ensureStampVerifier(batchSize: Int): Boolean {
                    val safeCount = batchSize.coerceIn(1, 9)
                    if (stampFboId != 0 && stampTexId != 0 && stampProgram != null && stampTexW == safeCount) {
                        return true
                    }
                    releaseStampVerifier()
                    val texIds = IntArray(1)
                    val fboIds = IntArray(1)
                    GLES20.glGenTextures(1, texIds, 0)
                    GLES20.glGenFramebuffers(1, fboIds, 0)
                    if (texIds[0] == 0 || fboIds[0] == 0) {
                        if (texIds[0] != 0) GLES20.glDeleteTextures(1, texIds, 0)
                        if (fboIds[0] != 0) GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    val prevFbo = IntArray(1)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D,
                        0,
                        GLES20.GL_RGBA,
                        safeCount,
                        1,
                        0,
                        GLES20.GL_RGBA,
                        GLES20.GL_UNSIGNED_BYTE,
                        null,
                    )
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                    GLES20.glFramebufferTexture2D(
                        GLES20.GL_FRAMEBUFFER,
                        GLES20.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_TEXTURE_2D,
                        texIds[0],
                        0,
                    )
                    val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                    if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                        GLES20.glDeleteTextures(1, texIds, 0)
                        GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    val prog = runCatching {
                        GlProgram(VERTEX_SHADER, OES_STAMP_READ_FRAG_SHADER).apply {
                            setBufferAttribute(
                                "aFramePosition",
                                GlUtil.getNormalizedCoordinateBounds(),
                                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                            )
                            val fallbackUv = StudioTileAtlas.computeTileStampUv(atlasLayout, 0)
                            for (i in 0 until 9) {
                                val uv = if (i < safeCount) {
                                    StudioTileAtlas.computeTileStampUv(atlasLayout, i)
                                } else {
                                    fallbackUv
                                }
                                setFloatsUniform("uStampUv$i", uv)
                            }
                        }
                    }.getOrNull()
                    if (prog == null) {
                        GLES20.glDeleteTextures(1, texIds, 0)
                        GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    stampFboId = fboIds[0]
                    stampTexId = texIds[0]
                    stampTexW = safeCount
                    stampProgram = prog
                    stampReadBuf = ByteBuffer.allocateDirect(safeCount * 4).order(ByteOrder.nativeOrder())
                    stampReadBytes = ByteArray(safeCount * 4)
                    return true
                }

                private fun releaseStampVerifier() {
                    runCatching { stampProgram?.delete() }
                    stampProgram = null
                    if (stampFboId != 0) {
                        runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(stampFboId), 0) }
                        stampFboId = 0
                    }
                    if (stampTexId != 0) {
                        runCatching { GLES20.glDeleteTextures(1, intArrayOf(stampTexId), 0) }
                        stampTexId = 0
                    }
                    stampTexW = 0
                    stampReadBuf = null
                    stampReadBytes = ByteArray(0)
                }

                /**
                 * Reads each tile's 4px bottom verification stamp into a persistent `batchSize x 1`
                 * FBO (16–36 bytes total) in a single `glReadPixels` call and checks every tile's
                 * RGB sequence color against [expectedSeq].
                 */
                private fun verifyAllTileStamps(expectedSeq: Int): Boolean {
                    if (expectedSeq <= 0 || !atlasLayout.isTiled || atlasLayout.effectiveStampH <= 0) {
                        return true
                    }
                    val count = atlasLayout.batchSize
                    if (!ensureStampVerifier(count)) return false
                    val prog = stampProgram ?: return false
                    val buf = stampReadBuf ?: return false
                    val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, stampPrevFbo, 0)
                    GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, stampPrevViewport, 0)
                    return try {
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, stampFboId)
                        GLES20.glDisable(GLES20.GL_BLEND)
                        GLES20.glViewport(0, 0, count, 1)
                        prog.use()
                        prog.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 0)
                        prog.setFloatsUniform("uOverlayMatrix", stMatrix)
                        prog.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        buf.rewind()
                        GLES20.glReadPixels(0, 0, count, 1, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                        buf.rewind()
                        buf.get(stampReadBytes)
                        var allMatch = true
                        for (i in 0 until count) {
                            if (!StudioTileAtlas.matchesStampRgba(stampReadBytes, i * 4, expectedSeq, i)) {
                                allMatch = false
                                break
                            }
                        }
                        allMatch
                    } catch (_: Throwable) {
                        false
                    } finally {
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, stampPrevFbo[0])
                        GLES20.glViewport(stampPrevViewport[0], stampPrevViewport[1], stampPrevViewport[2], stampPrevViewport[3])
                        if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND) else GLES20.glDisable(GLES20.GL_BLEND)
                    }
                }

                private fun clearPrefetch() {
                    activePrefetch = null
                }

                /**
                 * Waits for Chromium's LayerTreeHost to finish TileManager GPU rasterization and
                 * activate the pending tree across all same-origin tile iframes before latching
                 * SurfaceTexture. Prevents half-rastered tile cuts (checkerboarded photos) and
                 * mixed old/new scene tiles that would otherwise slip past the SolidColorDrawQuad
                 * verification stamp. Intentionally omits wv.invalidate() to avoid premature draws.
                 */
                private fun awaitAtlasVisualStateCommit(wv: WebView, onDone: (timedOut: Boolean) -> Unit) {
                    if (released.get() || renderProcessDead.get()) {
                        onDone(false)
                        return
                    }
                    val completed = AtomicBoolean(false)
                    fun finish(timedOut: Boolean) {
                        if (completed.compareAndSet(false, true)) {
                            onDone(timedOut)
                        }
                    }
                    val timeoutMs = StudioTileAtlas.computeVisualStateTimeoutMs(batchDurationEmaMs)
                    // Wait past typical heavy photo-batch raster (100-250ms) before nudging
                    // Choreographer so we never yank a half-rastered frame mid-commit, while still
                    // waking genuinely stalled idle VirtualDisplay draws well before timeoutMs.
                    val gentleNudgeMs = (timeoutMs / 2L).coerceIn(250L, 600L)
                    postMainDelayed(gentleNudgeMs) {
                        if (!completed.get() && !released.get() && !renderProcessDead.get()) {
                            runCatching { wv.postInvalidateOnAnimation() }
                        }
                    }
                    postMainDelayed(timeoutMs) { finish(true) }
                    try {
                        wv.postVisualStateCallback(
                            visualStateSeq.incrementAndGet(),
                            object : WebView.VisualStateCallback() {
                                override fun onComplete(requestId: Long) {
                                    finish(false)
                                }
                            },
                        )
                    } catch (_: Throwable) {
                        finish(false)
                    }
                }

                /**
                 * Depth-1 batch prefetch: after latching the current batch frame we issue the next
                 * batch's JS seek with a fresh monotonic [atlasBatchSeq] while the GL thread draws
                 * the current batch's tiles from the already-latched OES texture. Each prefetch owns
                 * an isolated [PrefetchJob] so a late callback after timeout/clear can never corrupt
                 * subsequent batches.
                 */
                private fun kickBatchPrefetch(nextStart: Int) {
                    if (!atlasLayout.isTiled || useBitmapAlphaOverlay || staticSinglePaint) return
                    if (released.get() || renderProcessDead.get()) return
                    if (effectiveTotalFrames > 0 && nextStart >= effectiveTotalFrames) return
                    if (activePrefetch != null) return
                    val wv = webViewRef.get() ?: return
                    val seq = nextAtlasBatchSeq()
                    val job = PrefetchJob(batchStart = nextStart, seq = seq)
                    activePrefetch = job
                    val arrLit = (0 until atlasLayout.batchSize).joinToString(",") { i ->
                        String.format(
                            java.util.Locale.US,
                            "%.3f",
                            StudioTileAtlas.frameTimeMs(nextStart + i, safeFps, timeOffsetMs),
                        )
                    }
                    postMainDelayed(0L) {
                        if (released.get() || renderProcessDead.get()) {
                            job.error.set(IllegalStateException("released"))
                            job.latch.countDown()
                            return@postMainDelayed
                        }
                        val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$arrLit], false, $seq):'0';})()"
                        wv.evaluateJavascript(js) { rawRes ->
                            if (released.get() || renderProcessDead.get()) {
                                job.error.set(IllegalStateException("released"))
                                job.latch.countDown()
                                return@evaluateJavascript
                            }
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            val cleaned = rawRes?.trim()?.removeSurrounding("\"").orEmpty()
                            val status = directive.statusCode
                            if (status == 0) {
                                job.error.set(IllegalStateException("Atlas prefetch seek failed: ${cleaned.ifBlank { "0" }}"))
                                job.latch.countDown()
                                return@evaluateJavascript
                            }
                            job.videoFx.set(directive.videoBatchPayload?.split(';') ?: emptyList())
                            if (status == 3) {
                                job.unchanged.set(true)
                                job.latch.countDown()
                                return@evaluateJavascript
                            }
                            if (status != 2) {
                                awaitAtlasVisualStateCommit(wv) { timedOut ->
                                    if (timedOut) job.visualStateTimedOut.set(true)
                                    job.latch.countDown()
                                }
                                return@evaluateJavascript
                            }
                            var tries = 0
                            fun pollAsync() {
                                if (released.get() || renderProcessDead.get()) {
                                    job.error.set(IllegalStateException("released"))
                                    job.latch.countDown()
                                    return
                                }
                                if (tries >= 1250) {
                                    job.error.set(IllegalStateException("Atlas prefetch async seek timed out"))
                                    job.latch.countDown()
                                    return
                                }
                                tries++
                                val pollJs = "(function(){if(window.__piStudioSeekPending!==0)return '0';var b=window.__piStudioReadBatchVideoFx?window.__piStudioReadBatchVideoFx():'';return b?('1|VB:'+b):'1';})()"
                                wv.evaluateJavascript(pollJs) { doneStr ->
                                    val cleanedDone = doneStr?.trim()?.removeSurrounding("\"").orEmpty()
                                    if (cleanedDone == "1" || cleanedDone.startsWith("1|")) {
                                        val doneDir = parseSeekFrameDirective(doneStr, renderH)
                                        if (doneDir.videoBatchPayload != null) {
                                            job.videoFx.set(doneDir.videoBatchPayload.split(';'))
                                        }
                                        awaitAtlasVisualStateCommit(wv) { timedOut ->
                                            if (timedOut) job.visualStateTimedOut.set(true)
                                            job.latch.countDown()
                                        }
                                    } else {
                                        postMainDelayed(4L) { pollAsync() }
                                    }
                                }
                            }
                            postMainDelayed(2L) { pollAsync() }
                        }
                    }
                }

                private fun awaitBatchPrefetchOrFallback(batchStart: Int): Boolean {
                    val job = activePrefetch ?: return false
                    activePrefetch = null
                    if (job.batchStart != batchStart) {
                        runCatching { job.latch.await(3, TimeUnit.SECONDS) }
                        return false
                    }
                    val completed = job.latch.await(6, TimeUnit.SECONDS)
                    if (!completed || job.error.get() != null) return false
                    batchVideoFx = job.videoFx.get()
                    if (!job.unchanged.get()) {
                        if (!awaitAtlasBatchSeq(job.seq, 5000L)) return false
                        if (!job.visualStateTimedOut.get()) {
                            val elapsedMs = (android.os.SystemClock.uptimeMillis() - job.startedAtMs).coerceAtLeast(1L)
                            batchDurationEmaMs = StudioTileAtlas.updateBatchDurationEmaMs(batchDurationEmaMs, elapsedMs)
                        }
                    }
                    return true
                }

                /**
                 * Waits for an OES frame whose per-tile bottom verification stamps ALL match
                 * [expectedSeq]. Stale leftover frames from prior batches or partial commits are
                 * rejected deterministically in GPU readback (~16–36 bytes). Staged recovery
                 * nudges HWUI at 120ms and re-applies the stamp + invalidate at 600ms.
                 */
                private fun awaitAtlasBatchSeq(expectedSeq: Int, timeoutMs: Long): Boolean {
                    val startMs = android.os.SystemClock.uptimeMillis()
                    val deadlineMs = startMs + timeoutMs
                    val (invalidateThresholdMs, forceStampThresholdMs) =
                        StudioTileAtlas.computeAtlasNudgeThresholdsMs(batchDurationEmaMs)
                    var nudgedInvalidate = false
                    var nudgedForceStamp = false
                    while (!released.get() && !renderProcessDead.get()) {
                        var toDrain = 0
                        synchronized(frameLock) {
                            if (frameAvailable.get()) {
                                frameAvailable.set(false)
                                toDrain = pendingFrameCount.getAndSet(0).coerceIn(1, 6)
                            }
                        }
                        if (toDrain > 0) {
                            var latched = false
                            for (step in 0 until toDrain) {
                                val stepOk = runCatching {
                                    surfaceTexture.updateTexImage()
                                    surfaceTexture.getTransformMatrix(stMatrix)
                                }.isSuccess
                                if (stepOk) latched = true
                            }
                            if (latched && verifyAllTileStamps(expectedSeq)) {
                                hasRenderedOverlayFrame = true
                                return true
                            }
                            if (frameAvailable.get()) continue
                        }
                        val nowMs = android.os.SystemClock.uptimeMillis()
                        val remaining = deadlineMs - nowMs
                        if (remaining <= 0L) return false
                        val elapsed = nowMs - startMs
                        if (!nudgedInvalidate && elapsed >= invalidateThresholdMs) {
                            nudgedInvalidate = true
                            postMainDelayed(0L) { runCatching { webViewRef.get()?.invalidate() } }
                        } else if (!nudgedForceStamp && elapsed >= forceStampThresholdMs) {
                            nudgedForceStamp = true
                            postMainDelayed(0L) {
                                runCatching {
                                    webViewRef.get()?.let { wv ->
                                        wv.evaluateJavascript(
                                            "window.__piStudioForceStampRepaint&&window.__piStudioForceStampRepaint($expectedSeq);",
                                            null,
                                        )
                                        wv.invalidate()
                                    }
                                }
                            }
                        }
                        synchronized(frameLock) {
                            if (!frameAvailable.get()) {
                                runCatching { frameLock.wait(minOf(remaining, 8L)) }
                            }
                        }
                    }
                    return false
                }

                private fun waitJsBatch(
                    batchStartFrame: Int,
                    batchCount: Int,
                    forceRepaint: Boolean = false,
                    verifyTimeoutMs: Long = 1500L,
                ) {
                    if (released.get()) return
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited during atlas batch seek")
                    }
                    val wv = webViewRef.get()
                        ?: throw VideoFrameProcessingException("WebView unavailable during atlas batch seek")
                    val jsLatch = CountDownLatch(1)
                    val unchangedRef = AtomicBoolean(false)
                    val visualStateTimedOutRef = AtomicBoolean(false)
                    val frameError = AtomicReference<Throwable?>(null)
                    val batchVideoFxRef = AtomicReference<List<String>>(emptyList())
                    val batchStartMs = android.os.SystemClock.uptimeMillis()
                    val seq = nextAtlasBatchSeq()
                    val arrLit = (0 until batchCount).joinToString(",") { i ->
                        String.format(
                            java.util.Locale.US,
                            "%.3f",
                            StudioTileAtlas.frameTimeMs(batchStartFrame + i, safeFps, timeOffsetMs),
                        )
                    }
                    postMainDelayed(0L) {
                        if (renderProcessDead.get() || released.get()) {
                            if (renderProcessDead.get()) {
                                frameError.compareAndSet(null, IllegalStateException("WebView render process exited during atlas batch seek"))
                            }
                            jsLatch.countDown()
                            return@postMainDelayed
                        }
                        val forceRepaintLit = if (forceRepaint || !hasRenderedOverlayFrame) "true" else "false"
                        val js = "(function(){return window.__piStudioSeekBatch?window.__piStudioSeekBatch([$arrLit], $forceRepaintLit, $seq):'1';})()"
                        wv.evaluateJavascript(js) { rawRes ->
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            val cleaned = rawRes?.trim()?.removeSurrounding("\"").orEmpty()
                            val status = directive.statusCode
                            batchVideoFxRef.set(directive.videoBatchPayload?.split(';') ?: emptyList())
                            if (status == 0) {
                                frameError.compareAndSet(
                                    null,
                                    IllegalStateException("Atlas batch seek failed: ${cleaned.ifBlank { "0" }}"),
                                )
                                jsLatch.countDown()
                                return@evaluateJavascript
                            }
                            if (status == 3 && hasRenderedOverlayFrame) {
                                unchangedRef.set(true)
                                jsLatch.countDown()
                                return@evaluateJavascript
                            }
                            if (status != 2) {
                                awaitAtlasVisualStateCommit(wv) { timedOut ->
                                    if (timedOut) visualStateTimedOutRef.set(true)
                                    jsLatch.countDown()
                                }
                                return@evaluateJavascript
                            }
                            var tries = 0
                            fun pollAsync() {
                                if (released.get() || renderProcessDead.get()) {
                                    if (renderProcessDead.get()) {
                                        frameError.compareAndSet(null, IllegalStateException("WebView render process exited during atlas async seek"))
                                    }
                                    jsLatch.countDown()
                                    return
                                }
                                if (tries >= 1250) {
                                    frameError.compareAndSet(
                                        null,
                                        IllegalStateException("Atlas async hf-seek waitUntil() timed out after 5s"),
                                    )
                                    jsLatch.countDown()
                                    return
                                }
                                tries++
                                val pollJs = "(function(){if(window.__piStudioSeekPending!==0)return '0';var b=window.__piStudioReadBatchVideoFx?window.__piStudioReadBatchVideoFx():'';return b?('1|VB:'+b):'1';})()"
                                wv.evaluateJavascript(pollJs) { doneStr ->
                                    val cleanedDone = doneStr?.trim()?.removeSurrounding("\"").orEmpty()
                                    if (cleanedDone == "1" || cleanedDone.startsWith("1|")) {
                                        val doneDir = parseSeekFrameDirective(doneStr, renderH)
                                        if (doneDir.videoBatchPayload != null) {
                                            batchVideoFxRef.set(doneDir.videoBatchPayload.split(';'))
                                        }
                                        awaitAtlasVisualStateCommit(wv) { timedOut ->
                                            if (timedOut) visualStateTimedOutRef.set(true)
                                            jsLatch.countDown()
                                        }
                                    } else {
                                        postMainDelayed(4L) { pollAsync() }
                                    }
                                }
                            }
                            postMainDelayed(2L) { pollAsync() }
                        }
                    }
                    val jsCompleted = jsLatch.await(6000, TimeUnit.MILLISECONDS)
                    if (released.get()) return
                    frameError.get()?.let { err ->
                        throw VideoFrameProcessingException("WebView atlas batch seek failed: ${err.message}", err)
                    }
                    if (!jsCompleted) {
                        throw VideoFrameProcessingException("WebView atlas batch seek timed out after 6s")
                    }
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited after atlas batch seek")
                    }
                    batchVideoFx = batchVideoFxRef.get()
                    if (!unchangedRef.get()) {
                        if (!awaitAtlasBatchSeq(seq, verifyTimeoutMs)) {
                            throw VideoFrameProcessingException("WebView atlas batch produced no verified frame for seq=$seq")
                        }
                        if (!visualStateTimedOutRef.get()) {
                            val elapsedMs = (android.os.SystemClock.uptimeMillis() - batchStartMs).coerceAtLeast(1L)
                            batchDurationEmaMs = StudioTileAtlas.updateBatchDurationEmaMs(batchDurationEmaMs, elapsedMs)
                        }
                    }
                }

                private fun waitJsFrame(targetMs: Long) {
                    if (released.get()) return
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited during frame seek at ${targetMs}ms")
                    }
                    val wv = webViewRef.get()
                        ?: throw VideoFrameProcessingException("WebView unavailable during frame seek at ${targetMs}ms")
                    val jsLatch = CountDownLatch(1)
                    val unchangedRef = AtomicBoolean(false)
                    val frameError = AtomicReference<Throwable?>(null)
                    val videoFxRef = AtomicReference<String>("")
                    if (!useBitmapAlphaOverlay && frameAvailable.getAndSet(false)) {
                        // Drain any stale OES frame on the GL thread BEFORE issuing next seek
                        runCatching { surfaceTexture.updateTexImage() }
                    }
                    postMainDelayed(0L) {
                        if (renderProcessDead.get() || released.get()) {
                            if (renderProcessDead.get()) {
                                frameError.compareAndSet(null, IllegalStateException("WebView render process exited at ${targetMs}ms"))
                            }
                            jsLatch.countDown()
                            return@postMainDelayed
                        }
                        val js = "window.__piStudioSeek ? window.__piStudioSeek($targetMs) : '1';"
                        wv.evaluateJavascript(js) { rawRes ->
                            val directive = parseSeekFrameDirective(rawRes, renderH)
                            videoFxRef.set(directive.videoPayload ?: directive.videoBatchPayload?.substringBefore(';').orEmpty())
                            if (directive.statusCode == 3 && hasRenderedOverlayFrame && (overlayTexUploadedW > 0 || !useBitmapAlphaOverlay)) {
                                // Overlay DOM/animations did not change since previous frame — zero-cost GPU reuse!
                                unchangedRef.set(true)
                                jsLatch.countDown()
                                return@evaluateJavascript
                            }
                            val hasAsyncWork = directive.statusCode == 2
                            fun finishRenderTick(useFullBand: Boolean) {
                                if (released.get() || renderProcessDead.get()) {
                                    if (renderProcessDead.get()) {
                                        frameError.compareAndSet(null, IllegalStateException("WebView render process exited at ${targetMs}ms"))
                                    }
                                    jsLatch.countDown()
                                    return
                                }
                                if (useBitmapAlphaOverlay) {
                                    val firstUpload = overlayTexUploadedW != renderW || overlayTexUploadedH != renderH
                                    if (firstUpload || useFullBand) {
                                        runCatching { paintWebViewToBitmap(wv, 0, renderH) }
                                        lastVisibleBandTop = 0
                                        lastVisibleBandBottom = renderH
                                    } else {
                                        val dirty = computeDirtyVerticalBand(
                                            prevTop = lastVisibleBandTop,
                                            prevBottom = lastVisibleBandBottom,
                                            currTop = directive.bandTop,
                                            currBottom = directive.bandBottom,
                                            totalHeight = renderH,
                                        )
                                        lastVisibleBandTop = directive.bandTop
                                        lastVisibleBandBottom = directive.bandBottom
                                        if (dirty[1] > dirty[0]) {
                                            runCatching { paintWebViewToBitmap(wv, dirty[0], dirty[1]) }
                                        }
                                    }
                                    hasRenderedOverlayFrame = true
                                    jsLatch.countDown()
                                } else {
                                    // Hardware VirtualDisplay: trigger HWUI draw immediately so the
                                    // newly committed frame reaches SurfaceTexture on the next VSync
                                    // (invalidate BEFORE postVisualStateCallback: 1 VSync per frame).
                                    val committed = AtomicBoolean(false)
                                    fun onCommitted() {
                                        if (committed.compareAndSet(false, true)) {
                                            jsLatch.countDown()
                                        }
                                    }
                                    runCatching { wv.invalidate() }
                                    postMainDelayed(150L) { onCommitted() }
                                    try {
                                        wv.postVisualStateCallback(
                                            visualStateSeq.incrementAndGet(),
                                            object : WebView.VisualStateCallback() {
                                                override fun onComplete(requestId: Long) {
                                                    onCommitted()
                                                }
                                            },
                                        )
                                    } catch (_: Throwable) {
                                        onCommitted()
                                    }
                                }
                            }
                            if (!hasAsyncWork) {
                                finishRenderTick(useFullBand = false)
                            } else {
                                var tries = 0
                                fun pollAsync() {
                                    if (released.get() || renderProcessDead.get()) {
                                        if (renderProcessDead.get()) {
                                            frameError.compareAndSet(null, IllegalStateException("WebView render process exited during async seek at ${targetMs}ms"))
                                        }
                                        jsLatch.countDown()
                                        return
                                    }
                                    if (tries >= 500) {
                                        frameError.compareAndSet(
                                            null,
                                            IllegalStateException("Async hf-seek waitUntil() timed out after 5s at ${targetMs}ms"),
                                        )
                                        jsLatch.countDown()
                                        return
                                    }
                                    tries++
                                    val pollJs = "(function(){if(window.__piStudioSeekPending!==0)return '0';var p=window.__piExtractVideoGpuState?window.__piExtractVideoGpuState():'';return p?('1|V:'+p):'1';})()"
                                    wv.evaluateJavascript(pollJs) { doneStr ->
                                        val cleanedDone = doneStr?.trim()?.removeSurrounding("\"").orEmpty()
                                        if (cleanedDone == "1" || cleanedDone.startsWith("1|")) {
                                            val doneDir = parseSeekFrameDirective(doneStr, renderH)
                                            if (doneDir.videoPayload != null) {
                                                videoFxRef.set(doneDir.videoPayload)
                                            }
                                            finishRenderTick(useFullBand = true)
                                        } else {
                                            postMainDelayed(4L) { pollAsync() }
                                        }
                                    }
                                }
                                postMainDelayed(2L) { pollAsync() }
                            }
                        }
                    }
                    val jsCompleted = jsLatch.await(6000, TimeUnit.MILLISECONDS)
                    if (released.get()) return
                    frameError.get()?.let { err ->
                        throw VideoFrameProcessingException("WebView frame seek failed at ${targetMs}ms: ${err.message}", err)
                    }
                    if (!jsCompleted) {
                        throw VideoFrameProcessingException("WebView frame seek timed out after 6s at ${targetMs}ms")
                    }
                    if (renderProcessDead.get()) {
                        throw VideoFrameProcessingException("WebView render process exited after frame seek at ${targetMs}ms")
                    }
                    currentVideoFx = videoFxRef.get()
                    if (useBitmapAlphaOverlay) {
                        uploadBitmapTo2dTextureIfDirty()
                    } else if (!unchangedRef.get()) {
                        synchronized(frameLock) {
                            if (!frameAvailable.get()) {
                                // Wakes immediately (2-15ms) via SurfaceTexture.onFrameAvailable;
                                // 200ms ceiling prevents heavy blur/SVG frames from grabbing stale textures.
                                frameLock.wait(if (!hasRenderedOverlayFrame) 1500 else 200)
                            }
                        }
                        frameAvailable.set(false)
                        runCatching {
                            surfaceTexture.updateTexImage()
                            surfaceTexture.getTransformMatrix(stMatrix)
                        }
                        hasRenderedOverlayFrame = true
                    }
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    val localMs = (presentationTimeUs / 1000L).coerceAtLeast(0L)
                    val globalMs = localMs + timeOffsetMs
                    val atlasActive = atlasLayout.isTiled && !useBitmapAlphaOverlay && !staticSinglePaint
                    var frameFxPayload = ""
                    if (atlasActive) {
                        val frameIndex = kotlin.math.round(
                            (presentationTimeUs.toDouble() / 1_000_000.0) * safeFps.toDouble(),
                        ).toInt().coerceAtLeast(0)
                        val batchStart = (frameIndex / atlasLayout.batchSize) * atlasLayout.batchSize
                        if (batchStart != loadedBatchStartFrame) {
                            // Never silently degrade the atlas permanently: retry the same batch with
                            // a fresh seq + forced repaint and progressively longer verify timeouts.
                            var loaded = false
                            var lastErr: Throwable? = null
                            for (attempt in atlasBatchRetryTimeouts.indices) {
                                if (released.get() || renderProcessDead.get()) break
                                try {
                                    val usedPrefetch = attempt == 0 && awaitBatchPrefetchOrFallback(batchStart)
                                    if (!usedPrefetch) {
                                        waitJsBatch(
                                            batchStartFrame = batchStart,
                                            batchCount = atlasLayout.batchSize,
                                            forceRepaint = attempt > 0,
                                            verifyTimeoutMs = atlasBatchRetryTimeouts[attempt],
                                        )
                                    }
                                    loaded = true
                                    break
                                } catch (t: Throwable) {
                                    lastErr = t
                                    clearPrefetch()
                                }
                            }
                            if (!loaded) {
                                throw VideoFrameProcessingException(
                                    "WebView atlas batch $batchStart failed after ${atlasBatchRetryTimeouts.size} attempts",
                                    lastErr ?: IllegalStateException("WebView atlas batch failed"),
                                )
                            }
                            loadedBatchStartFrame = batchStart
                            kickBatchPrefetch(batchStart + atlasLayout.batchSize)
                        }
                        frameFxPayload = batchVideoFx.getOrNull(frameIndex - batchStart).orEmpty()
                        val tileIdx = (frameIndex - batchStart).coerceIn(0, tileUvTable.lastIndex)
                        currentTileBounds = tileUvTable[tileIdx]
                    } else {
                        currentTileBounds = if (atlasLayout.isTiled) {
                            tileUvTable[0]
                        } else {
                            fullTileBounds
                        }
                        if (staticSinglePaint) {
                            if (!staticPainted) {
                                waitJsFrame(globalMs)
                                staticPainted = true
                            }
                        } else if (globalMs != lastSeekMs) {
                            waitJsFrame(globalMs)
                            lastSeekMs = globalMs
                        }
                        frameFxPayload = currentVideoFx
                    }

                    var alpha = 1f
                    if (staticSinglePaint) {
                        if (staticFadeInMs > 0L && localMs < staticFadeInMs) {
                            alpha *= (localMs.toFloat() / staticFadeInMs.toFloat()).coerceIn(0f, 1f)
                        }
                        if (staticFadeOutMs > 0L && durationMs > 0L && localMs > (durationMs - staticFadeOutMs)) {
                            alpha *= ((durationMs - localMs).toFloat() / staticFadeOutMs.toFloat()).coerceIn(0f, 1f)
                        }
                    }

                    try {
                        val vidState = if (!applyVideoDomFx || frameFxPayload.isEmpty()) {
                            StudioVideoDomBridge.VideoGpuTransformState.IDENTITY
                        } else {
                            if (frameFxPayload != cachedFxPayload) {
                                StudioVideoDomBridge.parseVideoTransformPayloadInto(frameFxPayload, renderH, vidFxState)
                                cachedFxPayload = frameFxPayload
                            }
                            vidFxState
                        }
                        val safeW = renderW.coerceAtLeast(1).toFloat()
                        val safeH = renderH.coerceAtLeast(1).toFloat()
                        val vidActive = vidState.hasTransformOrClip || vidState.hasColorFilter || vidState.blurPx >= 0.25f
                        val needsFullVidFx = vidActive && (
                            vidState.blurPx >= 0.25f ||
                                vidState.blendMode != 0 ||
                                vidState.maskType != StudioVideoDomBridge.MASK_NONE ||
                                vidState.shapeType != StudioVideoDomBridge.SHAPE_NONE
                            )
                        val activeProgram = when {
                            !vidActive -> passthroughProgram
                            !needsFullVidFx -> fastVidFxProgram ?: compileCompositeProgram(OES_FAST_VIDFX_FRAG_SHADER).also {
                                fastVidFxProgram = it
                            }
                            else -> fullVidFxProgram ?: compileCompositeProgram(OES_COMPOSITE_FRAG_SHADER).also {
                                fullVidFxProgram = it
                            }
                        }
                        activeProgram.use()
                        activeProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                        activeProgram.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 1)
                        activeProgram.setSamplerTexIdUniform("uOverlay2dSampler", overlay2dTexId, 2)
                        activeProgram.setFloatsUniform("uOverlayMatrix", stMatrix)
                        activeProgram.setFloatsUniform("uTileBounds", currentTileBounds)
                        activeProgram.setFloatUniform("uOverlayAlpha", alpha)
                        activeProgram.setFloatUniform("uUse2dOverlay", if (useBitmapAlphaOverlay) 1f else 0f)
                        if (!vidActive) {
                            val skipBase = !transparentBackground && alpha >= 0.999f
                            activeProgram.setFloatUniform("uSkipBaseSample", if (skipBase) 1f else 0f)
                        } else {
                            texelFlagsBuf[0] = 1f / safeW
                            texelFlagsBuf[1] = 1f / safeH
                            texelFlagsBuf[2] = if (vidState.hasTransformOrClip) 1f else 0f
                            texelFlagsBuf[3] = if (vidState.hasColorFilter) 1f else 0f
                            bgMetaBuf[0] = Color.red(bgColorArgb) / 255f
                            bgMetaBuf[1] = Color.green(bgColorArgb) / 255f
                            bgMetaBuf[2] = Color.blue(bgColorArgb) / 255f
                            bgMetaBuf[3] = safeW / safeH
                            activeProgram.setFloatsUniform("uVideoTexelAndFlags", texelFlagsBuf)
                            activeProgram.setFloatsUniform("uVideoInvRow0", vidState.invRow0)
                            activeProgram.setFloatsUniform("uVideoInvRow1", vidState.invRow1)
                            activeProgram.setFloatsUniform("uVideoInvRow2", vidState.invRow2)
                            activeProgram.setFloatsUniform("uVideoClipRect", vidState.clipRect)
                            activeProgram.setFloatsUniform("uVideoClipRadii", vidState.clipRadii)
                            activeProgram.setFloatsUniform("uVideoColorRow0", vidState.colorRow0)
                            activeProgram.setFloatsUniform("uVideoColorRow1", vidState.colorRow1)
                            activeProgram.setFloatsUniform("uVideoColorRow2", vidState.colorRow2)
                            activeProgram.setFloatsUniform("uVideoBgAndMeta", bgMetaBuf)
                            if (needsFullVidFx) {
                                activeProgram.setFloatUniform("uSkipBaseSample", 0f)
                                activeProgram.setFloatsUniform("uVideoClipLocal0", vidState.clipLocal0)
                                activeProgram.setFloatsUniform("uVideoClipLocal1", vidState.clipLocal1)
                                activeProgram.setFloatsUniform("uVideoClipShape", vidState.clipShape)
                                activeProgram.setFloatsUniform("uVideoClipShapeRadii", vidState.clipShapeRadii)
                                if (vidState.shapeType == StudioVideoDomBridge.SHAPE_POLYGON) {
                                    val pp = vidState.polyPts
                                    System.arraycopy(pp, 0, poly0Buf, 0, 4)
                                    System.arraycopy(pp, 4, poly1Buf, 0, 4)
                                    System.arraycopy(pp, 8, poly2Buf, 0, 4)
                                    System.arraycopy(pp, 12, poly3Buf, 0, 4)
                                    activeProgram.setFloatsUniform("uVideoPoly0", poly0Buf)
                                    activeProgram.setFloatsUniform("uVideoPoly1", poly1Buf)
                                    activeProgram.setFloatsUniform("uVideoPoly2", poly2Buf)
                                    activeProgram.setFloatsUniform("uVideoPoly3", poly3Buf)
                                }
                                activeProgram.setFloatsUniform("uVideoMask0", vidState.mask0)
                                activeProgram.setFloatsUniform("uVideoMask1", vidState.mask1)
                            }
                        }
                        activeProgram.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        when {
                            !vidActive && !passthroughGlChecked -> {
                                GlUtil.checkGlError()
                                passthroughGlChecked = true
                            }
                            vidActive && !needsFullVidFx && !fastVidFxGlChecked -> {
                                GlUtil.checkGlError()
                                fastVidFxGlChecked = true
                            }
                            needsFullVidFx && !fullVidFxGlChecked -> {
                                GlUtil.checkGlError()
                                fullVidFxGlChecked = true
                            }
                        }
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("WebViewOesCompositeEffect draw failed: ${err.message}", err)
                    }
                }

                override fun release() {
                    super.release()
                    releaseStampVerifier()
                    releaseWebViewOnMain()
                    runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
                    runCatching { oesCallbackThread.quitSafely() }
                    runCatching { surface.release() }
                    runCatching { surfaceTexture.release() }
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
                    runCatching { GLES20.glDeleteTextures(1, intArrayOf(overlay2dTexId), 0) }
                    runCatching { passthroughProgram.delete() }
                    runCatching { fastVidFxProgram?.delete() }
                    fastVidFxProgram = null
                    runCatching { fullVidFxProgram?.delete() }
                    fullVidFxProgram = null
                }
            }
        }
    }

    internal fun computeStaticFadeAlpha(
        ptsMs: Long,
        durationMs: Long,
        fadeInMs: Long,
        fadeOutMs: Long,
    ): Float {
        var alpha = 1f
        if (fadeInMs > 0L && ptsMs < fadeInMs) {
            alpha = min(alpha, (ptsMs.toFloat() / fadeInMs.toFloat()).coerceIn(0f, 1f))
        }
        if (fadeOutMs > 0L && durationMs > 0L && ptsMs > durationMs - fadeOutMs) {
            alpha = min(alpha, ((durationMs - ptsMs).toFloat() / fadeOutMs.toFloat()).coerceIn(0f, 1f))
        }
        return alpha
    }

    /**
     * Native Media3 [OverlayEffect] + [BitmapOverlay] for Tier 1 static HTML overlays
     * (with optional hardware alpha fade-in/out). Uploads the pre-rendered [bitmap] once
     * to GPU with zero custom GLSL and zero live WebView during `Transformer` encoding.
     */
    fun createStaticBitmapOverlayEffect(
        bitmap: Bitmap,
        durationMs: Long,
        fadeInMs: Long = 0L,
        fadeOutMs: Long = 0L,
        timeOffsetMs: Long = 0L,
    ): OverlayEffect {
        val identitySettings = StaticOverlaySettings.Builder().build()
        val hasFade = fadeInMs > 0L || fadeOutMs > 0L
        val overlay = object : BitmapOverlay() {
            override fun getBitmap(presentationTimeUs: Long): Bitmap = bitmap

            override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings {
                if (!hasFade) return identitySettings
                val ptsMs = timeOffsetMs + (presentationTimeUs / 1000L).coerceAtLeast(0L)
                val alpha = computeStaticFadeAlpha(ptsMs, durationMs, fadeInMs, fadeOutMs)
                return StaticOverlaySettings.Builder()
                    .setAlphaScale(alpha)
                    .build()
            }

            override fun release() {
                super.release()
                runCatching { if (!bitmap.isRecycled) bitmap.recycle() }
            }
        }
        return OverlayEffect(ImmutableList.of<TextureOverlay>(overlay))
    }

    internal fun isAlphaBufferTransparent(rgbaBytes: ByteArray): Boolean {
        if (rgbaBytes.size < 4 || rgbaBytes.size % 4 != 0) return false
        var i = 3
        while (i < rgbaBytes.size) {
            if ((rgbaBytes[i].toInt() and 0xFF) > 8) return false
            i += 4
        }
        return true
    }

    internal data class SeekFrameDirective(
        val statusCode: Int,
        val bandTop: Int,
        val bandBottom: Int,
        val videoPayload: String? = null,
        val videoBatchPayload: String? = null,
    )

    internal fun parseSeekFrameDirective(rawEvalResult: String?, totalHeight: Int): SeekFrameDirective {
        val raw = rawEvalResult?.trim()?.removeSurrounding("\"").orEmpty()
        if (raw.isEmpty()) return SeekFrameDirective(1, 0, totalHeight)
        var videoPayload: String? = null
        var videoBatchPayload: String? = null
        var cleaned = raw
        val vbIdx = cleaned.indexOf("|VB:")
        val vIdx = if (vbIdx >= 0) -1 else cleaned.indexOf("|V:")
        if (vbIdx >= 0) {
            videoBatchPayload = cleaned.substring(vbIdx + 4).ifBlank { null }
            cleaned = cleaned.substring(0, vbIdx)
        } else if (vIdx >= 0) {
            videoPayload = cleaned.substring(vIdx + 3).ifBlank { null }
            cleaned = cleaned.substring(0, vIdx)
        }
        if (!cleaned.contains(':')) {
            val code = cleaned.toIntOrNull() ?: 1
            return SeekFrameDirective(code, 0, totalHeight, videoPayload, videoBatchPayload)
        }
        val parts = cleaned.split(':')
        val code = parts[0].toIntOrNull() ?: 1
        val top = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val bottom = parts.getOrNull(2)?.toIntOrNull() ?: totalHeight
        return SeekFrameDirective(code, top, bottom, videoPayload, videoBatchPayload)
    }

    internal fun computeDirtyVerticalBand(
        prevTop: Int,
        prevBottom: Int,
        currTop: Int,
        currBottom: Int,
        totalHeight: Int,
    ): IntArray {
        val h = totalHeight.coerceAtLeast(1)
        val hasPrev = prevTop >= 0 && prevBottom > prevTop
        val hasCurr = currTop >= 0 && currBottom > currTop
        if (!hasPrev && !hasCurr) return intArrayOf(0, 0)
        val rawTop = when {
            hasPrev && hasCurr -> min(prevTop, currTop)
            hasPrev -> prevTop
            else -> currTop
        }.coerceIn(0, h - 1)
        val rawBottom = when {
            hasPrev && hasCurr -> max(prevBottom, currBottom)
            hasPrev -> prevBottom
            else -> currBottom
        }.coerceIn(rawTop + 1, h)
        val alignedTop = (rawTop and 1.inv()).coerceIn(0, h - 1)
        val alignedBottom = ((rawBottom + 1) and 1.inv()).coerceIn(alignedTop + 1, h)
        return if ((alignedBottom - alignedTop) * 100 >= h * 85) {
            intArrayOf(0, h)
        } else {
            intArrayOf(alignedTop, alignedBottom)
        }
    }

    internal fun shouldUseSoftwareAlphaSurface(
        transparentBackground: Boolean,
        virtualDisplaySupportsAlpha: Boolean? = cachedVirtualDisplayPreservesAlpha,
    ): Boolean = transparentBackground && virtualDisplaySupportsAlpha == false

    internal fun injectDeterministicClockShim(
        html: String,
        authoredW: Int,
        authoredH: Int,
        renderW: Int,
        renderH: Int,
        transparentBg: Boolean,
        disableWillChange: Boolean = transparentBg,
        reportDirtyBand: Boolean = disableWillChange,
        videoNaturalJson: String = "",
        atlasTileStampH: Int = 0,
    ): String {
        val sx = renderW.toDouble() / authoredW.coerceAtLeast(1).toDouble()
        val sy = renderH.toDouble() / authoredH.coerceAtLeast(1).toDouble()
        val safeStampH = atlasTileStampH.coerceAtLeast(0)
        val htmlH = renderH + safeStampH
        val bgCss = if (transparentBg) "background:transparent!important;background-color:transparent!important;background-image:none!important;" else ""
        val transparentOverlayRules = if (transparentBg) {
            "[data-composition-id]{background:transparent!important;background-color:transparent!important;background-image:none!important;}\nvideo{visibility:hidden!important;background:transparent!important;}\n"
        } else {
            ""
        }
        // In Android WebView LAYER_TYPE_SOFTWARE, Chromium's cc::SoftwareRenderer mis-scales layers
        // promoted by `will-change: transform/opacity` (squishing animated subtitles horizontally to ~64%).
        // On the hardware VirtualDisplay path, a transformed `will-change: transform` container becomes
        // a huge world-space composited layer whose tiles rasterize asynchronously; Chromium can swap a
        // frame before those tiles are ready, leaving half-painted photo tiles in the atlas. Neutralizing
        // `will-change` (a pure GPU compositor hint) restores exact geometry and keeps raster synchronous
        // with the commit, including official registry templates that ship with `will-change: transform`.
        val willChangeRule = if (disableWillChange) {
            "*,*::before,*::after{will-change:auto!important;}\n"
        } else {
            ""
        }
        val hasScale = abs(sx - 1.0) > 0.002 || abs(sy - 1.0) > 0.002
        // When tiled with a bottom stamp strip, make body the containing block for `position:fixed`
        // descendants via `contain:layout` so `bottom:0` anchors at renderH (not renderH+stampH)
        // WITHOUT overriding user `body { transform }` animations or allocating 4-9 extra full-screen
        // GPU compositor layers via `translateZ(0)`.
        val bodyTransformCss = when {
            hasScale && safeStampH > 0 -> "contain:layout!important;transform-origin:0 0!important;transform:scale($sx,$sy)!important;"
            hasScale -> "transform-origin:0 0!important;transform:scale($sx,$sy)!important;"
            safeStampH > 0 -> "contain:layout!important;"
            else -> ""
        }
        val transparentBgFlag = if (transparentBg) "true" else "false"
        val reportDirtyBandFlag = if (reportDirtyBand) "true" else "false"
        val shim = """
<style data-pi-studio-shim="1">
html{margin:0!important;padding:0!important;width:${renderW}px!important;height:${htmlH}px!important;overflow:hidden!important;$bgCss}
body{margin:0!important;padding:0!important;width:${authoredW}px!important;height:${authoredH}px!important;overflow:hidden!important;$bgCss$bodyTransformCss}
${willChangeRule}${transparentOverlayRules}.pi-hf-clip-hidden{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important;}
</style>
<script data-pi-studio-shim="1">
(function(){
  var __piTransparentBg = $transparentBgFlag;
  var __piReportDirtyBand = $reportDirtyBandFlag;
  var __piRenderW = $renderW;
  var __piRenderH = $renderH;
  var __piVideoNatural = ${if (videoNaturalJson.isBlank()) "{}" else videoNaturalJson};
  var __piStampH = $safeStampH;
  var __piPaintedOnce = false;
  var __piLastClipSig = null;
  var __piLastVisualSig = null;
  var __piDomRev = 0;
  var __piAnimStructRev = 0;
  var __piVideoChainDirtyRev = 1;
  var __piVideoInFlow = false;
  var __piLastVideoAnimSig = '';
  var __piLastAnims = null;
  var __piVideoFxCacheValid = false;
  var __piVideoFxCacheKey = '';
  var __piVideoFxCachePayload = '';
  var __piAnimStyleRe = /animation|transition/i;
  var __piDomObserver = null;
  try {
    if (typeof Element !== 'undefined' && Element.prototype && typeof Element.prototype.animate === 'function') {
      var __piOrigAnimate = Element.prototype.animate;
      Element.prototype.animate = function(){
        __piAnimStructRev++;
        if (__piTransparentBg) __piVideoChainDirtyRev++;
        return __piOrigAnimate.apply(this, arguments);
      };
    }
  } catch(_){}
  try {
    if (typeof CSSStyleSheet !== 'undefined' && CSSStyleSheet.prototype) {
      if (typeof CSSStyleSheet.prototype.insertRule === 'function') {
        var __piOrigInsertRule = CSSStyleSheet.prototype.insertRule;
        CSSStyleSheet.prototype.insertRule = function(){
          __piAnimStructRev++;
          if (__piTransparentBg) __piVideoChainDirtyRev++;
          return __piOrigInsertRule.apply(this, arguments);
        };
      }
      if (typeof CSSStyleSheet.prototype.deleteRule === 'function') {
        var __piOrigDeleteRule = CSSStyleSheet.prototype.deleteRule;
        CSSStyleSheet.prototype.deleteRule = function(){
          __piAnimStructRev++;
          if (__piTransparentBg) __piVideoChainDirtyRev++;
          return __piOrigDeleteRule.apply(this, arguments);
        };
      }
    }
  } catch(_){}
  var __piSilencingMedia = false;
  window.__piStudioTimeMs = 0;
  window.__piStudioAssetsReady = false;
  window.__piStudioSeekPending = 0;
  window.__hf = window.__hf || { buildReady: {} };
  if (!window.__hf.buildReady) window.__hf.buildReady = {};
  (function initHyperframesApi(){
    var measureCtx = null;
    function getMeasureCtx(){
      if (!measureCtx) {
        try {
          var c = document.createElement('canvas');
          measureCtx = c.getContext('2d');
        } catch(e){}
      }
      return measureCtx;
    }
    function measureTextWidth(text, font){
      var ctx = getMeasureCtx();
      if (!ctx) return String(text || '').length * 16;
      ctx.font = font;
      return ctx.measureText(String(text || '')).width;
    }
    var hfApi = window.__hyperframes || {};
    var __piFrameSources = [];
    if (typeof hfApi.getVariables !== 'function') {
      hfApi.getVariables = function(){
        var src = window.__hfVariables || window.__hyperframesVars;
        return (src && typeof src === 'object') ? Object.assign({}, src) : {};
      };
    }
    if (typeof hfApi.registerFrameSource !== 'function') {
      hfApi.registerFrameSource = function(source){
        if (!source || typeof source.seek !== 'function') return function(){};
        __piFrameSources.push(source);
        return function(){
          var idx = __piFrameSources.indexOf(source);
          if (idx >= 0) __piFrameSources.splice(idx, 1);
          try { if (typeof source.dispose === 'function') source.dispose(); } catch(e){}
        };
      };
    }
    window.__hfHasFrameSources = function(){ return __piFrameSources.length > 0; };
    window.__piGetFrameSources = function(){ return __piFrameSources; };
    if (typeof hfApi.fitTextFontSize !== 'function') {
      hfApi.fitTextFontSize = function(text, opts){
        opts = opts || {};
        var family = opts.fontFamily || 'sans-serif';
        var weight = opts.fontWeight != null ? opts.fontWeight : 700;
        var maxWidth = Number(opts.maxWidth) || 900;
        var baseSize = Number(opts.baseFontSize || opts.baseSize || opts.maxSize) || 78;
        var minSize = Number(opts.minFontSize || opts.minSize) || 24;
        var step = Math.max(1, Number(opts.step) || 2);
        var chosen = minSize;
        var measured = 0;
        for (var sz = baseSize; sz >= minSize; sz -= step) {
          var w = measureTextWidth(text, weight + ' ' + sz + 'px ' + family);
          chosen = sz;
          measured = w;
          if (w <= maxWidth) break;
        }
        return { fontSize: chosen, width: measured };
      };
    }
    if (!hfApi.pretext) {
      hfApi.pretext = { measureWidth: measureTextWidth };
    }
    window.__hyperframes = hfApi;
  })();
  var __piDecodedImgs = (typeof WeakSet === 'function') ? new WeakSet() : null;
  var __piDecodedSrc = (typeof WeakMap === 'function') ? new WeakMap() : null;
  var __piNudgeTick = 0;
  function __piBounded(p, ms){
    return Promise.race([
      Promise.resolve(p).catch(function(){}),
      new Promise(function(resolve){ setTimeout(resolve, ms); })
    ]);
  }
  function __piDecodeImg(im, ms, force){
    if (!im) return null;
    var srcKey = '';
    try { srcKey = im.currentSrc || im.src || ''; } catch(_){}
    if (!srcKey) return null;
    // Force PaintImage::DecodingMode::kSync so Chromium CheckerImageTracker never skips
    // large images with blank/black checkerboard tiles while decoding asynchronously.
    try { if (im.decoding !== 'sync') im.decoding = 'sync'; } catch(_){}
    var alreadyDecoded = __piDecodedImgs && __piDecodedImgs.has(im);
    if (alreadyDecoded) {
      var prevSrc = __piDecodedSrc ? __piDecodedSrc.get(im) : srcKey;
      if (prevSrc === srcKey && im.complete && im.naturalWidth > 0) return null;
      if (!force && prevSrc === srcKey) return null;
    }
    try { if (im.loading === 'lazy') im.loading = 'eager'; } catch(_){}
    if (typeof im.decode !== 'function') return null;
    var p = __piBounded(im.decode(), ms || 6000);
    if (__piDecodedImgs) p.then(function(){ try { if (im.complete) { __piDecodedImgs.add(im); if (__piDecodedSrc) __piDecodedSrc.set(im, im.currentSrc || im.src || srcKey); } } catch(_){} });
    return p;
  }
  window.__piSetTileStamp = function(cssColor){
    if (__piStampH <= 0 || !cssColor) return;
    try {
      var el = document.getElementById('__pi_tile_stamp');
      if (!el && document.documentElement) {
        el = document.createElement('div');
        el.id = '__pi_tile_stamp';
        el.style.cssText = 'position:fixed;left:0;top:' + __piRenderH + 'px;width:${StudioTileAtlas.STAMP_WIDTH_PX}px;height:' + __piStampH + 'px;pointer-events:none;z-index:2147483647;margin:0;padding:0;border:0;opacity:1;visibility:visible;';
        document.documentElement.appendChild(el);
      }
      if (el) el.style.backgroundColor = cssColor;
    } catch(_){}
  };
  window.__piStudioNudgeCompositor = function(){
    try {
      var el = document.getElementById('__pi_viz_nudge');
      if (!el && document.documentElement) {
        el = document.createElement('div');
        el.id = '__pi_viz_nudge';
        el.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;pointer-events:none;z-index:2147483647;background:rgba(1,1,1,0.004);transform:translateZ(0);';
        document.documentElement.appendChild(el);
      }
      if (el) el.style.opacity = ((++__piNudgeTick & 1) === 0) ? '0.99' : '1';
      if (document.body) void document.body.offsetHeight;
    } catch(_){}
  };
  window.__piStudioWaitReady = function(){
    if (window.__piStudioAssetsReady) return;
    var tasks = [];
    try {
      if (document.fonts) {
        var fontLoads = [];
        if (typeof document.fonts.forEach === 'function') {
          document.fonts.forEach(function(face){
            try {
              if (face && face.status !== 'loaded' && typeof face.load === 'function') {
                fontLoads.push(__piBounded(face.load(), 6000));
              }
            } catch(e){}
          });
        }
        tasks.push(Promise.all(fontLoads).then(function(){
          return document.fonts.ready ? __piBounded(document.fonts.ready, 6000) : undefined;
        }));
      }
    } catch(e){}
    try {
      var imgs = document.querySelectorAll('img');
      for (var i = 0; i < imgs.length; i++) {
        var dp = __piDecodeImg(imgs[i], 6000);
        if (dp) tasks.push(dp);
      }
    } catch(e){}
    try {
      if (window.__hf && window.__hf.buildReady && typeof window.__hf.buildReady === 'object') {
        var bkeys = Object.keys(window.__hf.buildReady);
        for (var j = 0; j < bkeys.length; j++) {
          var bp = window.__hf.buildReady[bkeys[j]];
          if (bp && typeof bp.then === 'function') tasks.push(__piBounded(bp, 8000));
        }
      }
    } catch(e){}
    try {
      var fsrcs = window.__piGetFrameSources ? window.__piGetFrameSources() : [];
      for (var fi = 0; fi < fsrcs.length; fi++) {
        if (fsrcs[fi] && fsrcs[fi].ready && typeof fsrcs[fi].ready.then === 'function') {
          tasks.push(__piBounded(fsrcs[fi].ready, 8000));
        }
      }
    } catch(e){}
    Promise.all(tasks).catch(function(){}).then(function(){
      window.__renderReady = true;
      window.__piStudioAssetsReady = true;
    });
  };
  function parseSec(raw){
    if (raw == null) return null;
    var s = String(raw).trim().toLowerCase();
    if (!s) return null;
    if (s.endsWith('ms')) { var mv = parseFloat(s.slice(0, -2)); return isNaN(mv) ? null : mv / 1000.0; }
    if (s.endsWith('s')) { var sv = parseFloat(s.slice(0, -1)); return isNaN(sv) ? null : sv; }
    var v = parseFloat(s);
    return isNaN(v) ? null : v;
  }
  var __piTimedNodesCache = null;
  var __piTimedNodesDirty = true;
  function syncTimedClips(sec){
    var sig = '';
    try {
      if (__piDomObserver) { drainDomMutations(__piDomObserver.takeRecords()); }
      var nodes = __piTimedNodesCache;
      if (!nodes || __piTimedNodesDirty) {
        nodes = document.querySelectorAll('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration], [data-start][data-end]');
        __piTimedNodesCache = nodes;
        __piTimedNodesDirty = false;
      }
      if (!nodes || nodes.length === 0) return '';
      var root = document.querySelector('[data-composition-id]');
      var totalDur = root ? parseSec(root.getAttribute('data-duration')) : null;
      var activeCount = 0;
      var entries = [];
      for (var i = 0; i < nodes.length; i++) {
        var el = nodes[i];
        if (el === root || el.hasAttribute('data-composition-id')) continue;
        var startSec = parseSec(el.getAttribute('data-start'));
        if (startSec === null) startSec = 0;
        var durSec = parseSec(el.getAttribute('data-duration'));
        var endSec = parseSec(el.getAttribute('data-end'));
        if (endSec === null && durSec !== null) endSec = startSec + durSec;
        var active = (sec >= startSec - 0.0005) && (endSec === null || sec < endSec - 0.0005);
        if (active) activeCount++;
        entries.push({ el: el, startSec: startSec, endSec: endSec, active: active });
      }
      if (activeCount === 0 && entries.length > 0 && totalDur !== null && sec >= totalDur - 0.05) {
        for (var j = 0; j < entries.length; j++) {
          var e = entries[j];
          if (e.endSec !== null && Math.abs(e.endSec - totalDur) < 0.05) {
            e.active = true;
          }
        }
      }
      for (var k = 0; k < entries.length; k++) {
        var item = entries[k];
        sig += item.active ? '1' : '0';
        var isHidden = item.el.classList.contains('pi-hf-clip-hidden');
        if (item.active && isHidden) {
          item.el.classList.remove('pi-hf-clip-hidden');
        } else if (!item.active && !isHidden) {
          item.el.classList.add('pi-hf-clip-hidden');
        }
      }
    } catch(e){}
    return sig;
  }
  var __piSeekVideoOnlyMap = null;
  function isVideoOnlyNode(el, depth){
    if (!__piTransparentBg || !el || el.nodeType !== 1) return false;
    var tag = el.tagName;
    if (tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE') return true;
    if (el === document.documentElement || el === document.body) return false;
    if ((depth || 0) > 6) return false;
    if (__piSeekVideoOnlyMap && __piSeekVideoOnlyMap.has(el)) {
      return __piSeekVideoOnlyMap.get(el);
    }
    var result = false;
    try {
      // Cheap child structure check BEFORE expensive getComputedStyle + ::before/::after queries
      var hasMediaChild = false;
      for (var c = el.firstChild; c; c = c.nextSibling) {
        if (c.nodeType === 3) {
          if (c.nodeValue && c.nodeValue.trim().length > 0) {
            if (__piSeekVideoOnlyMap) __piSeekVideoOnlyMap.set(el, false);
            return false;
          }
        } else if (c.nodeType === 1) {
          var ct = c.tagName;
          if (ct === 'SCRIPT' || ct === 'STYLE' || ct === 'META' || ct === 'LINK') continue;
          if (!isVideoOnlyNode(c, (depth || 0) + 1)) {
            if (__piSeekVideoOnlyMap) __piSeekVideoOnlyMap.set(el, false);
            return false;
          }
          hasMediaChild = true;
        }
      }
      if (!hasMediaChild) {
        if (__piSeekVideoOnlyMap) __piSeekVideoOnlyMap.set(el, false);
        return false;
      }
      var cs = window.getComputedStyle(el);
      if (cs) {
        var bg = cs.backgroundColor;
        if (bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') return false;
        if (cs.backgroundImage && cs.backgroundImage !== 'none') return false;
        if (cs.boxShadow && cs.boxShadow !== 'none') return false;
        if (parseFloat(cs.borderTopWidth) > 0 || parseFloat(cs.borderRightWidth) > 0 || parseFloat(cs.borderBottomWidth) > 0 || parseFloat(cs.borderLeftWidth) > 0) return false;
        if (cs.outlineStyle && cs.outlineStyle !== 'none' && parseFloat(cs.outlineWidth) > 0) return false;
        var bef = window.getComputedStyle(el, '::before');
        var aft = window.getComputedStyle(el, '::after');
        if ((bef && bef.content && bef.content !== 'none' && bef.content !== 'normal') || (aft && aft.content && aft.content !== 'none' && aft.content !== 'normal')) return false;
      }
      result = true;
    } catch(_) {
      result = false;
    } finally {
      if (__piSeekVideoOnlyMap) __piSeekVideoOnlyMap.set(el, result);
    }
    return result;
  }
  function drainDomMutations(records){
    if (!records || records.length === 0) return;
    if (__piSilencingMedia) return;
    var effectiveChanges = 0;
    var hasNewMedia = false;
    for (var i = 0; i < records.length; i++) {
      var rec = records[i];
      if (rec.type === 'attributes') {
        if (rec.target && rec.target.id === '__pi_tile_stamp') continue;
        var curVal = (rec.target && rec.target.getAttribute) ? rec.target.getAttribute(rec.attributeName) : null;
        if (curVal === rec.oldValue) continue;
        var attrName = rec.attributeName;
        if (__piTransparentBg) {
          if (attrName === 'class' || __piVideoInFlow || (rec.target && (rec.target.tagName === 'VIDEO' || rec.target.tagName === 'STYLE' || (rec.target.getElementsByTagName && rec.target.getElementsByTagName('video').length > 0)))) {
            __piVideoChainDirtyRev++;
          }
        }
        if (attrName === 'class' || (attrName === 'style' && ((curVal && __piAnimStyleRe.test(curVal)) || (rec.oldValue && __piAnimStyleRe.test(rec.oldValue))))) {
          __piAnimStructRev++;
        }
        if (rec.target && isVideoOnlyNode(rec.target, 0)) continue;
        effectiveChanges++;
      } else if (rec.type === 'characterData') {
        if (rec.target && rec.target.nodeValue === rec.oldValue) continue;
        if (rec.target && rec.target.parentNode && rec.target.parentNode.tagName === 'STYLE') {
          __piAnimStructRev++;
          if (__piTransparentBg) __piVideoChainDirtyRev++;
        }
        effectiveChanges++;
      } else {
        var added = rec.addedNodes;
        var removed = rec.removedNodes;
        if ((!added || added.length === 0) && (!removed || removed.length === 0)) continue;
        if (added && added.length === 1 && (!removed || removed.length === 0) && added[0] && added[0].id === '__pi_tile_stamp') continue;
        effectiveChanges++;
        __piTimedNodesDirty = true;
        __piAnimStructRev++;
        if (__piTransparentBg) __piVideoChainDirtyRev++;
        if (added && added.length > 0 && !hasNewMedia) {
          for (var j = 0; j < added.length; j++) {
            var nd = added[j];
            if (nd && nd.nodeType === 1) {
              if (nd.tagName === 'VIDEO' || nd.tagName === 'AUDIO' || (nd.querySelector && nd.querySelector('video,audio'))) {
                hasNewMedia = true;
                break;
              }
            }
          }
        }
      }
    }
    if (effectiveChanges > 0) __piDomRev += effectiveChanges;
    if (hasNewMedia) silenceDomMedia();
  }
  function computeVisibleVerticalBand(){
    try {
      if (document.querySelector('svg filter')) return '0:' + __piRenderH;
      var els = document.querySelectorAll('body *');
      var minY = 1e9, maxY = -1e9;
      for (var i = 0; i < els.length; i++) {
        var el = els[i];
        var tag = el.tagName;
        if (tag === 'SCRIPT' || tag === 'STYLE' || tag === 'META' || tag === 'LINK' || tag === 'VIDEO' || tag === 'AUDIO' || tag === 'SOURCE') continue;
        var cs = window.getComputedStyle(el);
        if (!cs || cs.display === 'none' || cs.visibility === 'hidden') continue;
        var op = parseFloat(cs.opacity);
        if (!isNaN(op) && op <= 0.002) continue;
        if (cs.backdropFilter && cs.backdropFilter !== 'none') return '0:' + __piRenderH;
        if (cs.filter && cs.filter !== 'none') return '0:' + __piRenderH;
        var hasPaint = (tag === 'IMG' || tag === 'SVG' || tag === 'CANVAS');
        if (!hasPaint) {
          var bg = cs.backgroundColor;
          if ((bg && bg !== 'rgba(0, 0, 0, 0)' && bg !== 'transparent') || (cs.backgroundImage && cs.backgroundImage !== 'none') || (cs.boxShadow && cs.boxShadow !== 'none') || parseFloat(cs.borderTopWidth) > 0 || parseFloat(cs.borderBottomWidth) > 0 || parseFloat(cs.borderLeftWidth) > 0 || parseFloat(cs.borderRightWidth) > 0) {
            hasPaint = true;
          } else {
            var bef = window.getComputedStyle(el, '::before');
            var aft = window.getComputedStyle(el, '::after');
            if ((bef && bef.content && bef.content !== 'none' && bef.content !== 'normal') || (aft && aft.content && aft.content !== 'none' && aft.content !== 'normal')) {
              hasPaint = true;
            }
          }
          if (!hasPaint) {
            for (var c = el.firstChild; c; c = c.nextSibling) {
              if (c.nodeType === 3 && c.nodeValue && c.nodeValue.trim().length > 0) { hasPaint = true; break; }
            }
          }
        }
        if (!hasPaint) continue;
        var r = el.getBoundingClientRect();
        if (r.width <= 0 && r.height <= 0) continue;
        if (r.top < minY) minY = r.top;
        if (r.bottom > maxY) maxY = r.bottom;
      }
      if (maxY <= minY) return '-1:-1';
      var pad = 64;
      var top = Math.max(0, Math.floor(minY - pad));
      var bot = Math.min(__piRenderH, Math.ceil(maxY + pad));
      return top + ':' + bot;
    } catch(e) {
      return '0:' + __piRenderH;
    }
  }
  function computeVisualFrameSig(clipSig){
    try {
      // Never skip when imperative pixel buffers, SMIL/Lottie/Anime, or registered frame sources are present
      if (document.querySelector('canvas, animate, animateTransform, animateMotion')) return null;
      if (Array.isArray(window.__hfLottie) && window.__hfLottie.length > 0) return null;
      if (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function' && window.lottie.getRegisteredAnimations().length > 0) return null;
      if (Array.isArray(window.__hfAnime) && window.__hfAnime.length > 0) return null;
      if (window.anime && Array.isArray(window.anime.running) && window.anime.running.length > 0) return null;
      if (window.__hfHasFrameSources && window.__hfHasFrameSources()) return null;
      if (__piDomObserver) {
        drainDomMutations(__piDomObserver.takeRecords());
      }
      var parts = [clipSig, String(__piDomRev)];
      if (document.getAnimations) {
        var anims = Array.isArray(__piLastAnims) ? __piLastAnims : document.getAnimations();
        for (var i = 0; i < anims.length; i++) {
          var a = anims[i];
          var tgt = a.effect && a.effect.target;
          if (tgt && isVideoOnlyNode(tgt, 0)) continue;
          var ct = a.effect && a.effect.getComputedTiming ? a.effect.getComputedTiming() : null;
          var prog = (ct && ct.progress != null && !isNaN(ct.progress)) ? Math.round(ct.progress * 100000) : 'n';
          var iter = (ct && ct.currentIteration != null && !isNaN(ct.currentIteration)) ? ct.currentIteration : 'n';
          parts.push(prog + ':' + iter);
        }
      }
      return parts.join('|');
    } catch(e) {
      return null;
    }
  }
  function __piVidNum(s){ var v = parseFloat(s); return isFinite(v) ? v : 0; }
  function __piFmt5(v){ return isFinite(v) ? String(Math.round(v * 100000) / 100000) : '0'; }
  function __piMat4Id(){ return [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,0,1]; }
  function __piMat4Mul(a, b){
    var o = new Array(16);
    for (var r = 0; r < 4; r++) {
      var r4 = r * 4;
      for (var c = 0; c < 4; c++) {
        o[r4 + c] = a[r4]*b[c] + a[r4+1]*b[4+c] + a[r4+2]*b[8+c] + a[r4+3]*b[12+c];
      }
    }
    return o;
  }
  function __piMat4Trans(x, y, z){ return [1,0,0,x, 0,1,0,y, 0,0,1,z, 0,0,0,1]; }
  function __piMat4Scale(x, y, z){ return [x,0,0,0, 0,y,0,0, 0,0,z,0, 0,0,0,1]; }
  function __piMat4Persp(d){ return (d > 1e-3) ? [1,0,0,0, 0,1,0,0, 0,0,1,0, 0,0,-1/d,1] : __piMat4Id(); }
  function __piMat4RotAxis(ax, ay, az, rad){
    var len = Math.sqrt(ax*ax + ay*ay + az*az);
    if (len < 1e-8) return __piMat4Id();
    var x = ax/len, y = ay/len, z = az/len;
    var c = Math.cos(rad), s = Math.sin(rad), t = 1 - c;
    return [
      t*x*x + c,   t*x*y - s*z, t*x*z + s*y, 0,
      t*x*y + s*z, t*y*y + c,   t*y*z - s*x, 0,
      t*x*z - s*y, t*y*z + s*x, t*z*z + c,   0,
      0,           0,           0,           1
    ];
  }
  function __piParseAngleRad(raw){
    if (!raw) return 0;
    var s = String(raw).trim().toLowerCase();
    var v = parseFloat(s);
    if (!isFinite(v)) return 0;
    if (s.endsWith('rad')) return v;
    if (s.endsWith('turn')) return v * Math.PI * 2;
    if (s.endsWith('grad')) return v * Math.PI / 200;
    return v * Math.PI / 180;
  }
  function __piParseCssMatrix(t){
    if (!t || t === 'none') return __piMat4Id();
    var m3 = /^matrix3d\(([^)]+)\)/i.exec(t);
    if (m3) {
      var p = m3[1].split(',');
      if (p.length === 16) {
        var c = p.map(function(x){ return __piVidNum(x); });
        // CSS matrix3d is column-major -> convert to row-major
        return [
          c[0], c[4], c[8],  c[12],
          c[1], c[5], c[9],  c[13],
          c[2], c[6], c[10], c[14],
          c[3], c[7], c[11], c[15]
        ];
      }
    }
    var m2 = /^matrix\(([^)]+)\)/i.exec(t);
    if (m2) {
      var q = m2[1].split(',');
      if (q.length === 6) {
        var a = __piVidNum(q[0]), b = __piVidNum(q[1]), c2 = __piVidNum(q[2]), d = __piVidNum(q[3]), e = __piVidNum(q[4]), f = __piVidNum(q[5]);
        return [a, c2, 0, e,  b, d, 0, f,  0, 0, 1, 0,  0, 0, 0, 1];
      }
    }
    return __piMat4Id();
  }
  function __piBuildElementTransformMatrix(cs, boxW, boxH){
    if ((!cs.translate || cs.translate === 'none') &&
        (!cs.rotate || cs.rotate === 'none') &&
        (!cs.scale || cs.scale === 'none') &&
        (!cs.transform || cs.transform === 'none')) return null;
    var m = __piMat4Id();
    // W3C CSS Transforms Level 2 composition order: translate * rotate * scale * transform
    var tr = cs.translate;
    if (tr && tr !== 'none') {
      var tp = tr.trim().split(/\s+/);
      var tx = tp[0] ? (tp[0].indexOf('%') >= 0 ? parseFloat(tp[0]) * boxW / 100 : __piVidNum(tp[0])) : 0;
      var ty = tp[1] ? (tp[1].indexOf('%') >= 0 ? parseFloat(tp[1]) * boxH / 100 : __piVidNum(tp[1])) : 0;
      var tz = tp[2] ? __piVidNum(tp[2]) : 0;
      m = __piMat4Mul(m, __piMat4Trans(tx, ty, tz));
    }
    var rt = cs.rotate;
    if (rt && rt !== 'none') {
      var rp = rt.trim().split(/\s+/);
      if (rp.length === 1) {
        m = __piMat4Mul(m, __piMat4RotAxis(0, 0, 1, __piParseAngleRad(rp[0])));
      } else if (rp.length === 2) {
        var ax = rp[0].toLowerCase();
        var rad = __piParseAngleRad(rp[1]);
        if (ax === 'x') m = __piMat4Mul(m, __piMat4RotAxis(1, 0, 0, rad));
        else if (ax === 'y') m = __piMat4Mul(m, __piMat4RotAxis(0, 1, 0, rad));
        else m = __piMat4Mul(m, __piMat4RotAxis(0, 0, 1, rad));
      } else if (rp.length >= 4) {
        m = __piMat4Mul(m, __piMat4RotAxis(__piVidNum(rp[0]), __piVidNum(rp[1]), __piVidNum(rp[2]), __piParseAngleRad(rp[3])));
      }
    }
    var sc = cs.scale;
    if (sc && sc !== 'none') {
      var sp = sc.trim().split(/\s+/);
      function parseSc(tok, defV){
        if (tok == null || tok === '') return defV;
        var v = parseFloat(tok);
        if (!isFinite(v)) return defV;
        return tok.indexOf('%') >= 0 ? (v / 100) : v;
      }
      var sx = parseSc(sp[0], 1);
      var sy = sp.length > 1 ? parseSc(sp[1], sx) : sx;
      var sz = sp.length > 2 ? parseSc(sp[2], 1) : 1;
      m = __piMat4Mul(m, __piMat4Scale(sx, sy, sz));
    }
    var tf = cs.transform;
    if (tf && tf !== 'none') {
      m = __piMat4Mul(m, __piParseCssMatrix(tf));
    }
    return m;
  }
  function __piIsMat4Id(m){
    return Math.abs(m[0]-1)<1e-5 && Math.abs(m[1])<1e-5 && Math.abs(m[2])<1e-5 && Math.abs(m[3])<1e-5 &&
           Math.abs(m[4])<1e-5 && Math.abs(m[5]-1)<1e-5 && Math.abs(m[6])<1e-5 && Math.abs(m[7])<1e-5 &&
           Math.abs(m[8])<1e-5 && Math.abs(m[9])<1e-5 && Math.abs(m[10]-1)<1e-5 && Math.abs(m[11])<1e-5 &&
           Math.abs(m[12])<1e-5 && Math.abs(m[13])<1e-5 && Math.abs(m[14])<1e-5 && Math.abs(m[15]-1)<1e-5;
  }
  function __piIsMat4AxisAligned2D(m){
    return Math.abs(m[1])<1e-4 && Math.abs(m[2])<1e-4 &&
           Math.abs(m[4])<1e-4 && Math.abs(m[6])<1e-4 &&
           Math.abs(m[12])<1e-5 && Math.abs(m[13])<1e-5 && Math.abs(m[15]-1)<1e-4 &&
           m[0] > 0 && m[5] > 0;
  }
  function __piMat3Mul(a, b){
    return [
      a[0]*b[0]+a[1]*b[3]+a[2]*b[6], a[0]*b[1]+a[1]*b[4]+a[2]*b[7], a[0]*b[2]+a[1]*b[5]+a[2]*b[8],
      a[3]*b[0]+a[4]*b[3]+a[5]*b[6], a[3]*b[1]+a[4]*b[4]+a[5]*b[7], a[3]*b[2]+a[4]*b[5]+a[5]*b[8],
      a[6]*b[0]+a[7]*b[3]+a[8]*b[6], a[6]*b[1]+a[7]*b[4]+a[8]*b[7], a[6]*b[2]+a[7]*b[5]+a[8]*b[8]
    ];
  }
  function __piInv2DFromMat4(M, canvasW, canvasH, cbW, cbH){
    var a = M[0], b = M[4], c = M[1], d = M[5], e = M[3], f = M[7];
    var det = a * d - b * c;
    if (!isFinite(det) || Math.abs(det) < 1e-8) return [canvasW/cbW, 0, 0, canvasH/cbH, 0, 0];
    var ia = d / det, ib = -b / det, ic = -c / det, id = a / det;
    var ie = -(ia * e + ic * f), if2 = -(ib * e + id * f);
    return [ia * canvasW / cbW, ib * canvasW / cbH, ic * canvasH / cbW, id * canvasH / cbH, ie / cbW, if2 / cbH];
  }
  var __piZeroRadii = [0, 0, 0, 0];
  function __piParseCornerRadiiPx(cs, boxW, boxH){
    var br = cs.borderRadius;
    if (!br || br === '0px' || br === '0%') return __piZeroRadii;
    function one(v){
      if (!v) return 0;
      if (v === '0px') return 0;
      var tok = String(v).trim().split(/\s+/)[0];
      if (!tok) return 0;
      if (tok.indexOf('%') >= 0) return Math.min(boxW, boxH) * (parseFloat(tok) / 100);
      var px = parseFloat(tok);
      return isFinite(px) && px > 0 ? px : 0;
    }
    return [
      one(cs.borderTopLeftRadius),
      one(cs.borderTopRightRadius),
      one(cs.borderBottomRightRadius),
      one(cs.borderBottomLeftRadius)
    ];
  }
  function __piParseBlendMode(raw){
    if (!raw || raw === 'normal') return 0;
    var map = {
      'multiply':1,'screen':2,'overlay':3,'darken':4,'lighten':5,
      'color-dodge':6,'color-burn':7,'hard-light':8,'soft-light':9,
      'difference':10,'exclusion':11
    };
    return map[String(raw).toLowerCase()] || 0;
  }
  function __piParseColorAlpha(tok){
    var s = String(tok || '').trim().toLowerCase();
    if (!s || s === 'transparent') return 0;
    var rgba = /rgba?\(([^)]+)\)/.exec(s);
    if (rgba) {
      var parts = rgba[1].split(/[,\s\/]+/).filter(Boolean);
      if (parts.length >= 4) {
        var a = parts[3];
        return a.indexOf('%') >= 0 ? Math.max(0, Math.min(1, parseFloat(a)/100)) : Math.max(0, Math.min(1, parseFloat(a)));
      }
      return 1;
    }
    if (s[0] === '#' && (s.length === 5 || s.length === 9)) {
      var hex = s.length === 5 ? (s[4]+s[4]) : s.slice(7, 9);
      return parseInt(hex, 16) / 255;
    }
    return 1;
  }
  function __piExtractFnInner(str, fnName){
    var lower = String(str || '').toLowerCase();
    var idx = lower.indexOf(fnName + '(');
    if (idx < 0) return null;
    var start = idx + fnName.length + 1;
    var depth = 1, i = start;
    for (; i < str.length; i++) {
      if (str[i] === '(') depth++;
      else if (str[i] === ')') { depth--; if (depth === 0) return str.slice(start, i); }
    }
    return null;
  }
  function __piParseMaskGradient(maskStr){
    if (!maskStr || maskStr === 'none') return '';
    var inner = __piExtractFnInner(maskStr, 'linear-gradient');
    if (inner !== null) {
      var args = [];
      var depth = 0, cur = '';
      for (var i = 0; i < inner.length; i++) {
        var ch = inner[i];
        if (ch === '(') depth++;
        else if (ch === ')') depth--;
        if (ch === ',' && depth === 0) { args.push(cur.trim()); cur = ''; }
        else cur += ch;
      }
      if (cur.trim()) args.push(cur.trim());
      if (args.length < 2) return '';
      var dx = 0, dy = 1, stopStart = 0;
      var first = args[0].toLowerCase();
      if (first.indexOf('to ') === 0) {
        stopStart = 1;
        dx = first.indexOf('right') >= 0 ? 1 : (first.indexOf('left') >= 0 ? -1 : 0);
        dy = first.indexOf('bottom') >= 0 ? 1 : (first.indexOf('top') >= 0 ? -1 : 0);
        var dl = Math.sqrt(dx*dx + dy*dy) || 1;
        dx /= dl; dy /= dl;
      } else if (/^-?[\d.]+(?:deg|rad|turn|grad)$/i.test(first)) {
        stopStart = 1;
        var rad = __piParseAngleRad(first);
        dx = Math.sin(rad); dy = -Math.cos(rad);
      }
      if (args.length - stopStart < 2) return '';
      function parseStop(st, defPos){
        var pm = /(\d+(?:\.\d+)?)\s*%/.exec(st);
        var pos = pm ? (parseFloat(pm[1]) / 100) : defPos;
        var col = pm ? st.slice(0, pm.index).trim() : st.trim();
        return [pos, __piParseColorAlpha(col)];
      }
      var st0 = parseStop(args[stopStart], 0);
      var st1 = parseStop(args[args.length - 1], 1);
      return 'L:' + [dx, dy, st0[0], st1[0], st0[1], st1[1]].map(__piFmt5).join(',');
    }
    var innerR = __piExtractFnInner(maskStr, 'radial-gradient');
    if (innerR !== null) {
      var rargs = [];
      var rdepth = 0, rcur = '';
      for (var ri = 0; ri < innerR.length; ri++) {
        var rch = innerR[ri];
        if (rch === '(') rdepth++;
        else if (rch === ')') rdepth--;
        if (rch === ',' && rdepth === 0) { rargs.push(rcur.trim()); rcur = ''; }
        else rcur += rch;
      }
      if (rcur.trim()) rargs.push(rcur.trim());
      if (rargs.length < 2) return '';
      var cx = 0.5, cy = 0.5, rStart = 0;
      var rf = rargs[0].toLowerCase();
      if (rf.indexOf('circle') >= 0 || rf.indexOf('ellipse') >= 0 || rf.indexOf('at ') >= 0) {
        rStart = 1;
        var atM = /at\s+([^\s]+)(?:\s+([^\s]+))?/.exec(rf);
        if (atM) {
          cx = atM[1].indexOf('%') >= 0 ? parseFloat(atM[1])/100 : (atM[1]==='left'?0:(atM[1]==='right'?1:0.5));
          var cyT = atM[2] || '50%';
          cy = cyT.indexOf('%') >= 0 ? parseFloat(cyT)/100 : (cyT==='top'?0:(cyT==='bottom'?1:0.5));
        }
      }
      if (rargs.length - rStart < 2) return '';
      function parseRStop(st, defPos){
        var pm = /(\d+(?:\.\d+)?)\s*%/.exec(st);
        var pos = pm ? (parseFloat(pm[1]) / 100) : defPos;
        var col = pm ? st.slice(0, pm.index).trim() : st.trim();
        return [pos * 0.7071, __piParseColorAlpha(col)];
      }
      var rs0 = parseRStop(rargs[rStart], 0);
      var rs1 = parseRStop(rargs[rargs.length - 1], 1);
      return 'R:' + [cx, cy, rs0[0], rs1[0], rs0[1], rs1[1]].map(__piFmt5).join(',');
    }
    return '';
  }
  function __piBuildLocalShapeToken(cpStr, clipM, canvasW, canvasH, cbW, cbH, fallbackRadiiPx){
    var inv2 = __piInv2DFromMat4(clipM, canvasW, canvasH, cbW, cbH);
    var sAsp = cbW / Math.max(cbH, 1);
    var head = inv2.concat([sAsp]).map(__piFmt5).join(',');
    function cpLen(s, base){
      if (!s) return 0;
      s = String(s).trim();
      if (s.indexOf('%') >= 0) return parseFloat(s) / 100;
      var pv = parseFloat(s);
      return isFinite(pv) ? pv / base : 0;
    }
    if (cpStr && cpStr !== 'none') {
      var mi = /^inset\(([^)]*)\)/i.exec(cpStr);
      if (mi) {
        var rPart = mi[1].split(/\s+round\s+/i);
        var iv = rPart[0].trim().split(/\s+/);
        var t1 = cpLen(iv[0], cbH), r1 = cpLen(iv[1] || iv[0], cbW), b1 = cpLen(iv[2] || iv[0], cbH), l1 = cpLen(iv[3] || iv[1] || iv[0], cbW);
        var rTL = 0, rTR = 0, rBR = 0, rBL = 0;
        if (rPart[1]) {
          var rv = rPart[1].split('/')[0].trim().split(/\s+/);
          rTL = cpLen(rv[0], cbH);
          rTR = cpLen(rv[1] || rv[0], cbH);
          rBR = cpLen(rv[2] || rv[0], cbH);
          rBL = cpLen(rv[3] || rv[1] || rv[0], cbH);
        }
        return 'R:' + head + ',' + [l1, t1, 1-r1, 1-b1, rTL, rTR, rBR, rBL].map(__piFmt5).join(',');
      }
      var mxy = /^xywh\(([^)]*)\)/i.exec(cpStr);
      if (mxy) {
        var xr = mxy[1].split(/\s+round\s+/i);
        var xv = xr[0].trim().split(/\s+/);
        var lx = cpLen(xv[0], cbW), ty = cpLen(xv[1], cbH), ww = cpLen(xv[2], cbW), hh = cpLen(xv[3], cbH);
        var xrTL = 0, xrTR = 0, xrBR = 0, xrBL = 0;
        if (xr[1]) {
          var xrv = xr[1].split('/')[0].trim().split(/\s+/);
          xrTL = cpLen(xrv[0], cbH); xrTR = cpLen(xrv[1] || xrv[0], cbH);
          xrBR = cpLen(xrv[2] || xrv[0], cbH); xrBL = cpLen(xrv[3] || xrv[1] || xrv[0], cbH);
        }
        return 'R:' + head + ',' + [lx, ty, lx+ww, ty+hh, xrTL, xrTR, xrBR, xrBL].map(__piFmt5).join(',');
      }
      var mrect = /^rect\(([^)]*)\)/i.exec(cpStr);
      if (mrect) {
        var rr = mrect[1].split(/\s+round\s+/i);
        var rvv = rr[0].trim().split(/[\s,]+/);
        var rt2 = rvv[0]==='auto' ? 0 : cpLen(rvv[0], cbH);
        var rr2 = rvv[1]==='auto' ? 1 : cpLen(rvv[1], cbW);
        var rb2 = rvv[2]==='auto' ? 1 : cpLen(rvv[2], cbH);
        var rl2 = rvv[3]==='auto' ? 0 : cpLen(rvv[3], cbW);
        var rrTL = 0, rrTR = 0, rrBR = 0, rrBL = 0;
        if (rr[1]) {
          var rrv = rr[1].split('/')[0].trim().split(/\s+/);
          rrTL = cpLen(rrv[0], cbH); rrTR = cpLen(rrv[1] || rrv[0], cbH);
          rrBR = cpLen(rrv[2] || rrv[0], cbH); rrBL = cpLen(rrv[3] || rrv[1] || rrv[0], cbH);
        }
        return 'R:' + head + ',' + [rl2, rt2, rr2, rb2, rrTL, rrTR, rrBR, rrBL].map(__piFmt5).join(',');
      }
      var mc = /^circle\(([^)]*)\)/i.exec(cpStr);
      if (mc) {
        var atP = mc[1].trim().split(/\s+at\s+/i);
        var refDiag = Math.sqrt((cbW*cbW + cbH*cbH) * 0.5) || Math.min(cbW, cbH);
        var radRaw = (atP[0] || '50%').trim();
        var cxy = (atP[1] || '50% 50%').trim().split(/\s+/);
        var cx = cpLen(cxy[0], cbW), cy = cpLen(cxy[1] || '50%', cbH);
        var rPx = (radRaw === 'closest-side') ? Math.min(cx*cbW, (1-cx)*cbW, cy*cbH, (1-cy)*cbH)
                : (radRaw === 'farthest-side') ? Math.max(cx*cbW, (1-cx)*cbW, cy*cbH, (1-cy)*cbH)
                : cpLen(radRaw, refDiag) * refDiag;
        return 'C:' + head + ',' + [cx, cy, rPx / cbW, rPx / cbH].map(__piFmt5).join(',');
      }
      var me = /^ellipse\(([^)]*)\)/i.exec(cpStr);
      if (me) {
        var eP = me[1].trim().split(/\s+at\s+/i);
        var er = (eP[0] || '50% 50%').trim().split(/\s+/);
        var ecxy = (eP[1] || '50% 50%').trim().split(/\s+/);
        var ecx = cpLen(ecxy[0], cbW), ecy = cpLen(ecxy[1] || '50%', cbH);
        var erx = cpLen(er[0] || '50%', cbW), ery = cpLen(er[1] || er[0] || '50%', cbH);
        return 'C:' + head + ',' + [ecx, ecy, erx, ery].map(__piFmt5).join(',');
      }
      var mp = /^polygon\(([^)]*)\)/i.exec(cpStr);
      if (mp) {
        var pBody = mp[1].trim().replace(/^(?:nonzero|evenodd)\s*,\s*/i, '');
        var vPairs = pBody.split(',');
        var coords = [];
        for (var vi = 0; vi < vPairs.length && coords.length < 16; vi++) {
          var xy = vPairs[vi].trim().split(/\s+/);
          if (xy.length >= 2) {
            coords.push(cpLen(xy[0], cbW), cpLen(xy[1], cbH));
          }
        }
        if (coords.length >= 6) {
          return 'P:' + head + ',' + coords.map(__piFmt5).join(',');
        }
      }
    }
    if (fallbackRadiiPx) {
      var fTL = fallbackRadiiPx[0] / Math.max(cbH, 1);
      var fTR = fallbackRadiiPx[1] / Math.max(cbH, 1);
      var fBR = fallbackRadiiPx[2] / Math.max(cbH, 1);
      var fBL = fallbackRadiiPx[3] / Math.max(cbH, 1);
      return 'R:' + head + ',' + [0, 0, 1, 1, fTL, fTR, fBR, fBL].map(__piFmt5).join(',');
    }
    return '';
  }
  function __piSelectActiveVideo(){
    var vids = document.getElementsByTagName('video');
    if (!vids || vids.length === 0) return null;
    var sec = (window.__piStudioTimeMs || 0) / 1000.0;
    var best = null, bestScore = -1, fallback = null;
    for (var i = 0; i < vids.length; i++) {
      var vv = vids[i];
      if (vv.classList && vv.classList.contains('pi-hf-clip-hidden')) continue;
      var hidden = false, op = 1, z = 0;
      var cur = vv;
      var chain = [];
      var styles = [];
      while (cur && cur !== document.documentElement) {
        if (cur.classList && cur.classList.contains('pi-hf-clip-hidden')) { hidden = true; break; }
        var cs = window.getComputedStyle(cur);
        if (!cs || cs.display === 'none') { hidden = true; break; }
        if (cur !== vv && cs.visibility === 'hidden') { hidden = true; break; }
        var o = parseFloat(cs.opacity);
        if (isFinite(o)) op *= Math.max(0, Math.min(1, o));
        var zv = parseInt(cs.zIndex, 10);
        if (isFinite(zv) && zv > z) z = zv;
        chain.unshift(cur);
        styles.unshift(cs);
        cur = cur.parentElement;
      }
      if (hidden) continue;
      var inWin = 1;
      var st = parseSec(vv.getAttribute('data-start'));
      var dur = parseSec(vv.getAttribute('data-duration'));
      var en = parseSec(vv.getAttribute('data-end'));
      if (en === null && st !== null && dur !== null) en = st + dur;
      if (st !== null && sec < st - 0.001) inWin = 0;
      if (en !== null && sec > en + 0.001) inWin = 0;
      var score = inWin * 1000 + (op > 0.001 ? 100 : 0) + op * 10 + z * 0.01 + i * 0.0001;
      if (score > bestScore) { bestScore = score; best = { el: vv, chain: chain, styles: styles, domIdx: i }; }
      fallback = { el: vv, chain: chain, styles: styles, domIdx: i };
    }
    return best || fallback;
  }
  function __piComputeVideoWinSig(vids, sec){
    var out = '';
    for (var i = 0; i < vids.length; i++) {
      var vv = vids[i];
      var hidden = (vv.classList && vv.classList.contains('pi-hf-clip-hidden')) ? 1 : 0;
      var st = parseSec(vv.getAttribute('data-start'));
      var dur = parseSec(vv.getAttribute('data-duration'));
      var en = parseSec(vv.getAttribute('data-end'));
      if (en === null && st !== null && dur !== null) en = st + dur;
      var inWin = 1;
      if (st !== null && sec < st - 0.001) inWin = 0;
      if (en !== null && sec > en + 0.001) inWin = 0;
      out += hidden + ':' + inWin + ',';
    }
    return out;
  }
  function __piExtractVideoGpuState(){
    try {
      var vids = document.getElementsByTagName('video');
      if (!vids || vids.length === 0) return '';
      if (__piDomObserver) { try { drainDomMutations(__piDomObserver.takeRecords()); } catch(_){} }
      var secNow = (window.__piStudioTimeMs || 0) / 1000.0;
      var vCacheKey = __piVideoChainDirtyRev + '|' + __piLastVideoAnimSig + '|' + __piComputeVideoWinSig(vids, secNow);
      if (__piVideoFxCacheValid && vCacheKey === __piVideoFxCacheKey) {
        return __piVideoFxCachePayload;
      }
      var sel = __piSelectActiveVideo();
      if (!sel) {
        __piVideoInFlow = false;
        __piVideoFxCacheValid = true;
        __piVideoFxCacheKey = vCacheKey;
        __piVideoFxCachePayload = '';
        return '';
      }
      var outOfFlow = false;
      for (var pki = 0; pki < sel.styles.length; pki++) {
        var posVal = sel.styles[pki] && sel.styles[pki].position;
        if (posVal === 'fixed' || posVal === 'absolute') {
          outOfFlow = true;
          break;
        }
      }
      __piVideoInFlow = !outOfFlow;
      var outPayload = __piExtractVideoStateFor(sel, sel.domIdx);
      __piVideoFxCacheValid = true;
      __piVideoFxCacheKey = vCacheKey;
      __piVideoFxCachePayload = outPayload;
      return outPayload;
    } catch(e) { return ''; }
  }
  function __piExtractVideoStateFor(sel, domIdx){
    try {
      var active = sel.el;
      var canvasW = (typeof __piRenderW === 'number' && __piRenderW > 0) ? __piRenderW : (window.innerWidth || 720);
      var canvasH = (typeof __piRenderH === 'number' && __piRenderH > 0) ? __piRenderH : (window.innerHeight || 1280);
      var chain = sel.chain;
      var selStyles = sel.styles;
      var M = __piMat4Id();
      var opacity = 1.0;
      var backfaceHidden = false;
      var filterParts = [];
      var blendMode = 0;
      var maskToken = '';
      var clipL = 0, clipT = 0, clipR = 1, clipB = 1;
      var clipRadii = [0, 0, 0, 0];
      var localShapeToken = '';
      var prevEl = null, prevOffsetParent = null, prevOffX = 0, prevOffY = 0;
      var pendingPersp = null;
      for (var k = 0; k < chain.length; k++) {
        var e = chain[k];
        var cs = selStyles[k] || window.getComputedStyle(e);
        var ox = 0, oy = 0;
        var curOp = e.offsetParent || null;
        var curOx = e.offsetLeft || 0, curOy = e.offsetTop || 0;
        if (e !== document.documentElement) {
          if (curOp === prevEl) {
            ox = curOx + (prevEl ? (prevEl.clientLeft || 0) : 0);
            oy = curOy + (prevEl ? (prevEl.clientTop || 0) : 0);
          } else if (curOp === prevOffsetParent) {
            ox = curOx - prevOffX;
            oy = curOy - prevOffY;
          } else {
            ox = curOx;
            oy = curOy;
          }
        }
        prevEl = e; prevOffsetParent = curOp; prevOffX = curOx; prevOffY = curOy;
        if (pendingPersp) {
          M = __piMat4Mul(M, pendingPersp);
          pendingPersp = null;
        }
        var ew = e.offsetWidth || canvasW;
        var eh = e.offsetHeight || canvasH;
        if (e === active && ew === 300 && eh === 150 && (!e.style.width && !e.style.height)) {
          ew = canvasW; eh = canvasH;
        }
        var local = __piMat4Trans(ox, oy, 0);
        var eTf = __piBuildElementTransformMatrix(cs, ew, eh);
        if (eTf && !__piIsMat4Id(eTf)) {
          var to = (cs.transformOrigin || '50% 50%').split(/\s+/);
          var tox = to[0] ? (to[0].indexOf('%') >= 0 ? parseFloat(to[0]) * ew / 100 : __piVidNum(to[0])) : ew * 0.5;
          var toy = to[1] ? (to[1].indexOf('%') >= 0 ? parseFloat(to[1]) * eh / 100 : __piVidNum(to[1])) : eh * 0.5;
          var toz = to[2] ? __piVidNum(to[2]) : 0;
          local = __piMat4Mul(local, __piMat4Trans(tox, toy, toz));
          local = __piMat4Mul(local, eTf);
          local = __piMat4Mul(local, __piMat4Trans(-tox, -toy, -toz));
        }
        M = __piMat4Mul(M, local);
        // Ancestor perspective applies to children in this element's coordinate space
        var persp = cs.perspective;
        if (persp && persp !== 'none') {
          var pd = parseFloat(persp);
          if (isFinite(pd) && pd > 1) {
            var po = (cs.perspectiveOrigin || '50% 50%').split(/\s+/);
            var pox = po[0] ? (po[0].indexOf('%') >= 0 ? parseFloat(po[0]) * ew / 100 : __piVidNum(po[0])) : ew * 0.5;
            var poy = po[1] ? (po[1].indexOf('%') >= 0 ? parseFloat(po[1]) * eh / 100 : __piVidNum(po[1])) : eh * 0.5;
            pendingPersp = __piMat4Mul(__piMat4Trans(pox, poy, 0), __piMat4Mul(__piMat4Persp(pd), __piMat4Trans(-pox, -poy, 0)));
          }
        }
        if (cs.backfaceVisibility === 'hidden') backfaceHidden = true;
        var op = parseFloat(cs.opacity);
        if (isFinite(op)) opacity *= Math.max(0, Math.min(1, op));
        var eflt = cs.filter || 'none';
        if (eflt && eflt !== 'none') filterParts.unshift(eflt);
        if (blendMode === 0) {
          var bm = __piParseBlendMode(cs.mixBlendMode);
          if (bm > 0) blendMode = bm;
        }
        var emask = cs.maskImage || cs.webkitMaskImage || 'none';
        if (emask && emask !== 'none') {
          var mt = __piParseMaskGradient(emask);
          if (mt) maskToken = mt;
        }
        var ovX = cs.overflowX || cs.overflow || 'visible';
        var ovY = cs.overflowY || cs.overflow || 'visible';
        var isClippedOv = (e !== document.documentElement && e !== document.body) &&
          (ovX === 'hidden' || ovX === 'clip' || ovY === 'hidden' || ovY === 'clip');
        var eRad = __piParseCornerRadiiPx(cs, ew, eh);
        var hasRad = eRad[0] > 0.25 || eRad[1] > 0.25 || eRad[2] > 0.25 || eRad[3] > 0.25;
        if (isClippedOv || (e === active && hasRad)) {
          if (__piIsMat4AxisAligned2D(M)) {
            var lPx = M[3], tPx = M[7], rPx = lPx + ew * M[0], bPx = tPx + eh * M[5];
            clipL = Math.max(clipL, lPx / canvasW);
            clipT = Math.max(clipT, tPx / canvasH);
            clipR = Math.min(clipR, rPx / canvasW);
            clipB = Math.min(clipB, bPx / canvasH);
            if (hasRad) {
              var sRad = Math.min(M[0], M[5]);
              for (var ri2 = 0; ri2 < 4; ri2++) {
                clipRadii[ri2] = Math.max(clipRadii[ri2], eRad[ri2] * sRad);
              }
            }
          } else {
            localShapeToken = __piBuildLocalShapeToken('none', M, canvasW, canvasH, ew, eh, eRad);
          }
        }
        var ecp = cs.clipPath || cs.webkitClipPath || 'none';
        if (ecp && ecp !== 'none') {
          var st = __piBuildLocalShapeToken(ecp, M, canvasW, canvasH, ew, eh, null);
          if (st) localShapeToken = st;
        }
      }
      var boxW = active.offsetWidth || canvasW;
      var boxH = active.offsetHeight || canvasH;
      if (boxW === 300 && boxH === 150 && (!active.style.width && !active.style.height)) {
        boxW = canvasW; boxH = canvasH;
      }
      var nat = null;
      var natKey = active.id || (typeof domIdx === 'number' ? ('video_' + domIdx) : '');
      if (typeof __piVideoNatural === 'object' && __piVideoNatural && natKey && __piVideoNatural[natKey]) {
        nat = __piVideoNatural[natKey];
      }
      var nw = (nat && nat[0] > 0) ? nat[0] : canvasW;
      var nh = (nat && nat[1] > 0) ? nat[1] : canvasH;
      var acs = selStyles.length ? selStyles[selStyles.length - 1] : window.getComputedStyle(active);
      var fit = ((acs.objectFit || 'fill') + '').toLowerCase();
      var pos = ((acs.objectPosition || '50% 50%') + '').trim().split(/\s+/);
      function posOffset(p, slack){
        if (!p) return slack * 0.5;
        var ps = String(p).trim().toLowerCase();
        if (ps === 'left' || ps === 'top') return 0;
        if (ps === 'right' || ps === 'bottom') return slack;
        if (ps === 'center') return slack * 0.5;
        if (ps.indexOf('%') >= 0) { var pct = parseFloat(ps); return isFinite(pct) ? slack * (pct / 100) : slack * 0.5; }
        var pv = parseFloat(ps);
        return isFinite(pv) ? pv : slack * 0.5;
      }
      var fitS = Math.min(canvasW / nw, canvasH / nh);
      var fw = nw * fitS, fh = nh * fitS;
      var fOffX = (canvasW - fw) / 2, fOffY = (canvasH - fh) / 2;
      // Forward B: uTexSampler DOM UV [0..1] -> local <video> pixel coords
      var B;
      var overflowsBox = false;
      if (fit === 'cover' || fit === 'contain' || fit === 'scale-down' || fit === 'none') {
        var s = 1;
        if (fit !== 'none') {
          s = (fit === 'cover') ? Math.max(boxW / nw, boxH / nh) : Math.min(boxW / nw, boxH / nh);
          if (fit === 'scale-down') s = Math.min(1, s);
        }
        var dw = nw * s, dh = nh * s;
        if (dw > boxW + 0.5 || dh > boxH + 0.5) overflowsBox = true;
        var ox2 = posOffset(pos[0], boxW - dw), oy2 = posOffset(pos[1], boxH - dh);
        var kk = s / fitS;
        B = [kk * canvasW, 0, ox2 - kk * fOffX,  0, kk * canvasH, oy2 - kk * fOffY,  0, 0, 1];
      } else {
        var kx = (boxW / fw) * canvasW, ky = (boxH / fh) * canvasH;
        B = [kx, 0, -fOffX * boxW / fw,  0, ky, -fOffY * boxH / fh,  0, 0, 1];
      }
      if (overflowsBox && !localShapeToken) {
        if (__piIsMat4AxisAligned2D(M)) {
          clipL = Math.max(clipL, M[3] / canvasW);
          clipT = Math.max(clipT, M[7] / canvasH);
          clipR = Math.min(clipR, (M[3] + boxW * M[0]) / canvasW);
          clipB = Math.min(clipB, (M[7] + boxH * M[5]) / canvasH);
        } else {
          localShapeToken = __piBuildLocalShapeToken('none', M, canvasW, canvasH, boxW, boxH, __piParseCornerRadiiPx(acs, boxW, boxH));
        }
      }
      var M3 = [M[0], M[1], M[3],  M[4], M[5], M[7],  M[12], M[13], M[15]];
      var Sinv = [1/canvasW, 0, 0,  0, 1/canvasH, 0,  0, 0, 1];
      var H = __piMat3Mul(Sinv, __piMat3Mul(M3, B));
      var hId = Math.abs(H[0]-1)<1e-4 && Math.abs(H[1])<1e-4 && Math.abs(H[2])<1e-4 &&
                Math.abs(H[3])<1e-4 && Math.abs(H[4]-1)<1e-4 && Math.abs(H[5])<1e-4 &&
                Math.abs(H[6])<1e-4 && Math.abs(H[7])<1e-4 && Math.abs(H[8]-1)<1e-4;
      var cId = clipL <= 1e-4 && clipT <= 1e-4 && clipR >= 0.9999 && clipB >= 0.9999;
      var rId = clipRadii[0] <= 0.25 && clipRadii[1] <= 0.25 && clipRadii[2] <= 0.25 && clipRadii[3] <= 0.25;
      var filterStr = filterParts.join(' ').replace(/[;~]/g, ' ').trim();
      var outPayload = '';
      if (!(hId && cId && rId && !localShapeToken && !maskToken && blendMode === 0 && !filterStr && opacity >= 0.999 && !backfaceHidden)) {
        var hTok = hId ? 'I' : H.map(__piFmt5).join(',');
        var opTok = __piFmt5(opacity) + (backfaceHidden ? 'b' : '');
        var clipTok = cId ? 'I' : [clipL, clipT, clipR, clipB].map(__piFmt5).join(',');
        var radTok = rId ? 'I' : clipRadii.map(__piFmt5).join(',');
        outPayload = [hTok, opTok, clipTok, radTok, localShapeToken, maskToken, String(blendMode), filterStr].join('~');
      }
      return outPayload;
    } catch(e) { return ''; }
  }
  function __piExtractAllVideoGpuStates(){
    try {
      var vids = document.getElementsByTagName('video');
      if (!vids || vids.length === 0) return { ids: [], states: [] };
      if (__piDomObserver) { try { drainDomMutations(__piDomObserver.takeRecords()); } catch(_){} }
      var ids = [];
      var states = [];
      for (var i = 0; i < vids.length; i++) {
        var vv = vids[i];
        ids.push(vv.id || ('video_' + i));
        var cur = vv, hidden = false, chain = [], styles = [];
        while (cur && cur !== document.documentElement) {
          if (cur.classList && cur.classList.contains('pi-hf-clip-hidden')) { hidden = true; break; }
          var cs = window.getComputedStyle(cur);
          if (!cs || cs.display === 'none') { hidden = true; break; }
          if (cur !== vv && cs.visibility === 'hidden') { hidden = true; break; }
          chain.unshift(cur);
          styles.unshift(cs);
          cur = cur.parentElement;
        }
        if (hidden) {
          states.push('I~0~I~I~~~0~');
        } else {
          states.push(__piExtractVideoStateFor({ el: vv, chain: chain, styles: styles }, i));
        }
      }
      return { ids: ids, states: states };
    } catch(e) {
      return { ids: [], states: [] };
    }
  }
  function __piPresampleAllVideoStates(timesMs){
    window.__piMultiVideoPresampleDone = 0;
    window.__piMultiVideoPresampleResult = '';
    if (!Array.isArray(timesMs) || timesMs.length === 0) {
      window.__piMultiVideoPresampleResult = JSON.stringify({ ids: [], frames: [] });
      window.__piMultiVideoPresampleDone = 1;
      return;
    }
    var allIds = null;
    var allFrames = [];
    var idx = 0;
    var chunkSize = 20;
    function finish(){
      try {
        window.__piMultiVideoPresampleResult = JSON.stringify({ ids: allIds || [], frames: allFrames });
      } catch(e) {
        window.__piMultiVideoPresampleResult = '{"ids":[],"frames":[]}';
      }
      window.__piMultiVideoPresampleDone = 1;
    }
    function recordAndAdvance(){
      var snap = __piExtractAllVideoGpuStates();
      if (allIds === null) allIds = snap.ids;
      allFrames.push(snap.states);
      idx++;
    }
    function waitPendingThenContinue(startedAt){
      if ((window.__piStudioSeekPending || 0) <= 0 || (Date.now() - startedAt) >= 400) {
        recordAndAdvance();
        setTimeout(stepChunk, 0);
      } else {
        setTimeout(function(){ waitPendingThenContinue(startedAt); }, 10);
      }
    }
    function stepChunk(){
      var count = 0;
      while (idx < timesMs.length && count < chunkSize) {
        try {
          window.__piStudioSeek(timesMs[idx], false);
        } catch(e) {}
        if ((window.__piStudioSeekPending || 0) > 0) {
          waitPendingThenContinue(Date.now());
          return;
        }
        recordAndAdvance();
        count++;
      }
      if (idx < timesMs.length) {
        setTimeout(stepChunk, 0);
      } else {
        finish();
      }
    }
    stepChunk();
  }
  window.__piExtractVideoGpuState = __piExtractVideoGpuState;
  window.__piExtractAllVideoGpuStates = __piExtractAllVideoGpuStates;
  window.__piPresampleAllVideoStates = __piPresampleAllVideoStates;
  function __piAppendVideoFx(sig){
    try { var p = __piExtractVideoGpuState(); return p ? (sig + '|V:' + p) : sig; } catch(e) { return sig; }
  }
  window.__piStudioSeek = function(ms, forceRepaint){
    __piSeekVideoOnlyMap = (typeof Map === 'function') ? new Map() : null;
    try {
    window.__piStudioTimeMs = ms;
    var sec = ms / 1000.0;
    window.__hfThreeTime = sec;
    window.__hfTypegpuTime = sec;
    var pendingPromises = [];
    var clipSig = syncTimedClips(sec);
    // CRITICAL: If a timed clip/badge/stamp just became visible (display:none -> visible),
    // flush layout BEFORE document.getAnimations() so Blink instantiates its CSS animations
    // immediately instead of leaving them un-seeked at keyframe 0% (opacity: 0) on cold stills!
    if (clipSig !== __piLastClipSig) {
      try { if (document.body) void document.body.offsetHeight; } catch(e){}
    }
    if (clipSig !== __piLastClipSig || !__piPaintedOnce || forceRepaint) {
      try {
        var vImgs = document.images;
        if (vImgs && vImgs.length > 0) {
          var forceDec = Boolean(forceRepaint);
          for (var vi = 0; vi < vImgs.length; vi++) {
            var vim = vImgs[vi];
            var vSrc = vim.currentSrc || vim.src || '';
            if (!vSrc) continue;
            if (!forceDec && __piDecodedImgs && __piDecodedImgs.has(vim) && (!__piDecodedSrc || __piDecodedSrc.get(vim) === vSrc)) continue;
            if (vim.closest && vim.closest('.pi-hf-clip-hidden')) continue;
            var vdp = __piDecodeImg(vim, 4000, forceDec);
            if (vdp) pendingPromises.push(vdp);
          }
        }
      } catch(e){}
    }
    try {
      if (window.gsap && window.gsap.globalTimeline) {
        window.gsap.globalTimeline.pause();
        window.gsap.globalTimeline.time(sec, false);
      }
    } catch(e){}
    function syncDocAnimations(){
      var vAnimParts = [];
      __piLastAnims = null;
      try {
        if (document.getAnimations) {
          var anims = document.getAnimations();
          __piLastAnims = anims;
          for (var i = 0; i < anims.length; i++) {
            try {
              var a = anims[i];
              var localMs = ms;
              var tgt = a.effect && a.effect.target;
              if (tgt && tgt.closest) {
                var clipEl = tgt.closest('.clip[data-start], [data-clip-id][data-start], [data-scene-id][data-start], [data-start][data-duration], [data-start][data-end]');
                if (clipEl && !clipEl.hasAttribute('data-composition-id')) {
                  var cs = parseSec(clipEl.getAttribute('data-start'));
                  if (cs !== null && cs > 0) localMs = Math.max(0, ms - cs * 1000.0);
                }
              }
              a.pause();
              a.currentTime = localMs;
              if (__piTransparentBg && tgt && (tgt.tagName === 'VIDEO' || (tgt.getElementsByTagName && tgt.getElementsByTagName('video').length > 0))) {
                var vct = a.effect && a.effect.getComputedTiming ? a.effect.getComputedTiming() : null;
                var vprog = (vct && vct.progress != null && !isNaN(vct.progress)) ? Math.round(vct.progress * 100000) : 'n';
                var viter = (vct && vct.currentIteration != null && !isNaN(vct.currentIteration)) ? vct.currentIteration : 'n';
                vAnimParts.push(vprog + ':' + viter);
              }
            } catch(e){}
          }
        }
      } catch(e){}
      __piLastVideoAnimSig = vAnimParts.join(',');
    }
    syncDocAnimations();
    try {
      var lotties = [];
      if (Array.isArray(window.__hfLottie)) lotties = lotties.concat(window.__hfLottie);
      if (window.lottie && typeof window.lottie.getRegisteredAnimations === 'function') {
        var reg = window.lottie.getRegisteredAnimations();
        if (Array.isArray(reg)) {
          for (var rli = 0; rli < reg.length; rli++) {
            if (lotties.indexOf(reg[rli]) < 0) lotties.push(reg[rli]);
          }
        }
      }
      for (var li = 0; li < lotties.length; li++) {
        var lp = lotties[li];
        if (!lp) continue;
        if (typeof lp.goToAndStop === 'function') {
          lp.goToAndStop(ms, false);
        } else if (typeof lp.setFrame === 'function') {
          var total = Number(lp.totalFrames || 0);
          var dur = Number(lp.duration || 0);
          if (total > 0 && dur > 0) {
            var frac = lp.loop ? ((sec % dur) / dur) : Math.min(1, Math.max(0, sec / dur));
            lp.setFrame(frac * (total - 1));
          }
        }
      }
    } catch(e){}
    try {
      var animes = [];
      if (Array.isArray(window.__hfAnime)) animes = animes.concat(window.__hfAnime);
      if (window.anime && Array.isArray(window.anime.running)) {
        for (var rai = 0; rai < window.anime.running.length; rai++) {
          if (animes.indexOf(window.anime.running[rai]) < 0) animes.push(window.anime.running[rai]);
        }
      }
      for (var ai = 0; ai < animes.length; ai++) {
        var an = animes[ai];
        if (an && typeof an.seek === 'function') an.seek(ms);
      }
    } catch(e){}
    try {
      var fsrcs = window.__piGetFrameSources ? window.__piGetFrameSources() : [];
      for (var fsi = 0; fsi < fsrcs.length; fsi++) {
        var pfs = fsrcs[fsi].seek(sec);
        if (pfs && typeof pfs.then === 'function') pendingPromises.push(pfs);
      }
    } catch(e){}
    try {
      if (window.__timelines && typeof window.__timelines === 'object') {
        var keys = Object.keys(window.__timelines);
        for (var k = 0; k < keys.length; k++) {
          var tl = window.__timelines[keys[k]];
          if (tl && typeof tl.pause === 'function' && typeof tl.time === 'function') {
            tl.pause(); tl.time(sec, false);
          }
        }
      }
    } catch(e){}
    if (__piDomObserver) { try { drainDomMutations(__piDomObserver.takeRecords()); } catch(_){} }
    var __piPreUserAnimRev = __piAnimStructRev;
    try {
      window.dispatchEvent(new CustomEvent('hf-seek', {
        detail: {
          time: sec,
          ms: ms,
          waitUntil: function(p) {
            if (p && typeof p.then === 'function') pendingPromises.push(p);
          }
        }
      }));
    } catch(e){}
    try { if (typeof window.__piSeek === 'function') window.__piSeek(ms); } catch(e){}
    try { if (typeof window.__hfSeek === 'function') window.__hfSeek(ms); } catch(e){}
    try { if (window.__hf && typeof window.__hf.seek === 'function') window.__hf.seek(ms); } catch(e){}
    try { if (window.__hyperframes && typeof window.__hyperframes.seek === 'function') window.__hyperframes.seek(ms); } catch(e){}
    try { if (typeof window.__hyperframesSeek === 'function') window.__hyperframesSeek(ms); } catch(e){}
    try { if (typeof window.seekTo === 'function') window.seekTo(sec); } catch(e){}
    // Drain mutations caused by user seek hooks (hf-seek / __hf.seek / __piSeek / seekTo) so
    // dynamically inserted/swapped <img> elements decode before stamp commit and newly triggered
    // CSS animations are paused and seeked deterministically — without forcing a duplicate
    // document.getAnimations() or querySelectorAll('img') on plain style/text frames.
    try {
      if (__piDomObserver) { drainDomMutations(__piDomObserver.takeRecords()); }
      var postImgs = document.images;
      if (postImgs && postImgs.length > 0) {
        for (var pvi = 0; pvi < postImgs.length; pvi++) {
          var pim = postImgs[pvi];
          var pSrc = pim.currentSrc || pim.src || '';
          if (!pSrc) continue;
          if (__piDecodedImgs && __piDecodedImgs.has(pim) && (!__piDecodedSrc || __piDecodedSrc.get(pim) === pSrc)) continue;
          if (pim.closest && pim.closest('.pi-hf-clip-hidden')) continue;
          var pvdp = __piDecodeImg(pim, 4000, false);
          if (pvdp) pendingPromises.push(pvdp);
        }
      }
      if (__piAnimStructRev !== __piPreUserAnimRev) {
        syncDocAnimations();
      }
    } catch(e){}
    try {
      if (document.fonts && document.fonts.status === 'loading' && document.fonts.ready) {
        pendingPromises.push(__piBounded(document.fonts.ready, 4000));
      }
    } catch(e){}
    if (pendingPromises.length > 0) {
      __piPaintedOnce = true;
      __piLastClipSig = clipSig;
      __piLastVisualSig = null;
      window.__piStudioSeekPending = pendingPromises.length;
      Promise.all(pendingPromises.map(function(p){ return Promise.resolve(p).catch(function(){}); })).then(function(){
        if (__piTransparentBg) __piVideoChainDirtyRev++;
        window.__piStudioSeekPending = 0;
      });
      return __piAppendVideoFx('2');
    }
    window.__piStudioSeekPending = 0;
    var visualSig = computeVisualFrameSig(clipSig);
    if (!forceRepaint && __piPaintedOnce && visualSig !== null && visualSig === __piLastVisualSig) {
      return __piAppendVideoFx('3');
    }
    __piPaintedOnce = true;
    __piLastClipSig = clipSig;
    __piLastVisualSig = visualSig;
    if (__piReportDirtyBand) {
      return __piAppendVideoFx('1:' + computeVisibleVerticalBand());
    }
    return __piAppendVideoFx('1');
    } finally {
      __piSeekVideoOnlyMap = null;
      __piLastAnims = null;
    }
  };
  function transparentizeVideoAncestors(){
    if (!__piTransparentBg) return;
    try {
      var videos = document.querySelectorAll('video');
      for (var i = 0; i < videos.length; i++) {
        var cur = videos[i].parentElement;
        while (cur && cur !== document.documentElement) {
          if (cur.getAttribute && cur.getAttribute('data-keep-bg') !== 'true') {
            if (cur.style.getPropertyValue('background-color') !== 'transparent') {
              cur.style.setProperty('background', 'transparent', 'important');
              cur.style.setProperty('background-color', 'transparent', 'important');
              cur.style.setProperty('background-image', 'none', 'important');
            }
          }
          cur = cur.parentElement;
        }
      }
    } catch(e){}
  }
  function silenceDomMedia(){
    if (__piSilencingMedia) return;
    __piSilencingMedia = true;
    try {
      var mediaEls = document.querySelectorAll('video,audio');
      for (var i = 0; i < mediaEls.length; i++) {
        var me = mediaEls[i];
        me.muted = true;
        try { me.volume = 0; } catch(e){}
        try { me.pause(); } catch(e){}
        if (me.tagName === 'VIDEO') {
          me.style.setProperty('visibility', 'hidden', 'important');
          me.style.setProperty('background', 'transparent', 'important');
        }
      }
      transparentizeVideoAncestors();
    } catch(e){} finally {
      __piSilencingMedia = false;
    }
  }
  document.addEventListener('DOMContentLoaded', function(){
    silenceDomMedia();
    syncTimedClips(window.__piStudioTimeMs / 1000.0);
    try {
      if (typeof MutationObserver === 'function' && document.documentElement) {
        __piDomObserver = new MutationObserver(drainDomMutations);
        __piDomObserver.observe(document.documentElement, {
          childList: true,
          subtree: true,
          attributes: true,
          attributeOldValue: true,
          characterData: true,
          characterDataOldValue: true
        });
      }
    } catch(e){}
  });
})();
</script>
""".trimIndent()
        val sanitizedHtml = stripViewportMetaTags(html)
        val headClose = sanitizedHtml.indexOf("</head>", ignoreCase = true)
        return if (headClose >= 0) {
            sanitizedHtml.substring(0, headClose) + shim + sanitizedHtml.substring(headClose)
        } else {
            "<!doctype html><html><head>$shim</head><body>$sanitizedHtml</body></html>"
        }
    }


    // ----------------------------------------- Multi-Video Per-Clip DOM FX (B1) ----

    /**
     * Runs a fast pure-JS pre-sample pass on a lightweight detached software WebView (zero pixel
     * rasterization / zero `draw(Canvas)` / zero VirtualDisplay) to collect every `<video>` tag's
     * CSS transform, clip-path, border-radius, filter, blur, opacity, and gradient mask across
     * the segment timeline. Returns null on failure or when no `<video>` elements are present.
     */
    internal fun presampleMultiVideoDomStates(
        context: Context,
        html: String,
        baseDir: File?,
        authoredWidth: Int,
        authoredHeight: Int,
        renderWidth: Int,
        renderHeight: Int,
        durationMs: Long,
        fps: Int,
        startOffsetMs: Long = 0L,
        videoNaturalJson: String = "",
        requestCwd: String? = MediaPathResolver.currentRequestCwd(),
    ): StudioVideoDomBridge.MultiVideoDomFxTable? {
        val safeDurMs = durationMs.coerceAtLeast(100L)
        val safeFps = fps.coerceIn(1, 120)
        val rawFrames = max(1, ((safeDurMs * safeFps + 500L) / 1000L).toInt())
        val maxSamples = 3600
        val sampleFps = if (rawFrames <= maxSamples) {
            safeFps
        } else {
            ((maxSamples.toLong() * 1000L) / safeDurMs).toInt().coerceIn(1, safeFps)
        }
        val sampleCount = max(1, ((safeDurMs * sampleFps + 500L) / 1000L).toInt().coerceAtMost(maxSamples))
        val timesJson = buildString(sampleCount * 6 + 2) {
            append('[')
            for (i in 0 until sampleCount) {
                if (i > 0) append(',')
                val tMs = startOffsetMs + (i.toLong() * 1000L) / sampleFps
                append(tMs)
            }
            append(']')
        }

        val appContext = context.applicationContext
        val capturedCwd = requestCwd ?: MediaPathResolver.currentRequestCwd()
        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val doneLatch = CountDownLatch(1)
        val resultRef = AtomicReference<String?>(null)
        val webViewRef = AtomicReference<WebView?>(null)
        val finished = AtomicBoolean(false)

        fun finishWith(json: String?) {
            if (finished.compareAndSet(false, true)) {
                resultRef.set(json)
                doneLatch.countDown()
            }
        }

        fun postMain(delayMs: Long = 0L, action: () -> Unit) {
            val msg = Message.obtain(mainHandler) {
                if (!finished.get()) action()
            }
            msg.obj = callbackToken
            if (delayMs > 0L) mainHandler.sendMessageDelayed(msg, delayMs) else mainHandler.sendMessage(msg)
        }

        val strippedHtml = stripViewportMetaTags(html)
        val preparedHtml = injectDeterministicClockShim(
            html = strippedHtml,
            authoredW = authoredWidth.coerceAtLeast(2),
            authoredH = authoredHeight.coerceAtLeast(2),
            renderW = renderWidth.coerceAtLeast(2),
            renderH = renderHeight.coerceAtLeast(2),
            transparentBg = true,
            disableWillChange = true,
            reportDirtyBand = false,
            videoNaturalJson = videoNaturalJson,
        )
        val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}__pi_presample.html"

        try {
            val w = renderWidth.coerceAtLeast(2)
            val h = renderHeight.coerceAtLeast(2)
            val samplingStarted = AtomicBoolean(false)

            fun startPresample(wv: WebView) {
                if (!samplingStarted.compareAndSet(false, true) || finished.get()) return
                val readyDeadline = android.os.SystemClock.uptimeMillis() + 3_000L

                fun pollPresampleDone(sampleDeadline: Long) {
                    if (finished.get()) return
                    if (android.os.SystemClock.uptimeMillis() >= sampleDeadline) {
                        finishWith(null)
                        return
                    }
                    wv.evaluateJavascript("window.__piMultiVideoPresampleDone ? window.__piMultiVideoPresampleResult : ''") { raw ->
                        if (finished.get()) return@evaluateJavascript
                        val unescaped = runCatching {
                            if (raw.isNullOrBlank() || raw == "null") null
                            else JSONTokener(raw).nextValue() as? String
                        }.getOrNull()
                        if (!unescaped.isNullOrEmpty()) {
                            finishWith(unescaped)
                        } else {
                            postMain(20L) { pollPresampleDone(sampleDeadline) }
                        }
                    }
                }

                fun kickPresample() {
                    if (finished.get()) return
                    val sampleDeadline = android.os.SystemClock.uptimeMillis() + 12_000L
                    wv.evaluateJavascript(
                        "(function(){ if (typeof window.__piPresampleAllVideoStates === 'function') { window.__piPresampleAllVideoStates($timesJson); return 1; } return 0; })()",
                    ) { kicked ->
                        if (finished.get()) return@evaluateJavascript
                        if (kicked?.trim() == "1") {
                            postMain(16L) { pollPresampleDone(sampleDeadline) }
                        } else {
                            finishWith(null)
                        }
                    }
                }

                fun waitFontsAndBuildReady() {
                    if (finished.get()) return
                    if (android.os.SystemClock.uptimeMillis() >= readyDeadline) {
                        kickPresample()
                        return
                    }
                    wv.evaluateJavascript(
                        "(function(){ var ok = true; try { if (document.fonts && document.fonts.status === 'loading') ok = false; } catch(e){} try { if (window.__hf && window.__hf.buildReady && typeof window.__hf.buildReady.then === 'function' && !window.__piPresampleBuildReady) { window.__piPresampleBuildReady = -1; window.__hf.buildReady.then(function(){ window.__piPresampleBuildReady = 1; }, function(){ window.__piPresampleBuildReady = 1; }); ok = false; } else if (window.__piPresampleBuildReady === -1) { ok = false; } } catch(e){} return ok ? 1 : 0; })()",
                    ) { rdy ->
                        if (finished.get()) return@evaluateJavascript
                        if (rdy?.trim() == "1") {
                            kickPresample()
                        } else {
                            postMain(25L) { waitFontsAndBuildReady() }
                        }
                    }
                }

                waitFontsAndBuildReady()
            }

            postMain(0L) {
                try {
                    val wv = WebView(create160DpiContext(appContext)).apply {
                        setBackgroundColor(Color.TRANSPARENT)
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.mediaPlaybackRequiresUserGesture = false
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.useWideViewPort = false
                        settings.loadWithOverviewMode = false
                        settings.cacheMode = WebSettings.LOAD_NO_CACHE
                        settings.textZoom = 100
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        webViewClient = object : WebViewClient() {
                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?,
                            ): WebResourceResponse? {
                                val req = request ?: return null
                                return WebViewLocalMediaResponder.intercept(
                                    appContext,
                                    req,
                                    baseDir,
                                    allowLocalMedia = true,
                                    requestCwd = capturedCwd,
                                )
                            }

                            override fun onPageCommitVisible(view: WebView?, url: String?) {
                                val tv = view ?: return
                                postMain(3_000L) { startPresample(tv) }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                val tv = view ?: return
                                startPresample(tv)
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?,
                            ): Boolean {
                                if (view != null && webViewRef.compareAndSet(view, null)) {
                                    runCatching { view.destroy() }
                                }
                                finishWith(null)
                                return true
                            }
                        }
                    }
                    layoutSoftwareWebView(wv, w, h)
                    webViewRef.set(wv)
                    wv.loadDataWithBaseURL(baseUrl, preparedHtml, "text/html", "UTF-8", null)
                } catch (_: Throwable) {
                    finishWith(null)
                }
            }

            doneLatch.await(15, TimeUnit.SECONDS)
        } catch (_: Throwable) {
            // Best-effort pre-sample: never crash rendering on pre-sample failure
        } finally {
            finished.set(true)
            mainHandler.removeCallbacksAndMessages(callbackToken)
            val cleanupLatch = CountDownLatch(1)
            mainHandler.post {
                try {
                    webViewRef.getAndSet(null)?.let { wv ->
                        runCatching { wv.stopLoading() }
                        runCatching { wv.onPause() }
                        runCatching { wv.destroy() }
                    }
                } finally {
                    cleanupLatch.countDown()
                }
            }
            runCatching { cleanupLatch.await(1_500L, TimeUnit.MILLISECONDS) }
        }

        return StudioVideoDomBridge.parsePresampledMultiVideoTable(
            rawJson = resultRef.get(),
            renderHeight = renderHeight,
            fps = sampleFps,
            startOffsetMs = startOffsetMs,
        )
    }

    /**
     * Per-clip hardware OpenGL ES effect driven by a pre-sampled [StudioVideoDomBridge.MultiVideoDomFxTable].
     * Executes inside each video clip's Media3 lane BEFORE `DefaultVideoCompositor` blends lanes
     * together, enabling true multi-`<video>` alpha compositing (PiP, split-screen, circle-clip
     * reveals, 3D cards over background video) with zero shared WebView locking.
     */
    internal class StudioPerVideoDomFxEffect(
        private val clipId: String?,
        private val clipIndex: Int,
        private val clipStartMs: Long,
        private val segmentOffsetMs: Long,
        private val fxTable: StudioVideoDomBridge.MultiVideoDomFxTable,
    ) : GlEffect {

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            return object : BaseGlShaderProgram(useHdr, 1) {
                private fun compileProgram(fragShader: String): GlProgram =
                    GlProgram(VERTEX_SHADER, fragShader).apply {
                        setBufferAttribute(
                            "aFramePosition",
                            GlUtil.getNormalizedCoordinateBounds(),
                            GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                        )
                    }

                private val passthroughProgram = compileProgram(PASSTHROUGH_FRAG_SHADER)
                private var fxProgram: GlProgram? = null
                private var outW = 1
                private var outH = 1
                private var ptsCalibrated = false
                private var ptsOffsetUs = 0L
                private var passthroughGlChecked = false
                private var fxGlChecked = false

                private val texelFlagsBuf = FloatArray(4)
                private val bgMetaBuf = FloatArray(4)
                private val poly0Buf = FloatArray(4)
                private val poly1Buf = FloatArray(4)
                private val poly2Buf = FloatArray(4)
                private val poly3Buf = FloatArray(4)

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    outW = inputWidth.coerceAtLeast(1)
                    outH = inputHeight.coerceAtLeast(1)
                    return Size(outW, outH)
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    if (!ptsCalibrated) {
                        ptsCalibrated = true
                        if (clipStartMs > 100L && presentationTimeUs < (clipStartMs - 100L) * 1000L) {
                            ptsOffsetUs = clipStartMs * 1000L - presentationTimeUs
                        } else {
                            ptsOffsetUs = 0L
                        }
                    }
                    val timelineMs = segmentOffsetMs + ((presentationTimeUs + ptsOffsetUs) / 1000L).coerceAtLeast(0L)
                    val vidState = fxTable.lookup(clipId, clipIndex, timelineMs)
                    val vidActive = vidState.hasTransformOrClip || vidState.hasColorFilter || vidState.blurPx >= 0.25f

                    try {
                        if (!vidActive) {
                            passthroughProgram.use()
                            passthroughProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                            passthroughProgram.bindAttributesAndUniforms()
                            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                            if (!passthroughGlChecked) {
                                GlUtil.checkGlError()
                                passthroughGlChecked = true
                            }
                            return
                        }

                        val prog = fxProgram ?: compileProgram(PER_VIDEO_DOM_FX_FRAG_SHADER).also { fxProgram = it }
                        val safeW = outW.toFloat()
                        val safeH = outH.toFloat()
                        texelFlagsBuf[0] = 1f / safeW
                        texelFlagsBuf[1] = 1f / safeH
                        texelFlagsBuf[2] = if (vidState.hasTransformOrClip) 1f else 0f
                        texelFlagsBuf[3] = if (vidState.hasColorFilter) 1f else 0f
                        bgMetaBuf[0] = 0f
                        bgMetaBuf[1] = 0f
                        bgMetaBuf[2] = 0f
                        bgMetaBuf[3] = safeW / safeH

                        prog.use()
                        prog.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                        prog.setFloatsUniform("uVideoTexelAndFlags", texelFlagsBuf)
                        prog.setFloatsUniform("uVideoBgAndMeta", bgMetaBuf)
                        prog.setFloatsUniform("uVideoInvRow0", vidState.invRow0)
                        prog.setFloatsUniform("uVideoInvRow1", vidState.invRow1)
                        prog.setFloatsUniform("uVideoInvRow2", vidState.invRow2)
                        prog.setFloatsUniform("uVideoClipRect", vidState.clipRect)
                        prog.setFloatsUniform("uVideoClipRadii", vidState.clipRadii)
                        prog.setFloatsUniform("uVideoClipLocal0", vidState.clipLocal0)
                        prog.setFloatsUniform("uVideoClipLocal1", vidState.clipLocal1)
                        prog.setFloatsUniform("uVideoClipShape", vidState.clipShape)
                        prog.setFloatsUniform("uVideoClipShapeRadii", vidState.clipShapeRadii)
                        if (vidState.shapeType == StudioVideoDomBridge.SHAPE_POLYGON) {
                            val pp = vidState.polyPts
                            System.arraycopy(pp, 0, poly0Buf, 0, 4)
                            System.arraycopy(pp, 4, poly1Buf, 0, 4)
                            System.arraycopy(pp, 8, poly2Buf, 0, 4)
                            System.arraycopy(pp, 12, poly3Buf, 0, 4)
                            prog.setFloatsUniform("uVideoPoly0", poly0Buf)
                            prog.setFloatsUniform("uVideoPoly1", poly1Buf)
                            prog.setFloatsUniform("uVideoPoly2", poly2Buf)
                            prog.setFloatsUniform("uVideoPoly3", poly3Buf)
                        }
                        prog.setFloatsUniform("uVideoMask0", vidState.mask0)
                        prog.setFloatsUniform("uVideoMask1", vidState.mask1)
                        prog.setFloatsUniform("uVideoColorRow0", vidState.colorRow0)
                        prog.setFloatsUniform("uVideoColorRow1", vidState.colorRow1)
                        prog.setFloatsUniform("uVideoColorRow2", vidState.colorRow2)
                        prog.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        if (!fxGlChecked) {
                            GlUtil.checkGlError()
                            fxGlChecked = true
                        }
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("StudioPerVideoDomFxEffect draw failed: ${err.message}", err)
                    }
                }

                override fun release() {
                    super.release()
                    runCatching { passthroughProgram.delete() }
                    runCatching { fxProgram?.delete() }
                    fxProgram = null
                }
            }
        }
    }

    // ----------------------------------------- In-Pipeline Zero-Redundant-Pass Frame Tap ----

    private const val PASSTHROUGH_FRAG_SHADER = """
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

    class InPipelineFrameTapEffect(
        targetTimesMs: List<Long>,
        private val outputDir: File,
        private val maxWidth: Int = 480,
        private val preserveResolution: Boolean = false,
        private val compressFormat: Bitmap.CompressFormat = Bitmap.CompressFormat.JPEG,
        private val compressQuality: Int = 82,
        private val explicitOutputFile: File? = null,
    ) : GlEffect {

        data class CapturedFrame(
            val requestedMs: Long,
            val actualMs: Long,
            val file: File,
            val width: Int,
            val height: Int,
        )

        val sortedTargets: List<Long> = targetTimesMs.distinct().sorted()
        private val capturedFlags = AtomicIntegerArray(sortedTargets.size)
        val capturedFrames = CopyOnWriteArrayList<CapturedFrame>()

        private val encodeExecutor = Executors.newSingleThreadExecutor { r ->
            Thread({
                runCatching { android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND) }
                r.run()
            }, "PiStudioFrameTap").apply { isDaemon = true }
        }

        fun awaitPendingEncodes(timeoutMs: Long = 5_000L) {
            encodeExecutor.shutdown()
            runCatching { encodeExecutor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS) }
        }

        override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram {
            return object : BaseGlShaderProgram(useHdr, 1) {
                private val program = GlProgram(VERTEX_SHADER, PASSTHROUGH_FRAG_SHADER).apply {
                    setBufferAttribute(
                        "aFramePosition",
                        GlUtil.getNormalizedCoordinateBounds(),
                        GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                    )
                }
                private var w = 1
                private var h = 1
                private var hdrScratchTexId = 0
                private var hdrScratchFboId = 0
                private var hdrScratchW = 0
                private var hdrScratchH = 0

                override fun configure(inputWidth: Int, inputHeight: Int): Size {
                    w = inputWidth.coerceAtLeast(1)
                    h = inputHeight.coerceAtLeast(1)
                    return Size(w, h)
                }

                private fun ensureHdrScratchFbo(width: Int, height: Int): Boolean {
                    if (hdrScratchFboId != 0 && hdrScratchTexId != 0 && hdrScratchW == width && hdrScratchH == height) {
                        return true
                    }
                    releaseHdrScratch()
                    val texIds = IntArray(1)
                    val fboIds = IntArray(1)
                    GLES20.glGenTextures(1, texIds, 0)
                    GLES20.glGenFramebuffers(1, fboIds, 0)
                    if (texIds[0] == 0 || fboIds[0] == 0) {
                        if (texIds[0] != 0) GLES20.glDeleteTextures(1, texIds, 0)
                        if (fboIds[0] != 0) GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texIds[0])
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                    GLES20.glTexImage2D(
                        GLES20.GL_TEXTURE_2D,
                        0,
                        GLES20.GL_RGBA,
                        width,
                        height,
                        0,
                        GLES20.GL_RGBA,
                        GLES20.GL_UNSIGNED_BYTE,
                        null,
                    )
                    val prevFbo = IntArray(1)
                    GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboIds[0])
                    GLES20.glFramebufferTexture2D(
                        GLES20.GL_FRAMEBUFFER,
                        GLES20.GL_COLOR_ATTACHMENT0,
                        GLES20.GL_TEXTURE_2D,
                        texIds[0],
                        0,
                    )
                    val status = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
                    if (status != GLES20.GL_FRAMEBUFFER_COMPLETE) {
                        GLES20.glDeleteTextures(1, texIds, 0)
                        GLES20.glDeleteFramebuffers(1, fboIds, 0)
                        return false
                    }
                    hdrScratchTexId = texIds[0]
                    hdrScratchFboId = fboIds[0]
                    hdrScratchW = width
                    hdrScratchH = height
                    return true
                }

                private fun releaseHdrScratch() {
                    if (hdrScratchFboId != 0) {
                        runCatching { GLES20.glDeleteFramebuffers(1, intArrayOf(hdrScratchFboId), 0) }
                        hdrScratchFboId = 0
                    }
                    if (hdrScratchTexId != 0) {
                        runCatching { GLES20.glDeleteTextures(1, intArrayOf(hdrScratchTexId), 0) }
                        hdrScratchTexId = 0
                    }
                    hdrScratchW = 0
                    hdrScratchH = 0
                }

                override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                    try {
                        program.use()
                        program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                        program.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GlUtil.checkGlError()

                        val nowMs = presentationTimeUs / 1000L
                        for (i in sortedTargets.indices) {
                            if (nowMs < sortedTargets[i]) break
                            if (capturedFlags.get(i) == 0 && capturedFlags.compareAndSet(i, 0, 1)) {
                                captureCurrentFramebufferAsync(inputTexId, i, sortedTargets[i], nowMs, w, h)
                            }
                        }
                    } catch (err: Exception) {
                        throw VideoFrameProcessingException("InPipelineFrameTapEffect draw failed: ${err.message}", err)
                    }
                }

                private fun captureCurrentFramebufferAsync(
                    inputTexId: Int,
                    targetIdx: Int,
                    reqMs: Long,
                    actualMs: Long,
                    width: Int,
                    height: Int,
                ) {
                    val buf = ByteBuffer.allocateDirect(width * height * 4).order(ByteOrder.LITTLE_ENDIAN)
                    var readSucceeded = false
                    if (useHdr) {
                        val prevFbo = IntArray(1)
                        val prevViewport = IntArray(4)
                        GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, prevFbo, 0)
                        GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, prevViewport, 0)
                        if (ensureHdrScratchFbo(width, height)) {
                            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, hdrScratchFboId)
                            GLES20.glViewport(0, 0, width, height)
                            program.use()
                            program.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                            program.bindAttributesAndUniforms()
                            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                            GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                            readSucceeded = GLES20.glGetError() == GLES20.GL_NO_ERROR
                        }
                        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, prevFbo[0])
                        GLES20.glViewport(prevViewport[0], prevViewport[1], prevViewport[2], prevViewport[3])
                    } else {
                        GLES20.glReadPixels(0, 0, width, height, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, buf)
                        readSucceeded = GLES20.glGetError() == GLES20.GL_NO_ERROR
                    }
                    // Always drain any local readback error so the next frame's GlUtil.checkGlError() never aborts render.
                    while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
                        readSucceeded = false
                    }
                    if (!readSucceeded) return
                    buf.rewind()
                    runCatching {
                        encodeExecutor.submit {
                            runCatching {
                                outputDir.mkdirs()
                                val rawBmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                                var scaled: Bitmap? = null
                                try {
                                    rawBmp.copyPixelsFromBuffer(buf)
                                    val targetW = if (preserveResolution) width else min(width, maxWidth).coerceAtLeast(64)
                                    val targetH = if (preserveResolution) {
                                        height
                                    } else {
                                        ((height.toDouble() * targetW) / width.toDouble()).roundToInt().coerceAtLeast(64)
                                    }
                                    val matrix = android.graphics.Matrix().apply {
                                        postScale(targetW.toFloat() / width.toFloat(), -targetH.toFloat() / height.toFloat())
                                        postTranslate(0f, targetH.toFloat())
                                    }
                                    val dst = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                                    scaled = dst
                                    Canvas(dst).drawBitmap(rawBmp, matrix, Paint(Paint.FILTER_BITMAP_FLAG))

                                    val outFile = if (explicitOutputFile != null && sortedTargets.size == 1) {
                                        explicitOutputFile.also { it.parentFile?.mkdirs() }
                                    } else {
                                        File(outputDir, "verify_${targetIdx}_${actualMs}ms.jpg")
                                    }
                                    FileOutputStream(outFile).use { fos ->
                                        dst.compress(compressFormat, compressQuality, fos)
                                    }
                                    capturedFrames.add(CapturedFrame(reqMs, actualMs, outFile, targetW, targetH))
                                } finally {
                                    runCatching { if (!rawBmp.isRecycled) rawBmp.recycle() }
                                    runCatching { scaled?.let { if (!it.isRecycled) it.recycle() } }
                                }
                            }
                        }
                    }
                }

                override fun release() {
                    super.release()
                    releaseHdrScratch()
                    runCatching { program.delete() }
                    runCatching { encodeExecutor.shutdown() }
                }
            }
        }
    }

    // ----------------------------------------- PCM Audio Volume + Fade + Auto-Duck Processor ----

    class StudioAudioGainFadeProcessor(
        private val volume: Float = 1f,
        private val fadeInMs: Long = 0L,
        private val fadeOutMs: Long = 0L,
        private val durationMs: Long = 0L,
        duckWindowsMs: List<LongRange> = emptyList(),
        private val duckGainLinear: Float = 0.2f,
        private val timelineStartMs: Long = 0L,
    ) : BaseAudioProcessor() {

        private val mergedDuckWindows: List<LongRange> = mergeDuckWindows(duckWindowsMs)

        private var pendingSampleRate = 48_000
        private var pendingChannels = 2
        private var pendingIsFloat = false

        private var sampleRate = 48_000
        private var channels = 2
        private var isFloat = false
        private var localFrames = 0L
        private var duckCursor = 0
        private var currentDuckGain = 1f

        fun isNoOp(): Boolean =
            abs(volume - 1f) < 0.001f &&
                fadeInMs <= 0L &&
                fadeOutMs <= 0L &&
                mergedDuckWindows.isEmpty()

        override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
            if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT &&
                inputAudioFormat.encoding != C.ENCODING_PCM_FLOAT
            ) {
                throw UnhandledAudioFormatException(inputAudioFormat)
            }
            pendingSampleRate = inputAudioFormat.sampleRate.coerceAtLeast(8_000)
            pendingChannels = inputAudioFormat.channelCount.coerceAtLeast(1)
            pendingIsFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
            return inputAudioFormat
        }

        override fun onFlush(streamMetadata: StreamMetadata) {
            sampleRate = pendingSampleRate
            channels = pendingChannels
            isFloat = pendingIsFloat
            localFrames = 0L
            duckCursor = 0
            currentDuckGain = 1f
        }

        override fun onReset() {
            localFrames = 0L
            duckCursor = 0
            currentDuckGain = 1f
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val remaining = inputBuffer.remaining()
            if (remaining <= 0) return
            val bytesPerSample = if (isFloat) 4 else 2
            val frameCount = remaining / (bytesPerSample * channels)
            if (frameCount <= 0) return

            val out = replaceOutputBuffer(frameCount * bytesPerSample * channels)
            val fadeInFrames = (fadeInMs * sampleRate) / 1000L
            val fadeOutFrames = (fadeOutMs * sampleRate) / 1000L
            val totalFrames = (durationMs * sampleRate) / 1000L
            val hasDuck = mergedDuckWindows.isNotEmpty()
            val rampFrames = (sampleRate * 0.04f).coerceAtLeast(1f)
            val maxDuckStep = abs(1f - duckGainLinear) / rampFrames

            for (f in 0 until frameCount) {
                val curLocalFrame = localFrames + f
                var gain = volume
                if (fadeInFrames > 0L && curLocalFrame < fadeInFrames) {
                    gain *= (curLocalFrame.toFloat() / fadeInFrames.toFloat()).coerceIn(0f, 1f)
                }
                if (fadeOutFrames > 0L && totalFrames > 0L && curLocalFrame > (totalFrames - fadeOutFrames)) {
                    gain *= ((totalFrames - curLocalFrame).toFloat() / fadeOutFrames.toFloat()).coerceIn(0f, 1f)
                }
                if (hasDuck) {
                    val timelineMs = timelineStartMs + (curLocalFrame * 1000L) / sampleRate
                    while (duckCursor < mergedDuckWindows.size && timelineMs > mergedDuckWindows[duckCursor].last) {
                        duckCursor++
                    }
                    val targetDuck = if (duckCursor < mergedDuckWindows.size && timelineMs >= mergedDuckWindows[duckCursor].first) {
                        duckGainLinear
                    } else {
                        1f
                    }
                    if (currentDuckGain > targetDuck) {
                        currentDuckGain = (currentDuckGain - maxDuckStep).coerceAtLeast(targetDuck)
                    } else if (currentDuckGain < targetDuck) {
                        currentDuckGain = (currentDuckGain + maxDuckStep).coerceAtMost(targetDuck)
                    }
                    gain *= currentDuckGain
                }
                for (ch in 0 until channels) {
                    if (isFloat) {
                        val s = inputBuffer.float * gain
                        out.putFloat(s.coerceIn(-4f, 4f))
                    } else {
                        val s = (inputBuffer.short.toFloat() * gain).roundToInt()
                            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
                        out.putShort(s.toShort())
                    }
                }
            }
            localFrames += frameCount
            out.flip()
        }

        companion object {
            private fun mergeDuckWindows(windows: List<LongRange>): List<LongRange> {
                if (windows.isEmpty()) return emptyList()
                val sorted = windows.filter { it.last >= it.first }.sortedBy { it.first }
                if (sorted.isEmpty()) return emptyList()
                val merged = ArrayList<LongRange>(sorted.size)
                var cur = sorted[0]
                for (i in 1 until sorted.size) {
                    val next = sorted[i]
                    if (next.first <= cur.last) {
                        cur = LongRange(cur.first, maxOf(cur.last, next.last))
                    } else {
                        merged.add(cur)
                        cur = next
                    }
                }
                merged.add(cur)
                return merged
            }
        }
    }
}
