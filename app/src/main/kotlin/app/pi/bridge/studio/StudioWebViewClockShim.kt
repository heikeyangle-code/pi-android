package app.pi.bridge.studio

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal data class SeekFrameDirective(
    val statusCode: Int,
    val bandTop: Int,
    val bandBottom: Int,
    val holdUntilMs: Long = -1L,
    val holdEmpty: Boolean = false,
)

/**
 * Deterministic WebView virtual clock, WebCodecs unified video hub bootstrap, and dirty-band /
 * seek-directive parsers.
 */
internal object StudioWebViewClockShim {

    private val VIEWPORT_META_REGEX = Regex(
        """<meta\b[^>]*\bname\s*=\s*(?:"viewport"|'viewport'|viewport\b)[^>]*>""",
        setOf(RegexOption.IGNORE_CASE),
    )

    internal fun stripViewportMetaTags(html: String): String =
        VIEWPORT_META_REGEX.replace(html, "")

    internal fun isAlphaBufferTransparent(rgbaBytes: ByteArray): Boolean {
        if (rgbaBytes.size < 4 || rgbaBytes.size % 4 != 0) return false
        var i = 3
        while (i < rgbaBytes.size) {
            if ((rgbaBytes[i].toInt() and 0xFF) > 8) return false
            i += 4
        }
        return true
    }

    internal fun parseSeekFrameDirective(rawEvalResult: String?, totalHeight: Int): SeekFrameDirective {
        val raw = rawEvalResult?.trim()?.removeSurrounding("\"").orEmpty()
        if (raw.isEmpty()) return SeekFrameDirective(1, 0, totalHeight)
        var holdUntilMs = -1L
        var holdEmpty = false
        val pipeIdx = raw.indexOf("|H=")
        val base = if (pipeIdx >= 0) {
            val holdSpec = raw.substring(pipeIdx + 3)
            val commaIdx = holdSpec.indexOf(',')
            if (commaIdx > 0) {
                val parsedMs = holdSpec.substring(0, commaIdx).trim().toLongOrNull()
                val mode = holdSpec.substring(commaIdx + 1).trim()
                if (parsedMs != null && parsedMs > 0L && (mode == "E" || mode == "S")) {
                    holdUntilMs = parsedMs
                    holdEmpty = mode == "E"
                }
            }
            raw.substring(0, pipeIdx)
        } else {
            raw
        }
        if (base.isEmpty()) return SeekFrameDirective(1, 0, totalHeight)
        if (!base.contains(':')) {
            val code = base.toIntOrNull() ?: 1
            return SeekFrameDirective(code, 0, totalHeight, holdUntilMs, holdEmpty)
        }
        val parts = base.split(':')
        val code = parts[0].toIntOrNull() ?: 1
        val top = parts.getOrNull(1)?.toIntOrNull() ?: 0
        val bottom = parts.getOrNull(2)?.toIntOrNull() ?: totalHeight
        return SeekFrameDirective(code, top, bottom, holdUntilMs, holdEmpty)
    }

    internal fun computeDirtyVerticalBand(
        prevTop: Int,
        prevBottom: Int,
        currTop: Int,
        currBottom: Int,
        totalHeight: Int,
    ): IntArray {
        val h = totalHeight.coerceAtLeast(1)
        val hasPrev = prevTop >= 0 && prevBottom > prevTop
        val hasCurr = currTop >= 0 && currBottom > currTop
        if (!hasPrev && !hasCurr) return intArrayOf(0, 0)
        val rawTop = when {
            hasPrev && hasCurr -> min(prevTop, currTop)
            hasPrev -> prevTop
            else -> currTop
        }.coerceIn(0, h - 1)
        val rawBottom = when {
            hasPrev && hasCurr -> max(prevBottom, currBottom)
            hasPrev -> prevBottom
            else -> currBottom
        }.coerceIn(rawTop + 1, h)
        val alignedTop = (rawTop and 1.inv()).coerceIn(0, h - 1)
        val alignedBottom = ((rawBottom + 1) and 1.inv()).coerceIn(alignedTop + 1, h)
        return if ((alignedBottom - alignedTop) * 100 >= h * 85) {
            intArrayOf(0, h)
        } else {
            intArrayOf(alignedTop, alignedBottom)
        }
    }

