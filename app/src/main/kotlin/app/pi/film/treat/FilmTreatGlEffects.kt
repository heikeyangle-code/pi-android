package app.pi.film.treat

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.opengl.GLES20
import androidx.annotation.OptIn
import androidx.media3.common.VideoFrameProcessingException
import androidx.media3.common.util.GlProgram
import androidx.media3.common.util.GlUtil
import androidx.media3.common.util.Size
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.BaseGlShaderProgram
import androidx.media3.effect.GlEffect
import androidx.media3.effect.GlShaderProgram
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.sin

/**
 * Hardware GLES 2.0 effects + single-pass mobile analyzer for OpenFilm video treatments:
 * - [FilmMotionAnalyzer]: single-pass `SIDE=192` downsampled extraction for both stabilization & 24-band deflicker
 * - [FilmStabilizeGlEffect]: zero-readback GPU affine rotate + translate + crop zoom from [FilmStabilizer.SteadyPlan]
 * - [FilmDeflickerGlEffect]: zero-readback GPU 24-band vertical rolling-shutter gain compensation
 */
data class FilmPrepassAnalysis(
    val motion: FilmStabilizer.MotionData,
    val deflickerBands: List<FloatArray>,
)

object FilmMotionAnalyzer {

    /**
     * Analyzes a video file in one lightweight pass using `getScaledFrameAtTime` (`SIDE=192`).
     * Extracts both camera motion vectors (for [FilmStabilizer]) and 24-band luminance profiles
     * (for [FilmDeflicker]) while keeping peak RAM under ~2 MB even for 4K phone videos.
     */
    fun analyze(
        videoFile: File,
        inSec: Double = 0.0,
        outSec: Double? = null,
        sampleFps: Double = 15.0,
        maxFrames: Int = 360,
        cacheDir: File? = null,
    ): FilmPrepassAnalysis? {
        if (!videoFile.isFile) return null
        val cacheFile = cacheDir?.let { dir ->
            val keyRaw = "${videoFile.absolutePath}|${videoFile.length()}|${videoFile.lastModified()}|$inSec|$outSec|$sampleFps|$maxFrames|v${FilmStabilizer.STEADY_VERSION}"
            val digest = java.security.MessageDigest.getInstance("SHA-256")
                .digest(keyRaw.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it) }.take(16)
            File(dir, "motion-$digest.json")
        }
        if (cacheFile != null && cacheFile.isFile) {
            runCatching { readCache(cacheFile) }.getOrNull()?.let { return it }
        }
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoFile.absolutePath)
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: return null
            val vidW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 1920
            val vidH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 1080
            val startSec = inSec.coerceAtLeast(0.0)
            val endSec = (outSec ?: (durMs / 1000.0)).coerceIn(startSec + 0.1, durMs / 1000.0)
            val spanSec = endSec - startSec
            val frameCount = (spanSec * sampleFps).toInt().coerceIn(2, maxFrames)
            val stepSec = spanSec / (frameCount - 1)

            val scale = FilmStabilizer.SIDE.toDouble() / maxOf(vidW, vidH).coerceAtLeast(1)
            val aw = (vidW * scale).toInt().coerceAtLeast(32).let { it and 1.inv() }
            val ah = (vidH * scale).toInt().coerceAtLeast(32).let { it and 1.inv() }

            val times = DoubleArray(frameCount)
            val moves = Array(frameCount) { doubleArrayOf(0.0, 0.0, 0.0) }
            val bands = ArrayList<FloatArray>(frameCount)
            var prevGrey: ByteArray? = null
            val pixels = IntArray(aw * ah)

            for (i in 0 until frameCount) {
                val t = startSec + i * stepSec
                times[i] = t
                val bmp: Bitmap? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O_MR1) {
                    retriever.getScaledFrameAtTime((t * 1_000_000.0).toLong(), MediaMetadataRetriever.OPTION_CLOSEST_SYNC, aw, ah)
                } else {
                    retriever.getFrameAtTime((t * 1_000_000.0).toLong(), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                        ?.let { Bitmap.createScaledBitmap(it, aw, ah, true) }
                }
                if (bmp == null) {
                    bands.add(bands.lastOrNull() ?: FloatArray(FilmDeflicker.BANDS))
                    continue
                }
                val bw = minOf(aw, bmp.width)
                val bh = minOf(ah, bmp.height)
                bmp.getPixels(pixels, 0, bw, 0, 0, bw, bh)
                val grey = ByteArray(aw * ah)
                for (y in 0 until bh) {
                    for (x in 0 until bw) {
                        val argb = pixels[y * bw + x]
                        val r = (argb ushr 16) and 0xFF
                        val g = (argb ushr 8) and 0xFF
                        val b = argb and 0xFF
                        grey[y * aw + x] = ((54 * r + 183 * g + 19 * b) shr 8).toByte()
                    }
                }
                bmp.recycle()
                if (prevGrey != null) {
                    moves[i] = FilmStabilizer.moveBetween(prevGrey, grey, aw, ah)
                }
                bands.add(FilmDeflicker.measureBands(grey, aw, ah))
                prevGrey = grey
            }
            val result = FilmPrepassAnalysis(
                motion = FilmStabilizer.MotionData(vidW, vidH, times, moves),
                deflickerBands = bands,
            )
            if (cacheFile != null) {
                runCatching { writeCache(cacheFile, result) }
            }
            result
        } catch (_: Exception) {
            null
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun writeCache(file: File, data: FilmPrepassAnalysis) {
        file.parentFile?.mkdirs()
        val obj = org.json.JSONObject().apply {
            put("w", data.motion.width)
            put("h", data.motion.height)
            put("times", org.json.JSONArray(data.motion.timesSec.toList()))
            val mvArr = org.json.JSONArray()
            for (m in data.motion.moves) mvArr.put(org.json.JSONArray(m.toList()))
            put("moves", mvArr)
            val bArr = org.json.JSONArray()
            for (b in data.deflickerBands) bArr.put(org.json.JSONArray(b.map { it.toDouble() }))
            put("bands", bArr)
        }
        file.writeText(obj.toString(), Charsets.UTF_8)
    }

    private fun readCache(file: File): FilmPrepassAnalysis {
        val obj = org.json.JSONObject(file.readText(Charsets.UTF_8))
        val w = obj.getInt("w")
        val h = obj.getInt("h")
        val tArr = obj.getJSONArray("times")
        val times = DoubleArray(tArr.length()) { tArr.getDouble(it) }
        val mvArr = obj.getJSONArray("moves")
        val moves = Array(mvArr.length()) { i ->
            val row = mvArr.getJSONArray(i)
            doubleArrayOf(row.getDouble(0), row.getDouble(1), row.getDouble(2))
        }
        val bArr = obj.getJSONArray("bands")
        val bands = List(bArr.length()) { i ->
            val row = bArr.getJSONArray(i)
            FloatArray(row.length()) { j -> row.getDouble(j).toFloat() }
        }
        return FilmPrepassAnalysis(FilmStabilizer.MotionData(w, h, times, moves), bands)
    }
}

