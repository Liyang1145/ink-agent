package com.inkagent.image

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * v0.6.32 「扫描化」: a photo (or screenshot) of handwriting / print → black ink on a transparent background.
 * Pure Kotlin on ARGB IntArrays (no Android types) so the JVM unit tests run exactly this code.
 *
 *  1. grey = 0.7·luma + 0.3·min(R,G,B) (coloured ink keeps its contrast, pale coloured grid lines stay pale);
 *     a dark-mode screenshot (paper median < 0.42) is inverted first.
 *  2. paper brightness: block max on a ~300-px grid → morphological closing (max then min, radius ≈1.2% of the
 *     short side: removes strokes, keeps shadow edges) → box blur → bilinear up; grey ÷ paper = flat page, so
 *     uneven light and soft shadows disappear. darkness d = 1 − grey/paper.
 *  3. thresholds from the darkness histogram: paper noise (p50, spread), Otsu over everything above the noise
 *     (faint marks vs ink), high threshold = faint-class mean + 0.38·(ink-class mean − faint mean), low threshold
 *     ≥ 0.22 above which a pixel can be ink at all (faint grid / ruled lines sit below it).
 *  4. hysteresis: 8-connected components of d > low are kept when they reach the high threshold, are not
 *     specks, and do not lie mostly in the outer 2.5% band (a desk/bezel edge left by a loose crop).
 *  5. soft alpha = smoothstep(d; 0.7·low → ~high+0.12) on and next to kept components — anti-aliased edges keep
 *     their partial coverage instead of being binarised. Ink is pure black, or (keepColor) the original colour
 *     with the paper's light divided out.
 */
object ImageScan {
    data class Params(val sensitivity: Float = 0f, val keepColor: Boolean = false)

    class Stats(
        val low: Float, val high: Float, val inkLevel: Float, val inverted: Boolean,
        val components: Int, val kept: Int, val transparentFrac: Float, val inkFrac: Float, val ms: Long,
    ) {
        override fun toString() = String.format(java.util.Locale.US, "low=%.3f high=%.3f ink=%.3f inv=%s comps=%d kept=%d transparent=%.3f inkFrac=%.4f ms=%d",
            low, high, inkLevel, inverted, components, kept, transparentFrac, inkFrac, ms)
    }

    class Result(val px: IntArray, val w: Int, val h: Int, val stats: Stats)

