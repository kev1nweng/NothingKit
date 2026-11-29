package io.github.kev1nweng.nothingkit.debug

/**
 * GLSL ES 3.0 ports of [RackDefocusShaders] for [BlurBench]'s timer queries; keep them in step.
 * `xy` is `gl_FragCoord.xy` (pixel centers, as in AGSL) and `child.eval(p)` is
 * `texture(child, p / childSize)`.
 */
internal object GlslShaders {
    const val VERTEX = """#version 300 es
        void main() {
            vec2 p = vec2(float((gl_VertexID << 1) & 2), float(gl_VertexID & 2));
            gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
        }
    """

    private const val HEAD = """#version 300 es
        precision highp float;
        out vec4 fragColor;
        uniform float boost;
        vec3 decode(vec3 c) { return c * c; }
        vec3 encode(vec3 c) { return sqrt(max(c, vec3(0.0))); }
        vec3 expand(vec3 y) { return y / (1.0 - boost * max(max(y.r, y.g), y.b)); }
        vec3 compress(vec3 x) { return x / (1.0 + boost * max(max(x.r, x.g), x.b)); }
    """

    const val PYRAMID = HEAD + """
        uniform sampler2D child;
        uniform vec2 childSize;
        uniform float scale;
        uniform float bias;
        uniform float stride;
        vec3 tap(vec2 p) { return expand(decode(texture(child, p / childSize).rgb)); }
        void main() {
            vec2 b = gl_FragCoord.xy * scale + bias;
            vec3 s = tap(b) + tap(b + vec2(stride, 0.0)) + tap(b + vec2(0.0, stride)) + tap(b + vec2(stride, stride));
            fragColor = vec4(encode(compress(s * 0.25)), 1.0);
        }
    """

    const val DOWNSAMPLE = HEAD + """
        uniform sampler2D image;
        uniform vec2 imageSize;
        uniform float factor;
        uniform float span;
        uniform int taps;
        uniform vec2 imageMax;
        void main() {
            vec2 base = gl_FragCoord.xy * factor + 0.5 * (span - factor);
            float step = span / float(taps);
            float center = (float(taps) - 1.0) * 0.5;
            vec3 sum = vec3(0.0);
            for (int j = 0; j < 16; j++) {
                if (j >= taps) break;
                for (int i = 0; i < 16; i++) {
                    if (i >= taps) break;
                    vec2 p = base + (vec2(float(i), float(j)) - center) * step;
                    sum += expand(decode(texture(image, clamp(p, vec2(0.5), imageMax) / imageSize).rgb));
                }
            }
            fragColor = vec4(encode(compress(sum / float(taps * taps))), 1.0);
        }
    """

    /** [RackDefocusShaders.discFixed]; [half] = false keeps the color math in highp to compare. */
    fun discFixed(layout: RackDefocusShaders.DiscLayout, half: Boolean = true): String {
        val c = if (half) "mediump" else "highp"
        return """#version 300 es
        precision highp float;
        out vec4 fragColor;
        uniform $c float boost;
        uniform sampler2D child;
        uniform sampler2D block;
        uniform vec2 childSize;
        uniform $c vec3 w[${layout.taps}];
        $c vec3 tap(sampler2D s, vec2 p) {
            $c vec3 y = texture(s, p).rgb;
            y = y * y;
            return y / (1.0 - boost * max(max(y.r, y.g), y.b));
        }
        void main() {
            vec2 inv = 1.0 / childSize;
            vec2 uv = gl_FragCoord.xy * inv;
            $c vec3 sum = vec3(0.0);
            ${RackDefocusShaders.discStatements(layout) { s, k, x, y -> "sum += w[$k] * tap($s, uv + vec2($x.0, $y.0) * inv);" }}
            sum = sum / (1.0 + boost * max(max(sum.r, sum.g), sum.b));
            fragColor = vec4(sqrt(max(sum, vec3(0.0))), 1.0);
        }
    """
    }

    const val UPSAMPLE = """#version 300 es
        precision highp float;
        out vec4 fragColor;
        uniform sampler2D src;
        uniform vec2 srcSize;
        uniform float scale;
        uniform float shift;
        vec4 ev(vec2 p) { return texture(src, p / srcSize); }
        void main() {
            vec2 t = gl_FragCoord.xy / scale - shift - 0.5;
            vec2 i = floor(t);
            vec2 f = t - i;
            vec2 f2 = f * f;
            vec2 f3 = f2 * f;
            vec2 w0 = (-f3 + 3.0 * f2 - 3.0 * f + 1.0) / 6.0;
            vec2 w1 = (3.0 * f3 - 6.0 * f2 + 4.0) / 6.0;
            vec2 w2 = (-3.0 * f3 + 3.0 * f2 + 3.0 * f + 1.0) / 6.0;
            vec2 w3 = f3 / 6.0;
            vec2 g0 = w0 + w1;
            vec2 g1 = w2 + w3;
            vec2 h0 = i - 0.5 + w1 / g0;
            vec2 h1 = i + 1.5 + w3 / g1;
            fragColor = g0.y * (g0.x * ev(vec2(h0.x, h0.y)) + g1.x * ev(vec2(h1.x, h0.y)))
                      + g1.y * (g0.x * ev(vec2(h0.x, h1.y)) + g1.x * ev(vec2(h1.x, h1.y)));
        }
    """

    const val KAWASE_DOWN = """#version 300 es
        precision highp float;
        out vec4 fragColor;
        uniform sampler2D child;
        uniform vec2 childSize;
        uniform float offset;
        vec4 ev(vec2 p) { return texture(child, p / childSize); }
        void main() {
            vec2 p = gl_FragCoord.xy * 2.0;
            vec4 c = ev(p) * 4.0;
            c += ev(p + vec2(-offset, -offset));
            c += ev(p + vec2(offset, offset));
            c += ev(p + vec2(offset, -offset));
            c += ev(p + vec2(-offset, offset));
            fragColor = c / 8.0;
        }
    """

    const val KAWASE_UP = """#version 300 es
        precision highp float;
        out vec4 fragColor;
        uniform sampler2D child;
        uniform vec2 childSize;
        uniform float offset;
        vec4 ev(vec2 p) { return texture(child, p / childSize); }
        void main() {
            vec2 p = gl_FragCoord.xy * 0.5;
            float o = offset;
            vec4 c = ev(p + vec2(-2.0 * o, 0.0));
            c += ev(p + vec2(-o, o)) * 2.0;
            c += ev(p + vec2(0.0, 2.0 * o));
            c += ev(p + vec2(o, o)) * 2.0;
            c += ev(p + vec2(2.0 * o, 0.0));
            c += ev(p + vec2(o, -o)) * 2.0;
            c += ev(p + vec2(0.0, -2.0 * o));
            c += ev(p + vec2(-o, -o)) * 2.0;
            fragColor = c / 12.0;
        }
    """
}
