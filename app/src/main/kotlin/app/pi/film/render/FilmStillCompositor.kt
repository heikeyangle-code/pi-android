package app.pi.film.render

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.media.MediaMetadataRetriever
import app.pi.bridge.studio.StudioStillAndPdfRenderer
import app.pi.film.audio.SpeedCurveMath
import app.pi.film.color.FilmColorGrade
import app.pi.film.doc.FilmClip
import app.pi.film.doc.FilmClipKind
import java.io.File

/**
 * Composes a single film frame at time [timeSec] into a [Bitmap] from a compiled
 * [FilmRenderPlan] — z-ordered video/still/HTML layers with placement, rotation, opacity,
 * clip fades, color grade approximation and WebVTT captions.
 *
 * Used by the built-in Pi `film` tool (`action="look"` / `action="frame"`) so the model can
 * actually see the composed film, and as a precise paused-frame fallback in the editor.
 */
object FilmStillCompositor {

    fun renderFrame(
        context: Context,
        plan: FilmRenderPlan,
        projectDir: File,
        timeSec: Double,
        outWidth: Int = plan.width.coerceAtMost(960),
        outHeight: Int = plan.height.coerceAtMost(960),
    ): Bitmap {
        val w = outWidth.coerceAtLeast(64)
        val h = outHeight.coerceAtLeast(64)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(Color.BLACK)

        val sx = w.toFloat() / plan.width.coerceAtLeast(1)
        val sy = h.toFloat() / plan.height.coerceAtLeast(1)

        val keyframesMap = FilmKeyframesParser.parseAll(plan.headCss)
        // Bottom-to-top: film tracks order is top-first, so iterate layers reversed.
        val activeLayers = plan.layers
            .filter { layer ->
                val start = layer.clip.atSec
                val end = start + layer.durationSec
                timeSec >= start - 0.001 && timeSec < end + 0.001
            }
            .sortedByDescending { it.zOrder }

        for (layer in activeLayers) {
            val clip = layer.clip
            val placement = FilmCompiler.parseClipPlacement(clip, plan.width, plan.height)
            val localFilmSec = (timeSec - clip.atSec).coerceAtLeast(0.0)
            val bitmap: Bitmap = when (clip.kind) {
                FilmClipKind.PAGE -> renderPageBitmap(context, plan, projectDir, clip, localFilmSec, w, h)
                FilmClipKind.STILL -> decodeStill(projectDir, clip)
                FilmClipKind.VIDEO -> decodeVideoFrame(projectDir, clip, localFilmSec)
                FilmClipKind.SOUND -> null
            } ?: continue

            val anim = FilmKeyframesParser.stateForClip(
                clip, keyframesMap, timeSec, plan.width.toFloat(), plan.height.toFloat(),
            )
            var alpha = placement.alpha * anim.opacity
            val fade = clip.overrides.firstOrNull { it.isClipLevel }?.fade
            if (fade != null) {
                if (fade.first > 0.0 && localFilmSec < fade.first) alpha *= (localFilmSec / fade.first).toFloat().coerceIn(0f, 1f)
                if (fade.second > 0.0 && layer.durationSec - localFilmSec < fade.second) {
                    alpha *= ((layer.durationSec - localFilmSec) / fade.second).toFloat().coerceIn(0f, 1f)
                }
            }
            if (alpha <= 0.002f) continue

            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            paint.alpha = (alpha * 255f).toInt().coerceIn(0, 255)
            if (!layer.colorGrade.isIdentity()) {
                paint.colorFilter = ColorMatrixColorFilter(buildColorMatrix(layer.colorGrade))
            }

            val boxW = placement.width * anim.scaleX * w
            val boxH = placement.height * anim.scaleY * h
            val cxPx = (placement.x + placement.width * 0.5f) * w + anim.translateX * sx
            val cyPx = (placement.y + placement.height * 0.5f) * h + anim.translateY * sy
            val left = cxPx - boxW * 0.5f
            val top = cyPx - boxH * 0.5f
            val dst = RectF(left, top, left + boxW, top + boxH)

            val save = canvas.save()
            val totalRotate = placement.rotateDeg + anim.rotateDeg
            if (kotlin.math.abs(totalRotate) > 0.01f) {
                canvas.rotate(totalRotate, dst.centerX(), dst.centerY())
            }
            // Fit source into box (contain or cover), matching object-fit.
            val bw = bitmap.width.coerceAtLeast(1).toFloat()
            val bh = bitmap.height.coerceAtLeast(1).toFloat()
            val scale = if (placement.coverFit) {
                maxOf(boxW / bw, boxH / bh)
            } else {
                minOf(boxW / bw, boxH / bh)
            }
            val drawW = bw * scale
            val drawH = bh * scale
            val dl = dst.centerX() - drawW / 2f
            val dt = dst.centerY() - drawH / 2f
            val src = Rect(0, 0, bw.toInt(), bh.toInt())
            val dstDraw = RectF(dl, dt, dl + drawW, dt + drawH)
            if (placement.coverFit) {
                canvas.clipRect(dst)
            }
            canvas.drawBitmap(bitmap, src, dstDraw, paint)
            canvas.restoreToCount(save)
            if (!bitmap.isRecycled && clip.kind != FilmClipKind.STILL) runCatching { bitmap.recycle() }
        }

        // Captions from WebVTT tracks.
        val cue = loadActiveCue(projectDir, plan, timeSec)
        if (cue != null) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.WHITE
                textSize = (h * 0.055f).coerceAtLeast(14f)
                textAlign = Paint.Align.CENTER
                setShadowLayer(4f, 0f, 2f, Color.BLACK)
                isFakeBoldText = true
            }
            val lines = cue.split("\n").take(3)
            var baseline = h * 0.90f - (lines.size - 1) * p.textSize * 1.2f
            for (line in lines) {
                canvas.drawText(line, w / 2f, baseline, p)
                baseline += p.textSize * 1.2f
            }
        }
        return out
    }

    private fun renderPageBitmap(
        context: Context,
        plan: FilmRenderPlan,
        projectDir: File,
        clip: FilmClip,
        localFilmSec: Double,
        w: Int,
        h: Int,
    ): Bitmap? {
        val file = if (clip.src.startsWith("/")) File(clip.src) else File(projectDir, clip.src)
        if (!file.isFile) return null
        val raw = runCatching { file.readText(Charsets.UTF_8) }.getOrNull() ?: return null
        val inSec = clip.fragment.startSec ?: 0.0
        val outSec = clip.fragment.endSec ?: (inSec + 3.0)
        var pageSec = if (clip.speedCurve.size >= 2) {
            SpeedCurveMath.filmOffsetToSource(localFilmSec, inSec, outSec, clip.speed, clip.speedCurve)
        } else {
            inSec + localFilmSec * clip.speed
        }
        if (clip.loopsPage && outSec > inSec) {
            val dur = outSec - inSec
            pageSec = inSec + ((((pageSec - inSec) % dur) + dur) % dur)
        }
        val pageSize = FilmCompiler.pageAuthoredSize(projectDir, clip, plan.width, plan.height)
        val bootstrap = FilmOverridesRuntime.buildFilmHostBootstrapJs(
            previewMode = true,
            loop = clip.loopsPage,
            keyframesJson = FilmOverridesRuntime.extractKeyframesJson(plan.headCss),
        )
        val ovJson = FilmOverridesRuntime.buildOverridesJson(clip.overrides)
        val headInject = "<meta name=\"viewport\" content=\"width=${pageSize.first}, height=${pageSize.second}\">" +
            "<style>html,body{margin:0;padding:0;background:transparent!important;}${plan.headCss.replace("</style", "")}</style>" +
            "<script>$bootstrap;window.__piFilmOverrides=$ovJson;window.__piFilmInMs=${(inSec * 1000.0).toLong()};window.__piFilmSpeed=${clip.speed};</script>"
        val headMatch = Regex("<head\\b[^>]*>", RegexOption.IGNORE_CASE).find(raw)
        val injected = if (headMatch != null) {
            val idx = headMatch.range.last + 1
            raw.substring(0, idx) + headInject + raw.substring(idx)
        } else if (raw.contains("<html", ignoreCase = true)) {
            raw.replaceFirst(Regex("<html\\b[^>]*>", RegexOption.IGNORE_CASE), "<head>$headInject</head>")
        } else {
            headInject + raw
        }
        return runCatching {
            StudioStillAndPdfRenderer.captureHtmlStillBitmap(
                context = context,
                html = injected,
                baseDir = projectDir,
                authoredW = pageSize.first,
                authoredH = pageSize.second,
                outW = w,
                outH = h,
                timeMs = (pageSec * 1000.0).toLong().coerceAtLeast(0L),
                transparentBg = true,
            )
        }.getOrNull()
    }

    private fun decodeStill(projectDir: File, clip: FilmClip): Bitmap? {
        val file = if (clip.src.startsWith("/")) File(clip.src) else File(projectDir, clip.src)
        if (!file.isFile) return null
        return runCatching { BitmapFactory.decodeFile(file.absolutePath) }.getOrNull()
    }

    private fun decodeVideoFrame(projectDir: File, clip: FilmClip, localFilmSec: Double): Bitmap? {
        val file = if (clip.src.startsWith("/")) File(clip.src) else File(projectDir, clip.src)
        if (!file.isFile) return null
        val inSec = clip.fragment.startSec ?: 0.0
        val outSec = clip.fragment.endSec ?: (inSec + 3.0)
        var srcSec = if (clip.speedCurve.size >= 2) {
            SpeedCurveMath.filmOffsetToSource(localFilmSec, inSec, outSec, clip.speed, clip.speedCurve)
        } else {
            inSec + localFilmSec * clip.speed
        }
        if (clip.reverse) {
            srcSec = inSec + (outSec - srcSec).coerceIn(0.0, outSec - inSec)
        }
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(file.absolutePath)
            val tUs = (srcSec.coerceAtLeast(0.0) * 1_000_000.0).toLong()
            mmr.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { mmr.release() }
        }
    }

    private fun loadActiveCue(projectDir: File, plan: FilmRenderPlan, timeSec: Double): String? {
        for (src in plan.captionFiles) {
            val f = if (src.startsWith("/")) File(src) else File(projectDir, src)
            if (!f.isFile) continue
            val doc = runCatching { app.pi.film.audio.FilmCaptions.parseVtt(f.readText(Charsets.UTF_8)) }.getOrNull() ?: continue
            doc.cues.firstOrNull { timeSec >= it.startSec && timeSec <= it.endSec }?.let { return it.text }
        }
        return null
    }

    /** Approximate ColorMatrix for exposure/contrast/saturation/temperature/tint. */
    private fun buildColorMatrix(grade: FilmColorGrade): ColorMatrix {
        val cm = ColorMatrix()
        val expScale = Math.pow(2.0, grade.exposure.toDouble()).toFloat()
        val contrast = 1f + grade.contrast / 100f
        val sat = (1f + grade.saturation / 100f).coerceAtLeast(0f)
        val temp = grade.temperature / 100f * 0.12f
        val tint = grade.tint / 100f * 0.08f
        cm.setSaturation(sat)
        val contrastM = ColorMatrix(
            floatArrayOf(
                contrast, 0f, 0f, 0f, (1f - contrast) * 127.5f,
                0f, contrast, 0f, 0f, (1f - contrast) * 127.5f,
                0f, 0f, contrast, 0f, (1f - contrast) * 127.5f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        cm.postConcat(contrastM)
        val expM = ColorMatrix(
            floatArrayOf(
                expScale, 0f, 0f, 0f, 0f,
                0f, expScale, 0f, 0f, 0f,
                0f, 0f, expScale, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        cm.postConcat(expM)
        val tempM = ColorMatrix(
            floatArrayOf(
                1f + temp, 0f, 0f, 0f, 0f,
                0f, 1f - tint * 0.5f, 0f, 0f, 0f,
                0f, 0f, 1f - temp, 0f, 0f,
                0f, 0f, 0f, 1f, 0f,
            ),
        )
        cm.postConcat(tempM)
        return cm
    }
}
