package app.pi.film.doc

/**
 * Lightweight span-preserving HTML tokenizer for `film.html`.
 *
 * Preserves exact UTF-16 character offsets (`TextSpan`), line/column numbers, comments,
 * raw `<style>`/`<script>` blocks, single/double quoted attribute values (including JSON
 * with embedded `<`, `>`, `&`, `"`), and boolean attributes.
 */
object FilmHtmlTokenizer {

    sealed interface Token {
        val span: TextSpan
        val line: Int
        val col: Int
    }

    data class AttrToken(
        val name: String,
        val rawName: String,
        val value: String?,
        val hasValue: Boolean,
        val nameSpan: TextSpan,
        val valueSpan: TextSpan?,
        val span: TextSpan,
        val quote: Char?,
        val line: Int,
        val col: Int,
    )

    data class StartTag(
        val name: String,
        val rawName: String,
        val attrs: List<AttrToken>,
        val selfClosing: Boolean,
        override val span: TextSpan,
        override val line: Int,
        override val col: Int,
    ) : Token {
        fun attr(attrName: String): AttrToken? =
            attrs.firstOrNull { it.name.equals(attrName, ignoreCase = true) }
    }

    data class EndTag(
        val name: String,
        val rawName: String,
        override val span: TextSpan,
        override val line: Int,
        override val col: Int,
    ) : Token

    data class Comment(
        val text: String,
        override val span: TextSpan,
        override val line: Int,
        override val col: Int,
    ) : Token

    data class Doctype(
        val raw: String,
        override val span: TextSpan,
        override val line: Int,
        override val col: Int,
    ) : Token

    data class Text(
        val text: String,
        override val span: TextSpan,
        override val line: Int,
        override val col: Int,
    ) : Token

    private class LineIndex(private val src: String) {
        private val lineStarts: IntArray

        init {
            val starts = ArrayList<Int>(src.length / 32 + 4)
            starts.add(0)
            for (i in src.indices) {
                if (src[i] == '\n') starts.add(i + 1)
            }
            lineStarts = starts.toIntArray()
        }

        fun lineOf(offset: Int): Int {
            val clamped = offset.coerceIn(0, src.length)
            var lo = 0
            var hi = lineStarts.lastIndex
            while (lo <= hi) {
                val mid = (lo + hi) ushr 1
                if (lineStarts[mid] <= clamped) lo = mid + 1 else hi = mid - 1
            }
            return hi + 1
        }

        fun colOf(offset: Int): Int {
            val line = lineOf(offset)
            return offset.coerceIn(0, src.length) - lineStarts[line - 1] + 1
        }
    }

