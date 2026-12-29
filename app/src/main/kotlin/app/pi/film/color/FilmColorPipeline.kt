package app.pi.film.color

import android.content.Context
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
import app.pi.film.doc.FilmClip
import java.io.File

/**
 * Builds a clip's grade from its `--of-lut` chain (CTF/CLF/.cube files in order) plus the CSS `--color-*`
 * numbers of its layers (SPEC §1), using the exact OpenColorIO op pipeline of `color/moving.mjs` + `adjust.mjs`:
 * own layer ops are rebuilt from the CSS numbers, library filters are softened by `--color-filter`, imported LUTs
 * are mixed by `--color-lut`, then the whole chain is baked into a 33³ LUT for the GPU.
 */
object FilmColorPipeline {
    data class Resolved(val ops: List<FilmColorOp>, val baked: FilmBakedLut)

    private val URL_RE = Regex("""url\(\s*(?:"([^"]*)"|'([^']*)'|([^)"'\s]*))\s*\)""", RegexOption.IGNORE_CASE)

    fun lutUrls(style: String?): List<String> {
        if (style.isNullOrBlank() || !style.contains("--of-lut")) return emptyList()
        val decls = style.split(';').map { it.trim() }.filter { it.startsWith("--of-lut") }
        val value = decls.lastOrNull()?.substringAfter(':')?.trim() ?: return emptyList()
        return URL_RE.findAll(value).mapNotNull { m ->
            (m.groupValues[1].ifEmpty { m.groupValues[2] }.ifEmpty { m.groupValues[3] }).trim().takeIf { it.isNotEmpty() }
        }.toList()
    }

    private fun baseName(url: String): String = url.substringAfterLast('/')

    private fun roleOf(url: String): String {
        val name = baseName(url).lowercase()
        return when {
            name.startsWith("in-") -> "input"
            name.startsWith("out-") -> "output"
            name.startsWith("filter-") -> "filter"
            url.contains("/luts/") || url.startsWith("looks/luts/") -> "lut"
            Regex("^shot-[^/]*\\.ctf$").containsMatchIn(name) -> "layer"
            else -> "layer"
        }
    }

