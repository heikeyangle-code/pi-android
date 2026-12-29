package app.pi.film.treat

/**
 * Shared GLSL snippets so the standalone effects and [FilmFillGlEffect] run identical math.
 */
object FilmCssFilterGlsl {
    const val UNIFORMS = """
            uniform float uBrightness;
            uniform float uContrast;
            uniform float uSaturate;
            uniform float uGrayscale;
            uniform float uSepia;
            uniform float uHueRotate;
            uniform float uInvert;
    """

    const val FUNCTIONS = """
            vec3 ffHueRotate(vec3 c, float a) {
                float cosA = cos(a), sinA = sin(a);
                mat3 m = mat3(
                    0.213 + cosA * 0.787 - sinA * 0.213,
                    0.213 - cosA * 0.213 + sinA * 0.143,
                    0.213 - cosA * 0.213 - sinA * 0.787,
                    0.715 - cosA * 0.715 - sinA * 0.715,
                    0.715 + cosA * 0.285 + sinA * 0.140,
                    0.715 - cosA * 0.715 + sinA * 0.715,
                    0.072 - cosA * 0.072 + sinA * 0.928,
                    0.072 - cosA * 0.072 - sinA * 0.283,
                    0.072 + cosA * 0.928 + sinA * 0.072
                );
                return clamp(c * m, 0.0, 1.0);
            }
            vec3 applyCssFilter(vec3 c) {
                c *= uBrightness;
                c = (c - 0.5) * uContrast + 0.5;
                float luma = dot(c, vec3(0.2126, 0.7152, 0.0722));
                c = mix(vec3(luma), c, uSaturate);
                if (abs(uHueRotate) > 1e-4) c = ffHueRotate(c, uHueRotate);
                if (uSepia > 0.001) {
                    vec3 s = vec3(
                        dot(c, vec3(0.393, 0.769, 0.189)),
                        dot(c, vec3(0.349, 0.686, 0.168)),
                        dot(c, vec3(0.272, 0.534, 0.131))
                    );
                    c = mix(c, s, uSepia);
                }
                if (uGrayscale > 0.001) c = mix(c, vec3(dot(c, vec3(0.2126, 0.7152, 0.0722))), uGrayscale);
                if (uInvert > 0.001) c = mix(c, vec3(1.0) - c, uInvert);
                return clamp(c, 0.0, 1.0);
            }
    """
}
