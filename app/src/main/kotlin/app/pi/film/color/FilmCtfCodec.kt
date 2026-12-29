package app.pi.film.color

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.pow

/** 1:1 port of OpenFilm `color/ctf.mjs`: .ctf/.clf XML reader and Iridas .cube reader into [FilmColorOp] lists. */
object FilmCtfCodec {
    private class XmlEl(val name: String, val attrs: MutableMap<String, String>, val children: MutableList<XmlEl>, var text: String, val line: Int) {
        val key: String get() = name.lowercase()
    }

    private val ENTITIES = mapOf("lt" to "<", "gt" to ">", "amp" to "&", "quot" to "\"", "apos" to "'")

    private fun decodeEntities(s: String): String {
        if (!s.contains('&')) return s
        return Regex("&(#x[0-9a-f]+|#[0-9]+|[a-z]+);", RegexOption.IGNORE_CASE).replace(s) { m ->
            val e = m.groupValues[1]
            if (e.startsWith("#")) {
                val cp = if (e.length > 1 && (e[1] == 'x' || e[1] == 'X')) e.substring(2).toIntOrNull(16) else e.substring(1).toIntOrNull()
                if (cp != null) String(Character.toChars(cp)) else m.value
            } else {
                ENTITIES[e.lowercase()] ?: m.value
            }
        }
    }

    private fun readXml(text: String): XmlEl {
        val stack = ArrayList<XmlEl>()
        var root: XmlEl? = null
        var i = 0
        fun lineAt(at: Int): Int = text.substring(0, at.coerceIn(0, text.length)).count { it == '\n' } + 1
        fun fail(msg: String, at: Int): Nothing = throw IllegalArgumentException("XML line ${lineAt(at)}: $msg")
        while (i < text.length) {
            val lt = text.indexOf('<', i)
            val chunk = text.substring(i, if (lt < 0) text.length else lt)
            if (stack.isNotEmpty()) stack.last().text += decodeEntities(chunk)
            else if (chunk.trim().isNotEmpty() && root != null) fail("text after the root element", i)
            if (lt < 0) break
            when {
                text.startsWith("<!--", lt) -> {
                    val end = text.indexOf("-->", lt + 4)
                    if (end < 0) fail("unclosed comment", lt)
                    i = end + 3
                }
                text.startsWith("<![CDATA[", lt) -> {
                    val end = text.indexOf("]]>", lt + 9)
                    if (end < 0) fail("unclosed CDATA", lt)
                    if (stack.isNotEmpty()) stack.last().text += text.substring(lt + 9, end)
                    i = end + 3
                }
                text.startsWith("<?", lt) -> {
                    val end = text.indexOf("?>", lt + 2)
                    if (end < 0) fail("unclosed processing instruction", lt)
                    i = end + 2
                }
                text.startsWith("<!", lt) -> {
                    val end = text.indexOf('>', lt + 2)
                    if (end < 0) fail("unclosed declaration", lt)
                    i = end + 1
                }
                text.getOrNull(lt + 1) == '/' -> {
                    val end = text.indexOf('>', lt)
                    if (end < 0) fail("unclosed end tag", lt)
                    val name = text.substring(lt + 2, end).trim()
                    val open = if (stack.isNotEmpty()) stack.removeAt(stack.size - 1) else null
                    if (open == null || open.name != name) fail("</$name> does not close <${open?.name ?: ""}>", lt)
                    i = end + 1
                }
                else -> {
                    val tag = Regex("^<([A-Za-z_][\\w.:-]*)").find(text.substring(lt, minOf(lt + 200, text.length)))
                        ?: fail("malformed tag", lt)
                    val el = XmlEl(tag.groupValues[1], HashMap(), ArrayList(), "", lineAt(lt))
                    var j = lt + tag.value.length
                    val attrRe = Regex("\\s*([A-Za-z_][\\w.:-]*)\\s*=\\s*(\"([^\"]*)\"|'([^']*)')|\\s*(/?)>")
                    while (true) {
                        val m = attrRe.matchAt(text, j) ?: fail("malformed attributes in <${el.name}>", j)
                        j += m.value.length
                        val name = m.groups[1]?.value
                        if (name == null) {
                            if (stack.isNotEmpty()) stack.last().children.add(el)
                            else if (root != null) fail("a second root element", lt)
                            else root = el
                            if (m.groups[5]?.value != "/") stack.add(el)
                            break
                        }
                        el.attrs[name.lowercase()] = decodeEntities(m.groups[3]?.value ?: m.groups[4]?.value ?: "")
                    }
                    i = j
                }
            }
        }
        if (stack.isNotEmpty()) throw IllegalArgumentException("<${stack.last().name}> is not closed")
        return root ?: throw IllegalArgumentException("XML: no root element")
    }

    private fun numbers(text: String, where: String): DoubleArray {
        val out = ArrayList<Double>()
        for (tok in text.split(Regex("[\\s,]+"))) {
            if (tok.isEmpty()) continue
            val t = tok.lowercase()
            val v = when (t) {
                "nan" -> Double.NaN
                "inf", "+inf", "infinity", "+infinity" -> Double.POSITIVE_INFINITY
                "-inf", "-infinity" -> Double.NEGATIVE_INFINITY
                else -> tok.toDoubleOrNull() ?: throw IllegalArgumentException("$where: '$tok' is not a number")
            }
            out.add(v)
        }
        return out.toDoubleArray()
    }

    private fun scalarAttr(el: XmlEl, name: String, fallback: Double? = null): Double {
        val raw = el.attrs[name.lowercase()]
        if (raw == null) {
            if (fallback == null) throw IllegalArgumentException("<${el.name}> (line ${el.line}) needs the attribute '$name'")
            return fallback
        }
        val v = numbers(raw, "<${el.name}> $name")
        if (v.size != 1) throw IllegalArgumentException("<${el.name}> $name must be a single number")
        return v[0]
    }

    private fun child(el: XmlEl, key: String): XmlEl? = el.children.firstOrNull { it.key == key }
    private fun childrenOf(el: XmlEl, key: String): List<XmlEl> = el.children.filter { it.key == key }
    private fun same(a: String, b: String): Boolean = a.equals(b, ignoreCase = true)
    private val METADATA = setOf("description", "inputdescriptor", "outputdescriptor", "info", "id", "dynamicparameter")
    private val BIT_DEPTH_MAX = mapOf("8i" to 255.0, "10i" to 1023.0, "12i" to 4095.0, "16i" to 65535.0, "16f" to 1.0, "32f" to 1.0)
    private const val MAX_LUT1D = 300000
    private const val MAX_LUT3D = 129