    fun scan(src: IntArray, w: Int, h: Int, p: Params = Params()): Result {
        val t0 = System.currentTimeMillis()
        val n = w * h
        require(src.size >= n && w > 0 && h > 0)
        val s = min(w, h)
        // ---- 1. grey (transparent source pixels composited over white)
        val g = FloatArray(n)
        for (i in 0 until n) {
            val c = src[i]
            val a = (c ushr 24) / 255f
            var r = ((c shr 16) and 255).toFloat(); var gg = ((c shr 8) and 255).toFloat(); var b = (c and 255).toFloat()
            if (a < 1f) { r = r * a + 255f * (1 - a); gg = gg * a + 255f * (1 - a); b = b * a + 255f * (1 - a) }
            val luma = 0.299f * r + 0.587f * gg + 0.114f * b
            g[i] = (0.7f * luma + 0.3f * min(r, min(gg, b))) / 255f
        }
        // ---- 2. paper brightness on a coarse grid
        val bs = max(1, (s / 300.0).roundToInt())
        val gw = (w + bs - 1) / bs; val gh = (h + bs - 1) / bs
        var blk = blockMax(g, w, h, bs, gw, gh)
        val inverted = median(blk) < 0.42f
        if (inverted) { for (i in 0 until n) g[i] = 1f - g[i]; blk = blockMax(g, w, h, bs, gw, gh) }
        val r = max(2, (0.012 * s / bs).roundToInt())
        var bg = minFilter(maxFilter(blk, gw, gh, r), gw, gh, r)
        val rb = max(1, r / 2)
        bg = boxBlur(boxBlur(bg, gw, gh, rb), gw, gh, rb)
        for (i in bg.indices) if (bg[i] < 0.06f) bg[i] = 0.06f
        val up = Upsampler(bg, gw, gh, bs, w)
        // d = 1 − grey/paper, in place
        val hist = IntArray(256)
        val bgRow = FloatArray(w)
        for (y in 0 until h) {
            up.row(y, bgRow)
            val o = y * w
            for (x in 0 until w) {
                val v = 1f - min(1f, g[o + x] / bgRow[x])
                g[o + x] = v
                hist[min(255, (v * 255f).toInt())]++
            }
        }
        val d = g
        // ---- 3. thresholds
        val p50 = percentileBin(hist, n, 0.5); val p75 = percentileBin(hist, n, 0.75)
        val noise = max(2.0, (p75 - p50) * 1.5)
        val lo = min(250, p50 + (3 * noise).toInt() + 6)
        val t = otsu(hist, lo, 256)
        var c0 = 0.0; var s0 = 0.0; var c1 = 0.0; var s1 = 0.0
        for (k in lo..t) { c0 += hist[k]; s0 += hist[k].toDouble() * k }
        for (k in t + 1 until 256) { c1 += hist[k]; s1 += hist[k].toDouble() * k }
        val m0 = s0 / max(1.0, c0); val m1 = s1 / max(1.0, c1)
        val th = ((m0 + 0.38 * (m1 - m0)) / 255.0).coerceIn(0.14, 0.42)
        val noiseFloor = (p50 + 4.0 * noise) / 255.0
        var tlo = max(0.22, noiseFloor).coerceIn(0.1, 0.45)
        var thi = max(tlo + 0.08, th)
        val f = 1.0 - 0.4 * p.sensitivity.coerceIn(-1f, 1f)
        tlo = (tlo * f).coerceIn(0.06, 0.6); thi = (thi * f).coerceIn(tlo + 0.04, 0.75)
        val low = tlo.toFloat(); val high = thi.toFloat()
        // typical ink darkness: 85th percentile of d above the high threshold
        val inkHist = IntArray(1024); var inkCount = 0
        for (i in 0 until n) { val v = d[i]; if (v > high) { inkHist[min(1023, (v * 1023f).toInt())]++; inkCount++ } }
        var inkL = if (inkCount > 50) percentileBin(inkHist, inkCount, 0.85) / 1023f else min(1f, high + 0.3f)
        inkL = max(inkL, high + 0.1f)
        // ---- 4. hysteresis components of d > low
        val cc = Components.label8(d, w, h, low)
        val nl = cc.count
        val area = IntArray(nl + 1); val peak = FloatArray(nl + 1); val inBand = IntArray(nl + 1)
        val band = max(2, (0.025 * s).roundToInt())
        val lab = cc.labels
        for (y in 0 until h) {
            val yb = y < band || y >= h - band
            val o = y * w
            for (x in 0 until w) {
                val l = lab[o + x]
                if (l == 0) continue
                area[l]++
                if (d[o + x] > peak[l]) peak[l] = d[o + x]
                if (yb || x < band || x >= w - band) inBand[l]++
            }
        }
        val amin = max(3.0, (s / 1000.0) * (s / 1000.0) * 4)
        val keep = BooleanArray(nl + 1)
        var kept = 0
        for (l in 1..nl) {
            keep[l] = area[l] >= amin && peak[l] > high && inBand[l] <= 0.5 * area[l]
            if (keep[l]) kept++
        }
        // ---- 5. soft alpha next to kept components
        val a0 = 0.7f * low
        val a1 = max(a0 + 0.1f, min(0.85f * inkL, high + 0.12f))
        val inv = 1f / (a1 - a0)
        val out = src
        var transparent = 0; var inkPx = 0
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) {
                val i = o + x
                val v = d[i]
                if (v <= a0 || !near(lab, keep, w, h, x, y)) { out[i] = 0; transparent++; continue }
                var q = (v - a0) * inv
                if (q > 1f) q = 1f
                val al = q * q * (3f - 2f * q)
                val a8 = (al * 255f + 0.5f).toInt()
                if (a8 == 0) { out[i] = 0; transparent++; continue }
                if (a8 >= 128) inkPx++
                val rgb = if (p.keepColor && !inverted) inkColour(src[i], up.at(x, y)) else 0
                out[i] = (a8 shl 24) or rgb
            }
        }
        val stats = Stats(low, high, inkL, inverted, nl, kept, transparent.toFloat() / n, inkPx.toFloat() / n, System.currentTimeMillis() - t0)
        return Result(out, w, h, stats)
    }

    /** The pixel's colour with the paper's light divided out, deepened a little (ink loses the paper's wash). */
    private fun inkColour(c: Int, paper: Float): Int {
        fun ch(v: Int): Int {
            var x = v / 255f / paper
            if (x > 1f) x = 1f
            x = (x - 0.5f) * 1.25f + 0.35f
            return (x.coerceIn(0f, 1f) * 255f).toInt()
        }
        return (ch((c shr 16) and 255) shl 16) or (ch((c shr 8) and 255) shl 8) or ch(c and 255)
    }

    private fun near(lab: IntArray, keep: BooleanArray, w: Int, h: Int, x: Int, y: Int): Boolean {
        val y0 = max(0, y - 1); val y1 = min(h - 1, y + 1); val x0 = max(0, x - 1); val x1 = min(w - 1, x + 1)
        for (yy in y0..y1) { val o = yy * w; for (xx in x0..x1) if (keep[lab[o + xx]]) return true }
        return false
    }

    // ---------------- shared helpers (also used by ImageGeom) ----------------

    internal fun blockMax(g: FloatArray, w: Int, h: Int, bs: Int, gw: Int, gh: Int): FloatArray {
        val out = FloatArray(gw * gh)
        java.util.Arrays.fill(out, -1f)
        for (y in 0 until h) {
            val gy = (y / bs) * gw; val o = y * w
            for (x in 0 until w) { val k = gy + x / bs; val v = g[o + x]; if (v > out[k]) out[k] = v }
        }
        return out
    }

    internal fun median(a: FloatArray): Float { val c = a.copyOf(); c.sort(); return c[c.size / 2] }

    /** Separable running max over a (2r+1)² window, edges clamped. */
    internal fun maxFilter(a: FloatArray, w: Int, h: Int, r: Int): FloatArray = extremum(a, w, h, r, true)
    internal fun minFilter(a: FloatArray, w: Int, h: Int, r: Int): FloatArray = extremum(a, w, h, r, false)

    private fun extremum(a: FloatArray, w: Int, h: Int, r: Int, isMax: Boolean): FloatArray {
        if (r <= 0) return a.copyOf()
        val tmp = FloatArray(w * h)
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) {
                var m = a[o + x]
                for (k in max(0, x - r)..min(w - 1, x + r)) { val v = a[o + k]; if (if (isMax) v > m else v < m) m = v }
                tmp[o + x] = m
            }
        }
        val out = FloatArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            var m = tmp[y * w + x]
            for (k in max(0, y - r)..min(h - 1, y + r)) { val v = tmp[k * w + x]; if (if (isMax) v > m else v < m) m = v }
            out[y * w + x] = m
        }
        return out
    }

    /** Separable box blur radius r, edges clamped (the window repeats the edge value). */
    internal fun boxBlur(a: FloatArray, w: Int, h: Int, r: Int): FloatArray {
        if (r <= 0) return a.copyOf()
        val tmp = FloatArray(w * h); val out = FloatArray(w * h); val k = 2 * r + 1
        for (y in 0 until h) {
            val o = y * w
            var sum = 0f
            for (j in -r..r) sum += a[o + j.coerceIn(0, w - 1)]
            for (x in 0 until w) {
                tmp[o + x] = sum / k
                sum += a[o + (x + r + 1).coerceAtMost(w - 1)] - a[o + (x - r).coerceAtLeast(0)]
            }
        }
        for (x in 0 until w) {
            var sum = 0f
            for (j in -r..r) sum += tmp[j.coerceIn(0, h - 1) * w + x]
            for (y in 0 until h) {
                out[y * w + x] = sum / k
                sum += tmp[(y + r + 1).coerceAtMost(h - 1) * w + x] - tmp[(y - r).coerceAtLeast(0) * w + x]
            }
        }
        return out
    }

    internal fun percentileBin(hist: IntArray, total: Int, q: Double): Int {
        val want = total * q
        var c = 0.0
        for (k in hist.indices) { c += hist[k]; if (c >= want) return k }
        return hist.size - 1
    }

    /** Otsu threshold index over hist[lo until hi] (class 0 = lo..t inclusive). */
    internal fun otsu(hist: IntArray, lo: Int, hi: Int): Int {
        var tot = 0.0; var mt = 0.0
        for (k in lo until hi) { tot += hist[k]; mt += hist[k].toDouble() * k }
        if (tot <= 0) return lo
        var w0 = 0.0; var m0 = 0.0; var best = -1.0; var bt = lo
        for (k in lo until hi) {
            w0 += hist[k]; m0 += hist[k].toDouble() * k
            val w1 = tot - w0
            if (w0 <= 0 || w1 <= 0) continue
            val num = mt * w0 / tot - m0
            val b = num * num / (w0 * w1)
            if (b > best) { best = b; bt = k }
        }
        return bt
    }

    /** Bilinear upsampling of a block grid back to pixel rows (pixel centres map to (x+0.5)/bs − 0.5). */
    internal class Upsampler(private val g: FloatArray, private val gw: Int, private val gh: Int, private val bs: Int, w: Int) {
        private val x0 = IntArray(w); private val x1 = IntArray(w); private val fx = FloatArray(w)
        init {
            for (x in 0 until w) {
                val xs = ((x + 0.5f) / bs - 0.5f).coerceIn(0f, (gw - 1).toFloat())
                val i = min(xs.toInt(), max(0, gw - 2)); x0[x] = i; x1[x] = min(i + 1, gw - 1); fx[x] = xs - i
            }
        }
        fun row(y: Int, out: FloatArray) {
            val ys = ((y + 0.5f) / bs - 0.5f).coerceIn(0f, (gh - 1).toFloat())
            val j = min(ys.toInt(), max(0, gh - 2)); val j1 = min(j + 1, gh - 1); val fy = ys - j
            val r0 = j * gw; val r1 = j1 * gw
            for (x in out.indices) {
                val a = g[r0 + x0[x]] * (1 - fx[x]) + g[r0 + x1[x]] * fx[x]
                val b = g[r1 + x0[x]] * (1 - fx[x]) + g[r1 + x1[x]] * fx[x]
                out[x] = a * (1 - fy) + b * fy
            }
        }
        fun at(x: Int, y: Int): Float {
            val ys = ((y + 0.5f) / bs - 0.5f).coerceIn(0f, (gh - 1).toFloat())
            val j = min(ys.toInt(), max(0, gh - 2)); val j1 = min(j + 1, gh - 1); val fy = ys - j
            val a = g[j * gw + x0[x]] * (1 - fx[x]) + g[j * gw + x1[x]] * fx[x]
            val b = g[j1 * gw + x0[x]] * (1 - fx[x]) + g[j1 * gw + x1[x]] * fx[x]
            return a * (1 - fy) + b * fy
        }
    }
}

