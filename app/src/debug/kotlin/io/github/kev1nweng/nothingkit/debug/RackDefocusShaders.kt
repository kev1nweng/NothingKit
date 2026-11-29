package io.github.kev1nweng.nothingkit.debug

/**
 * RackDefocus: a lens-defocus blur (flat disc kernel, highlights bloom into bokeh discs) at about
 * Dual Kawase's cost. AGSL, which is SkSL, so the same code can later run in RenderEngine.
 *
 * Two passes, like Kawase's downsample + blur:
 * 1. [PYRAMID] halves the image down to the 1/`f` level, averaging 2×2 texels in "HDR": sRGB
 *    is decoded (γ 2 as x², cheaper than pow 2.2) and inverse-tonemapped
 *    (`x = y / (1 − boost·max(y))`), so a bright pixel keeps its energy instead of being averaged
 *    away; each level is tonemapped back for its 8-bit layer. A last step at that level averages
 *    each texel with its right/bottom neighbours (the disc's quads). Every source pixel is read once
 *    (a single 16×16-box pass read each 4 times and cost ≈2.2ms at 1/8 on Adreno 825).
 * 2. [discFixed] (the main mode) reads every texel of the disc at that level, 2×2 quads at a time:
 *    each quad-average texel already holds its quad's HDR average, so the gather reads texel
 *    centers only. A bilinear 2×2 tap would average the 8-bit
 *    encoded values before expansion: darker, and striped where texture alternates per texel.
 *    No sparse sampling, so no noise; one pass, so the kernel stays a flat disc (iterated small
 *    kernels converge to a Gaussian, which is what makes Kawase look milky).
 *    [BOKEH] is the first attempt, kept for comparison: a sparse golden-angle spiral, which has to
 *    gather from a level as coarse as its tap spacing (≈ R·√(π/N)) and still aliases or, jittered,
 *    turns grainy.
 * Optional axial chromatic aberration gives each channel its own disc radius; every tap is still
 * read once and weighed per channel.
 * The result is drawn upscaled over the original, cross-faded at small radii.
 */
internal object RackDefocusShaders {
    private const val COMMON = """
        uniform float boost;
        float3 decode(float3 c) { return c * c; }
        float3 encode(float3 c) { return sqrt(max(c, float3(0.0))); }
        float3 expand(float3 y) { return y / (1.0 - boost * max(max(y.r, y.g), y.b)); }
        float3 compress(float3 x) { return x / (1.0 + boost * max(max(x.r, x.g), x.b)); }
    """

    val DOWNSAMPLE = COMMON + """
        uniform shader image;
        uniform float factor;
        uniform float span;
        uniform int taps;
        uniform float2 imageMax;
        half4 main(float2 xy) {
            float2 base = xy * factor + 0.5 * (span - factor);
            float step = span / float(taps);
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

    /**
     * One prefilter pyramid step: averages a 2×2 block of `child` texels in HDR (each read at its
     * texel center, expanded, then averaged: a bilinear tap would average the encoded values).
     * Halving: `scale` 2, `bias` −0.5, `stride` 1. The disc's quad average at the last level:
     * `scale` 1, `bias` 0, `stride` 1 (texels u and u + 1); its 4×4 block average from the quad
     * image: `stride` 2. The full-resolution image (plain sRGB) and the stored levels
     * (tonemapped, encoded) expand the same way.
     */
    val PYRAMID = COMMON + """
        uniform shader child;
        uniform float scale;
        uniform float bias;
        uniform float stride;
        float3 tap(float2 p) { return expand(decode(child.eval(p).rgb)); }
        half4 main(float2 xy) {
            float2 b = xy * scale + bias;
            float3 s = tap(b) + tap(b + float2(stride, 0.0)) + tap(b + float2(0.0, stride)) + tap(b + float2(stride, stride));
            return half4(half3(encode(compress(s * 0.25))), 1.0);
        }
    """

    val BOKEH = COMMON + """
        uniform shader child;
        uniform float toInput;
        uniform float radius;
        uniform int count;
        uniform float jitter;
        uniform float ca;
        uniform float2 maxXY;
        float3 tap(float2 p) { return expand(decode(child.eval(clamp(p * toInput, float2(0.5), maxXY)).rgb)); }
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

