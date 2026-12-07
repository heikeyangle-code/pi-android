package app.pi.bridge.media

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.text.LineBreakConfig
import android.os.Build
import android.text.Layout
import android.text.Spannable
import android.text.SpannableStringBuilder
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.MetricAffectingSpan
import androidx.annotation.OptIn
import androidx.media3.common.OverlaySettings
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.CanvasOverlay
import androidx.media3.effect.StaticOverlaySettings
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

/**
 * Official Android typography & layout helpers for `video_compose` overlays & subtitles:
 *  - Pixel-based `anchor` (`top-left`..`bottom-right`) + `insetPx` -> exact Media3 NDC anchors
 *  - Industry-standard SMPTE / Reels / Shorts `safeArea` clamping + optional [SafeAreaGuideOverlay]
 *  - Official `SpannableStringBuilder` multi-span rich text (`runs[]`) with per-run size/color/font/spacing
 *  - Official Android 13+ ICU `LineBreakConfig` (`STRICT` + `PHRASE`) CJK line-breaking + API 28-32 kinsoku fallback
 *  - Readability auto-shrink for SRT/VTT cues exceeding `maxLines`
 *  - Traditional right-to-left vertical CJK text layout (`vertical: true`) with vertical presentation forms
 */
@OptIn(UnstableApi::class)
object RichTextTypography {

    // ----------------------------------------- Pixel Anchor & Safe Area ----

    data class SafeAreaMargins(
        val leftPx: Int,
        val rightPx: Int,
        val topPx: Int,
        val bottomPx: Int,
        val profile: String,
    )

    data class NdcPlacement(
        val bgX: Float,
        val bgY: Float,
        val ovX: Float,
        val ovY: Float,
    )

    /**
     * Computes pixel safe-area margins for [canvasW] × [canvasH] according to [safeAreaRaw]:
     *  - `true` / `"title"` -> SMPTE RP 2046-2 title-safe (5% L/R, 5% T, 8% B)
     *  - `"action"` -> action-safe (3.5% all sides)
     *  - `"reels"` / `"shorts"` / `"9:16"` -> vertical short-form UI safe zone (6% L, 14% R, 12% T, 22% B)
     */
    fun resolveSafeAreaMargins(safeAreaRaw: Any?, canvasW: Int, canvasH: Int): SafeAreaMargins? {
        if (safeAreaRaw == null || safeAreaRaw === JSONObject.NULL || safeAreaRaw == false) return null
        val w = canvasW.coerceAtLeast(64)
        val h = canvasH.coerceAtLeast(64)
        val profile = when (safeAreaRaw) {
            is Boolean -> if (safeAreaRaw) "title" else return null
            is String -> safeAreaRaw.trim().lowercase(Locale.US).ifEmpty { return null }
            is JSONObject -> {
                if (safeAreaRaw.has("leftPx") || safeAreaRaw.has("rightPx") || safeAreaRaw.has("topPx") || safeAreaRaw.has("bottomPx")) {
                    return SafeAreaMargins(
                        leftPx = safeAreaRaw.optInt("leftPx", (w * 0.05f).roundToInt()).coerceIn(0, w / 3),
                        rightPx = safeAreaRaw.optInt("rightPx", (w * 0.05f).roundToInt()).coerceIn(0, w / 3),
                        topPx = safeAreaRaw.optInt("topPx", (h * 0.05f).roundToInt()).coerceIn(0, h / 3),
                        bottomPx = safeAreaRaw.optInt("bottomPx", (h * 0.08f).roundToInt()).coerceIn(0, h / 2),
                        profile = "custom",
                    )
                }
                safeAreaRaw.optString("profile", "title").trim().lowercase(Locale.US)
            }
            else -> return null
        }
        return when (profile) {
            "none", "false", "off" -> null
            "action" -> SafeAreaMargins(
                leftPx = (w * 0.035f).roundToInt(),
                rightPx = (w * 0.035f).roundToInt(),
                topPx = (h * 0.035f).roundToInt(),
                bottomPx = (h * 0.035f).roundToInt(),
                profile = "action",
            )
            "reels", "shorts", "tiktok", "9:16" -> SafeAreaMargins(
                leftPx = (w * 0.06f).roundToInt(),
                rightPx = (w * 0.14f).roundToInt(),
                topPx = (h * 0.12f).roundToInt(),
                bottomPx = (h * 0.22f).roundToInt(),
                profile = profile,
            )
            else -> SafeAreaMargins(
                leftPx = (w * 0.05f).roundToInt(),
                rightPx = (w * 0.05f).roundToInt(),
                topPx = (h * 0.05f).roundToInt(),
                bottomPx = (h * 0.08f).roundToInt(),
                profile = "title",
            )
        }
    }

