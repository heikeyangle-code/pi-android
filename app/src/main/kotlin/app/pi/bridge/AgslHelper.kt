package app.pi.bridge

import kotlin.math.roundToInt

/**
 * Pure-Kotlin AGSL shader inspection, `inputImage` smart binding, AOSP JNI binary-garbage
 * error sanitization, and WebView DPR math (100% JVM unit-testable without Android runtime).
 */
internal object AgslHelper {

    data class AgslDeclarations(
        val shaderUniforms: List<String>,
        val colorUniforms: Set<String>,
        val allUniforms: Set<String>,
        val hasUResolution: Boolean,
        val hasUTime: Boolean,
    )

    data class PreparedAgsl(
        val source: String,
        val declarations: AgslDeclarations,
        val remappedSingleInputName: String?,
        val notes: List<String>,
    )

    private val BLOCK_COMMENT_RE = Regex("/\\*[\\s\\S]*?\\*/")
    private val LINE_COMMENT_RE = Regex("//[^\\n]*")
    private val SHADER_UNIFORM_RE = Regex("\\buniform\\s+shader\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*;")
    private val COLOR_UNIFORM_RE = Regex(
        "(?:\\blayout\\s*\\(\\s*color\\s*\\)\\s*\\buniform|\\buniform\\s+\\blayout\\s*\\(\\s*color\\s*\\))\\s+[A-Za-z0-9_]+\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*;",
    )
    private val ANY_UNIFORM_RE = Regex(
        "(?:\\blayout\\s*\\([^)]*\\)\\s*)?\\buniform\\s+(?:\\blayout\\s*\\([^)]*\\)\\s*)?[A-Za-z0-9_]+\\s+([A-Za-z_][A-Za-z0-9_]*)\\s*(?:\\[[^\\]]*\\])?\\s*;",
    )

    fun stripComments(src: String): String =
        src.replace(BLOCK_COMMENT_RE, " ").replace(LINE_COMMENT_RE, "")

    fun parseDeclarations(rawAgsl: String): AgslDeclarations {
        val clean = stripComments(rawAgsl)
        val shaders = ArrayList<String>()
        for (m in SHADER_UNIFORM_RE.findAll(clean)) {
            val name = m.groupValues[1]
            if (name !in shaders) shaders.add(name)
        }
        val colors = LinkedHashSet<String>()
        for (m in COLOR_UNIFORM_RE.findAll(clean)) {
            colors.add(m.groupValues[1])
        }
        val all = LinkedHashSet<String>()
        for (m in ANY_UNIFORM_RE.findAll(clean)) {
            all.add(m.groupValues[1])
        }
        all.addAll(shaders)
        all.addAll(colors)
        return AgslDeclarations(
            shaderUniforms = shaders,
            colorUniforms = colors,
            allUniforms = all,
            hasUResolution = "uResolution" in all,
            hasUTime = "uTime" in all,
        )
    }

    /**
     * Prepares an AGSL source string for execution:
     *  - Auto-prepends `uniform float2 uResolution;`, `uniform float uTime;`, `uniform shader uInput;`,
     *    or `uniform float2 uInputSize;` ONLY if the shader body references them without declaring them.
     *  - If the caller passed shorthand `inputImage` (mapped to `"uInput"`) and the shader instead
     *    declares exactly one custom `uniform shader <name>;` not already supplied in `inputImages`,
     *    auto-maps `inputImage` to `<name>` so shorthand `inputImage` always works seamlessly!
     */
    fun prepareSource(
        rawAgsl: String,
        suppliedInputShaders: Set<String>,
        hasShorthandInputImage: Boolean,
    ): PreparedAgsl {
        val clean = stripComments(rawAgsl)
        val initial = parseDeclarations(rawAgsl)
        val notes = ArrayList<String>()
        val prepends = StringBuilder()

        fun references(ident: String): Boolean = Regex("\\b${Regex.escape(ident)}\\b").containsMatchIn(clean)

        var remappedSingle: String? = null
        if (hasShorthandInputImage && "uInput" !in initial.shaderUniforms) {
            val explicitOthers = suppliedInputShaders - "uInput"
            val unboundDeclared = initial.shaderUniforms.filter { it !in explicitOthers }
            if (unboundDeclared.size == 1 && !references("uInput")) {
                remappedSingle = unboundDeclared[0]
            } else if (references("uInput")) {
                prepends.append("uniform shader uInput;\n")
                notes.add("已自动补充声明 `uniform shader uInput;`。")
            }
        }
        if (references("uResolution") && !initial.hasUResolution) {
            prepends.append("uniform float2 uResolution;\n")
        }
        if (references("uTime") && !initial.hasUTime) {
            prepends.append("uniform float uTime;\n")
        }
        if (hasShorthandInputImage && references("uInputSize") && "uInputSize" !in initial.allUniforms) {
            prepends.append("uniform float2 uInputSize;\n")
        }

        val finalSource = if (prepends.isNotEmpty()) prepends.toString() + rawAgsl else rawAgsl
        val finalDecls = if (prepends.isNotEmpty()) parseDeclarations(finalSource) else initial
        return PreparedAgsl(
            source = finalSource,
            declarations = finalDecls,
            remappedSingleInputName = remappedSingle,
            notes = notes,
        )
    }

