package app.pi.bridge.studio

import android.opengl.GLES11Ext
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

/**
 * Hardware OpenGL ES 2.0 / GLSL ES 1.00 shader library and texture allocation helpers
 * for Pi Studio's zero-copy WebView OES compositor.
 *
 * With Unified Chromium + WebCodecs rendering, all `<video>` transforms, clips, masks, blurs,
 * blend modes, and `backdrop-filter` execute natively inside Chromium Blink/Skia/Viz, collapsing
 * Media3's GL shader stage to a single zero-copy OES passthrough blit and 4px Atlas stamp reader.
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
uniform vec4 uTileBounds;
varying vec2 vTexSamplingCoord;
void main() {
    if (uOverlayAlpha <= 0.0005) {
        gl_FragColor = texture2D(uTexSampler, vTexSamplingCoord);
        return;
    }
    vec4 ov;
    if (uUse2dOverlay > 0.5) {
        vec2 tileUv2d = mix(uTileBounds.xy, uTileBounds.zw, vTexSamplingCoord);
        vec2 ovUv2d = vec2(tileUv2d.x, 1.0 - tileUv2d.y);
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

    internal const val FLIP_Y_PASSTHROUGH_FRAG_SHADER = """
#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
varying vec2 vTexSamplingCoord;
void main() {
    gl_FragColor = texture2D(uTexSampler, vec2(vTexSamplingCoord.x, 1.0 - vTexSamplingCoord.y));
}
"""

    /**
     * Samples the WebView OES surface for one sub-frame of multi-sample motion blur,
     * optionally linearising sRGB light into working space before GPU running-average blending.
     */
    internal const val OES_MOTION_BLUR_ACCUM_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform samplerExternalOES uOverlaySampler;
uniform mat4 uOverlayMatrix;
uniform vec4 uTileBounds;
uniform float uLinearSpace;
varying vec2 vTexSamplingCoord;
void main() {
    vec2 tileUv = mix(uTileBounds.xy, uTileBounds.zw, vTexSamplingCoord);
    vec2 ovUv = (uOverlayMatrix * vec4(tileUv, 0.0, 1.0)).xy;
    vec4 ov = texture2D(uOverlaySampler, clamp(ovUv, 0.0, 1.0));
    vec3 rgb = ov.rgb;
    if (uLinearSpace > 0.5) {
        rgb = pow(max(rgb, vec3(0.0)), vec3(2.2));
    }
    gl_FragColor = vec4(rgb, ov.a);
}
"""

    /**
     * Resolves the accumulated motion-blur FBO texture (applying linear->sRGB gamma encode
     * when working in linear light) and composites over `uTexSampler` if transparent.
     */
    internal const val MOTION_BLUR_RESOLVE_FRAG_SHADER = """
#version 100
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform sampler2D uTexSampler;
uniform sampler2D uAccumSampler;
uniform float uOverlayAlpha;
uniform float uSkipBaseSample;
uniform float uLinearSpace;
varying vec2 vTexSamplingCoord;
void main() {
    vec4 ov = texture2D(uAccumSampler, vTexSamplingCoord);
    vec3 rgb = ov.rgb;
    if (uLinearSpace > 0.5) {
        rgb = pow(max(rgb, vec3(0.0)), vec3(1.0 / 2.2));
    }
    if (uSkipBaseSample > 0.5) {
        gl_FragColor = vec4(rgb, 1.0);
        return;
    }
    vec4 base = texture2D(uTexSampler, vTexSamplingCoord);
    float a = clamp(ov.a * uOverlayAlpha, 0.0, 1.0);
    vec3 premulOv = rgb * uOverlayAlpha;
    vec3 outRgb = premulOv + base.rgb * (1.0 - a);
    gl_FragColor = vec4(outRgb, max(base.a, a));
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
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        return texId
    }
}