@OptIn(UnstableApi::class)
class FilmStabilizeGlEffect(
    private val plan: FilmStabilizer.SteadyPlan,
    private val width: Int,
    private val height: Int,
    private val timesSec: DoubleArray,
    private val startOffsetSec: Double = 0.0,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {
            private val glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
            private val transformVec = FloatArray(4)

            override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(inputWidth, inputHeight)

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                val tSec = startOffsetSec + presentationTimeUs / 1_000_000.0
                val idx = nearestIndex(tSec)
                val ox = if (idx in plan.xPx.indices) (plan.xPx[idx] / width.coerceAtLeast(1)).toFloat() else 0f
                val oy = if (idx in plan.yPx.indices) (plan.yPx[idx] / height.coerceAtLeast(1)).toFloat() else 0f
                val rad = if (idx in plan.turnRad.indices) plan.turnRad[idx] else 0.0
                transformVec[0] = ox
                transformVec[1] = oy
                transformVec[2] = cos(rad).toFloat()
                transformVec[3] = sin(rad).toFloat()
                try {
                    glProgram.use()
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    glProgram.setFloatsUniform("uShiftRot", transformVec)
                    glProgram.setFloatUniform("uZoom", plan.zoom.toFloat().coerceIn(1f, 2f))
                    glProgram.setFloatUniform("uAspect", width.toFloat() / height.coerceAtLeast(1).toFloat())
                    glProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("FilmStabilizeGlEffect draw failed: ${err.message}", err)
                }
            }

            override fun release() {
                super.release()
                runCatching { glProgram.delete() }
            }

            private fun nearestIndex(t: Double): Int {
                if (timesSec.isEmpty()) return 0
                var lo = 0
                var hi = timesSec.lastIndex
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (timesSec[mid] < t) lo = mid + 1 else hi = mid
                }
                return lo
            }
        }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vUv;
            void main() {
                gl_Position = aFramePosition;
                vUv = aFramePosition.xy * 0.5 + 0.5;
            }
        """
        private const val FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTexSampler;
            uniform vec4 uShiftRot; // x=ox, y=oy, z=cos, w=sin
            uniform float uZoom;
            uniform float uAspect;
            varying vec2 vUv;
            void main() {
                vec2 p = (vUv - 0.5) / uZoom + uShiftRot.xy;
                p.x *= uAspect;
                vec2 r = vec2(
                    uShiftRot.z * p.x - uShiftRot.w * p.y,
                    uShiftRot.w * p.x + uShiftRot.z * p.y
                );
                r.x /= uAspect;
                vec2 srcUv = r + 0.5;
                if (srcUv.x < 0.0 || srcUv.x > 1.0 || srcUv.y < 0.0 || srcUv.y > 1.0) {
                    gl_FragColor = vec4(0.0, 0.0, 0.0, 1.0);
                } else {
                    gl_FragColor = texture2D(uTexSampler, srcUv);
                }
            }
        """
    }
}