    fun parseColorTransform(text: String, name: String): List<FilmColorOp> {
        val ext = Regex("\\.([a-z0-9]+)$", RegexOption.IGNORE_CASE).find(name)?.groupValues?.get(1)?.lowercase()
        return when (ext) {
            "cube" -> parseCube(text)
            "ctf" -> parseCtf(text, false)
            "clf" -> parseCtf(text, true)
            else -> throw IllegalArgumentException("$name: not a color transform file (.ctf, .clf or .cube)")
        }
    }

    private fun version(s: String): Int {
        val m = Regex("^\\s*(\\d+)(?:\\.(\\d+))?(?:\\.(\\d+))?\\s*$").matchEntire(s)
            ?: throw IllegalArgumentException("ProcessList: bad version '$s'")
        return m.groupValues[1].toInt() * 1000 + (m.groupValues[2].toIntOrNull() ?: 0)
    }

    private data class Ctx(val version: Int, val clf: Boolean, val inMax: Double, val outMax: Double)

    fun parseCtf(text: String, clfOption: Boolean = false): List<FilmColorOp> {
        val root = readXml(text)
        if (root.key != "processlist") throw IllegalArgumentException("CTF: the root element is <${root.name}>, not <ProcessList>")
        var clf = clfOption
        var ver = 1002
        val a = root.attrs
        val smpte = Regex("^http://www\\.smpte-ra\\.org/ns/2136-10/\\d{4}").containsMatchIn(a["xmlns"] ?: "")
        a["version"]?.let { ver = version(it) }
        if (a["compclfversion"] != null || smpte) {
            clf = true
            val clfVersion = a["compclfversion"]?.let { version(it) } ?: 3000
            if (clfVersion > 3000) throw IllegalArgumentException("CLF: unsupported compCLFversion '${a["compclfversion"]}'")
            ver = if (clfVersion <= 2000) 1007 else 2000
        }
        val ops = ArrayList<FilmColorOp>()
        var prevOutDepth = ""
        for (el in root.children) {
            if (el.key in METADATA) continue
            val inDepth = (el.attrs["inbitdepth"] ?: "").lowercase()
            val outDepth = (el.attrs["outbitdepth"] ?: "").lowercase()
            val inMax = BIT_DEPTH_MAX[inDepth]
                ?: throw IllegalArgumentException("<${el.name}> (line ${el.line}): inBitDepth '${el.attrs["inbitdepth"] ?: ""}' is missing or unknown")
            val outMax = BIT_DEPTH_MAX[outDepth]
                ?: throw IllegalArgumentException("<${el.name}> (line ${el.line}): outBitDepth '${el.attrs["outbitdepth"] ?: ""}' is missing or unknown")
            if (prevOutDepth.isNotEmpty() && prevOutDepth != inDepth) {
                throw IllegalArgumentException("<${el.name}> (line ${el.line}): inBitDepth '$inDepth' does not match the previous op's outBitDepth '$prevOutDepth'")
            }
            prevOutDepth = outDepth
            val ctx = Ctx(ver, clf, inMax, outMax)
            val op = when (el.key) {
                "matrix" -> readMatrix(el, ctx)
                "range" -> readRange(el, ctx)
                "log" -> readLog(el, ctx)
                "exponent", "gamma" -> readExponent(el, ctx)
                "asc_cdl" -> readCdl(el)
                "exposurecontrast" -> readExposureContrast(el)
                "gradingprimary" -> readGradingPrimary(el)
                "gradingtone" -> readGradingTone(el)
                "gradingrgbcurve" -> readGradingRgbCurve(el)
                "gradinghuecurve" -> readGradingHueCurve(el)
                "fixedfunction" -> readFixedFunction(el)
                "lut1d" -> readLut1D(el, ctx)
                "lut3d" -> readLut3D(el, ctx)
                else -> throw IllegalArgumentException("CTF: unsupported element <${el.name}> (line ${el.line})")
            }
            ops.add(op)
        }
        val keyEl = root.children.firstOrNull { it.key == "info" && it.attrs["name"] == "key" }
        if (keyEl != null && ops.isNotEmpty()) {
            val key = keyFromAttrs(keyEl.attrs) ?: return ops
            val wrapper = FilmColorOp("keyed")
            wrapper.key = key
            wrapper.keyedOps = ops
            return listOf(wrapper)
        }
        return ops
    }

    private fun keyFromAttrs(attrs: Map<String, String>): FilmColorKey? {
        val color = (attrs["color"] ?: "").trim().split(Regex("\\s+")).mapNotNull { it.toDoubleOrNull() }
        if (color.size != 3) return null
        fun n(name: String, def: Double): Double {
            val v = attrs[name]?.toDoubleOrNull() ?: return def
            return minOf(100.0, maxOf(0.0, v))
        }
        return FilmColorKey(
            color = color.toDoubleArray(),
            hue = n("hue", 15.0), saturation = n("saturation", 40.0), brightness = n("brightness", 60.0),
            soft = n("soft", 30.0), invert = attrs["invert"] == "true",
        )
    }

    private fun readArray(el: XmlEl): Pair<DoubleArray, DoubleArray> {
        val array = child(el, "array") ?: throw IllegalArgumentException("the <Array> element is missing")
        val dim = numbers(array.attrs["dim"] ?: "", "Array dim")
        if (dim.isEmpty()) throw IllegalArgumentException("the Array has no dim")
        return dim to numbers(array.text, "Array")
    }

    private fun readMatrix(el: XmlEl, ctx: Ctx): FilmColorOp {
        val (dim, values) = readArray(el)
        val rows: Int
        val cols: Int
        if (ctx.version <= 1002) {
            if (dim.size != 3 || dim[0] != dim[1] || dim[2] != 3.0 || (dim[0] != 3.0 && dim[0] != 4.0)) {
                throw IllegalArgumentException("bad Matrix dim '${dim.joinToString(" ")}'")
            }
            rows = dim[0].toInt(); cols = rows
        } else {
            if ((dim.size != 2 && dim.size != 3) || (dim.size == 3 && dim[0] != dim[2])) {
                throw IllegalArgumentException("bad Matrix dim '${dim.joinToString(" ")}'")
            }
            rows = dim[0].toInt(); cols = dim[1].toInt()
            val ok = (rows == 3 && (cols == 3 || cols == 4)) || (rows == 4 && (cols == 4 || cols == 5))
            if (!ok) throw IllegalArgumentException("bad Matrix dim '${dim.joinToString(" ")}'")
        }
        if (values.size != rows * cols) throw IllegalArgumentException("expected ${rows}x${cols} Array values, found ${values.size}")
        fun at(r: Int, c: Int): Double = values[r * cols + c]
        val matrix = DoubleArray(9)
        val offset = DoubleArray(3)
        for (r in 0..2) {
            matrix[r * 3] = at(r, 0); matrix[r * 3 + 1] = at(r, 1); matrix[r * 3 + 2] = at(r, 2)
            offset[r] = if (cols == 4) at(r, 3) else if (cols == 5) at(r, 3) + at(r, 4) else 0.0
        }
        val s = ctx.inMax / ctx.outMax
        val op = FilmColorOp("matrix")
        op.matrix = DoubleArray(9) { matrix[it] * s }
        op.offset = DoubleArray(3) { offset[it] / ctx.outMax }
        return op
    }

