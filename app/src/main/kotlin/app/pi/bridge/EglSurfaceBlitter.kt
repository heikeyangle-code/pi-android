package app.pi.bridge

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLUtils
import android.os.Handler
import android.os.HandlerThread
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Lightweight EGL14 + GLES20 surface blitter targeting a `MediaCodec.createInputSurface()`.
 *
 * Supports TWO input paths:
 * 1. **Zero-copy GPU external texture (`ExternalSurfaceInput`)**: creates an
 *    `GL_TEXTURE_EXTERNAL_OES` + `SurfaceTexture` + `Surface` that producers like Android 10+
 *    `HardwareRenderer` (AGSL shaders) or `VirtualDisplay` (WebView) render into directly on the
 *    GPU, completely avoiding `ImageReader` → CPU `Bitmap` → `GLUtils.texSubImage2D` round-trips.
 * 2. **Bitmap upload (`drawBitmap`)**: uploads a software/CPU `Bitmap` into a 2D texture for
 *    fallback software rendering paths.
 *
 * Sets exact CFR presentation timestamps via [EGLExt.eglPresentationTimeANDROID] so MediaCodec
 * receives nanosecond-accurate PTS independent of wall-clock frame rendering time.
 */
internal class EglSurfaceBlitter(
    inputSurface: Surface,
    private val width: Int,
    private val height: Int,
) {
    /**
     * Producer-facing GPU input surface backed by `GL_TEXTURE_EXTERNAL_OES` + `SurfaceTexture`.
     * Always release via [release] (also auto-released by [EglSurfaceBlitter.release]).
     */
    internal class ExternalSurfaceInput(
        val textureId: Int,
        val surfaceTexture: SurfaceTexture,
        val surface: Surface,
        private val callbackThread: HandlerThread,
    ) {
        private val frameSeq = AtomicLong(0L)
        private val frameWaitLatch = AtomicReference<CountDownLatch?>(null)
        @Volatile private var released = false

        init {
            surfaceTexture.setOnFrameAvailableListener({
                frameSeq.incrementAndGet()
                frameWaitLatch.getAndSet(null)?.countDown()
            }, Handler(callbackThread.looper))
        }

        fun currentSequence(): Long = frameSeq.get()

        /** Arms a one-shot waiter before triggering the GPU producer so no frame wakeup is missed. */
        fun armWaiter(): Pair<Long, CountDownLatch> {
            val seq = frameSeq.get()
            val latch = CountDownLatch(1)
            frameWaitLatch.set(latch)
            return seq to latch
        }

        /**
         * Arms a fresh one-shot waiter for a retry without advancing the baseline sequence,
         * preventing retries from sleeping blindly on a latch that was detached by a prior timeout.
         */
        fun armRetryWaiter(): CountDownLatch {
            val latch = CountDownLatch(1)
            frameWaitLatch.set(latch)
            return latch
        }

        /** Detaches an armed waiter when a static frame skips waiting for onFrameAvailable. */
        fun disarmWaiter(latch: CountDownLatch) {
            frameWaitLatch.compareAndSet(latch, null)
        }

        fun awaitFrame(prevSeq: Long, latch: CountDownLatch, timeoutMs: Long): Boolean {
            if (frameSeq.get() > prevSeq) {
                frameWaitLatch.compareAndSet(latch, null)
                return true
            }
            return try {
                latch.await(timeoutMs, TimeUnit.MILLISECONDS) || frameSeq.get() > prevSeq
            } finally {
                frameWaitLatch.compareAndSet(latch, null)
            }
        }

        fun release() {
            if (released) return
            released = true
            frameWaitLatch.getAndSet(null)?.countDown()
            runCatching { surfaceTexture.setOnFrameAvailableListener(null) }
            runCatching { surface.release() }
            runCatching { surfaceTexture.release() }
            runCatching { callbackThread.quitSafely() }
        }
    }

    private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
    private var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var program2dId: Int = 0
    private var tex2dLoc: Int = -1
    private var pos2dLoc: Int = -1
    private var uv2dLoc: Int = -1
    private var texture2dId: Int = 0
    private var programOesId: Int = 0
    private var oesTexLoc: Int = -1
    private var oesMatLoc: Int = -1
    private var oesPosLoc: Int = -1
    private var oesUvLoc: Int = -1
    private var tex2dWidth: Int = 0
    private var tex2dHeight: Int = 0
    private val quadBuffer: FloatBuffer
    private val oesQuadBuffer: FloatBuffer
    private val stMatrix = FloatArray(16)
    private val externalInputs = ArrayList<ExternalSurfaceInput>()
    private var released: Boolean = false

    init {
        quadBuffer = ByteBuffer.allocateDirect(QUAD_VERTICES_2D.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_VERTICES_2D)
                position(0)
            }
        oesQuadBuffer = ByteBuffer.allocateDirect(QUAD_VERTICES_OES.size * 4)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()
            .apply {
                put(QUAD_VERTICES_OES)
                position(0)
            }

        try {
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            check(eglDisplay != EGL14.EGL_NO_DISPLAY) { "eglGetDisplay failed" }

            val versions = IntArray(2)
            check(EGL14.eglInitialize(eglDisplay, versions, 0, versions, 1)) { "eglInitialize failed" }

            val configAttribs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8,
                EGL14.EGL_GREEN_SIZE, 8,
                EGL14.EGL_BLUE_SIZE, 8,
                EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL_RECORDABLE_ANDROID, 1,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val numConfigs = IntArray(1)
            check(EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) && numConfigs[0] > 0) {
                "eglChooseConfig failed"
            }
            val config = requireNotNull(configs[0])

            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, config, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            check(eglContext != EGL14.EGL_NO_CONTEXT) { "eglCreateContext failed" }

            val surfAttribs = intArrayOf(EGL14.EGL_NONE)
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, config, inputSurface, surfAttribs, 0)
            check(eglSurface != EGL14.EGL_NO_SURFACE) { "eglCreateWindowSurface failed" }

            makeCurrent()

            program2dId = buildProgram(VERTEX_SHADER_2D, FRAGMENT_SHADER_2D)
            tex2dLoc = GLES20.glGetUniformLocation(program2dId, "uTexture")
            pos2dLoc = GLES20.glGetAttribLocation(program2dId, "aPosition")
            uv2dLoc = GLES20.glGetAttribLocation(program2dId, "aTexCoord")
            val textures = IntArray(1)
            GLES20.glGenTextures(1, textures, 0)
            texture2dId = textures[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture2dId)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        } catch (error: Throwable) {
            release()
            throw error
        }
    }

    private fun makeCurrent() {
        check(EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
            "eglMakeCurrent failed (err=0x${EGL14.eglGetError().toString(16)})"
        }
    }

    /**
     * Creates a GPU zero-copy external texture input surface backed by `GL_TEXTURE_EXTERNAL_OES`.
     * Producers (`HardwareRenderer`, `VirtualDisplay`) draw directly into `input.surface`.
     */
    fun createExternalInputSurface(inputWidth: Int = width, inputHeight: Int = height): ExternalSurfaceInput {
        check(!released) { "EglSurfaceBlitter already released" }
        makeCurrent()
        if (programOesId == 0) {
            programOesId = buildProgram(VERTEX_SHADER_OES, FRAGMENT_SHADER_OES)
            oesTexLoc = GLES20.glGetUniformLocation(programOesId, "uTexture")
            oesMatLoc = GLES20.glGetUniformLocation(programOesId, "uTexMatrix")
            oesPosLoc = GLES20.glGetAttribLocation(programOesId, "aPosition")
            oesUvLoc = GLES20.glGetAttribLocation(programOesId, "aTexCoord")
        }
        val textures = IntArray(1)
        GLES20.glGenTextures(1, textures, 0)
        val oesTexId = textures[0]
        check(oesTexId != 0) { "glGenTextures for OES surface failed" }
        var st: SurfaceTexture? = null
        var surface: Surface? = null
        var thread: HandlerThread? = null
        return try {
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, oesTexId)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

            st = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(inputWidth, inputHeight)
            }
            surface = Surface(st)
            thread = HandlerThread("pi-egl-oes-${System.nanoTime()}").apply { start() }
            val input = ExternalSurfaceInput(oesTexId, st, surface, thread)
            externalInputs.add(input)
            input
        } catch (err: Throwable) {
            runCatching { surface?.release() }
            runCatching { st?.release() }
            runCatching { thread?.quitSafely() }
            runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
            throw err
        }
    }

    /**
     * Latches the latest GPU texture from [input] (`updateTexImage`), applies the SurfaceTexture
     * transform matrix, and presents directly to the MediaCodec input surface with zero CPU copy.
     */
    fun drawExternalTexture(input: ExternalSurfaceInput, presentationTimeUs: Long) {
        check(!released) { "EglSurfaceBlitter already released" }
        makeCurrent()
        input.surfaceTexture.updateTexImage()
        input.surfaceTexture.getTransformMatrix(stMatrix)

        GLES20.glViewport(0, 0, width, height)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

        GLES20.glUseProgram(programOesId)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, input.textureId)

        GLES20.glUniform1i(oesTexLoc, 0)
        GLES20.glUniformMatrix4fv(oesMatLoc, 1, false, stMatrix, 0)

        oesQuadBuffer.position(0)
        GLES20.glEnableVertexAttribArray(oesPosLoc)
        GLES20.glVertexAttribPointer(oesPosLoc, 2, GLES20.GL_FLOAT, false, 16, oesQuadBuffer)

        oesQuadBuffer.position(2)
        GLES20.glEnableVertexAttribArray(oesUvLoc)
        GLES20.glVertexAttribPointer(oesUvLoc, 2, GLES20.GL_FLOAT, false, 16, oesQuadBuffer)

        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

        GLES20.glDisableVertexAttribArray(oesPosLoc)
        GLES20.glDisableVertexAttribArray(oesUvLoc)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)

        EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeUs * 1000L)
        check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
            "eglSwapBuffers failed (err=0x${EGL14.eglGetError().toString(16)})"
        }
    }

    fun drawBitmap(bitmap: Bitmap, presentationTimeUs: Long) {
        check(!released) { "EglSurfaceBlitter already released" }
        makeCurrent()
        // GLUtils.texImage2D / texSubImage2D cannot upload Bitmap.Config.HARDWARE directly.
        val uploadBitmap = if (
            android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
            bitmap.config == Bitmap.Config.HARDWARE
        ) {
            bitmap.copy(Bitmap.Config.ARGB_8888, false)
                ?: error("Failed to convert HARDWARE bitmap for EGL upload")
        } else {
            bitmap
        }
        try {
            GLES20.glViewport(0, 0, width, height)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)

            GLES20.glUseProgram(program2dId)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texture2dId)

            if (tex2dWidth != uploadBitmap.width || tex2dHeight != uploadBitmap.height) {
                GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, uploadBitmap, 0)
                tex2dWidth = uploadBitmap.width
                tex2dHeight = uploadBitmap.height
            } else {
                GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, uploadBitmap)
            }

            GLES20.glUniform1i(tex2dLoc, 0)

            quadBuffer.position(0)
            GLES20.glEnableVertexAttribArray(pos2dLoc)
            GLES20.glVertexAttribPointer(pos2dLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)

            quadBuffer.position(2)
            GLES20.glEnableVertexAttribArray(uv2dLoc)
            GLES20.glVertexAttribPointer(uv2dLoc, 2, GLES20.GL_FLOAT, false, 16, quadBuffer)

            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)

            GLES20.glDisableVertexAttribArray(pos2dLoc)
            GLES20.glDisableVertexAttribArray(uv2dLoc)

            EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, presentationTimeUs * 1000L)
            check(EGL14.eglSwapBuffers(eglDisplay, eglSurface)) {
                "eglSwapBuffers failed (err=0x${EGL14.eglGetError().toString(16)})"
            }
        } finally {
            if (uploadBitmap !== bitmap) {
                uploadBitmap.recycle()
            }
        }
    }

    fun release() {
        if (released) return
        released = true
        for (input in externalInputs) {
            runCatching { input.release() }
        }
        if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
            val madeCurrent = eglSurface != EGL14.EGL_NO_SURFACE &&
                eglContext != EGL14.EGL_NO_CONTEXT &&
                runCatching { EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext) }.getOrDefault(false)
            if (madeCurrent) {
                for (input in externalInputs) {
                    if (input.textureId != 0) {
                        runCatching { GLES20.glDeleteTextures(1, intArrayOf(input.textureId), 0) }
                    }
                }
                if (texture2dId != 0) {
                    GLES20.glDeleteTextures(1, intArrayOf(texture2dId), 0)
                    texture2dId = 0
                }
                if (program2dId != 0) {
                    GLES20.glDeleteProgram(program2dId)
                    program2dId = 0
                }
                if (programOesId != 0) {
                    GLES20.glDeleteProgram(programOesId)
                    programOesId = 0
                }
            }
            runCatching {
                EGL14.eglMakeCurrent(
                    eglDisplay,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_SURFACE,
                    EGL14.EGL_NO_CONTEXT,
                )
            }
            if (eglSurface != EGL14.EGL_NO_SURFACE) {
                runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                eglSurface = EGL14.EGL_NO_SURFACE
            }
            if (eglContext != EGL14.EGL_NO_CONTEXT) {
                runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                eglContext = EGL14.EGL_NO_CONTEXT
            }
            // Never call eglTerminate() on EGL_DEFAULT_DISPLAY: it is process-shared with
            // Compose RenderThread, WebView, and Media3.
            eglDisplay = EGL14.EGL_NO_DISPLAY
        }
        externalInputs.clear()
    }

    private fun buildProgram(vertexSrc: String, fragmentSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentSrc)
        val program = GLES20.glCreateProgram()
        GLES20.glAttachShader(program, vs)
        GLES20.glAttachShader(program, fs)
        GLES20.glLinkProgram(program)
        val status = IntArray(1)
        GLES20.glGetProgramiv(program, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(program)
            GLES20.glDeleteProgram(program)
            error("EGL blitter link failed: $log")
        }
        return program
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            error("EGL blitter shader compile failed: $log")
        }
        return shader
    }

    companion object {
        private const val EGL_RECORDABLE_ANDROID = 0x3142

        // Interleaved (x, y, u, v): flips V so top-left Android Bitmap maps upright onto GL surface.
        private val QUAD_VERTICES_2D = floatArrayOf(
            -1f, -1f, 0f, 1f,
            1f, -1f, 1f, 1f,
            -1f, 1f, 0f, 0f,
            1f, 1f, 1f, 0f,
        )

        // Standard GL UV (0,0 bottom-left .. 1,1 top-right) transformed by SurfaceTexture.getTransformMatrix().
        private val QUAD_VERTICES_OES = floatArrayOf(
            -1f, -1f, 0f, 0f,
            1f, -1f, 1f, 0f,
            -1f, 1f, 0f, 1f,
            1f, 1f, 1f, 1f,
        )

        private const val VERTEX_SHADER_2D = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = aTexCoord;
            }
        """

        private const val FRAGMENT_SHADER_2D = """
            precision mediump float;
            uniform sampler2D uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """

        private const val VERTEX_SHADER_OES = """
            attribute vec2 aPosition;
            attribute vec2 aTexCoord;
            uniform mat4 uTexMatrix;
            varying vec2 vTexCoord;
            void main() {
                gl_Position = vec4(aPosition, 0.0, 1.0);
                vTexCoord = (uTexMatrix * vec4(aTexCoord, 0.0, 1.0)).xy;
            }
        """

        private const val FRAGMENT_SHADER_OES = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            uniform samplerExternalOES uTexture;
            varying vec2 vTexCoord;
            void main() {
                gl_FragColor = texture2D(uTexture, vTexCoord);
            }
        """
    }
}