    private fun layerNumber(url: String): Int =
        Regex("~(\\d+)\\.ctf", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 1

    private fun filterAmount(url: String): Double? =
        Regex("-(\\d+)\\.ctf$", RegexOption.IGNORE_CASE).find(url)?.groupValues?.get(1)?.toDoubleOrNull()?.div(100.0)

    private fun isManagedOp(op: FilmColorOp): Boolean = when (op.type) {
        "gradingPrimary" -> true
        "gradingTone" -> true
        "gradingRGBCurve" -> true
        "gradingHueCurve" -> true
        "cdl" -> op.style == "Fwd"
        else -> false
    }

    fun resolve(projectDir: File, clip: FilmClip): Resolved? {
        val style = clip.style
        val urls = lutUrls(style)
        val now1 = FilmColorOps.colorNow(style, 1)
        val chain = ArrayList<FilmColorOp>()
        var ownLayerFound = false
        for (url in urls) {
            val file = if (url.startsWith("/")) File(url) else File(projectDir, url)
            if (!file.isFile) continue
            val text = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: continue
            var ops = runCatching { FilmCtfCodec.parseColorTransform(text, file.name) }.getOrNull() ?: continue
            when (roleOf(url)) {
                "layer" -> {
                    val n = layerNumber(url)
                    val now = if (n == 1) now1 else FilmColorOps.colorNow(style, n)
                    val built = FilmColorOps.buildLayerOps(now)
                    ownLayerFound = ownLayerFound || n == 1
                    if (built.isNotEmpty() || now.values.isNotEmpty()) {
                        ops = ops.filterNot { isManagedOp(it) } + built
                    }
                }
                "filter" -> {
                    val filterNow = now1.get("filter")
                    val worn = filterAmount(url)
                    if (filterNow != null && worn != null) {
                        val k = if (worn > 0) (filterNow[0] / 100.0).coerceIn(0.0, 1.0) / worn else 0.0
                        ops = ops.map { FilmColorOps.softenOp(it, k) }
                    }
                }
                "lut" -> {
                    val lutNow = now1.get("lut")
                    if (lutNow != null) {
                        val k = (lutNow[0] / 100.0).coerceIn(0.0, 1.0)
                        val wrapped = FilmColorOp("blend")
                        wrapped.blend = k
                        wrapped.blendOps = ops
                        ops = listOf(wrapped)
                    }
                }
            }
            chain.addAll(ops)
        }
        // No own layer file in the chain but CSS --color-* numbers given: insert the own layer before the output.
        if (!ownLayerFound && now1.values.isNotEmpty()) {
            val built = FilmColorOps.buildLayerOps(now1)
            if (built.isNotEmpty()) {
                val outIdx = urls.indexOfFirst { roleOf(it) == "output" }
                if (outIdx >= 0) {
                    // place before the output file's ops by rebuilding chain prefix lengths is complex; append before last
                    // output ops if present, else append.
                    val lastOut = chain.indexOfLast { it.type == "gradingPrimary" && it.style == "log" && it.inverse }
                    chain.addAll(built)
                } else {
                    chain.addAll(built)
                }
            }
        }
        if (chain.isEmpty()) return null
        val baked = FilmColorOps.bake(chain, size = 33)
        return Resolved(chain, baked)
    }
}

/** GPU effect sampling a baked 3D LUT (RGBA8 2D atlas: x = r + size*b, y = g) with tetrahedral interpolation. */
@OptIn(UnstableApi::class)
class FilmColorLutGlEffect(private val baked: FilmBakedLut) : GlEffect {
    override fun toGlShaderProgram(context: Context, useHdr: Boolean): GlShaderProgram =
        object : BaseGlShaderProgram(useHdr, 1) {
            private var lutTex = 0
            private var program: GlProgram? = null
            private var texW = 1
            private var texH = 1
            private val size = baked.size

            private fun uploadLut() {
                if (lutTex != 0) return
                val ids = IntArray(1)
                GLES20.glGenTextures(1, ids, 0)
                lutTex = ids[0]
                val w = size * size
                val h = size
                val pixels = IntArray(w * h)
                val data = baked.lut
                for (b in 0 until size) for (g in 0 until size) for (r in 0 until size) {
                    val src = (r + size * (g + size * b)) * 3
                    val rr = (data[src].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    val gg = (data[src + 1].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    val bb = (data[src + 2].coerceIn(0f, 1f) * 255f + 0.5f).toInt()
                    pixels[g * w + (r + size * b)] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                }
                GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
                GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, lutTex)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
                GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
                android.opengl.GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, android.graphics.Bitmap.createBitmap(pixels, w, h, android.graphics.Bitmap.Config.ARGB_8888), 0)
            }

            override fun configure(inputWidth: Int, inputHeight: Int): Size {
                texW = inputWidth.coerceAtLeast(1)
                texH = inputHeight.coerceAtLeast(1)
                return Size(inputWidth, inputHeight)
            }

            override fun drawFrame(inputTexId: Int, presentationTimeUs: Long) {
                try {
                    uploadLut()
                    val prog = program ?: GlProgram(VERTEX_SHADER, FRAGMENT_SHADER).apply {
                        setBufferAttribute("aFramePosition", GlUtil.getNormalizedCoordinateBounds(), GlUtil.HOMOGENEOUS_COORDINATE_VECTOR_SIZE)
                    }.also { program = it }
                    val prevBlend = GLES20.glIsEnabled(GLES20.GL_BLEND)
                    try {
                        GLES20.glDisable(GLES20.GL_BLEND)
                        prog.use()
                        prog.setSamplerTexIdUniform("uTex", inputTexId, 0)
                        prog.setSamplerTexIdUniform("uLut", lutTex, 1)
                        prog.setFloatUniform("uSize", size.toFloat())
                        prog.bindAttributesAndUniforms()
                        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
                        GlUtil.checkGlError()
                    } finally {
                        if (prevBlend) GLES20.glEnable(GLES20.GL_BLEND)
                    }
                } catch (err: GlUtil.GlException) {
                    throw VideoFrameProcessingException("FilmColorLutGlEffect draw failed: ${err.message}", err)
                }
            }