    private fun readRange(el: XmlEl, ctx: Ctx): FilmColorOp {
        fun value(key: String): Double? {
            val c = child(el, key) ?: return null
            val v = numbers(c.text, c.name)
            if (v.size != 1) throw IllegalArgumentException("${c.name}: a single value is required")
            return v[0]
        }
        val minIn = value("mininvalue")?.div(ctx.inMax)
        val maxIn = value("maxinvalue")?.div(ctx.inMax)
        val minOut = value("minoutvalue")?.div(ctx.outMax)
        val maxOut = value("maxoutvalue")?.div(ctx.outMax)
        if ((minIn == null) != (minOut == null)) throw IllegalArgumentException("In and out minimum limits must be both set or both missing")
        if ((maxIn == null) != (maxOut == null)) throw IllegalArgumentException("In and out maximum limits must be both set or both missing")
        if (minIn == null && maxIn == null) throw IllegalArgumentException("At least minimum or maximum limits must be set")
        if (minIn != null && maxIn != null && minOut != null && maxOut != null) {
            if (minIn > maxIn) throw IllegalArgumentException("maximum input value is less than minimum input value")
            if (minOut > maxOut) throw IllegalArgumentException("maximum output value is less than minimum output value")
            if (abs(maxIn - minIn) < 1e-6) throw IllegalArgumentException("maxInValue is too close to minInValue")
        }
        val noClamp = ctx.version >= 1007 && same(el.attrs["style"] ?: "", "noClamp")
        if (noClamp) {
            if (minIn == null || maxIn == null || minOut == null || maxOut == null) {
                throw IllegalArgumentException("Non-clamping Range min & max values have to be set")
            }
            val k = (maxOut - minOut) / (maxIn - minIn)
            val o = minOut - k * minIn
            val op = FilmColorOp("matrix")
            op.matrix = doubleArrayOf(k, 0.0, 0.0, 0.0, k, 0.0, 0.0, 0.0, k)
            op.offset = doubleArrayOf(o, o, o)
            return op
        }
        val op = FilmColorOp("range")
        op.minIn = minIn; op.maxIn = maxIn; op.minOut = minOut; op.maxOut = maxOut
        return op
    }

    private fun cineonToParams(c: DoubleArray): DoubleArray {
        val gamma = c[0]; val refWhite = c[1]; val refBlack = c[2]; val highlight = c[3]; val shadow = c[4]
        if (!(gamma > 0.01)) throw IllegalArgumentException("Log: Invalid gamma value '$gamma', gamma should be greater than 0.01")
        if (!(refWhite > refBlack)) throw IllegalArgumentException("Log: refWhite should be greater than refBlack")
        if (!(highlight > shadow)) throw IllegalArgumentException("Log: highlight should be greater than shadow")
        val range = 0.002 * 1023
        val multFactor = range / gamma
        val tmp = minOf(((refBlack - refWhite) / 1023) * multFactor, -0.0001)
        val gain = (highlight - shadow) / (1 - 10.0.pow(tmp))
        val offset = gain - (highlight - shadow)
        return doubleArrayOf(1.0 / multFactor, refWhite / 1023, 1.0 / gain, (offset - shadow) / gain)
    }