    /**
     * Upscales a gather level to the screen with a cubic B-spline in 4 bilinear taps (GPU Gems 2,
     * ch. 20): smooth where bilinear shows the low-res grid. `scale` is the level factor, `shift`
     * where the level's content sits, in its texels.
     */
    const val UPSAMPLE = """
        uniform shader src;
        uniform float scale;
        uniform float shift;
        half4 main(float2 xy) {
            float2 t = xy / scale - shift - 0.5;
            float2 i = floor(t);
            float2 f = t - i;
            float2 f2 = f * f;
            float2 f3 = f2 * f;
            float2 w0 = (-f3 + 3.0 * f2 - 3.0 * f + 1.0) / 6.0;
            float2 w1 = (3.0 * f3 - 6.0 * f2 + 4.0) / 6.0;
            float2 w2 = (-3.0 * f3 + 3.0 * f2 + 3.0 * f + 1.0) / 6.0;
            float2 w3 = f3 / 6.0;
            float2 g0 = w0 + w1;
            float2 g1 = w2 + w3;
            float2 h0 = i - 0.5 + w1 / g0;
            float2 h1 = i + 1.5 + w3 / g1;
            return g0.y * (g0.x * src.eval(float2(h0.x, h0.y)) + g1.x * src.eval(float2(h1.x, h0.y)))
                 + g1.y * (g0.x * src.eval(float2(h0.x, h1.y)) + g1.x * src.eval(float2(h1.x, h1.y)));
        }
    """

    /** Smallest disc radius, in gather-level texels, that still reads as round. */
    private const val MIN_DISC_TEXELS = 8f

    /** Most taps a [discFixed] shader takes; the level gets coarser until the disc fits. */
    const val MAX_DISC_TAPS = 160

    /** Chromatic-aberration steps the disc layouts are built for. */
    private const val CA_STEP = 0.02f

    /**
     * Which [discFixed] shader draws a disc: level 1/[f], whole radius [r] in its texels, and
     * the aberration rounded up to [caStep] × [CA_STEP]: one shader serves a range of discs, so an
     * animated radius doesn't compile a shader per frame. With [exact] ≥ 0 it is instead built for
     * that one radius (texels) and aberration [exactCa]: no taps that only a larger disc in the
     * range would touch (R = 40: 64 taps instead of 76), for a radius that stays put.
     */
    data class DiscKey(val f: Int, val r: Int, val caStep: Int, val exact: Float = -1f, val exactCa: Float = 0f)

    /**
     * The key for a disc of [radius] full-resolution px: the finest level that gives the disc
     * ≥ [MIN_DISC_TEXELS] of radius (coarser draws it as a blocky polygon, and 5 at 1/8 for R = 40
     * had visibly soft edges even with the bicubic upscale), no finer than 1/4 (cost grows as
     * R²/f⁴), coarsened until the layout fits [MAX_DISC_TAPS].
     */
    fun discKey(radius: Float, ca: Float, exact: Boolean = false): DiscKey {
        val caStep = kotlin.math.ceil(ca / CA_STEP - 1e-4f).toInt().coerceAtLeast(0)
        var f = Integer.highestOneBit(kotlin.math.max(1, (radius / MIN_DISC_TEXELS).toInt())).coerceAtLeast(4)
        while (true) {
            val r = radius / f
            val key = if (exact) DiscKey(f, r.toInt(), caStep, r, ca) else DiscKey(f, r.toInt(), caStep)
            if (discLayout(key).taps <= MAX_DISC_TAPS) return key
            f *= 2
        }
    }

