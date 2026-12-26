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
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import app.pi.PiActivityTracker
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
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * 1-Pass Direct Hardware Encoder for pure opaque HTML compositions (zero audio, zero Media3 effects).
 *
 * Bypasses Media3 `Transformer` + `16×16` placeholder image decoding + intermediate FBO passes:
 * `WebView OES -> EGL14 (single glDrawArrays per tile) -> MediaCodec.createInputSurface() -> MediaMuxer`.
 *
 * Directly reuses our [StudioTileAtlas], [StudioRemoteSurfacePool] (with [ClosedLoopScaler]),
 * [StudioRenderBoost] (ADPF), [StudioGpuEffects.OesFrameSync], and
 * [StudioGpuEffects.StudioWebMessageChannel] so short clips, 60fps, 4K, AND long multi-process
 * renders all hit hardware limits with zero blank frames.
 */
@OptIn(UnstableApi::class)
internal object StudioDirectHtmlEncoder {

    private const val EGL_RECORDABLE_ANDROID = 0x3142

    private const val DIRECT_VERTEX_SHADER = """
#version 100
precision highp float;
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
uniform samplerExternalOES uOverlaySampler;
uniform mat4 uOverlayMatrix;
uniform vec4 uTileBounds;
uniform float uAlpha;
uniform vec3 uBgColor;
varying vec2 vUv;
void main() {
    vec2 tileUv = mix(uTileBounds.xy, uTileBounds.zw, vUv);
    vec2 uv = (uOverlayMatrix * vec4(tileUv, 0.0, 1.0)).xy;
    vec3 rgb = texture2D(uOverlaySampler, clamp(uv, 0.0, 1.0)).rgb;
    gl_FragColor = vec4(mix(uBgColor, rgb, clamp(uAlpha, 0.0, 1.0)), 1.0);
}
"""

    private val QUAD_COORDS = floatArrayOf(
        -1f, -1f,
        1f, -1f,
        -1f, 1f,
        1f, 1f,
    )

    private val FULL_UV_BOUNDS = floatArrayOf(0f, 0f, 1f, 1f)

    internal class DirectUnsupportedException(
        message: String,
        cause: Throwable? = null,
    ) : RuntimeException(message, cause)

    internal data class DirectEncodeParams(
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
        val outputFile: File,
        val requestCwd: String? = null,
        val isCancelled: () -> Boolean = { false },
        val onProgress: ((renderedFrames: Int, totalFrames: Int) -> Unit)? = null,
    )

    internal data class DirectEncodeResult(
        val renderedFrames: Int,
        val workersUsed: Int,
        val atlasBatchSize: Int,
        val elapsedMs: Long,
    )

    private class LocalBatchState(
        val startFrame: Int,
        val frameCount: Int,
        val baselineSeq: Long,
        val batchTimesMs: DoubleArray,
        val doneLatch: CountDownLatch = CountDownLatch(1),
        @Volatile var unchanged: Boolean = false,
        @Volatile var error: Throwable? = null,
    )

    internal fun isEligible(
        ir: StudioTimelineIr.TimelineIr,
        container: PiMuxerFactory.OutputContainer,
        verifyTimesMs: List<Long>,
    ): Boolean {
        if (!ir.hasHtmlGraphics || ir.assembledHtml.isNullOrBlank()) return false
        if (ir.videoClips.isNotEmpty() || ir.videoEffects.isNotEmpty()) return false
        if (ir.audioTracks.any { it.loop }) return false
        if (container != PiMuxerFactory.OutputContainer.MP4) return false
        if (ir.targetSizeMb != null || !ir.resumeFromPath.isNullOrBlank()) return false
        if (verifyTimesMs.isNotEmpty()) return false
        if (ir.durationMs <= 0L || ir.fps !in 1..240) return false
        if (ir.width !in 64..4096 || ir.height !in 64..4096) return false
        return true
    }

    internal fun computeTotalFrames(durationMs: Long, fps: Int): Int {
        val safeFps = fps.coerceIn(1, 240).toLong()
        return ((durationMs.coerceAtLeast(100L) * safeFps + 500L) / 1000L).toInt().coerceAtLeast(1)
    }

    internal fun framePtsUs(frameIdx: Int, fps: Int): Long {
        val safeFps = fps.coerceIn(1, 240).toLong()
        return (frameIdx.coerceAtLeast(0).toLong() * 1_000_000L) / safeFps
    }