    private fun readLog(el: XmlEl, ctx: Ctx): FilmColorOp {
        val styles = listOf("log10", "log2", "antiLog10", "antiLog2", "linToLog", "logToLin", "cameraLinToLog", "cameraLogToLin")
        val style = styles.firstOrNull { same(it, el.attrs["style"] ?: "") }
            ?: throw IllegalArgumentException("Log style '${el.attrs["style"] ?: ""}' is missing or invalid")
        val camera = style == "cameraLinToLog" || style == "cameraLogToLin"
        val cineonStyle = style == "linToLog" || style == "logToLin"
        val cineon = arrayOfNulls<DoubleArray>(3)
        val clfParams = arrayOfNulls<DoubleArray>(3)
        var base = Double.NaN
        var type = ""
        for (p in childrenOf(el, "logparams")) {
            val chanAttr = p.attrs["channel"]
            val chan = if (chanAttr == null) -1 else listOf("r", "g", "b").indexOf(chanAttr.lowercase())
            if (chanAttr != null && chan < 0) throw IllegalArgumentException("Illegal channel attribute value '$chanAttr'")
            val has = { keys: List<String> -> keys.any { p.attrs[it.lowercase()] != null } }
            val clfKeys = listOf("linSideSlope", "linSideOffset", "logSideSlope", "logSideOffset", "base", "linearSlope", "linSideBreak")
            val cineonKeys = listOf("gamma", "refWhite", "refBlack", "highlight", "shadow")
            val isClf = ctx.version >= 2000 && has(clfKeys)
            val isCineon = !camera && !(ctx.version >= 2000 && ctx.clf) && has(cineonKeys)
            if (isClf && isCineon) throw IllegalArgumentException("CLF type and Cineon types parameters can not be mixed")
            val t = if (isClf) "clf" else if (isCineon) "cineon" else ""
            if (t.isNotEmpty() && type.isNotEmpty() && t != type) throw IllegalArgumentException("CLF type and Cineon types parameters can not be mixed")
            if (t.isNotEmpty()) type = t
            val targets = if (chan < 0) listOf(0, 1, 2) else listOf(chan)
            if (t == "cineon" || (ctx.version < 2000 && t.isEmpty())) {
                val v = DoubleArray(5) { i -> scalarAttr(p, cineonKeys[i]) }
                for (c in targets) cineon[c] = v
            } else {
                val vList = arrayListOf(
                    scalarAttr(p, "logSideSlope", 1.0), scalarAttr(p, "logSideOffset", 0.0),
                    scalarAttr(p, "linSideSlope", 1.0), scalarAttr(p, "linSideOffset", 0.0),
                )
                val linSideBreak = p.attrs["linsidebreak"]?.let { scalarAttr(p, "linSideBreak") } ?: Double.NaN
                val linearSlope = p.attrs["linearslope"]?.let { scalarAttr(p, "linearSlope") } ?: Double.NaN
                if (!linSideBreak.isNaN()) {
                    if (!camera) throw IllegalArgumentException("Parameter 'linSideBreak' is only allowed for style 'cameraLogToLin' or 'cameraLinToLog'")
                    vList.add(linSideBreak)
                } else if (camera) {
                    throw IllegalArgumentException("Parameter 'linSideBreak' should be defined for style 'cameraLogToLin' or 'cameraLinToLog'")
                }
                if (!linearSlope.isNaN()) {
                    if (!camera) throw IllegalArgumentException("Parameter 'linearSlope' is only allowed for style 'cameraLogToLin' or 'cameraLinToLog'")
                    vList.add(linearSlope)
                }
                p.attrs["base"]?.let {
                    val b = scalarAttr(p, "base")
                    if (!base.isNaN() && base != b) throw IllegalArgumentException("Log base has to be the same on all components")
                    base = b
                }
                for (c in targets) clfParams[c] = vList.toDoubleArray()
            }
        }
        val params: Array<DoubleArray>
        if (type == "cineon" || ctx.version < 2000) {
            if (camera) throw IllegalArgumentException("camera Log styles need CTF 2.0 or later and LogParams with linSideBreak")
            if (cineonStyle) {
                base = 10.0
                params = Array(3) { c ->
                    val p = cineon[c] ?: throw IllegalArgumentException("Log: Cineon parameters are missing for a channel")
                    cineonToParams(p)
                }
            } else {
                base = if (style == "log2" || style == "antiLog2") 2.0 else 10.0
                params = Array(3) { doubleArrayOf(1.0, 0.0, 1.0, 0.0) }
            }
        } else {
            if (base.isNaN()) base = if (style == "log10" || style == "antiLog10") 10.0 else 2.0
            params = Array(3) { c -> clfParams[c] ?: doubleArrayOf(1.0, 0.0, 1.0, 0.0) }
            if (camera && clfParams.any { it == null }) throw IllegalArgumentException("Parameter 'linSideBreak' should be defined for style '$style'")
            if (params.any { it.size != params[0].size }) throw IllegalArgumentException("Log: Red, green & blue parameters must have the same size")
        }
        for (p in params) {
            if (abs(p[2]) < 1e-30) throw IllegalArgumentException("Log: linear side slope cannot be 0")
            if (abs(p[0]) < 1e-30) throw IllegalArgumentException("Log: log side slope cannot be 0")
        }
        if (base == 1.0) throw IllegalArgumentException("Log: base cannot be 1")
        if (base <= 0.0) throw IllegalArgumentException("Log: base must be greater than 0")
        val op = FilmColorOp("log")
        op.style = style; op.base = base; op.logParams = params
        return op
    }

    private fun readExponent(el: XmlEl, ctx: Ctx): FilmColorOp {
        val styles = listOf(
            "basicFwd", "basicRev", "basicMirrorFwd", "basicMirrorRev", "basicPassThruFwd", "basicPassThruRev",
            "monCurveFwd", "monCurveRev", "monCurveMirrorFwd", "monCurveMirrorRev",
        )
        val style = styles.firstOrNull { same(it, el.attrs["style"] ?: "") }
            ?: throw IllegalArgumentException("Exponent style '${el.attrs["style"] ?: ""}' is missing or invalid")
        if (ctx.version < 2000 && style !in listOf("basicFwd", "basicRev", "monCurveFwd", "monCurveRev")) {
            throw IllegalArgumentException("Style not handled: '$style' before CTF 2.0")
        }
        val moncurve = style.startsWith("monCurve")
        val params = Array(3) { if (moncurve) doubleArrayOf(1.0, 0.0) else doubleArrayOf(1.0) }
        for (p in el.children.filter { it.key == "exponentparams" || it.key == "gammaparams" }) {
            val chanName = p.attrs["channel"]
            val chan = if (chanName == null) -1 else listOf("r", "g", "b", "a").indexOf(chanName.lowercase())
            if (chanName != null && (chan < 0 || (chan == 3 && (ctx.version < 1005 || ctx.clf)))) {
                throw IllegalArgumentException("Invalid channel: $chanName")
            }
            if (p.attrs["exponent"] == null && p.attrs["gamma"] == null) {
                throw IllegalArgumentException("Missing required gamma parameter for style: $style")
            }
            val key = if (p.attrs["exponent"] != null) "exponent" else "gamma"
            val v = ArrayList<Double>()
            v.add(scalarAttr(p, key))
            if (moncurve) {
                if (p.attrs["offset"] == null) throw IllegalArgumentException("Missing required offset parameter for style: $style")
                v.add(scalarAttr(p, "offset"))
            } else if (p.attrs["offset"] != null) {
                throw IllegalArgumentException("Illegal offset parameter for style: $style")
            }
            if (chan == 3) continue
            for (c in (if (chan < 0) listOf(0, 1, 2) else listOf(chan))) params[c] = v.toDoubleArray()
        }
        for (v in params) {
            if (moncurve) {
                if (v[0] < 1.0 || v[0] > 10.0) throw IllegalArgumentException("Parameter ${v[0]} is outside [1, 10]")
                if (v[1] < 0.0 || v[1] > 0.9) throw IllegalArgumentException("Parameter ${v[1]} is outside [0, 0.9]")
            } else if (v[0] < 0.01 || v[0] > 100.0) {
                throw IllegalArgumentException("Parameter ${v[0]} is outside [0.01, 100]")
            }
        }
        val op = FilmColorOp("exponent")
        op.style = style; op.expParams = params
        return op
    }