    internal fun injectDeterministicClockShim(
        html: String,
        authoredW: Int,
        authoredH: Int,
        renderW: Int,
        renderH: Int,
        transparentBg: Boolean,
        disableWillChange: Boolean = transparentBg,
        reportDirtyBand: Boolean = disableWillChange,
        atlasTileStampH: Int = 0,
        videoHubManifestJson: String = "",
        mountLocalVideoHub: Boolean = false,
        atlasManagedVideo: Boolean = false,
        maxVideoCanvasDim: Int = 1920,
        fps: Int = 30,
    ): String {
        val sx = renderW.toDouble() / authoredW.coerceAtLeast(1).toDouble()
        val sy = renderH.toDouble() / authoredH.coerceAtLeast(1).toDouble()
        val safeStampH = atlasTileStampH.coerceAtLeast(0)
        val htmlH = renderH + safeStampH
        val bgCss = if (transparentBg) "background:transparent!important;background-color:transparent!important;background-image:none!important;" else ""
        val transparentOverlayRules = if (transparentBg) {
            "[data-composition-id]{background:transparent!important;background-color:transparent!important;background-image:none!important;}\nvideo{visibility:hidden!important;background:transparent!important;}\n"
        } else {
            ""
        }
        val willChangeRule = if (disableWillChange) {
            "*,*::before,*::after{will-change:auto!important;}\n"
        } else {
            ""
        }
        val hasScale = abs(sx - 1.0) > 0.002 || abs(sy - 1.0) > 0.002
        val bodyTransformCss = when {
            hasScale && safeStampH > 0 -> "contain:layout!important;transform-origin:0 0!important;transform:scale($sx,$sy)!important;"
            hasScale -> "transform-origin:0 0!important;transform:scale($sx,$sy)!important;"
            safeStampH > 0 -> "contain:layout!important;"
            else -> ""
        }
        val transparentBgFlag = if (transparentBg) "true" else "false"
        val reportDirtyBandFlag = if (reportDirtyBand) "true" else "false"
        val atlasManagedFlag = if (atlasManagedVideo) "true" else "false"
        val hasUnifiedVideo = atlasManagedVideo || (mountLocalVideoHub && videoHubManifestJson.isNotBlank()) || html.contains("data-pi-video=\"1\"")
        val videoSurfaceCss = if (hasUnifiedVideo) {
            "canvas:where([data-pi-video=\"1\"]){display:inline-block;vertical-align:top;}\n"
        } else {
            ""
        }
        val lowerHtml = html.lowercase(java.util.Locale.US)
        val needsPretext = lowerHtml.contains("pretext") || lowerHtml.contains("fittextfontsize")
        val needsColorGrading = lowerHtml.contains("data-color-grading") || lowerHtml.contains("data-color-group") || lowerHtml.contains("<hf-color-group")
        val needsVfx = lowerHtml.contains("data-vfx-chain")
        val lazyRuntimeTags = buildString {
            if (needsPretext) {
                append("<script data-pi-runtime=\"pretext\" src=\"/pi-runtime/hf-pretext.js\"></script>\n")
            }
            if (needsColorGrading) {
                append("<script data-pi-runtime=\"color-grading\" src=\"/pi-runtime/hf-color-grading.js\"></script>\n")
                append("<script data-pi-runtime=\"color-grading-init\">try{if(window.__piHfColorGrading&&window.__piHfColorGrading.installAuthoredOpacityCapture){window.__piHfColorGrading.installAuthoredOpacityCapture();}}catch(_){}</script>\n")
            }
            if (needsVfx) {
                append("<script data-pi-runtime=\"vfx\" src=\"/pi-runtime/hf-vfx.js\"></script>\n")
            }
        }
        val domCompatBlock = if (hasUnifiedVideo) StudioClockWebCodecsJs.DOM_COMPAT_SCRIPT else ""
        val localHubBlock = if (mountLocalVideoHub && videoHubManifestJson.isNotBlank()) {
            val safeManifest = videoHubManifestJson
                .replace("</", "<\\/")
                .replace("\u2028", "\\u2028")
                .replace("\u2029", "\\u2029")
            """
${StudioClockWebCodecsJs.VIDEO_HUB_SCRIPT}
window.__piVideoHub = window.__piCreateVideoHub($safeManifest, { maxCanvasDim: ${maxVideoCanvasDim.coerceIn(128, 4096)} });
"""
        } else {
            ""
        }
        val safeFps = fps.coerceIn(1, 120)
        val shim = """
<style data-pi-studio-shim="1">
html{margin:0!important;padding:0!important;width:${renderW}px!important;height:${htmlH}px!important;overflow:hidden!important;$bgCss}
body{margin:0!important;padding:0!important;width:${authoredW}px!important;height:${authoredH}px!important;overflow:hidden!important;$bgCss$bodyTransformCss}
${willChangeRule}${transparentOverlayRules}${videoSurfaceCss}[data-hidden]:not([data-hidden="false"]){display:none!important;}
hf-audio-group{display:contents!important;}hf-audio-group[data-hidden]{display:none!important;}
.pi-hf-clip-hidden{display:none!important;visibility:hidden!important;opacity:0!important;pointer-events:none!important;}
</style>
$lazyRuntimeTags<script data-pi-studio-shim="1">
$domCompatBlock
$localHubBlock
window.__HF_FPS = $safeFps;
(function(){
  var __piTransparentBg = $transparentBgFlag;
  var __piReportDirtyBand = $reportDirtyBandFlag;
  var __piRenderW = $renderW;
  var __piRenderH = $renderH;
  var __piStampH = $safeStampH;
  window.__piAtlasManagedVideo = $atlasManagedFlag;
${StudioClockCoreJs.SCRIPT}
${StudioClockSeekJs.SCRIPT}
</script>
""".trimIndent()
        val sanitizedHtml = stripViewportMetaTags(html)
        val headClose = sanitizedHtml.indexOf("</head>", ignoreCase = true)
        return if (headClose >= 0) {
            sanitizedHtml.substring(0, headClose) + shim + sanitizedHtml.substring(headClose)
        } else {
            "<!doctype html><html><head>$shim</head><body>$sanitizedHtml</body></html>"
        }
    }
}
