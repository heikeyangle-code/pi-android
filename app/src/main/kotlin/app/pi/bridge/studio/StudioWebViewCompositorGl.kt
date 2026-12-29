package app.pi.bridge.studio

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
 * Owns the OES/2D overlay textures, single zero-copy OES passthrough shader program,
 * optional 1ms GPU FBO alpha self-probe (only for transparent Hybrid Media3-LUT HUDs),
 * and 3x3 Atlas 4px stamp verification FBO readback.
 */
@OptIn(UnstableApi::class)
internal class StudioWebViewCompositorGl(
    private val transparentBackground: Boolean,
) {
    val oesTexId: Int = StudioGlShaders.createOesTextureId()
    val overlay2dTexId: Int = StudioGlShaders.create2dTextureId()

    private val passthroughProgram: GlProgram =
        GlProgram(StudioGlShaders.VERTEX_SHADER, StudioGlShaders.OES_PASSTHROUGH_FRAG_SHADER).apply {
            setBufferAttribute(
                "aFramePosition",
                GlUtil.getNormalizedCoordinateBounds(),
                GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
            )
        }
    private var passthroughGlChecked = false

    private var stampFboId: Int = 0
    private var stampTexId: Int = 0
    private var stampTexW: Int = 0
    private var stampProgram: GlProgram? = null
    private var stampReadBuf: ByteBuffer? = null
    private var stampReadBytes: ByteArray = ByteArray(0)
    private val stampPrevFbo = IntArray(1)
    private val stampPrevViewport = IntArray(4)

    fun configureOesNearestFilter() {
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
    }

    /**
     * 1ms GPU FBO self-probe (only executed if a Hybrid Media3-LUT render requests a transparent
     * WebView HUD): renders a blank transparent VirtualDisplay OES frame into a 4x4 RGBA FBO
     * cleared to opaque magenta first and reads back 64 bytes.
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
        useBitmapAlphaOverlay: Boolean,
        stMatrix: FloatArray,
        tileBounds: FloatArray,
        alpha: Float,
    ) {
        try {
            val skipBase = !transparentBackground && alpha >= 0.999f
            passthroughProgram.use()
            passthroughProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
            passthroughProgram.setSamplerTexIdUniform("uOverlaySampler", oesTexId, 1)
            passthroughProgram.setSamplerTexIdUniform("uOverlay2dSampler", overlay2dTexId, 2)
            passthroughProgram.setFloatsUniform("uOverlayMatrix", stMatrix)
            passthroughProgram.setFloatsUniform("uTileBounds", tileBounds)
            passthroughProgram.setFloatUniform("uOverlayAlpha", alpha)
            passthroughProgram.setFloatUniform("uUse2dOverlay", if (useBitmapAlphaOverlay) 1f else 0f)
            passthroughProgram.setFloatUniform("uSkipBaseSample", if (skipBase) 1f else 0f)
            passthroughProgram.bindAttributesAndUniforms()
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            if (!passthroughGlChecked) {
                GlUtil.checkGlError()
                passthroughGlChecked = true
            }
        } catch (err: Exception) {
            throw VideoFrameProcessingException("WebViewOesCompositeEffect draw failed: ${err.message}", err)
        }
    }

    fun release() {
        releaseStampVerifier()
        runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
        runCatching { GLES20.glDeleteTextures(1, intArrayOf(overlay2dTexId), 0) }
        runCatching { passthroughProgram.delete() }
    }
}