    private fun readCdl(el: XmlEl): FilmColorOp {
        val styles = mapOf(
            "fwd" to "Fwd", "rev" to "Rev", "fwdnoclamp" to "FwdNoClamp", "revnoclamp" to "RevNoClamp",
            "v1.2_fwd" to "Fwd", "v1.2_rev" to "Rev", "noclampfwd" to "FwdNoClamp", "noclamprev" to "RevNoClamp",
        )
        val style = el.attrs["style"]?.let { styles[it.lowercase()] }
            ?: if (el.attrs["style"] == null) "Fwd" else throw IllegalArgumentException("Unknown style for CDL: '${el.attrs["style"]}'")
        var slope = doubleArrayOf(1.0, 1.0, 1.0)
        var offset = doubleArrayOf(0.0, 0.0, 0.0)
        var power = doubleArrayOf(1.0, 1.0, 1.0)
        var saturation = 1.0
        child(el, "sopnode")?.let { sop ->
            fun triple(key: String): DoubleArray? {
                val c = child(sop, key) ?: return null
                val v = numbers(c.text, c.name)
                if (v.size != 3) throw IllegalArgumentException("SOPNode: 3 values required")
                return v
            }
            slope = triple("slope") ?: slope
            offset = triple("offset") ?: offset
            power = triple("power") ?: power
        }
        child(el, "satnode")?.let { sat ->
            child(sat, "saturation")?.let { c ->
                val v = numbers(c.text, c.name)
                if (v.size != 1) throw IllegalArgumentException("SatNode: non-single value")
                saturation = v[0]
            }
        }
        if (slope.any { !(it >= 0.0) }) throw IllegalArgumentException("CDL: Invalid 'slope' ${slope.joinToString(" ")}")
        if (power.any { !(it > 0.0) }) throw IllegalArgumentException("CDL: Invalid 'power' ${power.joinToString(" ")}")
        if (!(saturation >= 0.0)) throw IllegalArgumentException("CDL: Invalid 'saturation' $saturation")
        val op = FilmColorOp("cdl")
        op.style = style; op.slope = slope; op.offset = offset; op.power = power; op.saturation = saturation
        return op
    }

    private fun readExposureContrast(el: XmlEl): FilmColorOp {
        val styles = listOf("linear", "linearRev", "video", "videoRev", "log", "logRev")
        val style = styles.firstOrNull { same(it, el.attrs["style"] ?: "") }
            ?: throw IllegalArgumentException("ExposureContrast style '${el.attrs["style"] ?: ""}' is missing or invalid")
        val op = FilmColorOp("exposureContrast")
        op.style = style
        child(el, "ecparams")?.let { p ->
            op.exposure = scalarAttr(p, "exposure")
            op.contrast = scalarAttr(p, "contrast")
            op.pivot = scalarAttr(p, "pivot")
            op.gamma = scalarAttr(p, "gamma", 1.0)
            op.logExposureStep = scalarAttr(p, "logExposureStep", 0.088)
            op.logMidGray = scalarAttr(p, "logMidGray", 0.435)
        }
        return op
    }

    private fun gradingStyle(el: XmlEl): Pair<String, Boolean> {
        val s = (el.attrs["style"] ?: "").lowercase()
        val style = when (s) {
            "log", "logrev" -> "log"
            "linear", "linearrev" -> "linear"
            "video", "videorev" -> "video"
            else -> throw IllegalArgumentException("Required attribute 'style' '${el.attrs["style"] ?: ""}' is missing or invalid")
        }
        return style to s.endsWith("rev")
    }

    private fun rgbm(el: XmlEl, extra: Map<String, String> = emptyMap()): Map<String, Double> {
        val allowed = listOf("rgb", "master") + extra.values.map { it.lowercase() }
        for (k in el.attrs.keys) if (k !in allowed) throw IllegalArgumentException("Illegal attribute for '${el.name}': '$k'")
        val rgbRaw = el.attrs["rgb"] ?: throw IllegalArgumentException("Missing 'rgb' attribute for '${el.name}'")
        val rgb = numbers(rgbRaw, "${el.name} rgb")
        if (rgb.size != 3) throw IllegalArgumentException("Illegal number of 'rgb' values for '${el.name}'")
        val out = HashMap<String, Double>()
        out["r"] = rgb[0]; out["g"] = rgb[1]; out["b"] = rgb[2]
        out["m"] = scalarAttr(el, "master")
        for ((key, attr) in extra) out[key] = scalarAttr(el, attr)
        return out
    }

    private fun rgbmOf(m: Map<String, Double>): FilmColorGrading.Rgbm =
        FilmColorGrading.Rgbm(m["r"] ?: 0.0, m["g"] ?: 0.0, m["b"] ?: 0.0, m["m"] ?: 0.0)

    private fun readGradingPrimary(el: XmlEl): FilmColorOp {
        val (style, inverse) = gradingStyle(el)
        val op = FilmColorGrading.PrimaryOp(
            style = style, inverse = inverse,
            pivot = if (style == "log") -0.2 else 0.18,
            pivotBlack = 0.0, pivotWhite = 1.0,
            clampBlack = -Double.MAX_VALUE, clampWhite = Double.MAX_VALUE,
        )
        val known = listOf("brightness", "contrast", "gamma", "offset", "exposure", "lift", "gain", "pivot", "saturation", "clamp")
        for (c in el.children) {
            if (c.key in METADATA) continue
            when (c.key) {
                "pivot" -> {
                    if (c.attrs.isEmpty()) throw IllegalArgumentException("Missing 'contrast', 'black' or 'white' attribute for '${c.name}'")
                    for (k in c.attrs.keys) if (k !in listOf("contrast", "black", "white")) {
                        throw IllegalArgumentException("Illegal attribute for '${c.name}': '$k'")
                    }
                    op.pivot = scalarAttr(c, "contrast", op.pivot)
                    op.pivotBlack = scalarAttr(c, "black", op.pivotBlack)
                    op.pivotWhite = scalarAttr(c, "white", op.pivotWhite)
                }
                "clamp" -> {
                    if (c.attrs.isEmpty()) throw IllegalArgumentException("Missing 'black' or 'white' attribute for '${c.name}'")
                    for (k in c.attrs.keys) if (k !in listOf("black", "white")) {
                        throw IllegalArgumentException("Illegal attribute for '${c.name}': '$k'")
                    }
                    op.clampBlack = scalarAttr(c, "black", op.clampBlack)
                    op.clampWhite = scalarAttr(c, "white", op.clampWhite)
                }
                "saturation" -> {
                    for (k in c.attrs.keys) if (k != "master") throw IllegalArgumentException("Illegal attribute for '${c.name}': '$k'")
                    op.saturation = scalarAttr(c, "master")
                }
                in known -> {
                    val m = rgbm(c)
                    when (c.key) {
                        "brightness" -> op.brightness = rgbmOf(m)
                        "contrast" -> op.contrast = rgbmOf(m)
                        "gamma" -> op.gamma = rgbmOf(m)
                        "offset" -> op.offset = rgbmOf(m)
                        "exposure" -> op.exposure = rgbmOf(m)
                        "lift" -> op.lift = rgbmOf(m)
                        "gain" -> op.gain = rgbmOf(m)
                    }
                }
                else -> throw IllegalArgumentException("unsupported element <${c.name}>")
            }
        }
        val min = 0.01 - 0.000001
        fun below(v: FilmColorGrading.Rgbm): Boolean = v.r < min || v.g < min || v.b < min || v.m < min
        if (style != "linear" && below(op.gamma)) throw IllegalArgumentException("GradingPrimary gamma are below lower bound (0.01)")
        if (style == "linear" && below(op.contrast)) throw IllegalArgumentException("GradingPrimary contrast are below lower bound (0.01)")
        if (op.pivotWhite - op.pivotBlack < min) throw IllegalArgumentException("GradingPrimary black pivot should be smaller than white pivot")
        if (op.clampBlack > op.clampWhite) throw IllegalArgumentException("GradingPrimary black clamp should be smaller than white clamp")
        val res = FilmColorOp("gradingPrimary")
        res.style = style; res.inverse = inverse; res.primary = op
        return res
    }