    /**
     * Pure-JVM-testable conversion from ergonomic pixel `anchor` + `insetPx` (and optional [safeArea])
     * into exact Media3 `StaticOverlaySettings` NDC `backgroundFrameAnchor` / `overlayFrameAnchor`.
     *
     * Media3 NDC coordinate convention:
     *  - X: `-1.0` = left edge, `+1.0` = right edge
     *  - Y: `+1.0` = top edge, `-1.0` = bottom edge (`+y` is UP!)
     */
    fun computeAnchorNdcPlacement(
        anchor: String,
        insetXPx: Float,
        insetYPx: Float,
        canvasW: Int,
        canvasH: Int,
        safeArea: SafeAreaMargins? = null,
    ): NdcPlacement {
        val w = canvasW.coerceAtLeast(2).toFloat()
        val h = canvasH.coerceAtLeast(2).toFloat()
        val norm = anchor.trim().lowercase(Locale.US).replace('_', '-')

        val hAlign = when {
            norm.contains("left") || norm in setOf("tl", "cl", "bl") -> -1
            norm.contains("right") || norm in setOf("tr", "cr", "br") -> 1
            else -> 0
        }
        val vAlign = when {
            norm.contains("top") || norm in setOf("tl", "tc", "tr") -> 1
            norm.contains("bottom") || norm in setOf("bl", "bc", "br") -> -1
            else -> 0
        }

        val effInsetX = when (hAlign) {
            -1 -> maxOf(insetXPx, (safeArea?.leftPx ?: 0).toFloat())
            1 -> maxOf(insetXPx, (safeArea?.rightPx ?: 0).toFloat())
            else -> insetXPx
        }
        val effInsetY = when (vAlign) {
            1 -> maxOf(insetYPx, (safeArea?.topPx ?: 0).toFloat())
            -1 -> maxOf(insetYPx, (safeArea?.bottomPx ?: 0).toFloat())
            else -> insetYPx
        }

        val ovX = hAlign.toFloat()
        val bgX = when (hAlign) {
            -1 -> (-1f + 2f * effInsetX / w).coerceIn(-1f, 1f)
            1 -> (1f - 2f * effInsetX / w).coerceIn(-1f, 1f)
            else -> (2f * effInsetX / w).coerceIn(-1f, 1f)
        }
        val ovY = vAlign.toFloat()
        val bgY = when (vAlign) {
            1 -> (1f - 2f * effInsetY / h).coerceIn(-1f, 1f)
            -1 -> (-1f + 2f * effInsetY / h).coerceIn(-1f, 1f)
            else -> (2f * effInsetY / h).coerceIn(-1f, 1f)
        }
        return NdcPlacement(bgX = bgX, bgY = bgY, ovX = ovX, ovY = ovY)
    }

    /**
     * Parses `insetPx` (either `{ x, y }` object or single number `insetPx: 48`) from an overlay JSON.
     */
    fun parseInsetPx(spec: JSONObject): Pair<Float, Float> {
        val raw = spec.opt("insetPx")
        return when (raw) {
            is Number -> {
                val v = raw.toFloat().let { if (it.isNaN()) 0f else it }
                v to v
            }
            is JSONObject -> {
                val x = raw.optDouble("x", raw.optDouble("horizontal", 0.0)).toFloat().let { if (it.isNaN()) 0f else it }
                val y = raw.optDouble("y", raw.optDouble("vertical", 0.0)).toFloat().let { if (it.isNaN()) 0f else it }
                x to y
            }
            else -> {
                val x = spec.optDouble("insetX", 0.0).toFloat().let { if (it.isNaN()) 0f else it }
                val y = spec.optDouble("insetY", 0.0).toFloat().let { if (it.isNaN()) 0f else it }
                x to y
            }
        }
    }