    /** Dual Kawase (Marius Bjørge, ARM, SIGGRAPH 2015) downsample: `child` is twice the output size. */
    const val KAWASE_DOWN = """
        uniform shader child;
        uniform float offset;
        half4 main(float2 xy) {
            float2 p = xy * 2.0;
            half4 c = child.eval(p) * 4.0;
            c += child.eval(p + float2(-offset, -offset));
            c += child.eval(p + float2(offset, offset));
            c += child.eval(p + float2(offset, -offset));
            c += child.eval(p + float2(-offset, offset));
            return c / 8.0;
        }
    """

    /** Dual Kawase upsample: `child` is half the output size. */
    const val KAWASE_UP = """
        uniform shader child;
        uniform float offset;
        half4 main(float2 xy) {
            float2 p = xy * 0.5;
            float o = offset;
            half4 c = child.eval(p + float2(-2.0 * o, 0.0));
            c += child.eval(p + float2(-o, o)) * 2.0;
            c += child.eval(p + float2(0.0, 2.0 * o));
            c += child.eval(p + float2(o, o)) * 2.0;
            c += child.eval(p + float2(2.0 * o, 0.0));
            c += child.eval(p + float2(o, -o)) * 2.0;
            c += child.eval(p + float2(0.0, -2.0 * o));
            c += child.eval(p + float2(-o, -o)) * 2.0;
            return c / 12.0;
        }
    """

    /**
     * A fixed tap layout for [discFixed], valid for every disc its [DiscKey] covers (radius in
     * [r, r + 1) texels, aberration up to the key's step): [quads] are every 2×2 quad the largest
     * (red) disc touches, [blocks] the 4×4 blocks (4 quads) the smallest (blue) disc already
     * covers fully, read once from the block-average image. Grouping full texels is exact, so the
     * result equals the all-quads gather. Each tap is read once for all three channels, which
     * weigh it by their own disc's coverage, so aberration only adds the red disc's wider rim.
     * Offsets are first texels, as (x, y) pairs, in row order for the texture cache.
     */
    class DiscLayout(val quads: IntArray, val blocks: IntArray) {
        val taps get() = (quads.size + blocks.size) / 2
    }

    private val layouts = java.util.concurrent.ConcurrentHashMap<DiscKey, DiscLayout>()

    private fun quadCoverage(radius: Float, x: Int, y: Int): Float {
        var sum = 0f
        for (t in 0..3) {
            val dx = x + (t and 1) - 0.5f
            val dy = y + (t shr 1) - 0.5f
            sum += (radius + 0.5f - kotlin.math.sqrt(dx * dx + dy * dy)).coerceIn(0f, 1f)
        }
        return sum
    }

    fun discLayout(key: DiscKey): DiscLayout = layouts.getOrPut(key) {
        val ca = if (key.exact >= 0f) key.exactCa else key.caStep * CA_STEP
        val touch = if (key.exact >= 0f) key.exact * (1f + ca) else (key.r + 0.999f) * (1f + ca)
        val fullAt = (if (key.exact >= 0f) key.exact else key.r.toFloat()) * (1f - ca)
        val n = kotlin.math.ceil((touch + 3f) / 2f).toInt() + 1
        val all = ArrayList<Pair<Int, Int>>()
        for (j in -n..n) for (i in -n..n) if (quadCoverage(touch, 2 * i, 2 * j) > 0f) all += 2 * i to 2 * j
        val full = all.filter { quadCoverage(fullAt, it.first, it.second) >= 4f }.toSet()
        var best: Pair<List<Pair<Int, Int>>, List<Pair<Int, Int>>>? = null
        for (ox in intArrayOf(0, 2)) for (oy in intArrayOf(0, 2)) {
            val blocks = ArrayList<Pair<Int, Int>>()
            val used = HashSet<Pair<Int, Int>>()
            for (q in all) {
                if (Math.floorMod(q.first - ox, 4) != 0 || Math.floorMod(q.second - oy, 4) != 0) continue
                val four = listOf(q, q.first + 2 to q.second, q.first to q.second + 2, q.first + 2 to q.second + 2)
                if (four.all { it in full }) {
                    blocks += q
                    used += four
                }
            }
            val quads = all.filter { it !in used }
            if (best == null || blocks.size + quads.size < best.first.size + best.second.size) best = quads to blocks
        }
        fun flat(l: List<Pair<Int, Int>>) = l.sortedWith(compareBy({ it.second }, { it.first })).flatMap { listOf(it.first, it.second) }.toIntArray()
        DiscLayout(flat(best!!.first), flat(best.second))
    }

