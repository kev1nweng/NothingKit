package io.github.kev1nweng.nothingkit.debug

/**
 * RackDefocus: a lens-defocus blur (flat disc kernel, highlights bloom into bokeh discs) at about
 * Dual Kawase's cost. AGSL, which is SkSL, so the same code can later run in RenderEngine.
 *
 * Two passes, like Kawase's downsample + blur:
 * 1. [DOWNSAMPLE] box-averages a `factor`×`factor` block in "HDR": sRGB is decoded
 *    (γ 2.2) and inverse-tonemapped (`x = y / (1 − boost·max(y))`), so a bright pixel keeps its
 *    energy instead of being averaged away. The result is tonemapped back for the 8-bit layer.
 *    The level is about as coarse as the spiral's tap spacing (≈ R·√(π/N)): a sparse gather over
 *    a finer level only hits a small highlight with a few taps and draws it as a dot pattern.
 *    That spacing is also how soft the disc's edge is.
 * 2. [BOKEH] gathers `count` taps on a golden-angle spiral that fills the disc evenly (one pass,
 *    not iterated: iterated small kernels converge to a Gaussian, which is what makes Kawase look
 *    milky). Each pixel rotates the spiral by interleaved gradient noise, turning the sparse
 *    sampling's aliasing into fine grain. Optional axial chromatic aberration gives each channel
 *    its own disc radius (3 evals per tap).
 * The gather runs at its own (finer) level over the prefiltered one upscaled bilinearly, and its
 * result is drawn upscaled over the original, cross-faded at small radii.
 */
internal object RackDefocusShaders {
    private const val COMMON = """
        uniform float boost;
        float3 decode(float3 c) { return pow(max(c, float3(0.0)), float3(2.2)); }
        float3 encode(float3 c) { return pow(max(c, float3(0.0)), float3(1.0 / 2.2)); }
        float3 expand(float3 y) { return y / (1.0 - boost * max(max(y.r, y.g), y.b)); }
        float3 compress(float3 x) { return x / (1.0 + boost * max(max(x.r, x.g), x.b)); }
    """

    val DOWNSAMPLE = COMMON + """
        uniform shader image;
        uniform float factor;
        uniform int taps;
        uniform float2 imageMax;
        half4 main(float2 xy) {
            float2 base = xy * factor;
            float step = factor / float(taps);
            float center = (float(taps) - 1.0) * 0.5;
            float3 sum = float3(0.0);
            for (int j = 0; j < 16; j++) {
                if (j >= taps) break;
                for (int i = 0; i < 16; i++) {
                    if (i >= taps) break;
                    float2 p = base + (float2(float(i), float(j)) - center) * step;
                    sum += expand(decode(image.eval(clamp(p, float2(0.5), imageMax)).rgb));
                }
            }
            return half4(half3(encode(compress(sum / float(taps * taps)))), 1.0);
        }
    """

    val BOKEH = COMMON + """
        uniform shader child;
        uniform float radius;
        uniform int count;
        uniform float jitter;
        uniform float ca;
        uniform float2 maxXY;
        float3 tap(float2 p) { return expand(decode(child.eval(clamp(p, float2(0.5), maxXY)).rgb)); }
        half4 main(float2 xy) {
            float rot = jitter * 6.2831853 * fract(52.9829189 * fract(dot(xy, float2(0.06711056, 0.00583715))));
            float n = float(count);
            float3 sum = float3(0.0);
            for (int i = 0; i < 128; i++) {
                if (i >= count) break;
                float fi = float(i);
                float r = radius * sqrt((fi + 0.5) / n);
                float a = fi * 2.39996323 + rot;
                float2 o = float2(cos(a), sin(a)) * r;
                if (ca > 0.0) {
                    sum.r += tap(xy + o * (1.0 + ca)).r;
                    sum.g += tap(xy + o).g;
                    sum.b += tap(xy + o * (1.0 - ca)).b;
                } else {
                    sum += tap(xy + o);
                }
            }
            return half4(half3(encode(compress(sum / n))), 1.0);
        }
    """
}