    /**
     * Visual translucent safe-area guide frame overlay (enabled via `safeAreaGuide: true` in drafts/previews).
     */
    class SafeAreaGuideOverlay(
        private val canvasW: Int,
        private val canvasH: Int,
        private val margins: SafeAreaMargins,
    ) : CanvasOverlay(false) {
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = Color.argb(175, 0, 229, 255)
            strokeWidth = 3f
            pathEffect = DashPathEffect(floatArrayOf(18f, 10f), 0f)
        }
        private val shadePaint = Paint().apply {
            style = Paint.Style.FILL
            color = Color.argb(42, 255, 64, 64)
        }
        private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(215, 0, 229, 255)
            textSize = (minOf(canvasW, canvasH) * 0.024f).coerceIn(18f, 34f)
            typeface = Typeface.MONOSPACE
            isFakeBoldText = true
        }
        private val settings = StaticOverlaySettings.Builder().build()

        init {
            setCanvasSize(canvasW.coerceIn(64, 3840), canvasH.coerceIn(64, 3840))
        }

        override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
            val l = margins.leftPx.toFloat()
            val t = margins.topPx.toFloat()
            val r = (canvasW - margins.rightPx).toFloat()
            val b = (canvasH - margins.bottomPx).toFloat()
            // Lightly shade outer unsafe border strips
            canvas.drawRect(0f, 0f, canvasW.toFloat(), t, shadePaint)
            canvas.drawRect(0f, b, canvasW.toFloat(), canvasH.toFloat(), shadePaint)
            canvas.drawRect(0f, t, l, b, shadePaint)
            canvas.drawRect(r, t, canvasW.toFloat(), b, shadePaint)
            // Dashed inner safe frame
            canvas.drawRect(RectF(l, t, r, b), borderPaint)
            canvas.drawText("SAFE AREA (${margins.profile})", l + 12f, t + labelPaint.textSize + 8f, labelPaint)
        }

        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings = settings
    }

    // ----------------------------------------- Multi-Span Rich Text Runs ----

    data class TextRunSpec(
        val text: String,
        val sizePx: Float? = null,
        val color: Int? = null,
        val background: Int? = null,
        val bold: Boolean? = null,
        val italic: Boolean? = null,
        val letterSpacing: Float? = null,
        val typeface: Typeface? = null,
    )

    private class RunTypographySpan(
        private val customTypeface: Typeface?,
        private val bold: Boolean?,
        private val italic: Boolean?,
        private val letterSpacing: Float?,
    ) : MetricAffectingSpan() {
        private fun apply(tp: TextPaint) {
            if (customTypeface != null) {
                tp.typeface = customTypeface
            }
            if (bold != null) {
                tp.isFakeBoldText = bold
            }
            if (italic != null) {
                tp.textSkewX = if (italic) -0.22f else 0f
            }
            if (letterSpacing != null) {
                tp.letterSpacing = letterSpacing
            }
        }

        override fun updateDrawState(tp: TextPaint) = apply(tp)
        override fun updateMeasureState(tp: TextPaint) = apply(tp)
    }

    /**
     * Builds an official Android [SpannableStringBuilder] from multi-span [runs].
     * When [forStroke] is true, foreground/background fill spans are omitted so the stroke pass
     * matches the exact glyph positions, font sizes, bold/italic weights, and letter-spacing.
     */
    fun buildSpannableFromRuns(
        runs: List<TextRunSpec>,
        forStroke: Boolean = false,
    ): SpannableStringBuilder {
        val sb = SpannableStringBuilder()
        for (run in runs) {
            if (run.text.isEmpty()) continue
            val start = sb.length
            sb.append(run.text)
            val end = sb.length
            if (run.sizePx != null && run.sizePx > 1f) {
                sb.setSpan(AbsoluteSizeSpan(run.sizePx.roundToInt(), false), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            if (!forStroke) {
                if (run.color != null) {
                    sb.setSpan(ForegroundColorSpan(run.color), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
                if (run.background != null && Color.alpha(run.background) > 0) {
                    sb.setSpan(BackgroundColorSpan(run.background), start, end, Spannable.SPAN_EXCLUSIVE_EXCLUSIVE)
                }
            }
            if (run.typeface != null || run.bold != null || run.italic != null || run.letterSpacing != null) {
                sb.setSpan(
                    RunTypographySpan(run.typeface, run.bold, run.italic, run.letterSpacing),
                    start,
                    end,
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        return sb
    }

    // ----------------------------- Official API 33+ CJK LineBreakConfig ----

    private val CJK_NO_START_CHARS = setOf(
        '，', '。', '！', '？', '；', '：', '、', '》', '」', '』', '】', '）', '〉', '〕', '”', '’',
        ',', '.', '!', '?', ';', ':', ')', ']', '}', '…', '—', '·', '％', '%',
    )
    private val CJK_NO_END_CHARS = setOf(
        '《', '「', '『', '【', '（', '〈', '〔', '“', '‘', '(', '[', '{', '￥', '¥',
    )

    /**
     * Applies official Android 13+ (API 33+) ICU [LineBreakConfig] (`LINE_BREAK_STYLE_STRICT` +
     * `LINE_BREAK_WORD_STYLE_PHRASE`) to [builder] for native CJK kinsoku & phrase-aware wrapping.
     * Safe no-op on API 28–32 (guarded by `Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU`).
     */
    fun applyCjkLineBreakConfig(builder: StaticLayout.Builder, lineSpacingMult: Float = 1.0f): StaticLayout.Builder {
        if (lineSpacingMult != 1.0f && lineSpacingMult in 0.6f..3.0f) {
            builder.setLineSpacing(0f, lineSpacingMult)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val cfg = LineBreakConfig.Builder()
                .setLineBreakStyle(LineBreakConfig.LINE_BREAK_STYLE_STRICT)
                .setLineBreakWordStyle(LineBreakConfig.LINE_BREAK_WORD_STYLE_PHRASE)
                .build()
            builder.setLineBreakConfig(cfg)
        }
        return builder
    }

    /**
     * Pure-JVM-testable kinsoku line-breaking helper used on API 28–32 (and for verifying line balance)
     * ensuring closing punctuation never orphans at the start of a line and opening brackets never
     * dangle at the end of a line.
     */
    internal fun enforceKinsokuOnLines(lines: List<String>): List<String> {
        if (lines.size <= 1) return lines
        val mutable = lines.toMutableList()
        for (i in 1 until mutable.size) {
            val cur = mutable[i]
            val prev = mutable[i - 1]
            if (cur.isNotEmpty() && cur[0] in CJK_NO_START_CHARS && prev.length > 1) {
                // Pull leading closing punctuation onto end of previous line
                mutable[i - 1] = prev + cur[0]
                mutable[i] = cur.substring(1)
            } else if (prev.isNotEmpty() && prev.last() in CJK_NO_END_CHARS && prev.length > 1) {
                // Push dangling opening bracket down onto start of current line
                mutable[i] = prev.last() + cur
                mutable[i - 1] = prev.dropLast(1)
            }
        }
        return mutable.filter { it.isNotEmpty() }
    }

    /**
     * Pure-JVM-testable font-size readability step-down helper: picks the largest font size in
     * `[minSizePx..requestedSizePx]` where `lineCountProvider(sizePx) <= maxLines`.
     */
    internal fun chooseReadableFontSize(
        requestedSizePx: Float,
        maxLines: Int,
        minSizePx: Float = maxOf(16f, requestedSizePx * 0.62f),
        lineCountProvider: (Float) -> Int,
    ): Float {
        if (maxLines <= 0) return requestedSizePx
        var candidate = requestedSizePx
        val floor = minSizePx.coerceAtMost(requestedSizePx)
        while (candidate > floor + 0.5f && lineCountProvider(candidate) > maxLines) {
            candidate = (candidate - 2f).coerceAtLeast(floor)
        }
        return candidate
    }

    // ----------------------------- Traditional Vertical CJK Layout ----

    private val VERTICAL_CHAR_MAP = mapOf(
        '「' to '﹁', '」' to '﹂',
        '『' to '﹃', '』' to '﹄',
        '（' to '︵', '）' to '︶',
        '(' to '︵', ')' to '︶',
        '《' to '︽', '》' to '︾',
        '〈' to '︿', '〉' to '﹀',
        '【' to '︻', '】' to '︼',
        '〔' to '︹', '〕' to '︺',
        '—' to '︱', '–' to '︱', '-' to '︱',
        '…' to '︙',
        '～' to '︴', '~' to '︴',
    )

    private val VERTICAL_UPPER_RIGHT_PUNCT = setOf('，', '。', '、', '；', '：')

    /**
     * Pure-JVM-testable vertical CJK presentation-form character mapper (GB/T 15834 / JIS X 4051).
     */
    internal fun mapToVerticalGlyph(ch: Char): Char = VERTICAL_CHAR_MAP[ch] ?: ch

    /**
     * Pure-JVM-testable vertical column splitter respecting explicit `\n` breaks and [maxCharsPerCol].
     * Column 0 is rendered on the RIGHTMOST side (traditional Chinese/Japanese vertical reading order).
     */
    internal fun splitVerticalColumns(text: String, maxCharsPerCol: Int): List<String> {
        val cap = maxCharsPerCol.coerceAtLeast(1)
        val cols = ArrayList<String>()
        for (para in text.split('\n')) {
            if (para.isEmpty()) {
                cols.add("")
                continue
            }
            var idx = 0
            while (idx < para.length) {
                var end = minOf(idx + cap, para.length)
                // Avoid starting the next column with closing CJK punctuation when feasible
                if (end < para.length && para[end] in CJK_NO_START_CHARS && end - idx > 1) {
                    end--
                }
                cols.add(para.substring(idx, end))
                idx = end
            }
        }
        return if (cols.isEmpty()) listOf("") else cols
    }

    /**
     * Traditional right-to-left vertical CJK text `CanvasOverlay` (`vertical: true`).
     */
    class VerticalTextCanvasOverlay(
        text: String,
        private val sizePx: Float,
        fgColor: Int,
        strokeColor: Int?,
        private val strokeWidth: Float,
        bgColor: Int?,
        private val cornerRadius: Float,
        private val paddingPx: Int,
        maxHeightPx: Int,
        bold: Boolean,
        italic: Boolean,
        shadow: Boolean,
        letterSpacing: Float = 0.08f,
        lineSpacingMult: Float = 1.45f,
        customTypeface: Typeface? = null,
        private val settingsEvaluator: (Long) -> OverlaySettings,
    ) : CanvasOverlay(false) {

        private val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = sizePx
            color = fgColor
            textAlign = Paint.Align.CENTER
            if (customTypeface != null) {
                typeface = customTypeface
                isFakeBoldText = bold
            } else {
                typeface = if (bold) Typeface.create(Typeface.SERIF, Typeface.BOLD) else Typeface.SERIF
                if (bold) isFakeBoldText = true
            }
            if (italic) textSkewX = -0.20f
            if (shadow) setShadowLayer(6f, 0f, 3f, Color.argb(180, 0, 0, 0))
        }
        private val strokePaint = if (strokeColor != null && strokeWidth > 0f) {
            TextPaint(textPaint).apply {
                style = Paint.Style.STROKE
                this.strokeWidth = this@VerticalTextCanvasOverlay.strokeWidth * 2f
                strokeJoin = Paint.Join.ROUND
                strokeCap = Paint.Cap.ROUND
                color = strokeColor
                clearShadowLayer()
            }
        } else {
            null
        }
        private val bgPaint = bgColor?.takeIf { Color.alpha(it) > 0 }?.let { bc ->
            Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.FILL
                color = bc
            }
        }

        private val charStepY = sizePx * (1.0f + letterSpacing.coerceIn(-0.1f, 1.5f))
        private val colStepX = sizePx * lineSpacingMult.coerceIn(1.05f, 3.0f)
        private val columns: List<String>
        private val canvasW: Int
        private val canvasH: Int

        init {
            val safeMaxH = maxHeightPx.coerceIn((sizePx * 2f).roundToInt(), 3600)
            val maxChars = (safeMaxH / charStepY).toInt().coerceAtLeast(1)
            columns = splitVerticalColumns(text, maxChars)
            val maxLen = columns.maxOfOrNull { it.length }?.coerceAtLeast(1) ?: 1
            val contentW = ceil(columns.size * colStepX).toInt()
            val contentH = ceil(maxLen * charStepY + sizePx * 0.3f).toInt()
            val extraStroke = (strokeWidth * 2f).roundToInt() + 10
            canvasW = (contentW + paddingPx * 2 + extraStroke).coerceIn(32, 3840)
            canvasH = (contentH + paddingPx * 2 + extraStroke).coerceIn(32, 3840)
            setCanvasSize(canvasW, canvasH)
        }

        override fun onDraw(canvas: Canvas, presentationTimeUs: Long) {
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR)
            val inset = strokeWidth + 5f
            if (bgPaint != null) {
                canvas.drawRoundRect(RectF(inset, inset, canvasW - inset, canvasH - inset), cornerRadius, cornerRadius, bgPaint)
            }
            val fm = textPaint.fontMetrics
            val baselineAdjust = -(fm.ascent + fm.descent) * 0.5f
            val startRightX = canvasW - paddingPx - inset - colStepX * 0.5f
            val startTopY = paddingPx + inset + sizePx * 0.65f

            for (colIdx in columns.indices) {
                val colText = columns[colIdx]
                val cx = startRightX - colIdx * colStepX
                for (rowIdx in colText.indices) {
                    val rawCh = colText[rowIdx]
                    val mapped = mapToVerticalGlyph(rawCh)
                    val s = mapped.toString()
                    var drawX = cx
                    var drawY = startTopY + rowIdx * charStepY + baselineAdjust
                    if (rawCh in VERTICAL_UPPER_RIGHT_PUNCT) {
                        drawX += sizePx * 0.24f
                        drawY -= sizePx * 0.24f
                    }
                    strokePaint?.let { canvas.drawText(s, drawX, drawY, it) }
                    canvas.drawText(s, drawX, drawY, textPaint)
                }
            }
        }

        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
            settingsEvaluator(presentationTimeUs)
    }

    /**
     * Parses an optional `runs[]` JSON array into typed [TextRunSpec] entries using [typefaceLoader]
     * and [colorParser].
     */
    fun parseRuns(
        runsArr: JSONArray?,
        colorParser: (String, Int) -> Int,
        typefaceLoader: (JSONObject, String) -> Typeface?,
        label: String,
    ): List<TextRunSpec> {
        if (runsArr == null || runsArr.length() == 0) return emptyList()
        val out = ArrayList<TextRunSpec>(runsArr.length())
        for (i in 0 until runsArr.length()) {
            val r = runsArr.optJSONObject(i) ?: continue
            val text = r.optString("text", "")
            if (text.isEmpty()) continue
            val sizePx = if (r.has("sizePx") && !r.isNull("sizePx")) {
                r.optDouble("sizePx", 48.0).toFloat().coerceIn(10f, 320f)
            } else if (r.has("fontSize") && !r.isNull("fontSize")) {
                r.optDouble("fontSize", 48.0).toFloat().coerceIn(10f, 320f)
            } else {
                null
            }
            val color = r.optString("color").trim().takeIf { it.isNotEmpty() }?.let { colorParser(it, Color.WHITE) }
            val bg = r.optString("background").trim().takeIf { it.isNotEmpty() }?.let { colorParser(it, Color.TRANSPARENT) }
            val bold = if (r.has("bold") && !r.isNull("bold")) r.optBoolean("bold") else null
            val italic = if (r.has("italic") && !r.isNull("italic")) r.optBoolean("italic") else null
            val letterSpacing = if (r.has("letterSpacing") && !r.isNull("letterSpacing")) {
                r.optDouble("letterSpacing", 0.0).toFloat().coerceIn(-0.2f, 2.0f)
            } else {
                null
            }
            val tf = if (r.has("fontPath") || r.has("font")) typefaceLoader(r, "$label.runs[$i]") else null
            out.add(
                TextRunSpec(
                    text = text,
                    sizePx = sizePx,
                    color = color,
                    background = bg,
                    bold = bold,
                    italic = italic,
                    letterSpacing = letterSpacing,
                    typeface = tf,
                ),
            )
        }
        return out
    }
}
