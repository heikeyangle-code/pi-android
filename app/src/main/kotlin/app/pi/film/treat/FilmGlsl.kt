package app.pi.film.treat

/**
 * Shared GLSL snippets so the standalone effects and [FilmFillGlEffect] run identical math.
 */
object FilmFinishGlsl {
    const val UNIFORMS = """
            uniform vec2 uTexel;
            uniform float uSharpen;
            uniform float uClarity;
            uniform float uGrain;
            uniform float uVignette;
            uniform float uDenoise;
            uniform float uGrainSeed;
            uniform float uStageAspect;
    """

    const val FUNCTIONS = """
            float ffLuma(vec3 c) { return dot(c, vec3(0.2126, 0.7152, 0.0722)); }
            float ffHash(vec2 p) {
                p = fract(p * vec2(123.34, 456.21));
                p += dot(p, p + 45.32);
                return fract(p.x * p.y);
            }
            vec3 applyFinish(vec3 c, vec2 uv) {
                // Spatial denoise: edge-preserving blend with a 3x3 average (0..1 strength from --of-denoise/100).
                if (uDenoise > 0.001) {
                    vec3 avg = c * 0.25;
                    vec3 n = texture2D(uTexSampler, uv + vec2(0.0, uTexel.y)).rgb;
                    vec3 s = texture2D(uTexSampler, uv - vec2(0.0, uTexel.y)).rgb;
                    vec3 e = texture2D(uTexSampler, uv + vec2(uTexel.x, 0.0)).rgb;
                    vec3 w = texture2D(uTexSampler, uv - vec2(uTexel.x, 0.0)).rgb;
                    avg += (n + s + e + w) * 0.125;
                    vec3 ne = texture2D(uTexSampler, uv + uTexel).rgb;
                    vec3 nw = texture2D(uTexSampler, uv + vec2(-uTexel.x, uTexel.y)).rgb;
                    vec3 se = texture2D(uTexSampler, uv + vec2(uTexel.x, -uTexel.y)).rgb;
                    vec3 sw = texture2D(uTexSampler, uv - uTexel).rgb;
                    avg += (ne + nw + se + sw) * 0.0625;
                    float edge = smoothstep(0.02, 0.18, abs(ffLuma(c) - ffLuma(avg)));
                    c = mix(c, avg, uDenoise * (1.0 - edge));
                }
                // Sharpen: fine detail (3x3 laplacian), and clarity: larger shapes (5-tap mid-frequency contrast).
                if (uSharpen > 0.001) {
                    vec3 blur = (texture2D(uTexSampler, uv + vec2(0.0, uTexel.y)).rgb +
                                 texture2D(uTexSampler, uv - vec2(0.0, uTexel.y)).rgb +
                                 texture2D(uTexSampler, uv + vec2(uTexel.x, 0.0)).rgb +
                                 texture2D(uTexSampler, uv - vec2(uTexel.x, 0.0)).rgb) * 0.25;
                    c += (c - blur) * (uSharpen * 1.6);
                }
                if (abs(uClarity) > 0.001) {
                    vec2 d = uTexel * 3.0;
                    vec3 blur = (texture2D(uTexSampler, uv + vec2(0.0, d.y)).rgb +
                                 texture2D(uTexSampler, uv - vec2(0.0, d.y)).rgb +
                                 texture2D(uTexSampler, uv + vec2(d.x, 0.0)).rgb +
                                 texture2D(uTexSampler, uv - vec2(d.x, 0.0)).rgb) * 0.25;
                    c += (c - blur) * (uClarity * 0.9);
                }
                // Vignette: corners darker (or lighter below 0), sized by the stage's long side.
                if (abs(uVignette) > 0.001) {
                    vec2 p = uv - vec2(0.5);
                    p.x *= uStageAspect;
                    float r = length(p) / (0.5 * sqrt(1.0 + uStageAspect * uStageAspect));
                    float k = smoothstep(0.35, 1.0, r);
                    c *= mix(1.0, 1.0 - 0.65 * uVignette, k);
                }
                // Film grain: another each 24th of a second, the same at the same moment.
                if (uGrain > 0.001) {
                    float g = ffHash(uv * vec2(1920.0, 1080.0) + vec2(uGrainSeed * 91.7, uGrainSeed * 37.3)) - 0.5;
                    c += g * (uGrain * 0.22);
                }
                return c;
            }
    """
}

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
