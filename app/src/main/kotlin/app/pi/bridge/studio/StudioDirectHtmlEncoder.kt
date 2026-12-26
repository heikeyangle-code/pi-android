package app.pi.bridge.studio

import android.content.Context
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.Matrix
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.Process
import android.view.Surface
import android.view.View
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import app.pi.PiActivityTracker
import app.pi.bridge.MediaPathResolver
import app.pi.bridge.WebViewLocalMediaResponder
import app.pi.bridge.media.PiMuxerFactory
import app.pi.ui.render.rich.svg.PiWebViewBootstrap
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Single-Encoder 1-Pass Direct Hardware HTML Video Encoder:
 * `WebView (2x2 Tile Atlas + Cross-Process Zero-Copy Surface Pool) -> OES -> EGL14 -> MediaCodec -> MediaMuxer`.
 *
 * Key architectural advantages over both Media3 dummy-PNG compositing and MP4-chunk splicing:
 * 1. **Zero Media3 Overhead**: Draws OES textures straight into the hardware `MediaCodec` input
 *    `Surface` via EGL14 — no 16x16 PNG decode, no `DefaultVideoFrameProcessor` FBO pass, no
 *    MainLooper contention.
 * 2. **Static 1000fps Fast Path**: For static pure-HTML compositions (`staticSingleFrame = true`),
 *    renders frame 0 once and blasts `glDrawArrays + eglSwapBuffers` directly into `MediaCodec`
 *    (with optional hardware `uAlpha` fade-in/out).
 * 3. **2x2 Tile Atlas (Up to 4 Frames / VSync)**: Breaks the Android `VirtualDisplay` VSync
 *    ceiling inside every process via same-origin `<iframe>` grids driven over `WebMessagePort`.
 * 4. **Cross-Process Zero-Copy `Surface` Pool**: Spins up 1–2 background render-only WebView
 *    processes (`:studio_worker_1`, `:studio_worker_2`) feeding GPU `SurfaceTexture` BufferQueues
 *    into the SINGLE hardware encoder — zero MP4 splicing, zero seam black frames, zero VPU
 *    multi-instance limits, with depth-1 async prefetch on the local renderer.
 */
internal object StudioDirectHtmlEncoder {

    private const val EGL_RECORDABLE_ANDROID = 0x3142

    private const val DIRECT_VERT_SHADER = """
#version 100
attribute vec2 aPos;
varying vec2 vUv;
void main() {
    gl_Position = vec4(aPos, 0.0, 1.0);
    vUv = aPos * 0.5 + 0.5;
}
"""

    private const val DIRECT_FRAG_SHADER = """
#version 100
#extension GL_OES_EGL_image_external : require
#ifdef GL_FRAGMENT_PRECISION_HIGH
precision highp float;
#else
precision mediump float;
#endif
uniform samplerExternalOES uTex;
uniform mat4 uTexMatrix;
uniform vec4 uTileBounds;
uniform float uAlpha;
uniform vec3 uBgColor;
varying vec2 vUv;
void main() {
    vec2 tileUv = mix(uTileBounds.xy, uTileBounds.zw, vUv);
    vec2 uv = (uTexMatrix * vec4(tileUv, 0.0, 1.0)).xy;
    vec4 c = texture2D(uTex, clamp(uv, 0.0, 1.0));
    vec3 rgb = mix(uBgColor, c.rgb, uAlpha);
    gl_FragColor = vec4(rgb, 1.0);
}
"""

    private val QUAD_COORDS = floatArrayOf(
        -1f, -1f,
        1f, -1f,
        -1f, 1f,
        1f, 1f,
    )

    private val FULL_UV_BOUNDS = floatArrayOf(0f, 0f, 1f, 1f)

    internal class DirectEncodeUnsupportedException(
        message: String,
        cause: Throwable? = null,
    ) : RuntimeException(message, cause)

    internal data class EncodeParams(
        val html: String,
        val baseDir: File?,
        val authoredWidth: Int,
        val authoredHeight: Int,
        val width: Int,
        val height: Int,
        val fps: Int,
        val durationMs: Long,
        val videoMime: String,
        val bitrateBps: Int,
        val iFrameIntervalSec: Float = 2.0f,
        val maxBFrames: Int? = null,
        val bgColorArgb: Int = Color.BLACK,
        val staticSingleFrame: Boolean = false,
        val staticFadeInMs: Long = 0L,
        val staticFadeOutMs: Long = 0L,
        val maxRemoteWorkers: Int = 0,
        val outputFile: File,
        val directAudioFile: File? = null,
        val directAudioMaxUs: Long = Long.MAX_VALUE,
        val requestCwd: String? = null,
        val isCancelled: () -> Boolean = { false },
        val onProgress: ((renderedFrames: Int, totalFrames: Int) -> Unit)? = null,
    )

    internal data class EncodeResult(
        val outputFile: File,
        val renderedFrames: Int,
        val skippedRepaintFrames: Int,
        val workersUsed: Int,
        val atlasBatchSize: Int,
        val elapsedMs: Long,
    )

    private class LocalInFlightBatch(
        val startFrame: Int,
        val frameCount: Int,
        @Volatile var baselineSeq: Long,
        val forceRepaint: Boolean,
        val latch: CountDownLatch = CountDownLatch(1),
        @Volatile var unchanged: Boolean = false,
        @Volatile var errorMessage: String? = null,
    )

    private class LocalRenderLane(
        val laneIndex: Int,
        val oesTexId: Int,
        val surfaceTexture: SurfaceTexture,
        val vdSurface: Surface,
    ) {
        val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }
        val oesSync = StudioGpuEffects.OesFrameSync()
        val seekBridge = StudioGpuEffects.WebMessageSeekBridge()
        val webViewRef = AtomicReference<WebView?>(null)
        val virtualDisplayRef = AtomicReference<VirtualDisplay?>(null)
        val presentationRef = AtomicReference<android.app.Presentation?>(null)
        val readyLatch = CountDownLatch(1)
        val readySignaled = AtomicBoolean(false)
        val initError = AtomicReference<Throwable?>(null)
        val visualStateSeq = AtomicLong(0L)
        var hasRendered: Boolean = false
        var inFlight: LocalInFlightBatch? = null