    fun tokenize(input: String): List<Token> {
        val tokens = ArrayList<Token>(64)
        val n = input.length
        val lines = LineIndex(input)
        var i = 0

        fun emitText(start: Int, end: Int) {
            if (end > start) {
                tokens.add(Text(input.substring(start, end), TextSpan(start, end), lines.lineOf(start), lines.colOf(start)))
            }
        }

        while (i < n) {
            val lt = input.indexOf('<', i)
            if (lt < 0) {
                emitText(i, n)
                break
            }
            emitText(i, lt)

            // Comment <!-- ... -->
            if (input.startsWith("<!--", lt)) {
                val endIdx = input.indexOf("-->", lt + 4)
                val tokenEnd = if (endIdx >= 0) endIdx + 3 else n
                val content = if (endIdx >= 0) input.substring(lt + 4, endIdx) else input.substring(lt + 4)
                tokens.add(Comment(content, TextSpan(lt, tokenEnd), lines.lineOf(lt), lines.colOf(lt)))
                i = tokenEnd
                continue
            }

            // Doctype / PI
            if (lt + 1 < n && (input[lt + 1] == '!' || input[lt + 1] == '?')) {
                val gt = input.indexOf('>', lt + 2)
                val tokenEnd = if (gt >= 0) gt + 1 else n
                tokens.add(Doctype(input.substring(lt, tokenEnd), TextSpan(lt, tokenEnd), lines.lineOf(lt), lines.colOf(lt)))
                i = tokenEnd
                continue
            }

            // End tag </tag>
            if (lt + 1 < n && input[lt + 1] == '/') {
                var p = lt + 2
                while (p < n && input[p].isWhitespace()) p++
                val nameStart = p
                while (p < n && !input[p].isWhitespace() && input[p] != '>' && input[p] != '/') p++
                val rawName = input.substring(nameStart, p)
                val gt = input.indexOf('>', p)
                val tokenEnd = if (gt >= 0) gt + 1 else n
                tokens.add(EndTag(rawName.lowercase(), rawName, TextSpan(lt, tokenEnd), lines.lineOf(lt), lines.colOf(lt)))
                i = tokenEnd
                continue
            }

            // Start tag <tag ...>
            if (lt + 1 < n && isTagNameStart(input[lt + 1])) {
                var p = lt + 1
                val nameStart = p
                while (p < n && !input[p].isWhitespace() && input[p] != '>' && input[p] != '/') p++
                val rawName = input.substring(nameStart, p)
                val tagName = rawName.lowercase()
                val attrs = ArrayList<AttrToken>(8)
                var selfClosing = false

                while (p < n) {
                    while (p < n && input[p].isWhitespace()) p++
                    if (p >= n) break
                    if (input[p] == '>') {
                        p++
                        break
                    }
                    if (input[p] == '/' && p + 1 < n && input[p + 1] == '>') {
                        selfClosing = true
                        p += 2
                        break
                    }
                    if (input[p] == '/') {
                        selfClosing = true
                        p++
                        continue
                    }

                    val aStart = p
                    val aNameStart = p
                    while (p < n && !input[p].isWhitespace() && input[p] != '=' && input[p] != '>' && input[p] != '/') p++
                    val aRawName = input.substring(aNameStart, p)
                    if (aRawName.isEmpty()) {
                        p++
                        continue
                    }
                    val aNameEnd = p
                    while (p < n && input[p].isWhitespace()) p++

                    var hasValue = false
                    var quote: Char? = null
                    var valueSpan: TextSpan? = null
                    var decodedValue: String? = null
                    var aEnd = aNameEnd

                    if (p < n && input[p] == '=') {
                        hasValue = true
                        p++
                        while (p < n && input[p].isWhitespace()) p++
                        if (p < n && (input[p] == '"' || input[p] == '\'')) {
                            quote = input[p]
                            p++
                            val vStart = p
                            val closeQ = input.indexOf(quote, p)
                            val vEnd = if (closeQ >= 0) closeQ else n
                            valueSpan = TextSpan(vStart, vEnd)
                            decodedValue = decodeHtmlEntities(input.substring(vStart, vEnd))
                            p = if (closeQ >= 0) closeQ + 1 else n
                            aEnd = p
                        } else {
                            val vStart = p
                            while (p < n && !input[p].isWhitespace() && input[p] != '>') p++
                            valueSpan = TextSpan(vStart, p)
                            decodedValue = decodeHtmlEntities(input.substring(vStart, p))
                            aEnd = p
                        }
                    }

                    attrs.add(
                        AttrToken(
                            name = aRawName.lowercase(),
                            rawName = aRawName,
                            value = decodedValue,
                            hasValue = hasValue,
                            nameSpan = TextSpan(aStart, aNameEnd),
                            valueSpan = valueSpan,
                            span = TextSpan(aStart, aEnd),
                            quote = quote,
                            line = lines.lineOf(aStart),
                            col = lines.colOf(aStart),
                        ),
                    )
                }

                tokens.add(
                    StartTag(
                        name = tagName,
                        rawName = rawName,
                        attrs = attrs,
                        selfClosing = selfClosing,
                        span = TextSpan(lt, p),
                        line = lines.lineOf(lt),
                        col = lines.colOf(lt),
                    ),
                )
                i = p

                // Raw text elements (<style>, <script>) must not tokenize `<` inside CSS/JS.
                if (!selfClosing && (tagName == "style" || tagName == "script")) {
                    val closeIdx = findRawEndTag(input, i, tagName)
                    if (closeIdx >= 0) {
                        emitText(i, closeIdx)
                        i = closeIdx
                    } else {
                        emitText(i, n)
                        i = n
                    }
                }
                continue
            }

            // Stray `<`
            emitText(lt, lt + 1)
            i = lt + 1
        }

        return tokens
    }

    private fun isTagNameStart(c: Char): Boolean = c in 'a'..'z' || c in 'A'..'Z'

    private fun findRawEndTag(input: String, fromIndex: Int, tagName: String): Int {
        var pos = fromIndex
        val marker = "</$tagName"
        while (pos < input.length) {
            val idx = input.indexOf(marker, pos, ignoreCase = true)
            if (idx < 0) return -1
            val after = idx + marker.length
            if (after >= input.length || input[after].isWhitespace() || input[after] == '>' || input[after] == '/') {
                return idx
            }
            pos = after
        }
        return -1
    }

    fun decodeHtmlEntities(raw: String): String {
        if ('&' !in raw) return raw
        val entityRe = Regex("&(#x[0-9a-fA-F]+|#[0-9]+|amp|lt|gt|quot|apos|nbsp);")
        return entityRe.replace(raw) { m ->
            when (val ent = m.groupValues[1]) {
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "nbsp" -> "\u00A0"
                else -> {
                    val cp = when {
                        ent.startsWith("#x", ignoreCase = true) -> ent.substring(2).toIntOrNull(16)
                        ent.startsWith("#") -> ent.substring(1).toIntOrNull(10)
                        else -> null
                    }
                    if (cp != null && cp in 0..0x10FFFF) String(Character.toChars(cp)) else m.value
                }
            }
        }
    }

    fun encodeAttrValue(value: String, quote: Char = '"'): String = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> if (quote == '"') append("&quot;") else append('"')
                '\'' -> if (quote == '\'') append("&#39;") else append('\'')
                else -> append(ch)
            }
        }
    }
}
