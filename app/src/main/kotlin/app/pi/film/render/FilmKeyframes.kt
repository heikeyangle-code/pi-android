package app.pi.film.render

import app.pi.film.doc.FilmClip
import kotlin.math.abs

/**
 * Film-level CSS `@keyframes` (from film.html `<style>`) evaluated for a clip's `animation` at the clip's
 * own time (SPEC §1: "How a picture moves is CSS animation ... runs on the clip's own time, 0 at its `at`").
 *
 * Supports the properties a clip animation may change: `translate`, `scale`, `rotate`, `opacity`
 * (and `animation-timing-function` per stop). Timing: linear / ease / ease-in / ease-out /
 * ease-in-out / cubic-bezier() / steps().
 */
data class FilmAnimationState(
    val translateX: Float = 0f,
    val translateY: Float = 0f,
    val scaleX: Float = 1f,
    val scaleY: Float = 1f,
    val rotateDeg: Float = 0f,
    val opacity: Float = 1f,
)

data class FilmKeyframeStop(
    val offset: Float,
    val props: Map<String, String>,
    val easing: String? = null,
)

data class FilmKeyframes(
    val name: String,
    val stops: List<FilmKeyframeStop>,
)

data class FilmClipAnimation(
    val name: String,
    val durationSec: Float,
    val delaySec: Float = 0f,
    val timingFunction: String = "ease",
    val iterationCount: Float = 1f,
    val direction: String = "normal",
    val fillMode: String = "none",
)

object FilmKeyframesParser {

    private val KEYFRAMES_RE = Regex("@keyframes\\s+([A-Za-z0-9_-]+)\\s*\\{", RegexOption.IGNORE_CASE)

    fun parseAll(headCss: String): Map<String, FilmKeyframes> {
        if (!headCss.contains("@keyframes", ignoreCase = true)) return emptyMap()
        val out = LinkedHashMap<String, FilmKeyframes>()
        var from = 0
        while (true) {
            val m = KEYFRAMES_RE.find(headCss, from) ?: break
            val name = m.groupValues[1]
            var depth = 1
            var i = m.range.last + 1
            val bodyStart = i
            while (i < headCss.length && depth > 0) {
                when (headCss[i]) {
                    '{' -> depth++
                    '}' -> depth--
                }
                i++
            }
            val body = headCss.substring(bodyStart, (i - 1).coerceAtLeast(bodyStart))
            val stops = parseStops(body)
            if (stops.isNotEmpty()) out[name] = FilmKeyframes(name, stops)
            from = i
        }
        return out
    }

    private fun parseStops(body: String): List<FilmKeyframeStop> {
        val stops = ArrayList<FilmKeyframeStop>()
        var i = 0
        val n = body.length
        while (i < n) {
            while (i < n && body[i].isWhitespace()) i++
            if (i >= n) break
            val open = body.indexOf('{', i)
            if (open < 0) break
            val selector = body.substring(i, open).trim()
            val close = body.indexOf('}', open)
            if (close < 0) break
            val decls = body.substring(open + 1, close)
            val props = LinkedHashMap<String, String>()
            var easing: String? = null
            for (d in decls.split(';')) {
                val idx = d.indexOf(':')
                if (idx <= 0) continue
                val k = d.substring(0, idx).trim().lowercase()
                val v = d.substring(idx + 1).trim()
                if (k.isEmpty() || v.isEmpty()) continue
                if (k == "animation-timing-function") easing = v else props[k] = v
            }
            for (sel in selector.split(',')) {
                val off = parseOffset(sel.trim()) ?: continue
                stops.add(FilmKeyframeStop(off, props, easing))
            }
            i = close + 1
        }
        return stops.sortedBy { it.offset }
    }

    private fun parseOffset(raw: String): Float? {
        val s = raw.trim().lowercase()
        return when {
            s == "from" -> 0f
            s == "to" -> 1f
            s.endsWith("%") -> s.dropLast(1).trim().toFloatOrNull()?.div(100f)?.coerceIn(0f, 1f)
            else -> s.toFloatOrNull()?.takeIf { it in 0f..1f }
        }
    }