        fun signalReady() {
            if (readySignaled.compareAndSet(false, true)) {
                readyLatch.countDown()
            }
        }
    }

    /**
     * Pure-JVM eligibility gate for the 1-pass direct HTML hardware encoder.
     * Covers BOTH dynamic Tier 2 AND static Tier 1 pure opaque HTML compositions.
     */
    internal fun isEligibleForDirectEncode(
        ir: StudioTimelineIr.TimelineIr,
        container: PiMuxerFactory.OutputContainer,
    ): Boolean {
        if (!ir.hasHtmlGraphics || ir.assembledHtml.isNullOrBlank()) return false
        if (ir.videoClips.isNotEmpty()) return false
        if (ir.videoEffects.isNotEmpty()) return false
        if (container.isAudioOnly) return false
        if (container != PiMuxerFactory.OutputContainer.MP4 && container != PiMuxerFactory.OutputContainer.FMP4) return false
        if (!ir.resumeFromPath.isNullOrBlank()) return false
        if (ir.targetSizeMb != null) return false
        if (ir.durationMs <= 0L || ir.fps !in 1..240) return false
        if (ir.width !in 64..4096 || ir.height !in 64..4096) return false
        return true
    }

    /**
     * Pure-JVM check: returns true when a single audio track has zero audio DSP/gain/fade/trim-in/
     * loop/offset requirements and can therefore be losslessly interleaved straight into the 1-pass
     * direct [MediaMuxer] (0s audio re-encode, 0 extra temp files, zero generation loss) if the
     * source container already holds an AAC track.
     */
    internal fun canDirectTransmuxSingleAudioTrack(ir: StudioTimelineIr.TimelineIr): Boolean {
        if (ir.audioTracks.size != 1 || ir.audioEffects.isNotEmpty()) return false
        val track = ir.audioTracks[0]
        if (track.loop || track.timelineStartMs != 0L || track.inMs != 0L) return false
        if (abs(track.volume - 1.0f) > 0.005f) return false
        if (track.fadeInMs > 0L || track.fadeOutMs > 0L || track.audioEffects.isNotEmpty()) return false
        return true
    }

    internal fun probeDirectMuxAacFile(file: File): Boolean {
        if (!file.isFile || file.length() <= 0L) return false
        val ext = MediaExtractor()
        return try {
            ext.setDataSource(file.absolutePath)
            for (i in 0 until ext.trackCount) {
                val fmt = ext.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) && fmt.containsKey("csd-0")) {
                    return true
                }
            }
            false
        } catch (_: Throwable) {
            false
        } finally {
            runCatching { ext.release() }
        }
    }

    internal fun computeTotalFrames(durationMs: Long, fps: Int): Int {
        val safeFps = fps.coerceAtLeast(1).toLong()
        return ((durationMs.coerceAtLeast(1L) * safeFps + 999L) / 1000L).toInt().coerceAtLeast(1)
    }

    internal fun frameTimestampUs(frameIndex: Int, fps: Int): Long {
        val safeFps = fps.coerceAtLeast(1).toLong()
        return (frameIndex.toLong().coerceAtLeast(0L) * 1_000_000L) / safeFps
    }

    /**
     * Pure-JVM AAC direct-mux timestamp normalizer:
     * FFmpeg/Apple `.m4a` files routinely carry an MP4 edit-list priming delay causing Android's
     * `MediaExtractor.getSampleTime()` to return negative timestamps (e.g. `-21333us`) on sample 0.
     * Subtracting `audioPtsBaseUs` (first negative sample's PTS, or 0) preserves exact A/V sync
     * and guarantees monotonic `>= 0` muxer timestamps without mistaking priming packets for EOF.
     */
    internal fun normalizeDirectAudioSamplePtsUs(
        rawSampleTimeUs: Long,
        audioPtsBaseUs: Long,
        lastOutputPtsUs: Long,
    ): Long {
        val shifted = (rawSampleTimeUs - audioPtsBaseUs).coerceAtLeast(0L)
        return if (shifted <= lastOutputPtsUs) lastOutputPtsUs + 1L else shifted
    }

    internal fun frameTimestampMs(frameIndex: Int, fps: Int): Long {
        val safeFps = fps.coerceAtLeast(1).toLong()
        return (frameIndex.toLong().coerceAtLeast(0L) * 1000L + safeFps / 2L) / safeFps
    }

    fun encodeDirect(context: Context, params: EncodeParams): EncodeResult {
        val appContext = context.applicationContext
        val startWallMs = System.currentTimeMillis()
        val totalFrames = computeTotalFrames(params.durationMs, params.fps)
        val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }
            .getOrDefault(Process.THREAD_PRIORITY_DEFAULT)
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE) }
        val adpf = StudioHardwareOptimizer.beginBoost(appContext, params.fps)

        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var muxer: MediaMuxer? = null
        var drainThread: Thread? = null
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var glProgram = 0
        val localLanes = ArrayList<LocalRenderLane>(2)
        var oesCallbackThread: HandlerThread? = null
        var surfacePool: StudioHtmlSurfacePool? = null

        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val released = AtomicBoolean(false)
        val renderProcessDead = AtomicBoolean(false)
        val drainError = AtomicReference<Throwable?>(null)
        val muxerStarted = AtomicBoolean(false)

        fun postMainDelayed(delayMs: Long, block: () -> Unit) {
            if (released.get()) return
            val msg = Message.obtain(mainHandler) {
                if (!released.get()) block()
            }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        fun disposeLaneOnMain(lane: LocalRenderLane) {
            lane.oesSync.wakeAll()
            lane.seekBridge.close()
            lane.presentationRef.getAndSet(null)?.let { runCatching { it.dismiss() } }
            lane.webViewRef.getAndSet(null)?.let { wv ->
                runCatching {
                    wv.stopLoading()
                    wv.loadUrl("about:blank")
                    wv.destroy()
                }
            }
            lane.virtualDisplayRef.getAndSet(null)?.let { runCatching { it.release() } }
        }

        fun releaseWebViewSync() {
            if (!released.compareAndSet(false, true)) return
            mainHandler.removeCallbacksAndMessages(callbackToken)
            for (lane in localLanes) {
                lane.oesSync.wakeAll()
                lane.seekBridge.close()
            }
            val latch = CountDownLatch(1)
            val cleanup = Runnable {
                try {
                    for (lane in localLanes) {
                        disposeLaneOnMain(lane)
                    }
                } finally {
                    latch.countDown()
                }
            }
            if (Looper.myLooper() == Looper.getMainLooper()) {
                cleanup.run()
            } else {
                mainHandler.post(cleanup)
                latch.await(2500L, TimeUnit.MILLISECONDS)
            }
        }

        try {
            params.outputFile.parentFile?.mkdirs()
            if (params.outputFile.exists()) params.outputFile.delete()

            val capturedCwd = params.requestCwd ?: MediaPathResolver.currentRequestCwd()
            val strippedHtml = StudioTimelineIr.stripManagedMediaSrcForOverlay(
                html = params.html,
                stripVideo = false,
                stripAudio = true,
            )
            val memSnap = StudioHardwareOptimizer.queryMemorySnapshot(appContext)
            val atlasLayout = StudioTileAtlas.selectAtlasLayout(
                tileW = params.width,
                tileH = params.height,
                html = strippedHtml,
                totalFrames = totalFrames,
                staticSingleFrame = params.staticSingleFrame,
                transparentBackground = false,
                maxTiles = 9,
                availableRamBytes = memSnap.effectiveAvailableBytes(),
            )
            val externalized = StudioGpuEffects.externalizeInlineBase64Images(strippedHtml)
            val preparedTileHtml = StudioGpuEffects.injectDeterministicClockShim(
                html = externalized.html,
                authoredW = params.authoredWidth,
                authoredH = params.authoredHeight,
                renderW = atlasLayout.tileW,
                renderH = atlasLayout.tileH,
                transparentBg = false,
                disableWillChange = false,
                reportDirtyBand = false,
            )
            val targetRefreshHz = StudioHardwareOptimizer.queryMaxDisplayRefreshRate(appContext)

            // 1. Configure and start the single hardware MediaCodec Surface encoder
            codec = createAndConfigureEncoder(params)
            inputSurface = codec.createInputSurface()
            codec.start()

            // 2. Start dedicated high-priority MediaCodec output drain -> MediaMuxer thread
            //    (with optional 1-pass zero-reencode interleaved AAC audio transmuxing!)
            var directAudioExtractor: MediaExtractor? = null
            var directAudioFormat: MediaFormat? = null
            val directAudioSrc = params.directAudioFile
            if (directAudioSrc != null && directAudioSrc.isFile && directAudioSrc.length() > 0L) {
                val ext = MediaExtractor()
                try {
                    ext.setDataSource(directAudioSrc.absolutePath)
                    for (ti in 0 until ext.trackCount) {
                        val fmt = ext.getTrackFormat(ti)
                        val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                        if (mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) && fmt.containsKey("csd-0")) {
                            ext.selectTrack(ti)
                            directAudioExtractor = ext
                            directAudioFormat = fmt
                            break
                        }
                    }
                } catch (_: Throwable) {
                    // Fall back safely if probe failed unexpectedly
                }
                if (directAudioExtractor == null) {
                    runCatching { ext.release() }
                }
            }
            muxer = MediaMuxer(params.outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val activeCodec = codec
            val activeMuxer = muxer
            val activeAudioExt = directAudioExtractor
            val activeAudioFmt = directAudioFormat
            val maxAudioPtsUs = params.directAudioMaxUs.coerceAtLeast(1_000L)
            drainThread = Thread(
                {
                    runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
                    val bufInfo = MediaCodec.BufferInfo()
                    val audioBufInfo = MediaCodec.BufferInfo()
                    val audioBuf = if (activeAudioExt != null) ByteBuffer.allocateDirect(256 * 1024) else null
                    var videoTrackIdx = -1
                    var audioTrackIdx = -1
                    var lastPtsUs = -1L
                    var lastAudioPtsUs = -1L
                    var seenFirstAudioSample = false
                    var audioPtsBaseUs = 0L
                    var audioDone = activeAudioExt == null

                    fun pumpAudioUpTo(limitPtsUs: Long) {
                        val ext = activeAudioExt ?: return
                        val buf = audioBuf ?: return
                        if (audioDone || audioTrackIdx < 0 || !muxerStarted.get()) return
                        while (!audioDone) {
                            if (ext.sampleTrackIndex < 0) {
                                audioDone = true
                                break
                            }
                            val rawSampleTimeUs = ext.sampleTime
                            if (!seenFirstAudioSample) {
                                seenFirstAudioSample = true
                                audioPtsBaseUs = if (rawSampleTimeUs < 0L) rawSampleTimeUs else 0L
                            }
                            val normPtsUs = (rawSampleTimeUs - audioPtsBaseUs).coerceAtLeast(0L)
                            if (normPtsUs > maxAudioPtsUs) {
                                audioDone = true
                                break
                            }
                            if (normPtsUs > limitPtsUs) break
                            buf.clear()
                            val n = ext.readSampleData(buf, 0)
                            if (n < 0) {
                                audioDone = true
                                break
                            }
                            if (n > 0) {
                                val monoPts = normalizeDirectAudioSamplePtsUs(
                                    rawSampleTimeUs = rawSampleTimeUs,
                                    audioPtsBaseUs = audioPtsBaseUs,
                                    lastOutputPtsUs = lastAudioPtsUs,
                                )
                                lastAudioPtsUs = monoPts
                                val rawFlags = ext.sampleFlags
                                var muxFlags = 0
                                if ((rawFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                                    muxFlags = muxFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                                }
                                audioBufInfo.set(0, n, monoPts, muxFlags)
                                buf.position(0)
                                buf.limit(n)
                                activeMuxer.writeSampleData(audioTrackIdx, buf, audioBufInfo)
                            }
                            if (!ext.advance()) {
                                audioDone = true
                                break
                            }
                        }
                    }

                    try {
                        while (true) {
                            val outIdx = activeCodec.dequeueOutputBuffer(bufInfo, 10_000L)
                            when {
                                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                                    if (params.isCancelled()) break
                                }
                                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                    if (muxerStarted.get()) {
                                        throw IllegalStateException("MediaCodec output format changed twice")
                                    }
                                    videoTrackIdx = activeMuxer.addTrack(activeCodec.outputFormat)
                                    if (activeAudioFmt != null) {
                                        audioTrackIdx = activeMuxer.addTrack(activeAudioFmt)
                                    }
                                    activeMuxer.start()
                                    muxerStarted.set(true)
                                }
                                outIdx >= 0 -> {
                                    val encodedBuf = activeCodec.getOutputBuffer(outIdx)
                                    val isConfig = (bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                                    val isEos = (bufInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0
                                    if (!isConfig && bufInfo.size > 0 && encodedBuf != null && muxerStarted.get() && videoTrackIdx >= 0) {
                                        encodedBuf.position(bufInfo.offset)
                                        encodedBuf.limit(bufInfo.offset + bufInfo.size)
                                        if (bufInfo.presentationTimeUs <= lastPtsUs) {
                                            bufInfo.presentationTimeUs = lastPtsUs + 1L
                                        }
                                        lastPtsUs = bufInfo.presentationTimeUs
                                        activeMuxer.writeSampleData(videoTrackIdx, encodedBuf, bufInfo)
                                        pumpAudioUpTo(lastPtsUs)
                                    }
                                    activeCodec.releaseOutputBuffer(outIdx, false)
                                    if (isEos) {
                                        pumpAudioUpTo(maxAudioPtsUs)
                                        break
                                    }
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        drainError.compareAndSet(null, t)
                    } finally {
                        runCatching { activeAudioExt?.release() }
                    }
                },
                "PiStudioDirectDrain",
            ).apply {
                isDaemon = true
                start()
            }

            // 3. Create EGL14 context directly targeting the MediaCodec input Surface
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                throw DirectEncodeUnsupportedException("eglGetDisplay failed")
            }
            val eglVer = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, eglVer, 0, eglVer, 1)) {
                throw DirectEncodeUnsupportedException("eglInitialize failed")
            }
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
            if (!EGL14.eglChooseConfig(eglDisplay, configAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0) {
                throw DirectEncodeUnsupportedException("eglChooseConfig failed")
            }
            val eglConfig = configs[0] ?: throw DirectEncodeUnsupportedException("EGLConfig is null")
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, eglConfig, EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                throw DirectEncodeUnsupportedException("eglCreateContext failed")
            }
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, eglConfig, inputSurface, intArrayOf(EGL14.EGL_NONE), 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                throw DirectEncodeUnsupportedException("eglCreateWindowSurface failed")
            }
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw DirectEncodeUnsupportedException("eglMakeCurrent failed")
            }

            // 4. Compile 1-pass OES quad program (supports Tile Atlas UV bounds + hardware fade alpha)
            glProgram = compileProgram(DIRECT_VERT_SHADER, DIRECT_FRAG_SHADER)
            val aPosLoc = GLES20.glGetAttribLocation(glProgram, "aPos")
            val uTexLoc = GLES20.glGetUniformLocation(glProgram, "uTex")
            val uTexMatLoc = GLES20.glGetUniformLocation(glProgram, "uTexMatrix")
            val uTileBoundsLoc = GLES20.glGetUniformLocation(glProgram, "uTileBounds")
            val uAlphaLoc = GLES20.glGetUniformLocation(glProgram, "uAlpha")
            val uBgColorLoc = GLES20.glGetUniformLocation(glProgram, "uBgColor")
            val quadBuf: FloatBuffer = ByteBuffer.allocateDirect(QUAD_COORDS.size * 4)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
                .apply {
                    put(QUAD_COORDS)
                    position(0)
                }
            val bgR = Color.red(params.bgColorArgb) / 255f
            val bgG = Color.green(params.bgColorArgb) / 255f
            val bgB = Color.blue(params.bgColorArgb) / 255f

            fun drawOesTileToEncoder(
                texId: Int,
                texMatrix: FloatArray,
                tileBounds: FloatArray,
                alpha: Float,
                ptsUs: Long,
            ) {
                GLES20.glViewport(0, 0, params.width, params.height)
                GLES20.glUseProgram(glProgram)
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texId)
                GLES20.glUniform1i(uTexLoc, 0)
                GLES20.glUniformMatrix4fv(uTexMatLoc, 1, false, texMatrix, 0)
                GLES20.glUniform4f(uTileBoundsLoc, tileBounds[0], tileBounds[1], tileBounds[2], tileBounds[3])
                GLES20.glUniform1f(uAlphaLoc, alpha.coerceIn(0f, 1f))
                GLES20.glUniform3f(uBgColorLoc, bgR, bgG, bgB)
                quadBuf.position(0)
                GLES20.glEnableVertexAttribArray(aPosLoc)
                GLES20.glVertexAttribPointer(aPosLoc, 2, GLES20.GL_FLOAT, false, 0, quadBuf)
                GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                GLES20.glDisableVertexAttribArray(aPosLoc)
                GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, 0)
                EGLExt.eglPresentationTimeANDROID(eglDisplay, eglSurface, ptsUs * 1000L)
                EGL14.eglSwapBuffers(eglDisplay, eglSurface)
            }

            // 5. First-Principles Hybrid Cost-Model Execution Plan:
            // - In-process Dual Presentation Ping-Pong (0ms boot, shared MemoryCache) runs on ALL
            //   eligible dynamic clips (>=8 batches) for instant VSync/EGL pipeline hiding.
            // - Cross-process remote workers (~2s boot, true multi-core V8/Blink/Skia) ONLY spawn
            //   when estimated single-process render time beats cold-boot break-even (>=6.5s / >=13s)
            //   and RAM/CPU/thermal headroom safely sustain them — and they work CONCURRENTLY with
            //   in-process local lanes on a unified work-stealing PeerFrameScheduler!
            val liveActivity = PiActivityTracker.currentActivity()?.takeIf { !it.isFinishing && !it.isDestroyed }
            val hasLiveActivity = liveActivity != null
            val execPlan = StudioHardwareOptimizer.recommendDirectHtmlPlan(
                width = params.width,
                height = params.height,
                totalFrames = totalFrames,
                atlasBatchSize = atlasLayout.batchSize,
                staticSingleFrame = params.staticSingleFrame,
                html = strippedHtml,
                hasLiveActivity = hasLiveActivity,
                memory = memSnap,
                maxRemoteWorkers = params.maxRemoteWorkers,
            )
            val targetLocalLanes = execPlan.localLanes
            val requestedRemote = execPlan.remoteWorkers
            if (requestedRemote > 0) {
                val remotePreferredLayout = if (StudioTileAtlas.htmlIsHeavyDom(strippedHtml) && atlasLayout.batchSize > 2) {
                    StudioTileAtlas.selectAtlasLayout(
                        tileW = params.width,
                        tileH = params.height,
                        html = strippedHtml,
                        totalFrames = totalFrames,
                        staticSingleFrame = false,
                        transparentBackground = false,
                        maxTiles = 2,
                        availableRamBytes = memSnap.effectiveAvailableBytes(),
                    )
                } else {
                    atlasLayout
                }
                surfacePool = StudioHtmlSurfacePool(
                    appContext = appContext,
                    strippedHtml = strippedHtml,
                    baseDir = params.baseDir,
                    requestCwd = capturedCwd,
                    tileW = params.width,
                    tileH = params.height,
                    authoredW = params.authoredWidth,
                    authoredH = params.authoredHeight,
                    fps = params.fps,
                    totalFrames = totalFrames,
                    bgColorArgb = params.bgColorArgb,
                    maxRemoteWorkers = requestedRemote,
                    preferredLayout = remotePreferredLayout,
                ).apply {
                    seedInitialLocalBatch(min(atlasLayout.batchSize, totalFrames))
                    allocateAndStartOnGlThread()
                }
            }

            // 6. Create local OES SurfaceTexture(s) at atlas dimensions (1:1 tile pixel match)
            oesCallbackThread = HandlerThread("PiStudioDirectOesCb").apply { start() }
            val oesCallbackHandler = Handler(oesCallbackThread.looper)
            for (laneIdx in 0 until targetLocalLanes) {
                val texId = StudioGpuEffects.createOesTextureId(nearestFilter = true)
                val st = SurfaceTexture(texId).apply {
                    setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                }
                val lane = LocalRenderLane(
                    laneIndex = laneIdx,
                    oesTexId = texId,
                    surfaceTexture = st,
                    vdSurface = Surface(st),
                )
                st.setOnFrameAvailableListener({ lane.oesSync.onFrameAvailable() }, oesCallbackHandler)
                localLanes.add(lane)
            }

            // 7. Initialize local VirtualDisplay + Presentation + WebView lane(s) in parallel on Main Looper
            fun waitAssetsReady(lane: LocalRenderLane, targetView: WebView) {
                if (lane.readySignaled.get() || released.get()) return
                lane.seekBridge.attach(targetView, mainHandler)
                postMainDelayed(28_000L) {
                    if (!lane.readySignaled.get() && !released.get()) {
                        lane.initError.compareAndSet(null, IllegalStateException("Direct HTML WebView assets timed out after 28s"))
                        lane.signalReady()
                    }
                }
                targetView.evaluateJavascript(
                    "(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){window.__hfStartupError=String(e&&e.message||e);}})();",
                ) {
                    var tries = 0
                    fun pollOnce() {
                        if (lane.readySignaled.get() || released.get() || renderProcessDead.get()) {
                            lane.signalReady()
                            return
                        }
                        if (tries >= 1200) {
                            lane.initError.compareAndSet(null, IllegalStateException("Direct HTML WebView assets did not settle within 28s"))
                            lane.signalReady()
                            return
                        }
                        tries++
                        targetView.evaluateJavascript(
                            "(function(){if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';})()",
                        ) { res ->
                            val cleaned = res?.trim()?.removeSurrounding("\"").orEmpty()
                            when {
                                cleaned.startsWith("ERR:") -> {
                                    lane.initError.compareAndSet(null, IllegalStateException("Composition startup error: ${cleaned.removePrefix("ERR:")}"))
                                    lane.signalReady()
                                }
                                cleaned == "1" -> lane.signalReady()
                                else -> postMainDelayed(10L) { pollOnce() }
                            }
                        }
                    }
                    postMainDelayed(4L) { pollOnce() }
                }
            }

            PiWebViewBootstrap.ensureWholeDocumentDraw()
            val setupLatch = CountDownLatch(localLanes.size)
            for (lane in localLanes) {
                postMainDelayed(0L) {
                    var deferredLoad = false
                    try {
                        val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                            ?: throw DirectEncodeUnsupportedException("DisplayManager unavailable")
                        val vd = StudioGpuEffects.createRenderVirtualDisplay(
                            dm = dm,
                            name = "PiStudioDirect_L${lane.laneIndex}_${System.nanoTime()}",
                            w = atlasLayout.atlasW,
                            h = atlasLayout.atlasH,
                            surface = lane.vdSurface,
                            requestedRefreshRateHz = targetRefreshHz,
                        ) ?: throw DirectEncodeUnsupportedException("createVirtualDisplay returned null")
                        lane.virtualDisplayRef.set(vd)

                        val curAct = PiActivityTracker.currentActivity()?.takeIf { !it.isFinishing && !it.isDestroyed }
                        val presContext: Context = curAct
                            ?: runCatching { appContext.createDisplayContext(vd.display) }.getOrNull()
                            ?: throw DirectEncodeUnsupportedException("No Activity or DisplayContext for Presentation")
                        val usePrivateType = curAct == null
                        val hwWvHolder = AtomicReference<WebView?>(null)
                        val pres = object : android.app.Presentation(
                            presContext,
                            vd.display,
                            android.R.style.Theme_NoTitleBar_Fullscreen,
                        ) {
                            override fun onCreate(savedInstanceState: android.os.Bundle?) {
                                super.onCreate(savedInstanceState)
                                StudioGpuEffects.configurePresentationWindow(
                                    window = window,
                                    w = atlasLayout.atlasW,
                                    h = atlasLayout.atlasH,
                                    translucent = false,
                                    usePrivatePresentationType = usePrivateType,
                                )
                                val contentWv = hwWvHolder.get() ?: return
                                setContentView(contentWv, android.view.ViewGroup.LayoutParams(atlasLayout.atlasW, atlasLayout.atlasH))
                            }
                        }
                        val wv = WebView(StudioGpuEffects.presentationWebViewContext(pres)).apply {
                            setBackgroundColor(params.bgColorArgb)
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.mediaPlaybackRequiresUserGesture = false
                            settings.allowFileAccess = false
                            settings.allowContentAccess = false
                            settings.useWideViewPort = false
                            settings.loadWithOverviewMode = false
                            settings.cacheMode = WebSettings.LOAD_DEFAULT
                            settings.textZoom = 100
                            settings.offscreenPreRaster = true
                            setLayerType(View.LAYER_TYPE_NONE, null)
                            webViewClient = object : WebViewClient() {
                                override fun shouldInterceptRequest(
                                    view: WebView?,
                                    request: WebResourceRequest?,
                                ): WebResourceResponse? {
                                    val req = request ?: return null
                                    if (atlasLayout.isTiled && req.url?.path == StudioTileAtlas.ATLAS_TILE_PATH) {
                                        return WebResourceResponse(
                                            "text/html",
                                            "UTF-8",
                                            200,
                                            "OK",
                                            mapOf("Cache-Control" to "no-store"),
                                            ByteArrayInputStream(preparedTileHtml.toByteArray(Charsets.UTF_8)),
                                        )
                                    }
                                    StudioGpuEffects.interceptExternalizedAsset(req.url?.toString(), externalized.assets)?.let { return it }
                                    return WebViewLocalMediaResponder.intercept(
                                        appContext,
                                        req,
                                        params.baseDir,
                                        allowLocalMedia = true,
                                        requestCwd = capturedCwd,
                                    )
                                }

                                override fun onRenderProcessGone(
                                    view: WebView?,
                                    detail: RenderProcessGoneDetail?,
                                ): Boolean {
                                    renderProcessDead.set(true)
                                    for (l in localLanes) l.oesSync.wakeAll()
                                    if (view != null && lane.webViewRef.compareAndSet(view, null)) {
                                        runCatching { view.destroy() }
                                    }
                                    lane.initError.compareAndSet(
                                        null,
                                        IllegalStateException("Direct HTML WebView render process exited (didCrash=${detail?.didCrash() == true})"),
                                    )
                                    lane.signalReady()
                                    return true
                                }

                                override fun onPageCommitVisible(view: WebView?, url: String?) {
                                    val tv = view ?: return
                                    postMainDelayed(5000L) { waitAssetsReady(lane, tv) }
                                }

                                override fun onPageFinished(view: WebView?, url: String?) {
                                    val tv = view ?: run {
                                        lane.signalReady()
                                        return
                                    }
                                    waitAssetsReady(lane, tv)
                                }
                            }
                        }
                        hwWvHolder.set(wv)
                        lane.webViewRef.set(wv)
                        lane.presentationRef.set(pres)
                        pres.show()

                        deferredLoad = true
                        StudioGpuEffects.awaitPresentationLayoutThen(
                            wv = wv,
                            targetW = atlasLayout.atlasW,
                            targetH = atlasLayout.atlasH,
                            mainHandler = mainHandler,
                            callbackToken = callbackToken,
                            isDisposed = { released.get() },
                        ) {
                            try {
                                if (atlasLayout.isTiled) {
                                    val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_TILE_PATH}"
                                    val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_HOST_PATH}"
                                    val hostHtml = StudioTileAtlas.buildAtlasHostHtml(atlasLayout, tileUrl, params.bgColorArgb)
                                    wv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                                } else {
                                    val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
                                    wv.loadDataWithBaseURL(baseUrl, preparedTileHtml, "text/html", "UTF-8", null)
                                }
                            } catch (t: Throwable) {
                                lane.initError.compareAndSet(null, t)
                                lane.signalReady()
                            }
                        }
                    } catch (t: Throwable) {
                        lane.initError.compareAndSet(null, DirectEncodeUnsupportedException("Direct HTML setup failed: ${t.message}", t))
                        lane.signalReady()
                    } finally {
                        setupLatch.countDown()
                        if (!deferredLoad && lane.initError.get() != null) lane.signalReady()
                    }
                }
            }
            setupLatch.await(8_000L, TimeUnit.MILLISECONDS)

            // Primary lane 0 is mandatory; optional lane 1 gracefully degrades to 1 lane on any failure.
            val lane0 = localLanes[0]
            if (!lane0.readyLatch.await(30_000L, TimeUnit.MILLISECONDS)) {
                throw IllegalStateException("Direct HTML WebView did not become ready within 30s")
            }
            lane0.initError.get()?.let { throw it }
            if (lane0.webViewRef.get() == null) {
                throw DirectEncodeUnsupportedException("Direct HTML WebView unavailable after ready")
            }

            val activeLanes = ArrayList<LocalRenderLane>(2)
            activeLanes.add(lane0)
            if (localLanes.size > 1) {
                val lane1 = localLanes[1]
                val l1Ready = lane1.readyLatch.await(6_000L, TimeUnit.MILLISECONDS)
                if (l1Ready && lane1.initError.get() == null && lane1.webViewRef.get() != null && !renderProcessDead.get()) {
                    activeLanes.add(lane1)
                } else {
                    postMainDelayed(0L) { disposeLaneOnMain(lane1) }
                }
            }

            // Helper: strict 1-VSync zero-lag, zero-discard hardware commit on the Main Looper.
            // Never calls wv.invalidate() before VisualStateCallback.onComplete() (preventing stale
            // pre-commit frames!), and finishes immediately when Chromium's commit already landed.
            fun commitLaneHw(
                lane: LocalRenderLane,
                baselineSeq: Long,
                onDone: () -> Unit,
            ) {
                val wv = lane.webViewRef.get()
                if (wv == null || released.get() || renderProcessDead.get()) {
                    onDone()
                    return
                }
                StudioGpuEffects.commitWebViewFrameSync(
                    wv = wv,
                    visualStateSeq = lane.visualStateSeq,
                    mainHandler = mainHandler,
                    callbackToken = callbackToken,
                    isDisposed = { released.get() || renderProcessDead.get() },
                    hasNewFrame = { lane.oesSync.currentProducedSeq() > baselineSeq },
                    onFrameSubmitted = onDone,
                )
            }

            // Helper: kick off an async local batch render (single, 2x2, or 3x3 Tile Atlas) on Main Looper
            fun startLaneBatchAsync(
                lane: LocalRenderLane,
                startFrame: Int,
                frameCount: Int,
                forceRepaint: Boolean,
                nudgeBeforeCommit: Boolean = false,
            ): LocalInFlightBatch {
                val batch = LocalInFlightBatch(
                    startFrame = startFrame,
                    frameCount = frameCount,
                    baselineSeq = lane.oesSync.currentProducedSeq(),
                    forceRepaint = forceRepaint,
                )
                val timesMs = DoubleArray(frameCount) { i ->
                    StudioTileAtlas.frameTimeMsExact(startFrame + i, params.fps)
                }
                val onSeekResult: (String?) -> Unit = { rawRes ->
                    val wv = lane.webViewRef.get()
                    if (wv == null || released.get() || renderProcessDead.get()) {
                        batch.errorMessage = "Direct HTML WebView render process exited"
                        batch.latch.countDown()
                    } else if (rawRes != null && rawRes.startsWith("ERR:")) {
                        batch.errorMessage = "Frame render error: ${rawRes.removePrefix("ERR:")}"
                        batch.latch.countDown()
                    } else {
                        val directive = StudioGpuEffects.parseSeekFrameDirective(rawRes, atlasLayout.atlasH)
                        if (directive.statusCode == 0) {
                            batch.errorMessage = "Composition seek error at frame $startFrame"
                            batch.latch.countDown()
                        } else if (directive.statusCode == 3 && !forceRepaint) {
                            batch.unchanged = true
                            batch.latch.countDown()
                        } else {
                            fun finishCommit() {
                                if (nudgeBeforeCommit) {
                                    wv.evaluateJavascript(
                                        "(function(){try{window.__piStudioNudgeCompositor&&window.__piStudioNudgeCompositor();}catch(e){}return '1';})()",
                                    ) {
                                        commitLaneHw(lane, batch.baselineSeq) { batch.latch.countDown() }
                                    }
                                } else {
                                    commitLaneHw(lane, batch.baselineSeq) { batch.latch.countDown() }
                                }
                            }
                            if (directive.statusCode == 2) {
                                var polls = 0
                                fun pollPending() {
                                    if (released.get() || renderProcessDead.get()) {
                                        batch.errorMessage = "Direct HTML WebView render process exited"
                                        batch.latch.countDown()
                                        return
                                    }
                                    if (polls >= 60) {
                                        finishCommit()
                                        return
                                    }
                                    polls++
                                    lane.seekBridge.pollPending(wv) { pRes ->
                                        val cleaned = pRes?.trim()?.removeSurrounding("\"")
                                        if (cleaned == "1") {
                                            finishCommit()
                                        } else {
                                            postMainDelayed(12L) { pollPending() }
                                        }
                                    }
                                }
                                postMainDelayed(8L) { pollPending() }
                            } else {
                                finishCommit()
                            }
                        }
                    }
                }

                postMainDelayed(0L) {
                    val wv = lane.webViewRef.get()
                    if (wv == null || released.get() || renderProcessDead.get()) {
                        batch.errorMessage = "Direct HTML WebView unavailable"
                        batch.latch.countDown()
                        return@postMainDelayed
                    }
                    batch.baselineSeq = lane.oesSync.currentProducedSeq()
                    if (atlasLayout.isTiled) {
                        lane.seekBridge.seekBatch(wv, timesMs, forceRepaint, onSeekResult)
                    } else {
                        lane.seekBridge.seek(wv, timesMs[0], forceRepaint, onSeekResult)
                    }
                }
                return batch
            }

            fun latchLaneOesTexture(lane: LocalRenderLane) {
                if (!lane.oesSync.consumeLatestAll {
                        runCatching {
                            lane.surfaceTexture.updateTexImage()
                            lane.surfaceTexture.getTransformMatrix(lane.stMatrix)
                        }
                    }) {
                    runCatching {
                        lane.surfaceTexture.updateTexImage()
                        lane.surfaceTexture.getTransformMatrix(lane.stMatrix)
                    }
                }
            }

            fun awaitAndLatchLaneBatch(
                lane: LocalRenderLane,
                batch: LocalInFlightBatch,
                firstFrame: Boolean,
                firstFrameBudgetMs: Long = 1200L,
            ) {
                val ok = batch.latch.await(5_000L, TimeUnit.MILLISECONDS)
                if (!ok) {
                    throw IllegalStateException("Direct HTML local batch timed out at frame ${batch.startFrame}")
                }
                batch.errorMessage?.let { throw IllegalStateException(it) }
                if (!batch.unchanged || firstFrame) {
                    if (lane.oesSync.currentProducedSeq() <= batch.baselineSeq) {
                        val budgetMs = if (firstFrame) firstFrameBudgetMs else 180L
                        lane.oesSync.awaitFrameAfter(batch.baselineSeq, budgetMs) {
                            released.get() || renderProcessDead.get() || params.isCancelled()
                        }
                    }
                    latchLaneOesTexture(lane)
                }
            }

            var renderedCount = 0
            var skippedRepaints = 0

            if (params.staticSingleFrame) {
                // 9A. Static 1-Pass Zero-Stall Fast Path: combine seek(0) + 1px compositor damage nudge
                // into a SINGLE commit (waking in ~16ms instead of stalling 250ms + 1200ms!), then blast
                // all N frames straight into MediaCodec at hardware GPU speed (500-1000+ fps)!
                val alreadyProduced = lane0.oesSync.currentProducedSeq() > 0L
                val frame0Batch = startLaneBatchAsync(
                    lane = lane0,
                    startFrame = 0,
                    frameCount = 1,
                    forceRepaint = true,
                    nudgeBeforeCommit = true,
                )
                awaitAndLatchLaneBatch(
                    lane = lane0,
                    batch = frame0Batch,
                    firstFrame = true,
                    firstFrameBudgetMs = if (alreadyProduced) 250L else 600L,
                )
                for (frameIdx in 0 until totalFrames) {
                    if (params.isCancelled()) {
                        throw InterruptedException("Render cancelled")
                    }
                    drainError.get()?.let { throw it }
                    val ptsUs = frameTimestampUs(frameIdx, params.fps)
                    val ptsMs = frameTimestampMs(frameIdx, params.fps)
                    val alpha = StudioGpuEffects.computeStaticFadeAlpha(
                        ptsMs = ptsMs,
                        durationMs = params.durationMs,
                        fadeInMs = params.staticFadeInMs,
                        fadeOutMs = params.staticFadeOutMs,
                    )
                    drawOesTileToEncoder(lane0.oesTexId, lane0.stMatrix, FULL_UV_BOUNDS, alpha, ptsUs)
                    renderedCount++
                    if (frameIdx > 0) skippedRepaints++
                    if (renderedCount == 1 || renderedCount == totalFrames || renderedCount % 16 == 0) {
                        params.onProgress?.invoke(renderedCount, totalFrames)
                    }
                }
            } else {
                // 8. Cold-start warm-up prime on all active dynamic lanes in parallel BEFORE frame 0
                // so Chromium's compositor & VirtualDisplay BufferQueues are 100% live (zero blank first frames).
                val primeBaselines = LongArray(activeLanes.size) { idx ->
                    activeLanes[idx].oesSync.currentProducedSeq()
                }
                val primeLatch = CountDownLatch(activeLanes.size)
                for ((idx, lane) in activeLanes.withIndex()) {
                    postMainDelayed(0L) {
                        val wv = lane.webViewRef.get()
                        if (wv == null || released.get() || renderProcessDead.get()) {
                            primeLatch.countDown()
                            return@postMainDelayed
                        }
                        wv.evaluateJavascript(
                            "(function(){try{window.__piStudioNudgeCompositor&&window.__piStudioNudgeCompositor();}catch(e){}return '1';})()",
                        ) {
                            primeBaselines[idx] = lane.oesSync.currentProducedSeq()
                            commitLaneHw(
                                lane = lane,
                                baselineSeq = primeBaselines[idx],
                            ) {
                                primeLatch.countDown()
                            }
                        }
                    }
                }
                primeLatch.await(1_000L, TimeUnit.MILLISECONDS)
                for (idx in activeLanes.indices) {
                    val lane = activeLanes[idx]
                    lane.oesSync.awaitFrameAfter(primeBaselines[idx], 220L) {
                        released.get() || renderProcessDead.get() || params.isCancelled()
                    }
                    latchLaneOesTexture(lane)
                }

                // 9B. Unified Hybrid Work-Stealing Render Loop:
                // Seamlessly combines 1..2 in-process Ping-Pong local lanes + 0..2 cross-process
                // remote Chromium workers on a single PeerFrameScheduler with a closed-loop live
                // Thermal & Memory Governor (every 2s) so long renders stay fast, cool, and silky!
                var nextSequentialFrame = 0
                fun claimNextLocalRange(): IntRange? {
                    val pool = surfacePool
                    if (pool != null) {
                        return pool.claimNextLocalBatch(atlasLayout.batchSize)
                    }
                    if (nextSequentialFrame >= totalFrames) return null
                    val start = nextSequentialFrame
                    val end = min(totalFrames, start + atlasLayout.batchSize)
                    nextSequentialFrame = end
                    return start until end
                }

                for ((idx, lane) in activeLanes.withIndex()) {
                    val initialRange = if (idx == 0 && surfacePool != null) {
                        val cnt = min(atlasLayout.batchSize, totalFrames)
                        if (cnt > 0) 0 until cnt else null
                    } else {
                        claimNextLocalRange()
                    }
                    if (initialRange != null) {
                        lane.inFlight = startLaneBatchAsync(
                            lane = lane,
                            startFrame = initialRange.first,
                            frameCount = initialRange.last - initialRange.first + 1,
                            forceRepaint = true,
                        )
                    }
                }

                var frameIdx = 0
                var lastGovernorMs = System.currentTimeMillis()
                while (frameIdx < totalFrames) {
                    if (params.isCancelled()) {
                        throw InterruptedException("Render cancelled")
                    }
                    drainError.get()?.let { throw it }
                    if (renderProcessDead.get()) {
                        throw IllegalStateException("Direct HTML WebView render process exited")
                    }

                    // Closed-loop Live Thermal & Memory Governor (checks every 2s, <0.05ms)
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastGovernorMs >= 2_000L) {
                        lastGovernorMs = nowMs
                        val thermal = StudioHardwareOptimizer.queryThermalStatus(appContext)
                        val lowMem = StudioHardwareOptimizer.isLowMemoryNow(appContext)
                        if (surfacePool != null) {
                            val allowedRemote = when {
                                lowMem || thermal >= StudioHardwareOptimizer.THERMAL_SEVERE -> 0
                                thermal >= StudioHardwareOptimizer.THERMAL_MODERATE -> min(1, requestedRemote)
                                else -> requestedRemote
                            }
                            surfacePool.setMaxActiveWorkers(allowedRemote)
                        }
                        if (thermal >= StudioHardwareOptimizer.THERMAL_CRITICAL) {
                            runCatching { Thread.sleep(2L) }
                        }
                    }

                    // 1. Check if ANY local in-process lane already owns `frameIdx`
                    val readyLocalLane = activeLanes.firstOrNull { it.inFlight?.startFrame == frameIdx }
                    if (readyLocalLane != null) {
                        val batch = readyLocalLane.inFlight!!
                        readyLocalLane.inFlight = null
                        awaitAndLatchLaneBatch(readyLocalLane, batch, firstFrame = !readyLocalLane.hasRendered)
                        if (batch.unchanged && readyLocalLane.hasRendered) {
                            skippedRepaints += batch.frameCount
                        }
                        readyLocalLane.hasRendered = true

                        for (t in 0 until batch.frameCount) {
                            val ptsUs = frameTimestampUs(frameIdx + t, params.fps)
                            val bounds = StudioTileAtlas.computeTileUvBounds(atlasLayout, t)
                            drawOesTileToEncoder(readyLocalLane.oesTexId, readyLocalLane.stMatrix, bounds, 1f, ptsUs)
                            renderedCount++
                        }

                        // Kick off next batch AFTER drawing current OES texture so no race on texture latch!
                        val nextRange = claimNextLocalRange()
                        if (nextRange != null) {
                            readyLocalLane.inFlight = startLaneBatchAsync(
                                lane = readyLocalLane,
                                startFrame = nextRange.first,
                                frameCount = nextRange.last - nextRange.first + 1,
                                forceRepaint = false,
                            )
                        }

                        frameIdx += batch.frameCount
                        params.onProgress?.invoke(renderedCount, totalFrames)
                        continue
                    }

                    // 2. Check if a remote cross-process worker owns `frameIdx`
                    val remoteBatch = surfacePool?.findInFlightBatchStartingAt(frameIdx)
                    if (remoteBatch != null) {
                        val ok = surfacePool.awaitAndLatchRemoteBatch(remoteBatch, params.isCancelled)
                        if (ok) {
                            if (remoteBatch.unchanged) {
                                skippedRepaints += remoteBatch.frameCount
                            }
                            for (t in 0 until remoteBatch.frameCount) {
                                val ptsUs = frameTimestampUs(frameIdx + t, params.fps)
                                val bounds = StudioTileAtlas.computeTileUvBounds(remoteBatch.slot.layout, t)
                                drawOesTileToEncoder(
                                    texId = remoteBatch.slot.oesTexId,
                                    texMatrix = remoteBatch.slot.stMatrix,
                                    tileBounds = bounds,
                                    alpha = 1f,
                                    ptsUs = ptsUs,
                                )
                                renderedCount++
                            }
                            val consumed = remoteBatch.frameCount
                            surfacePool.onRemoteBatchConsumed(remoteBatch)
                            frameIdx += consumed
                            params.onProgress?.invoke(renderedCount, totalFrames)
                            continue
                        }
                    }

                    // 3. Self-healing fallback (e.g., remote worker died & requeued `frameIdx`):
                    // Prefer an idle local lane; only requeue the furthest future local lane if all are busy.
                    val fallbackLane = activeLanes.firstOrNull { it.inFlight == null }
                        ?: activeLanes.maxByOrNull { it.inFlight?.startFrame ?: -1 }
                        ?: lane0
                    val abandoned = fallbackLane.inFlight
                    if (abandoned != null) {
                        fallbackLane.inFlight = null
                        abandoned.latch.await(2_000L, TimeUnit.MILLISECONDS)
                        latchLaneOesTexture(fallbackLane)
                        surfacePool?.requeueLocalBatch(abandoned.startFrame, abandoned.frameCount)
                    }

                    val fallbackRange = surfacePool?.claimLocalFallbackRange(frameIdx, atlasLayout.batchSize)
                        ?: (frameIdx until min(totalFrames, frameIdx + atlasLayout.batchSize))
                    val fallbackCount = (fallbackRange.last - fallbackRange.first + 1).coerceAtLeast(1)
                    val syncBatch = startLaneBatchAsync(
                        lane = fallbackLane,
                        startFrame = frameIdx,
                        frameCount = fallbackCount,
                        forceRepaint = !fallbackLane.hasRendered,
                    )
                    awaitAndLatchLaneBatch(fallbackLane, syncBatch, firstFrame = !fallbackLane.hasRendered)
                    if (syncBatch.unchanged && fallbackLane.hasRendered) {
                        skippedRepaints += syncBatch.frameCount
                    }
                    fallbackLane.hasRendered = true

                    for (t in 0 until fallbackCount) {
                        val ptsUs = frameTimestampUs(frameIdx + t, params.fps)
                        val bounds = StudioTileAtlas.computeTileUvBounds(atlasLayout, t)
                        drawOesTileToEncoder(fallbackLane.oesTexId, fallbackLane.stMatrix, bounds, 1f, ptsUs)
                        renderedCount++
                    }

                    val nextRange = claimNextLocalRange()
                    if (nextRange != null) {
                        fallbackLane.inFlight = startLaneBatchAsync(
                            lane = fallbackLane,
                            startFrame = nextRange.first,
                            frameCount = nextRange.last - nextRange.first + 1,
                            forceRepaint = false,
                        )
                    }

                    frameIdx += fallbackCount
                    params.onProgress?.invoke(renderedCount, totalFrames)
                }

                for (lane in activeLanes) {
                    lane.inFlight?.latch?.await(500L, TimeUnit.MILLISECONDS)
                }
            }

            // 10. Signal EOS and wait cleanly for the async drain thread to finalize the MP4
            codec.signalEndOfInputStream()
            drainThread.join(30_000L)
            if (drainThread.isAlive) {
                throw IllegalStateException("Direct HTML encoder drain thread timed out")
            }
            drainError.get()?.let { throw it }
            if (!muxerStarted.get()) {
                throw IllegalStateException("MediaCodec produced no encoded output frames")
            }
            muxer.stop()
            muxer.release()
            muxer = null

            val workersUsed = activeLanes.size + (surfacePool?.peakRemoteRenderers() ?: 0)
            return EncodeResult(
                outputFile = params.outputFile,
                renderedFrames = renderedCount,
                skippedRepaintFrames = skippedRepaints,
                workersUsed = workersUsed,
                atlasBatchSize = atlasLayout.batchSize,
                elapsedMs = System.currentTimeMillis() - startWallMs,
            )
        } catch (t: Throwable) {
            runCatching { if (params.outputFile.exists()) params.outputFile.delete() }
            throw t
        } finally {
            releaseWebViewSync()
            runCatching { adpf.close() }
            runCatching { Process.setThreadPriority(prevPriority) }
            for (lane in localLanes) {
                runCatching { lane.surfaceTexture.setOnFrameAvailableListener(null) }
            }
            runCatching { oesCallbackThread?.quitSafely() }
            for (lane in localLanes) {
                runCatching { lane.vdSurface.release() }
                runCatching { lane.surfaceTexture.release() }
            }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching {
                    if (eglContext != EGL14.EGL_NO_CONTEXT && eglSurface != EGL14.EGL_NO_SURFACE) {
                        EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)
                    }
                    runCatching { surfacePool?.releaseOnGlThread() }
                    for (lane in localLanes) {
                        if (lane.oesTexId != 0) GLES20.glDeleteTextures(1, intArrayOf(lane.oesTexId), 0)
                    }
                    if (glProgram != 0) GLES20.glDeleteProgram(glProgram)
                    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                }
                if (eglSurface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                if (eglContext != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                runCatching { EGL14.eglTerminate(eglDisplay) }
            } else {
                runCatching { surfacePool?.releaseOnGlThread() }
            }
            runCatching { inputSurface?.release() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching {
                if (muxer != null) {
                    if (muxerStarted.get()) runCatching { muxer.stop() }
                    muxer.release()
                }
            }
            runCatching {
                if (drainThread != null && drainThread.isAlive) {
                    drainThread.interrupt()
                    drainThread.join(1500L)
                }
            }
        }
    }

    private fun buildBaseEncoderFormat(params: EncodeParams, includeProfile: Boolean): MediaFormat =
        MediaFormat.createVideoFormat(params.videoMime, params.width, params.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, params.bitrateBps.coerceAtLeast(250_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, params.fps.coerceAtLeast(1))
            val roundedI = params.iFrameIntervalSec.roundToInt().coerceAtLeast(1)
            if (abs(params.iFrameIntervalSec - roundedI.toFloat()) < 0.01f) {
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, roundedI)
            } else {
                setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, params.iFrameIntervalSec.coerceAtLeast(0.5f))
            }
            setInteger(MediaFormat.KEY_OPERATING_RATE, StudioHardwareOptimizer.selectOptimalOperatingRate())
            setInteger(MediaFormat.KEY_PRIORITY, 1)
            setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && params.maxBFrames != null) {
                setInteger(MediaFormat.KEY_MAX_B_FRAMES, params.maxBFrames.coerceAtLeast(0))
            }
            if (includeProfile) {
                val isHighTier = max(params.width, params.height) > 1920 || params.fps > 30
                when (params.videoMime) {
                    MediaFormat.MIMETYPE_VIDEO_AVC -> {
                        // Match Media3 DefaultEncoderFactory: High Profile (CABAC) yields ~20-30%
                        // sharper compression efficiency than HAL-default Baseline/CAVLC.
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                        setInteger(
                            MediaFormat.KEY_LEVEL,
                            if (isHighTier) {
                                MediaCodecInfo.CodecProfileLevel.AVCLevel51
                            } else {
                                MediaCodecInfo.CodecProfileLevel.AVCLevel41
                            },
                        )
                    }
                    MediaFormat.MIMETYPE_VIDEO_HEVC -> {
                        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                        setInteger(
                            MediaFormat.KEY_LEVEL,
                            if (isHighTier) {
                                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel5
                            } else {
                                MediaCodecInfo.CodecProfileLevel.HEVCMainTierLevel41
                            },
                        )
                    }
                }
            }
        }

    private fun createAndConfigureEncoder(params: EncodeParams): MediaCodec {
        for (includeProfile in booleanArrayOf(true, false)) {
            val fmt = buildBaseEncoderFormat(params, includeProfile = includeProfile)
            var candidate: MediaCodec? = null
            val configured = try {
                candidate = MediaCodec.createEncoderByType(params.videoMime)
                candidate.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                candidate
            } catch (_: Throwable) {
                runCatching { candidate?.release() }
                null
            }
            if (configured != null) return configured
        }

        val bareFormat = MediaFormat.createVideoFormat(params.videoMime, params.width, params.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, params.bitrateBps.coerceAtLeast(250_000))
            setInteger(MediaFormat.KEY_FRAME_RATE, params.fps.coerceAtLeast(1))
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, params.iFrameIntervalSec.roundToInt().coerceAtLeast(1))
        }
        var bareCodec: MediaCodec? = null
        return try {
            bareCodec = MediaCodec.createEncoderByType(params.videoMime)
            bareCodec.configure(bareFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            bareCodec
        } catch (t: Throwable) {
            runCatching { bareCodec?.release() }
            throw DirectEncodeUnsupportedException("Hardware MediaCodec configure failed for ${params.videoMime}: ${t.message}", t)
        }
    }

    private fun compileShader(type: Int, source: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) throw DirectEncodeUnsupportedException("glCreateShader failed")
        GLES20.glShaderSource(shader, source)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw DirectEncodeUnsupportedException("GLSL compile error: $log")
        }
        return shader
    }

    private fun compileProgram(vertSrc: String, fragSrc: String): Int {
        val v = compileShader(GLES20.GL_VERTEX_SHADER, vertSrc)
        val f = try {
            compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
        } catch (t: Throwable) {
            GLES20.glDeleteShader(v)
            throw t
        }
        val prog = GLES20.glCreateProgram()
        GLES20.glAttachShader(prog, v)
        GLES20.glAttachShader(prog, f)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(v)
        GLES20.glDeleteShader(f)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw DirectEncodeUnsupportedException("GLSL link error: $log")
        }
        return prog
    }
}