    private fun readGradingTone(el: XmlEl): FilmColorOp {
        val (style, inverse) = gradingStyle(el)
        val defaults = when (style) {
            "linear" -> mapOf(
                "blacks" to (0.0 to 4.0), "shadows" to (2.0 to -7.0), "midtones" to (0.0 to 8.0),
                "highlights" to (-2.0 to 9.0), "whites" to (0.0 to 8.0),
            )
            "video" -> mapOf(
                "blacks" to (0.4 to 0.4), "shadows" to (0.6 to 0.0), "midtones" to (0.4 to 0.7),
                "highlights" to (0.2 to 1.0), "whites" to (0.5 to 0.5),
            )
            else -> mapOf(
                "blacks" to (0.4 to 0.4), "shadows" to (0.5 to 0.0), "midtones" to (0.4 to 0.6),
                "highlights" to (0.3 to 1.0), "whites" to (0.4 to 0.5),
            )
        }
        fun zoneOf(name: String): FilmColorGrading.ToneZone {
            val (start, width) = defaults.getValue(name)
            return FilmColorGrading.ToneZone(start = start, width = width)
        }
        val tone = FilmColorGrading.ToneOp(
            style = style, inverse = inverse,
            blacks = zoneOf("blacks"), shadows = zoneOf("shadows"), midtones = zoneOf("midtones"),
            highlights = zoneOf("highlights"), whites = zoneOf("whites"), scontrast = 1.0,
        )
        val extra = mapOf(
            "blacks" to mapOf("start" to "start", "width" to "width"),
            "shadows" to mapOf("start" to "start", "width" to "pivot"),
            "midtones" to mapOf("start" to "center", "width" to "width"),
            "highlights" to mapOf("start" to "start", "width" to "pivot"),
            "whites" to mapOf("start" to "start", "width" to "width"),
        )
        for (c in el.children) {
            if (c.key in METADATA) continue
            if (c.key == "scontrast") {
                for (k in c.attrs.keys) if (k != "master") throw IllegalArgumentException("Illegal attribute for '${c.name}': '$k'")
                tone.scontrast = scalarAttr(c, "master")
            } else {
                val ex = extra[c.key] ?: throw IllegalArgumentException("unsupported element <${c.name}>")
                val m = rgbm(c, ex)
                val z = when (c.key) {
                    "blacks" -> tone.blacks; "shadows" -> tone.shadows; "midtones" -> tone.midtones
                    "highlights" -> tone.highlights; else -> tone.whites
                }
                z.r = m["r"]!!; z.g = m["g"]!!; z.b = m["b"]!!; z.m = m["m"]!!
                z.start = m["start"] ?: z.start
                z.width = m["width"] ?: z.width
            }
        }
        val e = 0.000001
        fun outside(z: FilmColorGrading.ToneZone, lo: Double, hi: Double): Boolean =
            listOf(z.r, z.g, z.b, z.m).any { it < lo - e || it > hi + e }
        for ((name, z) in listOf("blacks" to tone.blacks, "midtones" to tone.midtones, "whites" to tone.whites)) {
            if (outside(z, 0.1, 1.9)) throw IllegalArgumentException("GradingTone $name are outside [0.1, 1.9]")
            if (z.width < 0.01 - e) throw IllegalArgumentException("GradingTone $name width is below 0.01")
        }
        for ((name, z) in listOf("shadows" to tone.shadows, "highlights" to tone.highlights)) {
            if (outside(z, 0.2, 1.8)) throw IllegalArgumentException("GradingTone $name are outside [0.2, 1.8]")
        }
        if (tone.shadows.start < tone.shadows.width + 0.01 - e) throw IllegalArgumentException("GradingTone shadows start must be above its pivot + 0.01")
        if (tone.highlights.start > tone.highlights.width - 0.01 + e) throw IllegalArgumentException("GradingTone highlights start must be below its pivot - 0.01")
        if (tone.scontrast < 0.01 - e || tone.scontrast > 1.99 + e) throw IllegalArgumentException("GradingTone s-contrast is outside [0.01, 1.99]")
        val res = FilmColorOp("gradingTone")
        res.style = style; res.inverse = inverse; res.tone = tone
        return res
    }

    private fun readCurve(el: XmlEl): FilmBSpline.Curve {
        val cp = child(el, "controlpoints") ?: throw IllegalArgumentException("<${el.name}> has no ControlPoints")
        val v = numbers(cp.text, "ControlPoints").map { it.toFloat().toDouble() }
        if (v.size % 2 != 0) throw IllegalArgumentException("Control points element: odd number of values")
        val points = ArrayList<Pair<Double, Double>>()
        var i = 0
        while (i < v.size) {
            points.add(v[i] to v[i + 1])
            i += 2
        }
        var slopes = DoubleArray(points.size)
        child(el, "slopes")?.let { sl ->
            slopes = numbers(sl.text, "Slopes").map { it.toFloat().toDouble() }.toDoubleArray()
            if (slopes.size != points.size) throw IllegalArgumentException("Number of slopes must match number of control points")
        }
        return FilmBSpline.Curve(points, slopes)
    }

    private fun readGradingRgbCurve(el: XmlEl): FilmColorOp {
        val (style, inverse) = gradingStyle(el)
        val bypassAttr = el.attrs["bypasslintolog"]
        if (bypassAttr != null && !same(bypassAttr, "true")) throw IllegalArgumentException("Unknown bypassLinToLog value: '$bypassAttr'")
        val def = if (style == "linear") listOf(-7.0 to -7.0, 0.0 to 0.0, 7.0 to 7.0) else listOf(0.0 to 0.0, 0.5 to 0.5, 1.0 to 1.0)
        fun curve(name: String): FilmBSpline.Curve {
            val c = child(el, name)
            val curve = c?.let { readCurve(it) } ?: FilmBSpline.Curve(def.map { it.first.toFloat().toDouble() to it.second.toFloat().toDouble() })
            FilmBSpline.validateCurve(curve, FilmBSpline.SplineType.RGB, name)
            return curve
        }
        val op = FilmColorGrading.RgbCurveOp(
            style = style, inverse = inverse, bypassLinToLog = bypassAttr != null,
            red = curve("red"), green = curve("green"), blue = curve("blue"), master = curve("master"),
        )
        val allowed = setOf("red", "green", "blue", "master")
        for (c in el.children) if (c.key !in METADATA && c.key !in allowed) throw IllegalArgumentException("unsupported element <${c.name}>")
        val res = FilmColorOp("gradingRGBCurve")
        res.style = style; res.inverse = inverse; res.rgbCurve = op
        return res
    }