    /** Parses a clip's `animation` shorthand (first animation in the list). */
    fun parseAnimation(style: String?): FilmClipAnimation? {
        if (style.isNullOrBlank()) return null
        val m = Regex("""(?:^|;)\s*animation\s*:\s*([^;]+)""", RegexOption.IGNORE_CASE).find(style) ?: return null
        val first = m.groupValues[1].split(',').firstOrNull()?.trim().orEmpty()
        if (first.isEmpty()) return null
        var name: String? = null
        var duration = 0f
        var delay = 0f
        var timing = "ease"
        var iterations = 1f
        var direction = "normal"
        var fill = "none"
        var timeCount = 0
        for (tok in first.split(Regex("\\s+"))) {
            val low = tok.lowercase()
            val time = parseTime(low)
            if (time != null) {
                if (timeCount == 0) duration = time else if (timeCount == 1) delay = time
                timeCount++
                continue
            }
            when {
                low == "linear" || low == "ease" || low == "ease-in" || low == "ease-out" || low == "ease-in-out" ||
                    low.startsWith("cubic-bezier(") || low.startsWith("steps(") -> timing = low
                low == "infinite" -> iterations = Float.POSITIVE_INFINITY
                low.toFloatOrNull() != null -> iterations = low.toFloatOrNull()!!
                low == "normal" || low == "reverse" || low == "alternate" || low == "alternate-reverse" -> direction = low
                low == "none" || low == "forwards" || low == "backwards" || low == "both" -> fill = low
                low == "running" || low == "paused" -> Unit
                else -> if (name == null) name = tok
            }
        }
        val animName = name ?: return null
        if (duration <= 0f) return null
        return FilmClipAnimation(
            name = animName,
            durationSec = duration,
            delaySec = delay,
            timingFunction = timing,
            iterationCount = iterations,
            direction = direction,
            fillMode = fill,
        )
    }

    private fun parseTime(raw: String): Float? = when {
        raw.endsWith("ms") -> raw.dropLast(2).toFloatOrNull()?.div(1000f)
        raw.endsWith("s") -> raw.dropLast(1).toFloatOrNull()
        else -> null
    }

    /** Evaluates a clip's animation at clip-local film seconds [localSec]. */
    fun evaluate(
        animation: FilmClipAnimation?,
        keyframes: Map<String, FilmKeyframes>,
        localSec: Float,
    ): FilmAnimationState {
        if (animation == null) return FilmAnimationState()
        val kf = keyframes[animation.name] ?: return FilmAnimationState()
        if (kf.stops.isEmpty()) return FilmAnimationState()
        var t = localSec - animation.delaySec
        if (t < 0f) {
            if (animation.fillMode == "backwards" || animation.fillMode == "both") t = 0f else return FilmAnimationState()
        }
        var iter = t / animation.durationSec
        if (iter < 0f) iter = 0f
        if (animation.iterationCount.isFinite() && iter >= animation.iterationCount) {
            if (animation.fillMode == "forwards" || animation.fillMode == "both") {
                iter = animation.iterationCount
            } else {
                return FilmAnimationState()
            }
        }
        val iterIndex = kotlin.math.floor(iter).toInt()
        var progress = iter - iterIndex
        val dir = animation.direction
        if (dir == "reverse" || (dir == "alternate" && iterIndex % 2 == 1) || (dir == "alternate-reverse" && iterIndex % 2 == 0)) {
            progress = 1f - progress
        }
        // Find the surrounding stops.
        val stops = kf.stops
        val first = stops.first()
        val last = stops.last()
        if (progress <= first.offset) {
            return stateFromProps(first.props, FilmAnimationState())
        }
        if (progress >= last.offset) {
            return stateFromProps(last.props, FilmAnimationState())
        }
        var i = 0
        while (i < stops.lastIndex && stops[i + 1].offset < progress) i++
        val a = stops[i]
        val b = stops[i + 1]
        val span = (b.offset - a.offset).coerceAtLeast(1e-6f)
        val rawU = ((progress - a.offset) / span).coerceIn(0f, 1f)
        val easing = a.easing ?: animation.timingFunction
        val u = ease(rawU, easing)
        val baseA = stateFromProps(a.props, FilmAnimationState())
        val baseB = stateFromProps(b.props, baseA)
        return FilmAnimationState(
            translateX = baseA.translateX + (baseB.translateX - baseA.translateX) * u,
            translateY = baseA.translateY + (baseB.translateY - baseA.translateY) * u,
            scaleX = baseA.scaleX + (baseB.scaleX - baseA.scaleX) * u,
            scaleY = baseA.scaleY + (baseB.scaleY - baseA.scaleY) * u,
            rotateDeg = baseA.rotateDeg + (baseB.rotateDeg - baseA.rotateDeg) * u,
            opacity = baseA.opacity + (baseB.opacity - baseA.opacity) * u,
        )
    }