    /**
     * Cleans up AOSP Android 13–15 `hwui/jni/Shader.cpp` `%s` varargs heap-garbage leaks
     * (e.g. `unable to find shader named Р\u0013B|`) and appends actionable AGSL guidance.
     */
    fun sanitizeRuntimeError(rawMessage: String?, rawAgsl: String? = null, uniformName: String? = null): String {
        val raw = rawMessage?.trim().orEmpty()
        val sb = StringBuilder(raw.length)
        var sawGarbled = false
        for (ch in raw) {
            val code = ch.code
            val isPrintableAscii = code in 0x20..0x7E
            val isWhitespace = ch == '\n' || ch == '\t'
            val isCjkOrCommonPunct = code in 0x3000..0x9FFF || code in 0xFF00..0xFFEF || code in 0x2000..0x206F
            if (isPrintableAscii || isWhitespace || isCjkOrCommonPunct) {
                sb.append(ch)
            } else {
                sawGarbled = true
            }
        }
        var cleaned = sb.toString().replace(Regex("\\s{2,}"), " ").trim()

        // Specifically rewrite AOSP's broken "unable to find shader/uniform named <garbage>" message.
        val missingShaderPrefix = "unable to find shader named"
        val missingUniformPrefix = "unable to find uniform named"
        if (cleaned.lowercase().contains(missingShaderPrefix)) {
            cleaned = if (!uniformName.isNullOrBlank()) {
                "着色器中未声明 `uniform shader $uniformName;`"
            } else {
                "着色器中未找到对应的 `uniform shader` 声明"
            }
        } else if (cleaned.lowercase().contains(missingUniformPrefix) && (sawGarbled || !uniformName.isNullOrBlank())) {
            cleaned = if (!uniformName.isNullOrBlank()) {
                "着色器中未声明 uniform `$uniformName`"
            } else {
                "着色器中未找到对应的 uniform 声明"
            }
        } else if (cleaned.isEmpty()) {
            cleaned = "AGSL 运行时错误"
        }

        val hints = ArrayList<String>()
        if (!rawAgsl.isNullOrBlank()) {
            val codeOnly = stripComments(rawAgsl)
            if (Regex("\\b(gl_FragCoord|gl_FragColor|texture2D|sampler2D|vec2|vec3|vec4)\\b").containsMatchIn(codeOnly)) {
                hints.add("Android AGSL 使用 `half4 main(float2 fragCoord)`、`float2/float4`、`uniform shader uInput;` 与 `uInput.eval(coord)`（非 GLSL `sampler2D`/`texture2D`/`vec4`）")
            }
        }
        if (cleaned.lowercase().contains("color") && cleaned.lowercase().contains("uniform")) {
            hints.add("十六进制颜色字符串 uniform 需声明为 `layout(color) uniform half4 uColor;`")
        }
        return if (hints.isEmpty()) cleaned else "$cleaned（提示：${hints.joinToString("；")}）"
    }

    /**
     * Converts requested `dpr` (default `1.0`, range `0.5..4.0`) to Android `DisplayMetrics` DPI
     * (`160 * dpr`), so `web_render` at `dpr = 1.0` maps `1 CSS px == 1 output px` (`window.innerWidth == width`).
     */
    fun computeWebRenderDensityDpi(dpr: Double): Int {
        val clamped = if (dpr.isNaN() || dpr.isInfinite()) 1.0 else dpr.coerceIn(0.5, 4.0)
        return (160.0 * clamped).roundToInt().coerceIn(80, 640)
    }

    fun normalizeDpr(raw: Double): Double =
        if (raw.isNaN() || raw.isInfinite()) 1.0 else raw.coerceIn(0.5, 4.0)
}