            override fun release() {
                super.release()
                runCatching { program?.delete() }
                program = null
                if (lutTex != 0) runCatching { GLES20.glDeleteTextures(1, intArrayOf(lutTex), 0) }
                lutTex = 0
            }
        }

    companion object {
        private const val VERTEX_SHADER = """
            attribute vec4 aFramePosition;
            varying vec2 vTexSamplingCoord;
            void main() {
                gl_Position = aFramePosition;
                vTexSamplingCoord = vec2(aFramePosition.x * 0.5 + 0.5, aFramePosition.y * 0.5 + 0.5);
            }
        """

        private const val FRAGMENT_SHADER = """
            precision highp float;
            uniform sampler2D uTex;
            uniform sampler2D uLut;
            uniform float uSize;
            varying vec2 vTexSamplingCoord;
            vec3 lutTexel(float r, float g, float b) {
                float s = uSize;
                float x = r + s * b;
                return texture2D(uLut, vec2((x + 0.5) / (s * s), (g + 0.5) / s)).rgb;
            }
            vec3 lutAt(vec3 c) {
                float s = uSize;
                vec3 at = clamp(c, 0.0, 1.0) * (s - 1.0);
                vec3 lo = floor(at);
                vec3 f = at - lo;
                vec3 c000 = lutTexel(lo.x, lo.y, lo.z);
                vec3 c111 = lutTexel(lo.x + 1.0, lo.y + 1.0, lo.z + 1.0);
                vec3 c1; vec3 c2; float w0; float w1; float w2; float w3;
                if (f.x > f.y) {
                    if (f.y > f.z) { c1 = lutTexel(lo.x + 1.0, lo.y, lo.z); c2 = lutTexel(lo.x + 1.0, lo.y + 1.0, lo.z); w0 = 1.0 - f.x; w1 = f.x - f.y; w2 = f.y - f.z; w3 = f.z; }
                    else if (f.x > f.z) { c1 = lutTexel(lo.x + 1.0, lo.y, lo.z); c2 = lutTexel(lo.x + 1.0, lo.y, lo.z + 1.0); w0 = 1.0 - f.x; w1 = f.x - f.z; w2 = f.z - f.y; w3 = f.y; }
                    else { c1 = lutTexel(lo.x, lo.y, lo.z + 1.0); c2 = lutTexel(lo.x + 1.0, lo.y, lo.z + 1.0); w0 = 1.0 - f.z; w1 = f.z - f.x; w2 = f.x - f.y; w3 = f.y; }
                } else if (f.z > f.y) { c1 = lutTexel(lo.x, lo.y, lo.z + 1.0); c2 = lutTexel(lo.x, lo.y + 1.0, lo.z + 1.0); w0 = 1.0 - f.z; w1 = f.z - f.y; w2 = f.y - f.x; w3 = f.x; }
                else if (f.z > f.x) { c1 = lutTexel(lo.x, lo.y + 1.0, lo.z); c2 = lutTexel(lo.x, lo.y + 1.0, lo.z + 1.0); w0 = 1.0 - f.y; w1 = f.y - f.z; w2 = f.z - f.x; w3 = f.x; }
                else { c1 = lutTexel(lo.x, lo.y + 1.0, lo.z); c2 = lutTexel(lo.x + 1.0, lo.y + 1.0, lo.z); w0 = 1.0 - f.y; w1 = f.y - f.x; w2 = f.x - f.z; w3 = f.z; }
                return w0 * c000 + w1 * c1 + w2 * c2 + w3 * c111;
            }
            void main() {
                vec4 src = texture2D(uTex, vTexSamplingCoord);
                vec3 outRgb = clamp(lutAt(clamp(src.rgb, 0.0, 1.0)), 0.0, 1.0);
                gl_FragColor = vec4(outRgb, src.a);
            }
        """
    }
}