    private fun stateFromProps(props: Map<String, String>, base: FilmAnimationState): FilmAnimationState {
        var st = base
        props["translate"]?.let { v ->
            val parts = v.split(Regex("\\s+")).filter { it.isNotBlank() }
            val x = parseLength(parts.getOrNull(0)) ?: 0f
            val y = parseLength(parts.getOrNull(1)) ?: 0f
            st = st.copy(translateX = x, translateY = y)
        }
        props["scale"]?.let { v ->
            val parts = v.split(Regex("\\s+")).filter { it.isNotBlank() }
            val sx = parts.getOrNull(0)?.toFloatOrNull() ?: 1f
            val sy = parts.getOrNull(1)?.toFloatOrNull() ?: sx
            st = st.copy(scaleX = sx, scaleY = sy)
        }
        props["rotate"]?.let { v ->
            val deg = v.removeSuffix("deg").trim().toFloatOrNull() ?: 0f
            st = st.copy(rotateDeg = deg)
        }
        props["opacity"]?.let { v ->
            val o = v.toFloatOrNull() ?: 1f
            st = st.copy(opacity = o.coerceIn(0f, 1f))
        }
        return st
    }

    /** Parses a stage length: px or bare number (vw/vh handled by caller where stage is known). */
    private fun parseLength(raw: String?): Float? {
        if (raw.isNullOrBlank()) return null
        val s = raw.trim().lowercase()
        return when {
            s.endsWith("px") -> s.dropLast(2).trim().toFloatOrNull()
            s.endsWith("vw") -> s.dropLast(2).trim().toFloatOrNull()?.let { it * 19.2f } // 1920 stage default
            s.endsWith("vh") -> s.dropLast(2).trim().toFloatOrNull()?.let { it * 10.8f } // 1080 stage default
            else -> s.toFloatOrNull()
        }
    }

    /** Evaluates a clip's animation with stage-relative vw/vh resolved against the actual stage size. */
    fun evaluateForStage(
        animation: FilmClipAnimation?,
        keyframes: Map<String, FilmKeyframes>,
        localSec: Float,
        stageWidth: Float,
        stageHeight: Float,
    ): FilmAnimationState {
        if (animation == null) return FilmAnimationState()
        val kf = keyframes[animation.name] ?: return FilmAnimationState()
        // Resolve vw/vh by re-evaluating props with stage scale: temporarily map lengths.
        if (!kf.stops.any { s -> s.props.values.any { it.contains("vw") || it.contains("vh") } }) {
            return evaluate(animation, keyframes, localSec)
        }
        val scaled = FilmKeyframes(
            kf.name,
            kf.stops.map { stop ->
                stop.copy(props = stop.props.mapValues { (k, v) ->
                    if (k == "translate") {
                        v.split(Regex("\\s+")).filter { it.isNotBlank() }.joinToString(" ") { part ->
                            val s = part.lowercase()
                            when {
                                s.endsWith("vw") -> "${(s.dropLast(2).toFloatOrNull() ?: 0f) * stageWidth / 100f}px"
                                s.endsWith("vh") -> "${(s.dropLast(2).toFloatOrNull() ?: 0f) * stageHeight / 100f}px"
                                else -> part
                            }
                        }
                    } else v
                })
            },
        )
        return evaluate(animation, mapOf(scaled.name to scaled), localSec)
    }

    fun ease(u: Float, spec: String): Float {
        val s = spec.trim().lowercase()
        return when {
            s == "linear" -> u
            s == "ease" -> cubicBezier(u, 0.25f, 0.1f, 0.25f, 1f)
            s == "ease-in" -> cubicBezier(u, 0.42f, 0f, 1f, 1f)
            s == "ease-out" -> cubicBezier(u, 0f, 0f, 0.58f, 1f)
            s == "ease-in-out" -> cubicBezier(u, 0.42f, 0f, 0.58f, 1f)
            s.startsWith("cubic-bezier(") -> {
                val nums = s.substringAfter("(").substringBefore(")").split(',').mapNotNull { it.trim().toFloatOrNull() }
                if (nums.size == 4) cubicBezier(u, nums[0], nums[1], nums[2], nums[3]) else u
            }
            s.startsWith("steps(") -> {
                val n = s.substringAfter("(").substringBefore(")").split(',').first().trim().toIntOrNull() ?: 1
                if (n <= 1) 0f else kotlin.math.floor(u * n).coerceIn(0f, n - 1f) / (n - 1f)
            }
            else -> u
        }
    }