/** Connected-component labelling (two-pass, union–find on provisional labels). */
internal object Components {
    class Labels(val labels: IntArray, val count: Int)

    /** 8-connected components of pixels with v > thr. Labels are 1..count, 0 = background. */
    fun label8(v: FloatArray, w: Int, h: Int, thr: Float): Labels {
        val m = BooleanArray(w * h)
        for (i in m.indices) m[i] = v[i] > thr
        return label(m, w, h, true)
    }

    fun label(mask: BooleanArray, w: Int, h: Int, eight: Boolean): Labels {
        val lab = IntArray(w * h)
        var parent = IntArray(1024)
        var next = 1
        fun find(x0: Int): Int {
            var x = x0
            while (parent[x] != x) { parent[x] = parent[parent[x]]; x = parent[x] }
            return x
        }
        fun union(a: Int, b: Int): Int {
            val ra = find(a); val rb = find(b)
            if (ra == rb) return ra
            return if (ra < rb) { parent[rb] = ra; ra } else { parent[ra] = rb; rb }
        }
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) {
                val i = o + x
                if (!mask[i]) continue
                var l = 0
                if (x > 0) { val q = lab[i - 1]; if (q != 0) l = if (l == 0) q else union(l, q) }
                if (y > 0) {
                    val up = i - w
                    val q = lab[up]; if (q != 0) l = if (l == 0) q else union(l, q)
                    if (eight) {
                        if (x > 0) { val q2 = lab[up - 1]; if (q2 != 0) l = if (l == 0) q2 else union(l, q2) }
                        if (x < w - 1) { val q3 = lab[up + 1]; if (q3 != 0) l = if (l == 0) q3 else union(l, q3) }
                    }
                }
                if (l == 0) {
                    if (next >= parent.size) parent = parent.copyOf(parent.size * 2)
                    parent[next] = next; l = next; next++
                }
                lab[i] = l
            }
        }
        // compact roots to 1..count
        val map = IntArray(next)
        var count = 0
        for (k in 1 until next) { val r = find(k); if (map[r] == 0) { count++; map[r] = count }; map[k] = map[r] }
        for (i in lab.indices) if (lab[i] != 0) lab[i] = map[lab[i]]
        return Labels(lab, count)
    }
}