    /**
     * Per-channel weights (r, g, b per tap: quads, then blocks) for [layout] at [radius] gather
     * texels; each channel sums to 1. Axial aberration: red's disc is (1 + [ca])× green's, blue's
     * (1 − [ca])×.
     */
    fun discWeights(layout: DiscLayout, radius: Float, ca: Float): FloatArray {
        val w = FloatArray(layout.taps * 3)
        val q = layout.quads.size / 2
        for ((c, scale) in floatArrayOf(1f + ca, 1f, 1f - ca).withIndex()) {
            val r = radius * scale
            var total = 0f
            for (k in 0 until layout.taps) {
                val v = if (k < q) quadCoverage(r, layout.quads[2 * k], layout.quads[2 * k + 1]) else 16f
                w[3 * k + c] = v
                total += v
            }
            if (total <= 0f) {
                // A disc under ~0.2 texels covers no texel center: the center quad alone.
                for (k in 0 until q) if (layout.quads[2 * k] == 0 && layout.quads[2 * k + 1] == 0) w[3 * k + c] = 1f
            } else {
                for (k in 0 until layout.taps) w[3 * k + c] /= total
            }
        }
        return w
    }

    /** One statement per tap of [layout]; [line] gets (sampler, weight index, x, y). */
    fun discStatements(layout: DiscLayout, line: (String, Int, Int, Int) -> String): String {
        val q = layout.quads.size / 2
        return (0 until layout.taps).joinToString("\n") { k ->
            if (k < q) line("child", k, layout.quads[2 * k], layout.quads[2 * k + 1])
            else line("block", k, layout.blocks[2 * (k - q)], layout.blocks[2 * (k - q) + 1])
        }
    }

    /**
     * The dense disc gather: every texel of the disc at the gather level, read as 2×2 quads from a
     * prefilter whose texels already average their quad (in HDR), so each tap is one texel-center
     * read with the quad's coverage weight; no sparse sampling, so no aliasing or noise, and the
     * edge is antialiased by texel coverage. Compiled for one [DiscLayout]: offsets are constants (no uniform-array loop, no
     * per-tap edge clamp; the taps are texel centers, so CLAMP tiling already repeats the edge),
     * weights are uniforms. ≈40% faster than a uniform-array loop on Adreno 825; the 4×4 blocks cut the taps
     * by another third. `block` is the quad image's [PYRAMID] with `stride` 2. The color math is
     * half precision (fp16 ALU runs at twice the rate on Adreno; HDR values stay under
     * 1 / (1 − boost) and the 8-bit output hides fp16 rounding); coordinates stay float.
     */
    fun discFixed(layout: DiscLayout) = """
        uniform half boost;
        uniform shader child;
        uniform shader block;
        uniform half3 w[${layout.taps}];
        half3 expandEncoded(half3 c) {
            half3 y = c * c;
            return y / (1.0 - boost * max(max(y.r, y.g), y.b));
        }
        half3 tap_child(float2 p) { return expandEncoded(child.eval(p).rgb); }
        half3 tap_block(float2 p) { return expandEncoded(block.eval(p).rgb); }
        half4 main(float2 xy) {
            half3 sum = half3(0.0);
            ${discStatements(layout) { s, k, x, y -> "sum += w[$k] * tap_$s(xy + float2($x, $y));" }}
            sum = sum / (1.0 + boost * max(max(sum.r, sum.g), sum.b));
            return half4(sqrt(max(sum, half3(0.0))), 1.0);
        }
    """
}