    /** Solves CSS cubic-bezier(x1,y1,x2,y2) for input progress [u] (x). */
    private fun cubicBezier(u: Float, x1: Float, y1: Float, x2: Float, y2: Float): Float {
        if (abs(x1 - y1) < 1e-5f && abs(x2 - y2) < 1e-5f) return u
        fun bx(t: Float): Float = 3f * (1 - t) * (1 - t) * t * x1 + 3f * (1 - t) * t * t * x2 + t * t * t
        fun by(t: Float): Float = 3f * (1 - t) * (1 - t) * t * y1 + 3f * (1 - t) * t * t * y2 + t * t * t
        fun dbx(t: Float): Float = 3f * (1 - t) * (1 - t) * x1 + 6f * (1 - t) * t * (x2 - x1) + 3f * t * t * (1 - x2)
        var t = u
        repeat(8) {
            val x = bx(t) - u
            if (abs(x) < 1e-5f) return by(t)
            val d = dbx(t)
            if (abs(d) < 1e-6f) return by(t)
            t = (t - x / d).coerceIn(0f, 1f)
        }
        return by(t)
    }

    /**
     * Serializes a clip's animation + its resolved keyframe stops for the page prelude evaluator
     * (`window.__piFilmClipAnim`), resolving `vw`/`vh` against the real stage size.
     */
    fun toJsJson(clip: FilmClip, keyframes: Map<String, FilmKeyframes>, stageWidth: Float, stageHeight: Float): String {
        val anim = parseAnimation(clip.style) ?: return "null"
        val kf = keyframes[anim.name] ?: return "null"
        if (kf.stops.isEmpty()) return "null"
        fun resolvedProps(stop: FilmKeyframeStop): FilmAnimationState {
            val props = HashMap<String, String>()
            for ((k, v) in stop.props) {
                props[k] = if (k == "translate") {
                    v.split(Regex("\\s+")).filter { it.isNotBlank() }.joinToString(" ") { part ->
                        val s = part.lowercase()
                        when {
                            s.endsWith("vw") -> "${(s.dropLast(2).toFloatOrNull() ?: 0f) * stageWidth / 100f}px"
                            s.endsWith("vh") -> "${(s.dropLast(2).toFloatOrNull() ?: 0f) * stageHeight / 100f}px"
                            else -> part
                        }
                    }
                } else v
            }
            return stateFromProps(props, FilmAnimationState())
        }
        val stopsJson = kf.stops.joinToString(",") { stop ->
            val st = resolvedProps(stop)
            val ease = stop.easing ?: anim.timingFunction
            """{"o":${stop.offset},"tx":${st.translateX},"ty":${st.translateY},"sx":${st.scaleX},"sy":${st.scaleY},"r":${st.rotateDeg},"op":${st.opacity},"e":${org.json.JSONObject.quote(ease)}}"""
        }
        return """{"duration":${anim.durationSec},"delay":${anim.delaySec},"timing":${org.json.JSONObject.quote(anim.timingFunction)},"iterations":${if (anim.iterationCount.isFinite()) anim.iterationCount else -1},"direction":${org.json.JSONObject.quote(anim.direction)},"fill":${org.json.JSONObject.quote(anim.fillMode)},"stops":[$stopsJson]}"""
    }

    /** Convenience: clip animation state at film time [timeSec] (clip-local, film's time). */
    fun stateForClip(
        clip: FilmClip,
        keyframes: Map<String, FilmKeyframes>,
        timeSec: Double,
        stageWidth: Float,
        stageHeight: Float,
    ): FilmAnimationState {
        val anim = parseAnimation(clip.style)
        if (anim == null) return FilmAnimationState()
        val local = (timeSec - clip.atSec).toFloat().coerceAtLeast(0f)
        return evaluateForStage(anim, keyframes, local, stageWidth, stageHeight)
    }
}