    /**
     * Returns the local source file when a single unmodified AAC track inside an MP4/M4A container
     * can be sample-copied directly into the final MP4 with zero audio decode/re-encode.
     */
    internal fun canDirectCopyAacAudio(
        context: Context,
        ir: StudioTimelineIr.TimelineIr,
        baseDir: File?,
    ): File? {
        if (ir.audioTracks.size != 1 || ir.audioEffects.isNotEmpty()) return null
        val t = ir.audioTracks[0]
        if (
            t.timelineStartMs != 0L ||
            t.inMs != 0L ||
            t.loop ||
            t.autoDuck ||
            t.fadeInMs != 0L ||
            t.fadeOutMs != 0L ||
            t.audioEffects.isNotEmpty() ||
            abs(t.volume - 1f) > 0.002f
        ) {
            return null
        }
        val uri = runCatching { StudioSmartPlanner.resolveMediaUri(context, baseDir, t.src) }.getOrNull()
            ?: return null
        if (uri.scheme != "file") return null
        val file = uri.path?.let { File(it) }?.takeIf { it.isFile && it.length() > 0L } ?: return null
        val ext = file.extension.lowercase(java.util.Locale.US)
        if (ext != "m4a" && ext != "mp4" && ext != "aac") return null
        var extractor: MediaExtractor? = null
        return try {
            extractor = MediaExtractor().apply { setDataSource(file.absolutePath) }
            var foundAac = false
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.equals(MediaFormat.MIMETYPE_AUDIO_AAC, ignoreCase = true) && fmt.containsKey("csd-0")) {
                    foundAac = true
                    break
                }
            }
            if (foundAac) file else null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { extractor?.release() }
        }
    }

    /**
     * Zero-copy interleaved MP4 remux combining direct-encoded H.264/HEVC video packets with a
     * prepared AAC audio file, enforcing strictly non-decreasing per-track PTS and clamping audio
     * to [maxAudioDurationMs].
     */
    internal fun muxVideoAndAudioToMp4(
        videoMp4: File,
        audioFile: File,
        outFile: File,
        maxAudioDurationMs: Long,
    ) {
        var vExtractor: MediaExtractor? = null
        var aExtractor: MediaExtractor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var succeeded = false
        try {
            vExtractor = MediaExtractor().apply { setDataSource(videoMp4.absolutePath) }
            var vSrcTrack = -1
            var vFormat: MediaFormat? = null
            for (i in 0 until vExtractor.trackCount) {
                val fmt = vExtractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("video/")) {
                    vSrcTrack = i
                    vFormat = fmt
                    break
                }
            }
            if (vSrcTrack < 0 || vFormat == null) {
                throw DirectUnsupportedException("Direct video track missing during A/V remux")
            }
            vExtractor.selectTrack(vSrcTrack)

            aExtractor = MediaExtractor().apply { setDataSource(audioFile.absolutePath) }
            var aSrcTrack = -1
            var aFormat: MediaFormat? = null
            for (i in 0 until aExtractor.trackCount) {
                val fmt = aExtractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) {
                    aSrcTrack = i
                    aFormat = fmt
                    break
                }
            }
            if (aSrcTrack < 0 || aFormat == null) {
                throw DirectUnsupportedException("Prepared audio track missing during A/V remux")
            }
            aExtractor.selectTrack(aSrcTrack)

            outFile.parentFile?.mkdirs()
            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val vMuxTrack = muxer.addTrack(vFormat)
            val aMuxTrack = muxer.addTrack(aFormat)
            muxer.start()
            muxerStarted = true

            val vMaxInput = if (vFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                vFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                0
            }
            val aMaxInput = if (aFormat.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                aFormat.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE)
            } else {
                0
            }
            val vBuf = ByteBuffer.allocateDirect(max(2 * 1024 * 1024, vMaxInput))
            val aBuf = ByteBuffer.allocateDirect(max(256 * 1024, aMaxInput))
            val info = MediaCodec.BufferInfo()
            val maxAudioUs = maxAudioDurationMs.coerceAtLeast(100L) * 1000L + 50_000L

            var vDone = false
            var aDone = false
            var lastVideoPtsUs = -1L
            var lastAudioPtsUs = -1L
            var videoSamples = 0
            var audioSamples = 0

            while (!vDone || !aDone) {
                val vPts = if (!vDone) vExtractor.sampleTime else Long.MAX_VALUE
                if (vPts < 0L) vDone = true
                val aPts = if (!aDone) aExtractor.sampleTime else Long.MAX_VALUE
                if (aPts < 0L || aPts > maxAudioUs) aDone = true
                if (vDone && aDone) break

                val pickVideo = !vDone && (aDone || vPts <= aPts)
                if (pickVideo) {
                    vBuf.clear()
                    val size = vExtractor.readSampleData(vBuf, 0)
                    if (size < 0) {
                        vDone = true
                        continue
                    }
                    val pts = if (vPts <= lastVideoPtsUs) lastVideoPtsUs + 1L else vPts
                    lastVideoPtsUs = pts
                    val extFlags = vExtractor.sampleFlags
                    var codecFlags = 0
                    if ((extFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                    }
                    info.set(0, size, pts, codecFlags)
                    muxer.writeSampleData(vMuxTrack, vBuf, info)
                    videoSamples++
                    if (!vExtractor.advance()) vDone = true
                } else {
                    aBuf.clear()
                    val size = aExtractor.readSampleData(aBuf, 0)
                    if (size < 0) {
                        aDone = true
                        continue
                    }
                    val pts = if (aPts <= lastAudioPtsUs) lastAudioPtsUs + 1L else aPts
                    lastAudioPtsUs = pts
                    val extFlags = aExtractor.sampleFlags
                    var codecFlags = 0
                    if ((extFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                        codecFlags = codecFlags or MediaCodec.BUFFER_FLAG_KEY_FRAME
                    }
                    info.set(0, size, pts, codecFlags)
                    muxer.writeSampleData(aMuxTrack, aBuf, info)
                    audioSamples++
                    if (!aExtractor.advance()) aDone = true
                }
            }

            if (videoSamples <= 0 || audioSamples <= 0) {
                throw DirectUnsupportedException("A/V remux produced empty stream (video=$videoSamples, audio=$audioSamples)")
            }
            muxer.stop()
            muxerStarted = false
            succeeded = true
        } catch (e: DirectUnsupportedException) {
            throw e
        } catch (t: Throwable) {
            throw DirectUnsupportedException("A/V remux failed: ${t.message}", t)
        } finally {
            if (muxerStarted) runCatching { muxer?.stop() }
            runCatching { muxer?.release() }
            runCatching { vExtractor?.release() }
            runCatching { aExtractor?.release() }
            if (!succeeded) runCatching { if (outFile.exists()) outFile.delete() }
        }
    }

    private fun buildMediaFormat(
        mime: String,
        params: DirectEncodeParams,
        withOperatingRate: Boolean,
    ): MediaFormat = MediaFormat.createVideoFormat(mime, params.width, params.height).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, params.bitrateBps.coerceAtLeast(250_000))
        setInteger(MediaFormat.KEY_FRAME_RATE, params.fps.coerceIn(1, 240))
        setFloat(MediaFormat.KEY_I_FRAME_INTERVAL, params.iFrameIntervalSec.coerceIn(0.5f, 30f))
        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        setInteger(MediaFormat.KEY_PRIORITY, 0)
        if (withOperatingRate) {
            setInteger(MediaFormat.KEY_OPERATING_RATE, Short.MAX_VALUE.toInt())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            params.maxBFrames?.let { setInteger(MediaFormat.KEY_MAX_B_FRAMES, it.coerceIn(0, 8)) }
        }
    }

    private fun configureEncoder(params: DirectEncodeParams): MediaCodec {
        val candidates = ArrayList<Pair<String, Boolean>>(4)
        val primaryMime = params.videoMime.ifBlank { MediaFormat.MIMETYPE_VIDEO_AVC }
        candidates.add(primaryMime to true)
        candidates.add(primaryMime to false)
        if (!primaryMime.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)) {
            candidates.add(MediaFormat.MIMETYPE_VIDEO_AVC to true)
            candidates.add(MediaFormat.MIMETYPE_VIDEO_AVC to false)
        }
        var lastErr: Throwable? = null
        for ((mime, opRate) in candidates) {
            var codec: MediaCodec? = null
            try {
                codec = MediaCodec.createEncoderByType(mime)
                val fmt = buildMediaFormat(mime, params, withOperatingRate = opRate)
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return codec
            } catch (t: Throwable) {
                lastErr = t
                runCatching { codec?.release() }
            }
        }
        throw DirectUnsupportedException("Hardware MediaCodec configure failed: ${lastErr?.message}", lastErr)
    }

    private fun compileShader(type: Int, src: String): Int {
        val shader = GLES20.glCreateShader(type)
        if (shader == 0) throw DirectUnsupportedException("glCreateShader failed for type $type")
        GLES20.glShaderSource(shader, src)
        GLES20.glCompileShader(shader)
        val status = IntArray(1)
        GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
        if (status[0] == 0) {
            val log = GLES20.glGetShaderInfoLog(shader)
            GLES20.glDeleteShader(shader)
            throw DirectUnsupportedException("Shader compile failed: $log")
        }
        return shader
    }

    private fun linkProgram(vertexSrc: String, fragSrc: String): Int {
        val vs = compileShader(GLES20.GL_VERTEX_SHADER, vertexSrc)
        val fs = try {
            compileShader(GLES20.GL_FRAGMENT_SHADER, fragSrc)
        } catch (t: Throwable) {
            GLES20.glDeleteShader(vs)
            throw t
        }
        val prog = GLES20.glCreateProgram()
        if (prog == 0) {
            GLES20.glDeleteShader(vs)
            GLES20.glDeleteShader(fs)
            throw DirectUnsupportedException("glCreateProgram failed")
        }
        GLES20.glAttachShader(prog, vs)
        GLES20.glAttachShader(prog, fs)
        GLES20.glLinkProgram(prog)
        val status = IntArray(1)
        GLES20.glGetProgramiv(prog, GLES20.GL_LINK_STATUS, status, 0)
        GLES20.glDeleteShader(vs)
        GLES20.glDeleteShader(fs)
        if (status[0] == 0) {
            val log = GLES20.glGetProgramInfoLog(prog)
            GLES20.glDeleteProgram(prog)
            throw DirectUnsupportedException("Program link failed: $log")
        }
        return prog
    }

    fun encodeDirect(context: Context, params: DirectEncodeParams): DirectEncodeResult {
        val appContext = context.applicationContext
        val startWallMs = System.currentTimeMillis()
        val liveActivity = PiActivityTracker.currentActivity()
        if (liveActivity == null || liveActivity.isFinishing || liveActivity.isDestroyed) {
            throw DirectUnsupportedException("No live Activity for hardware Presentation")
        }

        val safeFps = params.fps.coerceIn(1, 240)
        val totalFrames = computeTotalFrames(params.durationMs, safeFps)
        val prevPriority = runCatching { Process.getThreadPriority(Process.myTid()) }
            .getOrDefault(Process.THREAD_PRIORITY_DEFAULT)
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        val boostSession = StudioRenderBoost.beginBoost(appContext, safeFps)

        var codec: MediaCodec? = null
        var inputSurface: Surface? = null
        var muxer: MediaMuxer? = null
        var drainThread: Thread? = null
        var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
        var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
        var eglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
        var glProgram = 0
        var oesTexId = 0
        var surfaceTexture: SurfaceTexture? = null
        var vdSurface: Surface? = null
        var oesCallbackThread: HandlerThread? = null
        var remotePool: StudioRemoteSurfacePool? = null

        val mainHandler = Handler(Looper.getMainLooper())
        val callbackToken = Any()
        val released = AtomicBoolean(false)
        val renderProcessDead = AtomicBoolean(false)
        val webViewRef = AtomicReference<WebView?>(null)
        val virtualDisplayRef = AtomicReference<VirtualDisplay?>(null)
        val presentationRef = AtomicReference<android.app.Presentation?>(null)
        val oesSync = StudioGpuEffects.OesFrameSync()
        val msgChannel = StudioGpuEffects.StudioWebMessageChannel()
        val drainError = AtomicReference<Throwable?>(null)
        val visualStateSeq = AtomicLong(0L)
        var succeeded = false

        fun postMainDelayed(delayMs: Long, block: () -> Unit) {
            if (released.get()) return
            val msg = Message.obtain(mainHandler) {
                if (!released.get()) block()
            }
            msg.obj = callbackToken
            mainHandler.sendMessageDelayed(msg, delayMs.coerceAtLeast(0L))
        }

        fun releaseWebViewOnMain() {
            if (!released.compareAndSet(false, true)) return
            msgChannel.close()
            oesSync.wakeAll()
            mainHandler.removeCallbacksAndMessages(callbackToken)
            val latch = CountDownLatch(1)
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
                latch.countDown()
            }
            latch.await(1500L, TimeUnit.MILLISECONDS)
        }

        try {
            if (params.isCancelled()) {
                throw InterruptedException("Render cancelled")
            }
            params.outputFile.parentFile?.mkdirs()
            if (params.outputFile.exists()) params.outputFile.delete()

            // 1. Hardware MediaCodec encoder + async MediaMuxer drain thread
            val enc = configureEncoder(params)
            codec = enc
            val encSurface = enc.createInputSurface()
            inputSurface = encSurface
            enc.start()

            val outMuxer = MediaMuxer(params.outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = outMuxer
            val muxerStarted = AtomicBoolean(false)
            drainThread = Thread({
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_MORE_FAVORABLE) }
                val info = MediaCodec.BufferInfo()
                var trackIdx = -1
                try {
                    while (!params.isCancelled()) {
                        val outIdx = enc.dequeueOutputBuffer(info, 10_000L)
                        when {
                            outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                            outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                                if (muxerStarted.get()) {
                                    throw IllegalStateException("MediaCodec output format changed twice")
                                }
                                trackIdx = outMuxer.addTrack(enc.outputFormat)
                                outMuxer.start()
                                muxerStarted.set(true)
                            }
                            outIdx >= 0 -> {
                                try {
                                    if ((info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                                        info.size = 0
                                    }
                                    if (info.size > 0 && muxerStarted.get() && trackIdx >= 0) {
                                        val buf = enc.getOutputBuffer(outIdx)
                                        if (buf != null) {
                                            buf.position(info.offset)
                                            buf.limit(info.offset + info.size)
                                            outMuxer.writeSampleData(trackIdx, buf, info)
                                        }
                                    }
                                } finally {
                                    enc.releaseOutputBuffer(outIdx, false)
                                }
                                if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                    break
                                }
                            }
                        }
                    }
                    if (muxerStarted.get()) {
                        runCatching { outMuxer.stop() }
                    }
                } catch (t: Throwable) {
                    drainError.compareAndSet(null, t)
                }
            }, "PiStudioDirectDrain").apply { start() }

            // 2. EGL14 recordable GLES 2.0 context bound directly to MediaCodec InputSurface
            eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
                throw DirectUnsupportedException("eglGetDisplay failed")
            }
            val eglVer = IntArray(2)
            if (!EGL14.eglInitialize(eglDisplay, eglVer, 0, eglVer, 1)) {
                throw DirectUnsupportedException("eglInitialize failed")
            }
            val cfgAttribs = intArrayOf(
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
            if (!EGL14.eglChooseConfig(eglDisplay, cfgAttribs, 0, configs, 0, 1, numConfigs, 0) || numConfigs[0] <= 0 || configs[0] == null) {
                throw DirectUnsupportedException("eglChooseConfig failed for recordable surface")
            }
            val ctxAttribs = intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE)
            eglContext = EGL14.eglCreateContext(eglDisplay, configs[0], EGL14.EGL_NO_CONTEXT, ctxAttribs, 0)
            if (eglContext == EGL14.EGL_NO_CONTEXT) {
                throw DirectUnsupportedException("eglCreateContext failed")
            }
            eglSurface = EGL14.eglCreateWindowSurface(eglDisplay, configs[0], encSurface, intArrayOf(EGL14.EGL_NONE), 0)
            if (eglSurface == EGL14.EGL_NO_SURFACE) {
                throw DirectUnsupportedException("eglCreateWindowSurface failed")
            }
            if (!EGL14.eglMakeCurrent(eglDisplay, eglSurface, eglSurface, eglContext)) {
                throw DirectUnsupportedException("eglMakeCurrent failed")
            }

            glProgram = linkProgram(DIRECT_VERTEX_SHADER, DIRECT_FRAG_SHADER)
            val aPosLoc = GLES20.glGetAttribLocation(glProgram, "aPos")
            val uSamplerLoc = GLES20.glGetUniformLocation(glProgram, "uOverlaySampler")
            val uMatrixLoc = GLES20.glGetUniformLocation(glProgram, "uOverlayMatrix")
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

            fun drawQuadToEncoder(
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
                GLES20.glUniform1i(uSamplerLoc, 0)
                GLES20.glUniformMatrix4fv(uMatrixLoc, 1, false, texMatrix, 0)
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

            // 3. Prepare HTML & Tile Atlas layout
            val strippedHtml = StudioTimelineIr.stripManagedMediaSrcForOverlay(
                html = params.html,
                stripVideo = false,
                stripAudio = true,
            )
            val memSnap = StudioRenderBoost.queryMemorySnapshot(appContext)
            val atlasLayout = StudioTileAtlas.selectAtlasLayout(
                tileW = params.width,
                tileH = params.height,
                html = strippedHtml,
                totalFrames = totalFrames,
                staticSinglePaint = params.staticSingleFrame,
                transparentBackground = false,
                availableRamBytes = memSnap.availBytes,
            )
            val preparedTileHtml = StudioGpuEffects.injectDeterministicClockShim(
                html = strippedHtml,
                authoredW = params.authoredWidth,
                authoredH = params.authoredHeight,
                renderW = params.width,
                renderH = params.height,
                transparentBg = false,
                disableWillChange = false,
                reportDirtyBand = false,
            )

            // 4. Local OES SurfaceTexture + VirtualDisplay + Presentation + WebView
            oesTexId = StudioGpuEffects.createOesTextureId(nearestFilter = atlasLayout.isTiled)
            val oesThread = HandlerThread("PiStudioDirectOesCb").apply { start() }
            oesCallbackThread = oesThread
            val st = SurfaceTexture(oesTexId).apply {
                setDefaultBufferSize(atlasLayout.atlasW, atlasLayout.atlasH)
                setOnFrameAvailableListener({ oesSync.onFrameAvailable() }, Handler(oesThread.looper))
            }
            surfaceTexture = st
            val vds = Surface(st)
            vdSurface = vds
            val stMatrix = FloatArray(16).apply { Matrix.setIdentityM(this, 0) }

            val readyLatch = CountDownLatch(1)
            val readySignaled = AtomicBoolean(false)
            val initError = AtomicReference<Throwable?>(null)
            fun signalReady() {
                if (readySignaled.compareAndSet(false, true)) readyLatch.countDown()
            }

            fun waitAssetsReady(targetView: WebView) {
                if (readySignaled.get() || released.get()) return
                msgChannel.attach(targetView, mainHandler)
                postMainDelayed(10_000L) {
                    if (!readySignaled.get() && !released.get()) {
                        initError.compareAndSet(null, IllegalStateException("Direct HTML WebView assets timed out after 10s"))
                        signalReady()
                    }
                }
                targetView.evaluateJavascript(
                    "(function(){try{window.__piStudioWaitReady&&window.__piStudioWaitReady();}catch(e){window.__hfStartupError=String(e&&e.message||e);}if(window.__hfStartupError)return 'ERR:'+String(window.__hfStartupError);return window.__piStudioAssetsReady===true?'1':'0';})()",
                ) { initRes ->
                    val initClean = initRes?.trim()?.removeSurrounding("\"").orEmpty()
                    if (initClean.startsWith("ERR:")) {
                        initError.compareAndSet(null, IllegalStateException("Composition startup error: ${initClean.removePrefix("ERR:")}"))
                        signalReady()
                        return@evaluateJavascript
                    }
                    if (initClean == "1") {
                        signalReady()
                        return@evaluateJavascript
                    }
                    var tries = 0
                    fun pollOnce() {
                        if (readySignaled.get() || released.get() || renderProcessDead.get()) {
                            signalReady()
                            return
                        }
                        if (tries >= 1200) {
                            initError.compareAndSet(null, IllegalStateException("Direct HTML WebView assets did not settle within 10s"))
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
                                    initError.compareAndSet(null, IllegalStateException("Composition startup error: ${cleaned.removePrefix("ERR:")}"))
                                    signalReady()
                                }
                                cleaned == "1" -> signalReady()
                                else -> postMainDelayed(8L) { pollOnce() }
                            }
                        }
                    }
                    postMainDelayed(4L) { pollOnce() }
                }
            }

            PiWebViewBootstrap.ensureWholeDocumentDraw()
            val maxDisplayHz = StudioRenderBoost.queryMaxDisplayRefreshRate(appContext)
            val baseUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${WebViewLocalMediaResponder.LOCAL_ASSET_PREFIX}index.html"
            val tileUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_TILE_PATH}"
            val hostUrl = "https://${WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN}${StudioTileAtlas.ATLAS_HOST_PATH}"

            val setupLatch = CountDownLatch(1)
            val setupError = AtomicReference<Throwable?>(null)
            postMainDelayed(0L) {
                var deferredLoad = false
                try {
                    val dm = appContext.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                        ?: throw DirectUnsupportedException("DisplayManager unavailable")
                    val vd = StudioGpuEffects.createRenderVirtualDisplay(
                        dm = dm,
                        name = "PiStudioDirect_${System.nanoTime()}",
                        w = atlasLayout.atlasW,
                        h = atlasLayout.atlasH,
                        surface = vds,
                        requestedRefreshRateHz = maxDisplayHz,
                    ) ?: throw DirectUnsupportedException("createVirtualDisplay returned null")
                    virtualDisplayRef.set(vd)

                    val activity = PiActivityTracker.currentActivity()
                    if (activity == null || activity.isFinishing || activity.isDestroyed) {
                        throw DirectUnsupportedException("Activity became unavailable during Presentation init")
                    }
                    val hwWvHolder = AtomicReference<WebView?>(null)
                    val pres = object : android.app.Presentation(
                        activity,
                        vd.display,
                        android.R.style.Theme_Translucent_NoTitleBar_Fullscreen,
                    ) {
                        override fun onCreate(savedInstanceState: android.os.Bundle?) {
                            super.onCreate(savedInstanceState)
                            val contentWv = hwWvHolder.get() ?: return
                            StudioGpuEffects.configurePresentationWindow(window, atlasLayout.atlasW, atlasLayout.atlasH, translucent = false)
                            setContentView(contentWv, ViewGroup.LayoutParams(atlasLayout.atlasW, atlasLayout.atlasH))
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
                                val reqUrl = req.url
                                if (
                                    atlasLayout.isTiled &&
                                    reqUrl?.host == WebViewLocalMediaResponder.LOCAL_ASSET_DOMAIN &&
                                    reqUrl.path == StudioTileAtlas.ATLAS_TILE_PATH
                                ) {
                                    return WebResourceResponse(
                                        "text/html",
                                        "UTF-8",
                                        200,
                                        "OK",
                                        mapOf("Cache-Control" to "no-store"),
                                        ByteArrayInputStream(preparedTileHtml.toByteArray(Charsets.UTF_8)),
                                    )
                                }
                                return WebViewLocalMediaResponder.intercept(
                                    context = appContext,
                                    request = req,
                                    baseDir = params.baseDir,
                                    allowLocalMedia = true,
                                    requestCwd = params.requestCwd,
                                )
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?,
                            ): Boolean {
                                renderProcessDead.set(true)
                                msgChannel.close()
                                oesSync.wakeAll()
                                if (view != null && webViewRef.compareAndSet(view, null)) {
                                    runCatching { view.destroy() }
                                }
                                initError.compareAndSet(
                                    null,
                                    IllegalStateException("WebView render process exited (didCrash=${detail?.didCrash() == true})"),
                                )
                                signalReady()
                                return true
                            }

                            override fun onPageCommitVisible(view: WebView?, url: String?) {
                                val tv = view ?: return
                                postMainDelayed(5_000L) { waitAssetsReady(tv) }
                            }

                            override fun onPageFinished(view: WebView?, url: String?) {
                                val tv = view ?: run {
                                    signalReady()
                                    return
                                }
                                waitAssetsReady(tv)
                            }
                        }
                    }
                    hwWvHolder.set(wv)
                    webViewRef.set(wv)
                    presentationRef.set(pres)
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
                                val hostHtml = StudioTileAtlas.buildAtlasHostHtml(atlasLayout, tileUrl, params.bgColorArgb)
                                wv.loadDataWithBaseURL(hostUrl, hostHtml, "text/html", "UTF-8", null)
                            } else {
                                wv.loadDataWithBaseURL(baseUrl, preparedTileHtml, "text/html", "UTF-8", null)
                            }
                        } catch (t: Throwable) {
                            initError.set(t)
                            signalReady()
                        } finally {
                            setupLatch.countDown()
                        }
                    }
                } catch (t: Throwable) {
                    setupError.set(t)
                    signalReady()
                    if (!deferredLoad) setupLatch.countDown()
                }
            }

            setupLatch.await(5, TimeUnit.SECONDS)
            setupError.get()?.let { err ->
                if (err is DirectUnsupportedException) throw err
                throw DirectUnsupportedException("Direct Presentation setup failed: ${err.message}", err)
            }
            if (!readyLatch.await(15, TimeUnit.SECONDS)) {
                throw IllegalStateException("Direct HTML WebView init timed out (15s)")
            }
            initError.get()?.let { throw it }

            var hasRenderedLocal = false

            fun startLocalBatchAsync(
                startFrame: Int,
                frameCount: Int,
                forceRepaint: Boolean,
            ): LocalBatchState {
                val safeCount = frameCount.coerceAtLeast(1)
                val lastValidMs = StudioTileAtlas.frameTimeMs(startFrame + safeCount - 1, safeFps, 0L)
                val padTimes = DoubleArray(if (atlasLayout.isTiled) atlasLayout.batchSize else 1) { i ->
                    if (i < safeCount) StudioTileAtlas.frameTimeMs(startFrame + i, safeFps, 0L) else lastValidMs
                }
                val baselineSeq = oesSync.currentProducedSeq()
                val state = LocalBatchState(
                    startFrame = startFrame,
                    frameCount = safeCount,
                    baselineSeq = baselineSeq,
                    batchTimesMs = padTimes,
                )
                val wv = webViewRef.get()
                if (released.get() || renderProcessDead.get() || wv == null) {
                    state.error = IllegalStateException("WebView unavailable at frame $startFrame")
                    state.doneLatch.countDown()
                    return state
                }
                val needsNudge = !hasRenderedLocal || forceRepaint
                postMainDelayed(0L) {
                    if (released.get() || renderProcessDead.get()) {
                        state.error = IllegalStateException("WebView render process exited at frame $startFrame")
                        state.doneLatch.countDown()
                        return@postMainDelayed
                    }
                    val onSeekResult: (String?) -> Unit = onSeek@{ rawRes ->
                        if (released.get() || renderProcessDead.get()) {
                            state.error = IllegalStateException("WebView render process exited at frame $startFrame")
                            state.doneLatch.countDown()
                            return@onSeek
                        }
                        if (rawRes != null && rawRes.startsWith("ERR:")) {
                            state.error = IllegalStateException(rawRes.removePrefix("ERR:"))
                            state.doneLatch.countDown()
                            return@onSeek
                        }
                        val cleaned = rawRes?.trim()?.removeSurrounding("\"").orEmpty()
                        if (atlasLayout.isTiled && cleaned == "0") {
                            wv.evaluateJavascript("window.__piBatchError || 'Atlas batch seek failed'") { errRaw ->
                                state.error = IllegalStateException(errRaw?.trim()?.removeSurrounding("\"") ?: "Atlas batch seek failed at frame $startFrame")
                                state.doneLatch.countDown()
                            }
                            return@onSeek
                        }
                        val directive = StudioGpuEffects.parseSeekFrameDirective(rawRes, params.height)
                        if (directive.statusCode == 3 && hasRenderedLocal && !forceRepaint) {
                            state.unchanged = true
                            state.doneLatch.countDown()
                            return@onSeek
                        }
                        fun commitHw() {
                            val committed = AtomicBoolean(false)
                            fun done() {
                                if (committed.compareAndSet(false, true)) state.doneLatch.countDown()
                            }
                            runCatching { wv.invalidate() }
                            postMainDelayed(150L) { done() }
                            try {
                                wv.postVisualStateCallback(
                                    visualStateSeq.incrementAndGet(),
                                    object : WebView.VisualStateCallback() {
                                        override fun onComplete(requestId: Long) { done() }
                                    },
                                )
                            } catch (_: Throwable) {
                                done()
                            }
                        }
                        if (directive.statusCode != 2) {
                            commitHw()
                        } else {
                            var tries = 0
                            fun pollAsync() {
                                if (released.get() || renderProcessDead.get()) {
                                    state.error = IllegalStateException("WebView exited during async batch at frame $startFrame")
                                    state.doneLatch.countDown()
                                    return
                                }
                                if (tries >= 2500) {
                                    state.error = IllegalStateException("Async hf-seek waitUntil() timed out after 5s at frame $startFrame")
                                    state.doneLatch.countDown()
                                    return
                                }
                                tries++
                                msgChannel.pollPending(wv) { doneStr ->
                                    if (doneStr?.contains("1") == true) {
                                        commitHw()
                                    } else {
                                        postMainDelayed(2L) { pollAsync() }
                                    }
                                }
                            }
                            postMainDelayed(2L) { pollAsync() }
                        }
                    }
                    if (needsNudge) {
                        val js = if (atlasLayout.isTiled) {
                            val arrLit = padTimes.joinToString(prefix = "[", postfix = "]", separator = ",") {
                                String.format(java.util.Locale.US, "%.3f", it)
                            }
                            "(function(){if(window.__piStudioNudgeCompositor)window.__piStudioNudgeCompositor();return window.__piStudioSeekBatch?window.__piStudioSeekBatch($arrLit,true):'0';})()"
                        } else {
                            val tLit = String.format(java.util.Locale.US, "%.3f", padTimes[0])
                            "(function(){if(window.__piStudioNudgeCompositor)window.__piStudioNudgeCompositor();return window.__piStudioSeek?window.__piStudioSeek($tLit,true):'1';})()"
                        }
                        wv.evaluateJavascript(js, onSeekResult)
                    } else if (atlasLayout.isTiled) {
                        msgChannel.seekBatch(wv, padTimes, forceRepaint = false, onResult = onSeekResult)
                    } else {
                        msgChannel.seek(wv, padTimes[0], forceRepaint = false, onResult = onSeekResult)
                    }
                }
                return state
            }

            fun awaitAndLatchLocalBatch(state: LocalBatchState, waitBudgetMs: Long) {
                val ok = state.doneLatch.await(6000L, TimeUnit.MILLISECONDS)
                if (released.get()) return
                state.error?.let { throw it }
                if (!ok) throw IllegalStateException("Direct HTML batch seek timed out at frame ${state.startFrame}")
                if (renderProcessDead.get()) throw IllegalStateException("WebView exited at frame ${state.startFrame}")
                if (!state.unchanged) {
                    oesSync.awaitFrameAfter(state.baselineSeq, waitBudgetMs) {
                        released.get() || renderProcessDead.get() || params.isCancelled()
                    }
                    oesSync.consumeLatestAll {
                        runCatching {
                            st.updateTexImage()
                            st.getTransformMatrix(stMatrix)
                        }
                    }
                    hasRenderedLocal = true
                }
            }

            // 5. Double-barrier prime on Batch 0 (eliminates blank/checkerboard frame 0)
            val initCount = if (params.staticSingleFrame) 1 else min(atlasLayout.batchSize, totalFrames)
            val batch0 = startLocalBatchAsync(0, initCount, forceRepaint = true)
            awaitAndLatchLocalBatch(batch0, waitBudgetMs = 1500L)
            // Skip redundant 250ms second nudge whenever Batch 0 already delivered a fresh OES frame.
            if (oesSync.currentProducedSeq() <= batch0.baselineSeq) {
                val nudgeLatch = CountDownLatch(1)
                val nudgeBaseSeq = oesSync.currentProducedSeq()
                postMainDelayed(0L) {
                    val wv = webViewRef.get()
                    if (wv == null || released.get() || renderProcessDead.get()) {
                        nudgeLatch.countDown()
                        return@postMainDelayed
                    }
                    wv.evaluateJavascript(
                        "(function(){if(window.__piStudioNudgeCompositor)window.__piStudioNudgeCompositor();return '1';})()",
                    ) {
                        val done = AtomicBoolean(false)
                        fun finish() { if (done.compareAndSet(false, true)) nudgeLatch.countDown() }
                        runCatching { wv.invalidate() }
                        postMainDelayed(200L) { finish() }
                        try {
                            wv.postVisualStateCallback(
                                visualStateSeq.incrementAndGet(),
                                object : WebView.VisualStateCallback() {
                                    override fun onComplete(requestId: Long) { finish() }
                                },
                            )
                        } catch (_: Throwable) {
                            finish()
                        }
                    }
                }
                nudgeLatch.await(400L, TimeUnit.MILLISECONDS)
                if (oesSync.awaitFrameAfter(nudgeBaseSeq, 200L) { released.get() || renderProcessDead.get() || params.isCancelled() }) {
                    oesSync.consumeLatestAll {
                        runCatching {
                            st.updateTexImage()
                            st.getTransformMatrix(stMatrix)
                        }
                    }
                }
            }
            hasRenderedLocal = true

            if (params.staticSingleFrame) {
                // Path A: Static single-frame direct draw into MediaCodec at full GPU speed
                for (frameIdx in 0 until totalFrames) {
                    if (params.isCancelled()) throw InterruptedException("Render cancelled")
                    drainError.get()?.let { throw it }
                    val ptsUs = framePtsUs(frameIdx, safeFps)
                    val ptsMs = ptsUs / 1000L
                    val alpha = StudioGpuEffects.computeStaticFadeAlpha(
                        ptsMs = ptsMs,
                        durationMs = params.durationMs,
                        fadeInMs = params.staticFadeInMs,
                        fadeOutMs = params.staticFadeOutMs,
                    )
                    drawQuadToEncoder(oesTexId, stMatrix, FULL_UV_BOUNDS, alpha, ptsUs)
                    if (frameIdx == 0 || frameIdx == totalFrames - 1 || (frameIdx + 1) % 16 == 0) {
                        params.onProgress?.invoke(frameIdx + 1, totalFrames)
                    }
                }
            } else {
                // Path B: Dynamic 2x2 Tile Atlas + Depth-1 Prefetch + Optional Remote Surface Pool
                val pool = if (
                    totalFrames >= 600 &&
                    StudioRemoteSurfacePool.crossProcessSurfaceSupported &&
                    StudioRenderBoost.safeExtraChromiumWorkers(appContext) > 0
                ) {
                    StudioRemoteSurfacePool(
                        appContext = appContext,
                        strippedHtml = strippedHtml,
                        baseDir = params.baseDir,
                        capturedCwd = params.requestCwd,
                        tileW = params.width,
                        tileH = params.height,
                        authoredW = params.authoredWidth,
                        authoredH = params.authoredHeight,
                        fps = safeFps,
                        timeOffsetMs = 0L,
                        totalFrames = totalFrames,
                        bgColorArgb = params.bgColorArgb,
                    ).also {
                        it.allocateSlotsOnGlThread()
                        it.seedInitialLocalBatch(initCount)
                    }
                } else {
                    null
                }
                remotePool = pool

                var nextLocalCursor = initCount
                var inFlightLocal: LocalBatchState? = null
                var steadyWindowStartNs = 0L
                var steadyWindowFrames = 0
                var ewmaMsPerFrame = 0.0
                var lastBatchKickNs = 0L

                fun recordSteadyBatchFinished(batchFrameCount: Int, currentLastFrameIdx: Int) {
                    if (batchFrameCount <= 0) return
                    val now = System.nanoTime()
                    if (steadyWindowStartNs == 0L) {
                        steadyWindowStartNs = now
                        steadyWindowFrames = 0
                        return
                    }
                    steadyWindowFrames += batchFrameCount
                    val minWindow = max(4, atlasLayout.batchSize)
                    if (steadyWindowFrames >= minWindow) {
                        val elapsedMs = (now - steadyWindowStartNs).toDouble() / 1_000_000.0
                        val sample = elapsedMs / steadyWindowFrames.toDouble()
                        ewmaMsPerFrame = if (ewmaMsPerFrame <= 0.0) sample else 0.45 * sample + 0.55 * ewmaMsPerFrame
                        steadyWindowStartNs = now
                        steadyWindowFrames = 0
                        pool?.onThroughputSample(
                            ewmaMsPerFrame = ewmaMsPerFrame,
                            remainingFrames = (totalFrames - currentLastFrameIdx - 1).coerceAtLeast(0),
                        )
                    }
                }

                fun maybeScheduleLocalPrefetch() {
                    if (inFlightLocal != null) return
                    val start: Int
                    val count: Int
                    if (pool != null) {
                        val claimed = pool.claimNextLocalBatch(atlasLayout.batchSize) ?: return
                        start = claimed.first
                        count = claimed.last - claimed.first + 1
                    } else {
                        start = nextLocalCursor
                        if (start >= totalFrames) return
                        count = min(atlasLayout.batchSize, totalFrames - start)
                        nextLocalCursor = start + count
                    }
                    lastBatchKickNs = System.nanoTime()
                    inFlightLocal = startLocalBatchAsync(start, count, forceRepaint = false)
                }

                // Draw already-latched Batch 0 immediately while prefetching the next local batch!
                maybeScheduleLocalPrefetch()
                for (t in 0 until initCount) {
                    if (params.isCancelled()) throw InterruptedException("Render cancelled")
                    val uv = StudioTileAtlas.computeTileUvBounds(atlasLayout, t)
                    drawQuadToEncoder(oesTexId, stMatrix, uv, 1f, framePtsUs(t, safeFps))
                }
                params.onProgress?.invoke(initCount, totalFrames)
                var frameIdx = initCount
                steadyWindowStartNs = System.nanoTime()

                while (frameIdx < totalFrames) {
                    if (params.isCancelled()) throw InterruptedException("Render cancelled")
                    drainError.get()?.let { throw it }
                    if (renderProcessDead.get()) throw IllegalStateException("Direct HTML WebView render process exited")

                    // 1. Remote peer batch ready for this cursor
                    val pendingRemote = pool?.findInFlightBatchStartingAt(frameIdx)
                    if (pendingRemote != null && pool.awaitAndLatchRemoteBatch(pendingRemote)) {
                        maybeScheduleLocalPrefetch()
                        for (t in 0 until pendingRemote.frameCount) {
                            val uv = StudioTileAtlas.computeTileUvBounds(pendingRemote.slot.layout, t)
                            drawQuadToEncoder(
                                pendingRemote.slot.oesTexId,
                                pendingRemote.slot.stMatrix,
                                uv,
                                1f,
                                framePtsUs(frameIdx + t, safeFps),
                            )
                        }
                        val consumed = pendingRemote.frameCount
                        pool.onRemoteBatchConsumed(pendingRemote)
                        frameIdx += consumed
                        recordSteadyBatchFinished(consumed, frameIdx - 1)
                        params.onProgress?.invoke(frameIdx, totalFrames)
                        continue
                    }

                    // 2. Local depth-1 prefetched batch
                    val inflight = inFlightLocal
                    if (inflight != null && inflight.startFrame == frameIdx) {
                        inFlightLocal = null
                        awaitAndLatchLocalBatch(inflight, waitBudgetMs = 200L)
                        if (lastBatchKickNs > 0L) {
                            boostSession.reportWorkDurationNs(
                                (System.nanoTime() - lastBatchKickNs) / inflight.frameCount.coerceAtLeast(1).toLong(),
                            )
                        }
                        maybeScheduleLocalPrefetch()
                        for (t in 0 until inflight.frameCount) {
                            val uv = StudioTileAtlas.computeTileUvBounds(atlasLayout, t)
                            drawQuadToEncoder(oesTexId, stMatrix, uv, 1f, framePtsUs(frameIdx + t, safeFps))
                        }
                        frameIdx += inflight.frameCount
                        recordSteadyBatchFinished(inflight.frameCount, frameIdx - 1)
                        params.onProgress?.invoke(frameIdx, totalFrames)
                        continue
                    }

                    // 3. Inline fallback (e.g. remote peer died and its range was requeued)
                    var requeuedFuture = false
                    if (inflight != null) {
                        inFlightLocal = null
                        awaitAndLatchLocalBatch(inflight, waitBudgetMs = 200L)
                        if (inflight.startFrame > frameIdx) {
                            if (pool != null) {
                                pool.requeueLocalBatch(inflight.startFrame, inflight.frameCount)
                            } else {
                                requeuedFuture = true
                            }
                        }
                    }
                    val fallbackCount = (pool?.maxLocalFallbackSpan(frameIdx, atlasLayout.batchSize)
                        ?: min(atlasLayout.batchSize, totalFrames - frameIdx)).coerceAtLeast(1)
                    if (pool == null) {
                        nextLocalCursor = if (requeuedFuture) {
                            frameIdx + fallbackCount
                        } else {
                            maxOf(nextLocalCursor, frameIdx + fallbackCount)
                        }
                    }
                    lastBatchKickNs = System.nanoTime()
                    val syncBatch = startLocalBatchAsync(frameIdx, fallbackCount, forceRepaint = false)
                    awaitAndLatchLocalBatch(syncBatch, waitBudgetMs = 200L)
                    if (lastBatchKickNs > 0L) {
                        boostSession.reportWorkDurationNs(
                            (System.nanoTime() - lastBatchKickNs) / fallbackCount.toLong(),
                        )
                    }
                    maybeScheduleLocalPrefetch()
                    for (t in 0 until fallbackCount) {
                        val uv = StudioTileAtlas.computeTileUvBounds(atlasLayout, t)
                        drawQuadToEncoder(oesTexId, stMatrix, uv, 1f, framePtsUs(frameIdx + t, safeFps))
                    }
                    frameIdx += fallbackCount
                    recordSteadyBatchFinished(fallbackCount, frameIdx - 1)
                    params.onProgress?.invoke(frameIdx, totalFrames)
                }

                inFlightLocal?.let { trailing ->
                    runCatching { trailing.doneLatch.await(500L, TimeUnit.MILLISECONDS) }
                }
            }

            // 6. Finalize encoder & MP4 muxer cleanly
            enc.signalEndOfInputStream()
            drainThread.join(30_000L)
            if (drainThread.isAlive) {
                throw IllegalStateException("Direct HTML encoder drain thread timed out")
            }
            drainError.get()?.let { throw it }
            if (!params.outputFile.isFile || params.outputFile.length() <= 0L) {
                throw IllegalStateException("Direct HTML encoder produced empty output file")
            }
            succeeded = true
            return DirectEncodeResult(
                renderedFrames = totalFrames,
                workersUsed = remotePool?.peakWorkersUsed() ?: 1,
                atlasBatchSize = atlasLayout.batchSize,
                elapsedMs = System.currentTimeMillis() - startWallMs,
            )
        } finally {
            runCatching { remotePool?.releaseOnGlThread() }
            remotePool = null
            releaseWebViewOnMain()
            runCatching { oesCallbackThread?.quitSafely() }
            runCatching { vdSurface?.release() }
            runCatching { surfaceTexture?.release() }
            if (oesTexId != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(oesTexId), 0) }
            if (glProgram != 0) runCatching { GLES20.glDeleteProgram(glProgram) }
            if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
                runCatching { EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT) }
                if (eglSurface != EGL14.EGL_NO_SURFACE) runCatching { EGL14.eglDestroySurface(eglDisplay, eglSurface) }
                if (eglContext != EGL14.EGL_NO_CONTEXT) runCatching { EGL14.eglDestroyContext(eglDisplay, eglContext) }
                runCatching { EGL14.eglTerminate(eglDisplay) }
            }
            runCatching { drainThread?.join(2_000L) }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { inputSurface?.release() }
            runCatching { muxer?.release() }
            runCatching { boostSession.close() }
            runCatching { Process.setThreadPriority(prevPriority) }
            if (!succeeded || params.isCancelled()) {
                runCatching { if (params.outputFile.exists()) params.outputFile.delete() }
            }
        }
    }
}
