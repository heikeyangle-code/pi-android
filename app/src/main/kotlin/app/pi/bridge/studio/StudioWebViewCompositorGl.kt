package app.pi.bridge.studio

import android.graphics.Color
import android.opengl.GLES11Ext
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Pure OpenGL ES 2.0 compositor for [StudioGpuEffects.WebViewOesCompositeEffect].
 *
 * Owns the OES/2D overlay textures, lazy 3-tier composite shader programs (passthrough,
 * fast video-FX, full W3C mask/clip/blend superset), separable Gaussian blur pyramid,
 * 1ms GPU FBO alpha self-probe, and 3x3 Atlas stamp verification FBO readback.
 */
@OptIn(UnstableApi::class)
internal class StudioWebViewCompositorGl(
    private val authoredHeight: Int,
    private val transparentBackground: Boolean,
    private val bgColorArgb: Int,
    private val applyVideoDomFx: Boolean,
    private val layerMode: Boolean = false,
) {
    val oesTexId: Int = StudioGlShaders.createOesTextureId()
    val overlay2dTexId: Int = StudioGlShaders.create2dTextureId()

    private fun compileCompositeProgram(fragShader: String): GlProgram =
        GlProgram(StudioGlShaders.VERTEX_SHADER, fragShader).apply {
            setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
        }

    private val passthroughProgram: GlProgram =
        compileCompositeProgram(StudioGlShaders.OES_PASSTHROUGH_FRAG_SHADER)
    private var fastVidFxProgram: GlProgram? = null
    private var fullVidFxProgram: GlProgram? = null
    private var passthroughGlChecked = false
    private var fastVidFxGlChecked = false
    private var fullVidFxGlChecked = false

    private var stampFboId: Int = 0
    private var stampTexId: Int = 0
    private var stampTexW: Int = 0
    private var stampProgram: GlProgram? = null
    private var stampReadBuf: ByteBuffer? = null
    private var stampReadBytes: ByteArray = ByteArray(0)
    private val stampPrevFbo = IntArray(1)
    private val stampPrevViewport = IntArray(4)

    private val texelFlagsBuf = FloatArray(4)
    private val bgMetaBuf = FloatArray(4)
    private val poly0Buf = FloatArray(4)
    private val poly1Buf = FloatArray(4)
    private val poly2Buf = FloatArray(4)
    private val poly3Buf = FloatArray(4)
    private val poly4Buf = FloatArray(4)
    private val poly5Buf = FloatArray(4)
    private val poly6Buf = FloatArray(4)
    private val poly7Buf = FloatArray(4)

    private val gaussianBlur = StudioSeparableGaussianBlur()
    private val vidFxState = StudioVideoDomBridge.VideoGpuTransformState.mutableIdentity()
    private var cachedFxPayload: String = ""

    fun configureOesNearestFilter() {
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    /**
     * 1ms GPU FBO self-probe (runs at most ONCE per process on the Media3 GL thread):
     * renders a blank transparent VirtualDisplay OES frame into a 4x4 RGBA FBO (cleared
     * to opaque magenta first so any draw failure safely returns false) and reads back 64 bytes.
     */
    fun probeOesAlphaTransparent(stMatrix: FloatArray): Boolean {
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

            probeProgram = GlProgram(StudioGlShaders.VERTEX_SHADER, StudioGlShaders.OES_PROBE_FRAG_SHADER).apply {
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
            StudioWebViewClockShim.isAlphaBufferTransparent(bytes)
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

    private fun ensureStampVerifier(atlasLayout: StudioTileAtlas.AtlasLayout, batchSize: Int): Boolean {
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
            GlProgram(StudioGlShaders.VERTEX_SHADER, StudioGlShaders.OES_STAMP_READ_FRAG_SHADER).apply {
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

    fun releaseStampVerifier() {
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
     * FBO (16-36 bytes total) in a single `glReadPixels` call and checks every tile's
     * RGB sequence color against [expectedSeq].
     */
    fun verifyAllTileStamps(
        atlasLayout: StudioTileAtlas.AtlasLayout,
        expectedSeq: Int,
        stMatrix: FloatArray,
    ): Boolean {
        if (expectedSeq <= 0 || !atlasLayout.isTiled || atlasLayout.effectiveStampH <= 0) {
            return true
        }
        val count = atlasLayout.batchSize
        if (!ensureStampVerifier(atlasLayout, count)) return false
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

    fun drawCompositeFrame(
        inputTexId: Int,
        inputTexW: Int,
        inputTexH: Int,
        renderW: Int,
        renderH: Int,
        usingScaledIframeHost: Boolean,
        useBitmapAlphaOverlay: Boolean,
        stMatrix: FloatArray,
        tileBounds: FloatArray,
        alpha: Float,
        frameFxPayload: String,
    ) {
        try {
            val fxRefH = if (usingScaledIframeHost) authoredHeight.coerceAtLeast(1) else renderH.coerceAtLeast(1)
            val vidState = if (!applyVideoDomFx || frameFxPayload.isEmpty()) {
                StudioVideoDomBridge.VideoGpuTransformState.IDENTITY
            } else {
                if (frameFxPayload != cachedFxPayload) {
                    StudioVideoDomBridge.parseVideoTransformPayloadInto(frameFxPayload, fxRefH, vidFxState)
                    cachedFxPayload = frameFxPayload
                }
                vidFxState
            }
            val safeW = renderW.coerceAtLeast(1).toFloat()
            val safeH = renderH.coerceAtLeast(1).toFloat()
            val vidActive = vidState.hasTransformOrClip || vidState.hasColorFilter
            val effectiveTexId = if (vidState.blurPx >= 0.25f && (vidActive || transparentBackground || alpha < 0.999f)) {
                gaussianBlur.blurIfNeeded(
                    inputTexId = inputTexId,
                    srcW = inputTexW,
                    srcH = inputTexH,
                    sigmaPx = vidState.blurPx * (inputTexH.toFloat() / fxRefH.toFloat()),
                )
            } else {
                inputTexId
            }
            val needsFullVidFx = vidActive && (
                vidState.blendMode != 0 ||
                    vidState.maskType != StudioVideoDomBridge.MASK_NONE ||
                    vidState.shapeType != StudioVideoDomBridge.SHAPE_NONE
                )
            val activeProgram = when {
                !vidActive -> passthroughProgram
                !needsFullVidFx -> fastVidFxProgram ?: compileCompositeProgram(StudioGlShaders.OES_FAST_VIDFX_FRAG_SHADER).also {
                    fastVidFxProgram = it
                }
                else -> fullVidFxProgram ?: compileCompositeProgram(StudioGlShaders.OES_COMPOSITE_FRAG_SHADER).also {
                    fullVidFxProgram = it
                }
            }
            activeProgram.use()
            activeProgram.setSamplerTexIdUniform("uTexSampler", effectiveTexId, 0)
            activeProgram.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 1)
            activeProgram.setSamplerTexIdUniform("uOverlay2dSampler", overlay2dTexId, 2)
            activeProgram.setFloatsUniform("uOverlayMatrix", stMatrix)
            activeProgram.setFloatsUniform("uTileBounds", tileBounds)
            activeProgram.setFloatUniform("uOverlayAlpha", alpha)
            activeProgram.setFloatUniform("uUse2dOverlay", if (useBitmapAlphaOverlay) 1f else 0f)
            if (!vidActive) {
                val skipBase = !layerMode && !transparentBackground && alpha >= 0.999f
                activeProgram.setFloatUniform("uSkipBaseSample", if (skipBase) 1f else 0f)
                activeProgram.setFloatUniform("uLayerMode", if (layerMode) 1f else 0f)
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
                    activeProgram.setFloatsUniform("uVideoClipInv0", vidState.clipInv0)
                    activeProgram.setFloatsUniform("uVideoClipInv1", vidState.clipInv1)
                    activeProgram.setFloatsUniform("uVideoClipInv2", vidState.clipInv2)
                    activeProgram.setFloatsUniform("uVideoClipShape", vidState.clipShape)
                    activeProgram.setFloatsUniform("uVideoClipShapeRadii", vidState.clipShapeRadii)
                    if (vidState.shapeType == StudioVideoDomBridge.SHAPE_POLYGON) {
                        val pp = vidState.polyPts
                        System.arraycopy(pp, 0, poly0Buf, 0, 4)
                        System.arraycopy(pp, 4, poly1Buf, 0, 4)
                        System.arraycopy(pp, 8, poly2Buf, 0, 4)
                        System.arraycopy(pp, 12, poly3Buf, 0, 4)
                        System.arraycopy(pp, 16, poly4Buf, 0, 4)
                        System.arraycopy(pp, 20, poly5Buf, 0, 4)
                        System.arraycopy(pp, 24, poly6Buf, 0, 4)
                        System.arraycopy(pp, 28, poly7Buf, 0, 4)
                        activeProgram.setFloatsUniform("uVideoPoly0", poly0Buf)
                        activeProgram.setFloatsUniform("uVideoPoly1", poly1Buf)
                        activeProgram.setFloatsUniform("uVideoPoly2", poly2Buf)
                        activeProgram.setFloatsUniform("uVideoPoly3", poly3Buf)
                        activeProgram.setFloatsUniform("uVideoPoly4", poly4Buf)
                        activeProgram.setFloatsUniform("uVideoPoly5", poly5Buf)
                        activeProgram.setFloatsUniform("uVideoPoly6", poly6Buf)
                        activeProgram.setFloatsUniform("uVideoPoly7", poly7Buf)
                    }
                    activeProgram.setFloatsUniform("uVideoMask0", vidState.mask0)
                    activeProgram.setFloatsUniform("uVideoMask1", vidState.mask1)
                    activeProgram.setFloatsUniform("uVideoMask2", vidState.mask2)
                    activeProgram.setFloatsUniform("uVideoMaskInv0", vidState.maskInv0)
                    activeProgram.setFloatsUniform("uVideoMaskInv1", vidState.maskInv1)
                    activeProgram.setFloatsUniform("uVideoMaskInv2", vidState.maskInv2)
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

    fun release() {
        gaussianBlur.release()
        releaseStampVerifier()
        runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
        runCatching { GLES20.glDeleteTextures(1, intArrayOf(overlay2dTexId), 0) }
        runCatching { passthroughProgram.delete() }
        runCatching { fastVidFxProgram?.delete() }
        fastVidFxProgram = null
        runCatching { fullVidFxProgram?.delete() }
        fullVidFxProgram = null
    }
}