    private fun readGradingHueCurve(el: XmlEl): FilmColorOp {
        val (style, inverse) = gradingStyle(el)
        val hsyAttr = el.attrs["hsytransform"]
        if (hsyAttr != null && !same(hsyAttr, "none")) throw IllegalArgumentException("Unknown hsyTransform value: '$hsyAttr'")
        val sixths = listOf(0.0, 1.0 / 6.0, 2.0 / 6.0, 0.5, 4.0 / 6.0, 5.0 / 6.0).map { it.toFloat().toDouble() }
        fun defPoints(name: String): List<Pair<Double, Double>> = when (name) {
            "hueHue" -> sixths.map { it to it }
            "hueSat", "hueLum" -> sixths.map { it to 1.0 }
            "hueFx" -> sixths.map { it to 0.0 }
            "lumSat" -> if (style == "linear") listOf(-7.0 to 1.0, 0.0 to 1.0, 7.0 to 1.0) else listOf(0.0 to 1.0, 0.5 to 1.0, 1.0 to 1.0)
            "satSat", "lumLum" -> if (name == "lumLum" && style == "linear") listOf(-7.0 to -7.0, 0.0 to 0.0, 7.0 to 7.0) else listOf(0.0 to 0.0, 0.5 to 0.5, 1.0 to 1.0)
            else -> listOf(0.0 to 1.0, 0.5 to 1.0, 1.0 to 1.0)
        }
        val spline = mapOf(
            "hueHue" to FilmBSpline.SplineType.HUE_HUE, "hueSat" to FilmBSpline.SplineType.PERIODIC_1,
            "hueLum" to FilmBSpline.SplineType.PERIODIC_1, "lumSat" to FilmBSpline.SplineType.HORIZONTAL_1,
            "satSat" to FilmBSpline.SplineType.DIAGONAL, "lumLum" to FilmBSpline.SplineType.DIAGONAL,
            "satLum" to FilmBSpline.SplineType.HORIZONTAL_1, "hueFx" to FilmBSpline.SplineType.PERIODIC_0,
        )
        fun curve(name: String): FilmBSpline.Curve {
            val c = child(el, name.lowercase())
            val curve = c?.let { readCurve(it) } ?: FilmBSpline.Curve(defPoints(name))
            FilmBSpline.validateCurve(curve, spline.getValue(name), name)
            return curve
        }
        val op = FilmColorGrading.HueCurveOp(
            style = style, inverse = inverse, hsy = hsyAttr == null,
            hueHue = curve("hueHue"), hueSat = curve("hueSat"), hueLum = curve("hueLum"),
            lumSat = curve("lumSat"), satSat = curve("satSat"), lumLum = curve("lumLum"),
            satLum = curve("satLum"), hueFx = curve("hueFx"),
        )
        val allowed = setOf("huehue", "huesat", "huelum", "lumsat", "satsat", "lumlum", "satlum", "huefx")
        for (c in el.children) if (c.key !in METADATA && c.key !in allowed) throw IllegalArgumentException("unsupported element <${c.name}>")
        val res = FilmColorOp("gradingHueCurve")
        res.style = style; res.inverse = inverse; res.hueCurve = op
        return res
    }

    private val FF_STYLES = mapOf(
        "GamutComp13Fwd" to 7, "GamutComp13Rev" to 7, "Rec2100SurroundFwd" to 1, "Rec2100SurroundRev" to 1,
        "RGB_TO_HSV" to 0, "HSV_TO_RGB" to 0, "RGB_TO_HSY_LIN" to 0, "RGB_TO_HSY_LOG" to 0, "RGB_TO_HSY_VID" to 0,
        "HSY_LIN_TO_RGB" to 0, "HSY_LOG_TO_RGB" to 0, "HSY_VID_TO_RGB" to 0,
        "XYZ_TO_xyY" to 0, "xyY_TO_XYZ" to 0, "XYZ_TO_uvY" to 0, "uvY_TO_XYZ" to 0,
        "XYZ_TO_LUV" to 0, "LUV_TO_XYZ" to 0, "Lin_TO_PQ" to 0, "PQ_TO_Lin" to 0,
    )

    private fun readFixedFunction(el: XmlEl): FilmColorOp {
        val name = el.attrs["style"] ?: ""
        val mapped = if (same(name, "Surround")) "Rec2100SurroundFwd" else name
        val style = FF_STYLES.keys.firstOrNull { same(it, mapped) }
            ?: throw IllegalArgumentException("FixedFunction style '$name' is missing or not supported")
        val params = el.attrs["params"]?.let { numbers(it, "FixedFunction params") } ?: DoubleArray(0)
        val count = FF_STYLES.getValue(style)
        if (params.size != count) throw IllegalArgumentException("The style '$style' must have $count parameters but ${params.size} found")
        fun bound(what: String, v: Double, lo: Double, hi: Double) {
            if (v < lo || v > hi) throw IllegalArgumentException("Parameter $what $v is outside [$lo, $hi]")
        }
        if (style.startsWith("GamutComp13")) {
            for (i in 0..2) bound("lim", params[i], 1.001, 65504.0)
            for (i in 3..5) bound("thr", params[i], 0.0, 0.9995)
            bound("power", params[6], 1.0, 65504.0)
        } else if (style.startsWith("Rec2100Surround")) {
            bound("gamma", params[0], 0.01, 100.0)
        }
        val op = FilmColorOp("fixedFunction")
        op.style = style; op.ffParams = params
        return op
    }