@OptIn(UnstableApi::class)
class FilmDeflickerGlEffect(
    private val frameBandGains: List<FloatArray>,
    private val timesSec: DoubleArray,
    private val startOffsetSec: Double = 0.0,
) : GlEffect {

    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {
            private val bands = frameBandGains.firstOrNull()?.size ?: FilmDeflicker.BANDS
            private val glProgram = GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
                setBufferAttribute(
                    "aFramePosition",
                    GlUtil.getNormalizedCoordinateBounds(),
                    GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE,
                )
            }
            private val gainTexId: Int = createGainTexture(bands)
            private val gainBuf = ByteBuffer.allocateDirect(bands * 4)

            override fun configure(inputWidth: Int, inputHeight: Int): Size = Size(inputWidth, inputHeight)

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                val tSec = startOffsetSec + presentationTimeUs / 1_000_000.0
                val idx = nearestIndex(tSec).coerceIn(0, (frameBandGains.size - 1).coerceAtLeast(0))
                val gains = frameBandGains.getOrNull(idx)
                if (gains != null) {
                    gainBuf.clear()
                    for (b in 0 until bands) {
                        // Encode gain [0, 2.0] into 8-bit [0, 255].
                        val enc = ((gains.getOrElse(b) { 1f } * 0.5f).coerceIn(0f, 1f) * 255f + 0.5f).toInt().toByte()
                        gainBuf.put(enc); gainBuf.put(enc); gainBuf.put(enc); gainBuf.put(0xFF.toByte())
                    }
                    gainBuf.flip()
                    GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, gainTexId)
                    GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, 1, bands, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, gainBuf)
                }
                try {
                    glProgram.use()
                    glProgram.setSamplerTexIdUniform("uTexSampler", inputTexId, 0)
                    glProgram.setSamplerTexIdUniform("uGainStrip", gainTexId, 1)
                    glProgram.bindAttributesAndUniforms()
                    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                    GlUtil.checkGlError()
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("FilmDeflickerGlEffect draw failed: ${err.message}", err)
                }
            }

            override fun release() {
                super.release()
                runCatching { glProgram.delete() }
                runCatching { GLES20.glDeleteTextures(1, intArrayOf(gainTexId), 0) }
            }

            private fun createGainTexture(h: Int): Int {
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[0])
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, 1, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
                return ids[0]
            }

            private fun nearestIndex(t: Double): Int {
                if (timesSec.isEmpty()) return 0
                var lo = 0
                var hi = timesSec.lastIndex
                while (lo < hi) {
                    val mid = (lo + hi) ushr 1
                    if (timesSec[mid] < t) lo = mid + 1 else hi = mid
                }
                return lo
            }
        }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vUv;
            void main() {
                gl_Position = aFramePosition;
                vUv = aFramePosition.xy * 0.5 + 0.5;
            }
        """
        private const val FRAGMENT_SHADER = """
            precision mediump float;
            uniform sampler2D uTexSampler;
            uniform sampler2D uGainStrip;
            varying vec2 vUv;
            void main() {
                vec4 src = texture2D(uTexSampler, vUv);
                float gain = texture2D(uGainStrip, vec2(0.5, 1.0 - vUv.y)).r * 2.0;
                gl_FragColor = vec4(clamp(src.rgb * gain, 0.0, 1.0), src.a);
            }
        """
    }
}