    private fun readLut1D(el: XmlEl, ctx: Ctx): FilmColorOp {
        val interp = el.attrs["interpolation"]
        if (interp != null && !same(interp, "linear")) throw IllegalArgumentException("1D LUT interpolation not recognized: '$interp'")
        fun flag(name: String, value: String): Boolean {
            val v = el.attrs[name.lowercase()]
            if (v != null && !same(v, value)) throw IllegalArgumentException("Illegal '$name' attribute '$v'")
            return v != null
        }
        val halfDomain = flag("halfDomain", "true")
        val rawHalfs = flag("rawHalfs", "true")
        val hueAdjust = ctx.version >= 1004 && flag("hueAdjust", "dw3")
        val (dim, values) = readArray(el)
        if (dim.size != 2 || (dim[1] != 3.0 && dim[1] != 1.0) || dim[0] < 2 || dim[0] > MAX_LUT1D) {
            throw IllegalArgumentException("bad LUT1D dim '${dim.joinToString(" ")}'")
        }
        val size = dim[0].toInt()
        val comps = dim[1].toInt()
        if (values.size != size * comps) throw IllegalArgumentException("Expected ${size}x$comps Array values, found ${values.size}")
        if (halfDomain && size != 65536) throw IllegalArgumentException("A half-domain LUT1D must have 65536 entries")
        val out = FloatArray(size * 3)
        for (i in 0 until size) {
            for (c in 0..2) {
                val v = values[i * comps + (if (comps == 1) 0 else c)]
                out[i * 3 + c] = ((if (rawHalfs) FilmColorOps.halfToFloat(v.toInt()) else v) / ctx.outMax).toFloat()
            }
        }
        val op = FilmColorOp("lut1d")
        op.lutSize = size; op.lutValues = out; op.halfDomain = halfDomain; op.hueAdjust = hueAdjust
        return op
    }

    private fun readLut3D(el: XmlEl, ctx: Ctx): FilmColorOp {
        var interpolation = "trilinear"
        val interp = el.attrs["interpolation"]
        if (interp != null) {
            if (same(interp, "tetrahedral")) interpolation = "tetrahedral"
            else if (!same(interp, "trilinear")) throw IllegalArgumentException("3D LUT interpolation not recognized: '$interp'")
        }
        val (dim, values) = readArray(el)
        if (dim.size != 4 || dim[3] != 3.0 || dim[1] != dim[0] || dim[2] != dim[0] || dim[0] < 2 || dim[0] > MAX_LUT3D) {
            throw IllegalArgumentException("bad LUT3D dim '${dim.joinToString(" ")}'")
        }
        val size = dim[0].toInt()
        if (values.size != size * size * size * 3) throw IllegalArgumentException("Expected ${size}x${size}x${size}x3 Array values, found ${values.size}")
        val out = FloatArray(values.size) { (values[it] / ctx.outMax).toFloat() }
        val op = FilmColorOp("lut3d")
        op.lutSize = size; op.lutValues = out; op.interpolation = interpolation
        return op
    }

    fun parseCube(text: String): List<FilmColorOp> {
        var size1 = 0
        var size3 = 0
        var min = doubleArrayOf(0.0, 0.0, 0.0)
        var max = doubleArrayOf(1.0, 1.0, 1.0)
        val raw = ArrayList<Double>()
        var line = 0
        for (rawLine in text.split(Regex("\\r\\n|\\r|\\n"))) {
            line++
            val s = rawLine.trim()
            if (s.isEmpty() || s.startsWith("#")) continue
            val words = s.split(Regex("\\s+"))
            val key = words[0].lowercase()
            fun fail(m: String): Nothing = throw IllegalArgumentException(".cube line $line: $m")
            fun nums(n: Int): DoubleArray {
                if (words.size != n + 1) fail("malformed '${words[0]}'")
                return numbers(words.drop(1).joinToString(" "), words[0])
            }
            when {
                key == "title" -> Unit
                key == "lut_1d_size" || key == "lut_3d_size" -> {
                    val n = nums(1)[0]
                    val limit = if (key == "lut_1d_size") MAX_LUT1D else MAX_LUT3D
                    if (n != floor(n) || n < 2 || n > limit) fail("'${words[0]}' must be between 2 and $limit")
                    if (key == "lut_1d_size") size1 = n.toInt() else size3 = n.toInt()
                }
                key == "lut_2d_size" -> fail("unsupported tag 'LUT_2D_SIZE'")
                key == "domain_min" -> min = nums(3)
                key == "domain_max" -> max = nums(3)
                key == "lut_1d_input_range" || key == "lut_3d_input_range" -> {
                    val v = nums(2)
                    min = doubleArrayOf(v[0], v[0], v[0])
                    max = doubleArrayOf(v[1], v[1], v[1])
                }
                Regex("^[a-z_]", RegexOption.IGNORE_CASE).containsMatchIn(key) && !Regex("^(nan|[+-]?inf)", RegexOption.IGNORE_CASE).containsMatchIn(key) -> fail("unknown keyword '${words[0]}'")
                else -> {
                    if (words.size != 3) fail("malformed color triple")
                    for (v in numbers(s, "color triple")) raw.add(v.toFloat().toDouble())
                }
            }
        }
        if (size1 != 0 && size3 != 0) throw IllegalArgumentException(".cube: a file with both a 1D and a 3D LUT is not supported")
        if (size1 == 0 && size3 == 0) throw IllegalArgumentException(".cube: LUT type (1D/3D) unspecified")
        val ops = ArrayList<FilmColorOp>()
        if (min.indices.any { min[it] != 0.0 || max[it] != 1.0 }) {
            val k = DoubleArray(3) { 1.0 / (max[it] - min[it]) }
            val op = FilmColorOp("matrix")
            op.matrix = doubleArrayOf(k[0], 0.0, 0.0, 0.0, k[1], 0.0, 0.0, 0.0, k[2])
            op.offset = DoubleArray(3) { -min[it] * k[it] }
            ops.add(op)
        }
        if (size1 != 0) {
            if (raw.size != size1 * 3) throw IllegalArgumentException(".cube: incorrect number of lut1d entries. Found ${raw.size / 3}, expected $size1")
            val op = FilmColorOp("lut1d")
            op.lutSize = size1; op.lutValues = FloatArray(raw.size) { raw[it].toFloat() }
            op.halfDomain = false; op.hueAdjust = false
            ops.add(op)
        } else {
            val n = size3
            if (raw.size != n * n * n * 3) throw IllegalArgumentException(".cube: incorrect number of 3D LUT entries. Found ${raw.size / 3}, expected ${n * n * n}")
            val values = FloatArray(raw.size)
            for (b in 0 until n) for (g in 0 until n) for (r in 0 until n) {
                val from = 3 * (r + n * (g + n * b))
                val to = 3 * (b + n * (g + n * r))
                values[to] = raw[from].toFloat(); values[to + 1] = raw[from + 1].toFloat(); values[to + 2] = raw[from + 2].toFloat()
            }
            val op = FilmColorOp("lut3d")
            op.lutSize = n; op.lutValues = values; op.interpolation = "trilinear"
            ops.add(op)
        }
        return ops
    }
}
