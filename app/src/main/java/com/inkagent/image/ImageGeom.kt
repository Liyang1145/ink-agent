package com.inkagent.image

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * v0.6.32 「裁剪」 geometry, pure Kotlin on ARGB IntArrays: document/page quadrilateral detection, perspective
 * correction, rectangle crop and 「裁掉空白」 content bounds.
 */
object ImageGeom {
    /** Corners TL, TR, BR, BL as x0,y0,…,x3,y3 in source pixels, and how sure the detector is (0–1). */
    class Quad(val pts: DoubleArray, val conf: Double) {
        fun x(i: Int) = pts[2 * i]
        fun y(i: Int) = pts[2 * i + 1]
        override fun toString() = (0 until 4).joinToString(" ") { "(%.0f,%.0f)".format(x(it), y(it)) } + " conf=%.2f".format(conf)
    }

    class Image(val px: IntArray, val w: Int, val h: Int)

    // ---------------- page detection ----------------

    /**
     * The page (paper / screen) as a quadrilateral:
     *  downscale to ≤400 px (area average) → whiteness = min(R,G,B) (paper is bright AND unsaturated; a wooden
     *  desk or a coloured cover is not) → box blur → Otsu → closing (fills the writing) and opening → the largest
     *  4-connected bright region → convex hull → the largest-area quadrilateral on the hull (O(n³), n ≤ 48) →
     *  each side re-fitted (total least squares) to the region's boundary pixels along its middle 76%, corners =
     *  intersections of adjacent lines (robust to rounded / dog-eared corners).
     *  Confidence = solidity × the worst side's edge support (fraction of samples along the side with a real
     *  brightness step across it; a side cutting through the page has none). 0 when the region covers ≥ 3 photo
     *  borders (the page fills the photo) or is < 12% / > 97% of it. Returns null when nothing bright was found.
     */
    fun detectQuad(px: IntArray, w: Int, h: Int): Quad? {
        val k = max(1, ceil(max(w, h) / 400.0).toInt())
        val gw = w / k; val gh = h / k
        if (gw < 8 || gh < 8) return null
        val wh = FloatArray(gw * gh)
        val inv = 1f / (k * k)
        for (gy in 0 until gh) for (gx in 0 until gw) {
            var sr = 0; var sg = 0; var sb = 0
            for (yy in gy * k until gy * k + k) { val o = yy * w; for (xx in gx * k until gx * k + k) { val c = px[o + xx]; sr += (c shr 16) and 255; sg += (c shr 8) and 255; sb += c and 255 } }
            wh[gy * gw + gx] = min(sr, min(sg, sb)) * inv
        }
        val wb = ImageScan.boxBlur(wh, gw, gh, 1)
        val hist = IntArray(256)
        for (v in wb) hist[v.toInt().coerceIn(0, 255)]++
        val t = ImageScan.otsu(hist, 0, 256)
        var m = FloatArray(gw * gh) { if (wb[it].toInt().coerceIn(0, 255) > t) 1f else 0f }
        m = ImageScan.minFilter(ImageScan.maxFilter(m, gw, gh, 3), gw, gh, 3)
        m = ImageScan.maxFilter(ImageScan.minFilter(m, gw, gh, 2), gw, gh, 2)
        val mask = BooleanArray(gw * gh) { m[it] > 0.5f }
        val cc = Components.label(mask, gw, gh, false)
        if (cc.count == 0) return null
        val areas = IntArray(cc.count + 1)
        for (l in cc.labels) if (l != 0) areas[l]++
        var best = 1
        for (l in 1..cc.count) if (areas[l] > areas[best]) best = l
        val comp = BooleanArray(gw * gh) { cc.labels[it] == best }
        // row extremes → convex hull
        val pts = ArrayList<DoubleArray>()
        for (y in 0 until gh) {
            var a = -1; var b = -1
            for (x in 0 until gw) if (comp[y * gw + x]) { if (a < 0) a = x; b = x }
            if (a >= 0) { pts.add(doubleArrayOf(a.toDouble(), y.toDouble())); pts.add(doubleArrayOf(b + 1.0, y.toDouble())) }
        }
        if (pts.size < 3) return null
        pts.add(doubleArrayOf(pts[pts.size - 1][0], pts[pts.size - 1][1] + 1))
        pts.add(doubleArrayOf(pts[pts.size - 3][0], pts[pts.size - 3][1] + 1))
        var hull = convexHull(pts)
        if (hull.size > 48) hull = List(48) { hull[(it.toLong() * hull.size / 48).toInt()] }
        val q = maxQuad(hull) ?: return null
        val ord = orderCorners(q)
        // boundary pixels of the region (4-neighbour erosion, outside counts as background)
        val bx = ArrayList<Int>(); val by = ArrayList<Int>()
        for (y in 0 until gh) for (x in 0 until gw) {
            val i = y * gw + x
            if (!comp[i]) continue
            if (x == 0 || y == 0 || x == gw - 1 || y == gh - 1 || !comp[i - 1] || !comp[i + 1] || !comp[i - gw] || !comp[i + gw]) { bx.add(x); by.add(y) }
        }
        val lines = Array(4) { i ->
            val ax = ord[i][0]; val ay = ord[i][1]; val bxx = ord[(i + 1) % 4][0]; val byy = ord[(i + 1) % 4][1]
            val L = hypot(bxx - ax, byy - ay)
            val dx = (bxx - ax) / L; val dy = (byy - ay) / L
            val nx = -dy; val ny = dx
            var sx = 0.0; var sy = 0.0; var c = 0
            val sel = ArrayList<Int>()
            for (j in bx.indices) {
                val rx = bx[j] - ax; val ry = by[j] - ay
                val along = rx * dx + ry * dy; val dist = abs(rx * nx + ry * ny)
                if (along > 0.12 * L && along < 0.88 * L && dist < max(3.0, 0.02 * L)) { sel.add(j); sx += bx[j]; sy += by[j]; c++ }
            }
            if (c > 8) {
                val mx = sx / c; val my = sy / c
                var sxx = 0.0; var syy = 0.0; var sxy = 0.0
                for (j in sel) { val u = bx[j] - mx; val v = by[j] - my; sxx += u * u; syy += v * v; sxy += u * v }
                val ang = 0.5 * atan2(2 * sxy, sxx - syy)  // principal direction
                doubleArrayOf(mx, my, kotlin.math.cos(ang), kotlin.math.sin(ang))
            } else doubleArrayOf(ax, ay, dx, dy)
        }
        val qs = DoubleArray(8)
        for (i in 0 until 4) {
            val p = intersect(lines[(i + 3) % 4], lines[i])
            qs[2 * i] = p?.get(0) ?: ord[i][0]; qs[2 * i + 1] = p?.get(1) ?: ord[i][1]
        }
        // confidence
        val qa = polyArea(qs)
        val area = areas[best].toDouble()
        val solidity = min(1.0, area / max(1.0, qa))
        val frac = qa / (gw.toDouble() * gh)
        var touch = 0
        fun rowFrac(y: Int): Double { var c = 0; for (x in 0 until gw) if (comp[y * gw + x]) c++; return c.toDouble() / gw }
        fun colFrac(x: Int): Double { var c = 0; for (y in 0 until gh) if (comp[y * gw + x]) c++; return c.toDouble() / gh }
        if (rowFrac(0) > 0.5) touch++; if (rowFrac(gh - 1) > 0.5) touch++; if (colFrac(0) > 0.5) touch++; if (colFrac(gw - 1) > 0.5) touch++
        var inSum = 0.0; var inN = 0; var outSum = 0.0; var outN = 0
        for (i in wh.indices) if (comp[i]) { inSum += wh[i]; inN++ } else { outSum += wh[i]; outN++ }
        val sep = if (outN > 0 && inN > 0) max(12.0, 0.35 * abs(inSum / inN - outSum / outN)) else 12.0
        var support = 1.0
        val cx0 = gw / 2.0; val cy0 = gh / 2.0
        for (i in 0 until 4) {
            val ax = qs[2 * i]; val ay = qs[2 * i + 1]; val bxx = qs[2 * ((i + 1) % 4)]; val byy = qs[2 * ((i + 1) % 4) + 1]
            val L = hypot(bxx - ax, byy - ay)
            if (L < 4) { support = 0.0; break }
            var nx = -(byy - ay) / L; var ny = (bxx - ax) / L
            if ((cx0 - (ax + bxx) / 2) * nx + (cy0 - (ay + byy) / 2) * ny < 0) { nx = -nx; ny = -ny }
            var hits = 0; var tot = 0
            for (s in 0 until 32) {
                val tt = 0.08 + 0.84 * s / 31.0
                val x = ax + tt * (bxx - ax); val y = ay + tt * (byy - ay)
                val ix = x + 3 * nx; val iy = y + 3 * ny; val ox = x - 3 * nx; val oy = y - 3 * ny
                if (ox < 0 || ox >= gw || oy < 0 || oy >= gh) { hits++; tot++; continue }
                if (ix < 0 || ix >= gw || iy < 0 || iy >= gh) continue
                tot++
                if (abs(wh[iy.toInt() * gw + ix.toInt()] - wh[oy.toInt() * gw + ox.toInt()]) > sep) hits++
            }
            support = min(support, hits.toDouble() / max(1, tot))
        }
        val conf = if (frac > 0.12 && frac < 0.97 && touch < 3) solidity * support else 0.0
        for (i in 0 until 8) qs[i] = (qs[i] * k).coerceIn(-0.02 * max(w, h), 1.02 * max(w, h))
        for (i in 0 until 4) { qs[2 * i] = qs[2 * i].coerceIn(0.0, w.toDouble()); qs[2 * i + 1] = qs[2 * i + 1].coerceIn(0.0, h.toDouble()) }
        return Quad(qs, conf)
    }

    private fun convexHull(p: List<DoubleArray>): List<DoubleArray> {
        val s = p.distinctBy { it[0] * 1e6 + it[1] }.sortedWith(compareBy({ it[0] }, { it[1] }))
        if (s.size < 3) return s
        fun cross(o: DoubleArray, a: DoubleArray, b: DoubleArray) = (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
        val lo = ArrayList<DoubleArray>()
        for (q in s) { while (lo.size >= 2 && cross(lo[lo.size - 2], lo[lo.size - 1], q) <= 0) lo.removeAt(lo.size - 1); lo.add(q) }
        val up = ArrayList<DoubleArray>()
        for (q in s.asReversed()) { while (up.size >= 2 && cross(up[up.size - 2], up[up.size - 1], q) <= 0) up.removeAt(up.size - 1); up.add(q) }
        return lo.dropLast(1) + up.dropLast(1)
    }

    private fun tri(a: DoubleArray, b: DoubleArray, c: DoubleArray) = abs((b[0] - a[0]) * (c[1] - a[1]) - (b[1] - a[1]) * (c[0] - a[0])) / 2

    private fun maxQuad(h: List<DoubleArray>): List<DoubleArray>? {
        val n = h.size
        if (n < 4) return null
        var best = 0.0; var bi = IntArray(0)
        for (i in 0 until n) for (k in i + 2 until n) {
            var bj = -1; var aj = -1.0
            for (j in i + 1 until k) { val a = tri(h[i], h[j], h[k]); if (a > aj) { aj = a; bj = j } }
            var bl = -1; var al = -1.0
            for (l in (k + 1 until n) + (0 until i)) { val a = tri(h[i], h[l], h[k]); if (a > al) { al = a; bl = l } }
            if (bj < 0 || bl < 0) continue
            if (aj + al > best) { best = aj + al; bi = intArrayOf(i, bj, k, bl).sortedArray() }
        }
        return if (bi.isEmpty()) null else bi.map { h[it] }
    }

    /** Order four points TL, TR, BR, BL (clockwise on screen, starting from the smallest x+y). */
    fun orderCorners(q: List<DoubleArray>): List<DoubleArray> {
        val cx = q.sumOf { it[0] } / 4; val cy = q.sumOf { it[1] } / 4
        val s = q.sortedBy { atan2(it[1] - cy, it[0] - cx) }
        var k = 0
        for (i in 1 until 4) if (s[i][0] + s[i][1] < s[k][0] + s[k][1]) k = i
        return List(4) { s[(k + it) % 4] }
    }

    private fun intersect(l1: DoubleArray, l2: DoubleArray): DoubleArray? {
        // l = (cx, cy, dx, dy): solve c1 + t d1 = c2 + u d2
        val det = l1[2] * (-l2[3]) - (-l2[2]) * l1[3]
        if (abs(det) < 1e-9) return null
        val rx = l2[0] - l1[0]; val ry = l2[1] - l1[1]
        val t = (rx * (-l2[3]) - (-l2[2]) * ry) / det
        return doubleArrayOf(l1[0] + t * l1[2], l1[1] + t * l1[3])
    }

    fun polyArea(q: DoubleArray): Double {
        var a = 0.0
        for (i in 0 until 4) { val j = (i + 1) % 4; a += q[2 * i] * q[2 * j + 1] - q[2 * j] * q[2 * i + 1] }
        return abs(a) / 2
    }

    /** True when the quad is (within half a pixel) an axis-aligned rectangle — a plain crop, no resampling. */
    fun isAxisRect(q: DoubleArray): Boolean =
        abs(q[1] - q[3]) < 0.5 && abs(q[5] - q[7]) < 0.5 && abs(q[0] - q[6]) < 0.5 && abs(q[2] - q[4]) < 0.5

    /** Bounding box l, t, r, b of a quad. */
    fun bounds(q: DoubleArray): DoubleArray = doubleArrayOf(
        min(min(q[0], q[2]), min(q[4], q[6])), min(min(q[1], q[3]), min(q[5], q[7])),
        max(max(q[0], q[2]), max(q[4], q[6])), max(max(q[1], q[3]), max(q[5], q[7])),
    )

    // ---------------- crop / warp ----------------

    fun crop(px: IntArray, w: Int, h: Int, l: Int, t: Int, r: Int, b: Int): Image {
        val x0 = l.coerceIn(0, w - 1); val y0 = t.coerceIn(0, h - 1)
        val x1 = r.coerceIn(x0 + 1, w); val y1 = b.coerceIn(y0 + 1, h)
        val ow = x1 - x0; val oh = y1 - y0
        val out = IntArray(ow * oh)
        for (y in 0 until oh) System.arraycopy(px, (y0 + y) * w + x0, out, y * ow, ow)
        return Image(out, ow, oh)
    }

    /**
     * Output size of the rectified page. The page's true aspect ratio is recovered from the perspective itself
     * (Zhang & He, "Whiteboard scanning and image enhancement", 2007): with the principal point at the photo centre,
     * the quad's vanishing geometry gives the focal length f and then w/h. When the quad is too close to affine
     * (f² ≤ 0, e.g. sides clipped by the photo border) or the estimate is implausible, the longer of each pair of
     * opposite sides is used. The longer measured side keeps its length; longest side ≤ [maxSide].
     */
    fun warpSize(q: DoubleArray, imgW: Int, imgH: Int, maxSide: Int = 4096): IntArray {
        fun len(i: Int, j: Int) = hypot(q[2 * i] - q[2 * j], q[2 * i + 1] - q[2 * j + 1])
        val mw = max(len(0, 1), len(3, 2)); val mh = max(len(0, 3), len(1, 2))
        val naive = mw / max(1e-6, mh)
        val r = trueAspect(q, imgW, imgH)?.takeIf { it > naive / 1.6 && it < naive * 1.6 } ?: naive
        var ow: Double; var oh: Double
        if (mw / r >= mh) { ow = mw; oh = mw / r } else { oh = mh; ow = mh * r }
        val s = min(1.0, maxSide / max(ow, oh))
        ow *= s; oh *= s
        return intArrayOf(max(1, ow.roundToInt()), max(1, oh.roundToInt()))
    }

    /** w/h of the rectangle the quad (TL, TR, BR, BL) is a photo of, or null when it can't be told (near-affine). */
    fun trueAspect(q: DoubleArray, imgW: Int, imgH: Int): Double? {
        val u0 = imgW / 2.0; val v0 = imgH / 2.0
        fun p(i: Int) = doubleArrayOf(q[2 * i] - u0, q[2 * i + 1] - v0, 1.0)
        val m1 = p(0); val m2 = p(1); val m4 = p(2); val m3 = p(3)
        fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])
        fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
        val d2 = dot(cross(m2, m4), m3); val d3 = dot(cross(m3, m4), m2)
        if (abs(d2) < 1e-9 || abs(d3) < 1e-9) return null
        val k2 = dot(cross(m1, m4), m3) / d2; val k3 = dot(cross(m1, m4), m2) / d3
        val n2 = DoubleArray(3) { k2 * m2[it] - m1[it] }; val n3 = DoubleArray(3) { k3 * m3[it] - m1[it] }
        if (abs(n2[2] * n3[2]) < 1e-12) return null
        val f2 = -(n2[0] * n3[0] + n2[1] * n3[1]) / (n2[2] * n3[2])
        val diag = hypot(imgW.toDouble(), imgH.toDouble())
        if (!(f2 > (0.2 * diag) * (0.2 * diag) && f2 < (20 * diag) * (20 * diag))) return null
        val a = (n2[0] * n2[0] + n2[1] * n2[1]) / f2 + n2[2] * n2[2]
        val b = (n3[0] * n3[0] + n3[1] * n3[1]) / f2 + n3[2] * n3[2]
        if (a <= 0 || b <= 0) return null
        return sqrt(a / b)
    }

    /** Perspective-correct the quad [q] (TL, TR, BR, BL) to an upright rectangle; bilinear, ARGB channels separately. */
    fun warp(px: IntArray, w: Int, h: Int, q: DoubleArray, maxSide: Int = 4096): Image {
        val sz = warpSize(q, w, h, maxSide)
        val ow = sz[0]; val oh = sz[1]
        val H = homography(doubleArrayOf(0.0, 0.0, ow.toDouble(), 0.0, ow.toDouble(), oh.toDouble(), 0.0, oh.toDouble()), q)
        val out = IntArray(ow * oh)
        for (y in 0 until oh) {
            val yc = y + 0.5
            for (x in 0 until ow) {
                val xc = x + 0.5
                val den = H[6] * xc + H[7] * yc + 1.0
                val u = ((H[0] * xc + H[1] * yc + H[2]) / den - 0.5).coerceIn(0.0, w - 1.001)
                val v = ((H[3] * xc + H[4] * yc + H[5]) / den - 0.5).coerceIn(0.0, h - 1.001)
                out[y * ow + x] = bilinear(px, w, h, u, v)
            }
        }
        return Image(out, ow, oh)
    }

    private fun bilinear(px: IntArray, w: Int, h: Int, u: Double, v: Double): Int {
        val x0 = u.toInt(); val y0 = v.toInt(); val x1 = min(x0 + 1, w - 1); val y1 = min(y0 + 1, h - 1)
        val fx = u - x0; val fy = v - y0
        val c00 = px[y0 * w + x0]; val c10 = px[y0 * w + x1]; val c01 = px[y1 * w + x0]; val c11 = px[y1 * w + x1]
        var out = 0
        for (sh in intArrayOf(24, 16, 8, 0)) {
            val a = ((c00 ushr sh) and 255) * (1 - fx) + ((c10 ushr sh) and 255) * fx
            val b = ((c01 ushr sh) and 255) * (1 - fx) + ((c11 ushr sh) and 255) * fx
            out = out or (((a * (1 - fy) + b * fy) + 0.5).toInt().coerceIn(0, 255) shl sh)
        }
        return out
    }

    /** 3×3 homography (h33 = 1, returned as 8 numbers) mapping src points onto dst points (4 pairs). */
    fun homography(src: DoubleArray, dst: DoubleArray): DoubleArray {
        val a = Array(8) { DoubleArray(9) }
        for (i in 0 until 4) {
            val x = src[2 * i]; val y = src[2 * i + 1]; val u = dst[2 * i]; val v = dst[2 * i + 1]
            a[2 * i] = doubleArrayOf(x, y, 1.0, 0.0, 0.0, 0.0, -u * x, -u * y, u)
            a[2 * i + 1] = doubleArrayOf(0.0, 0.0, 0.0, x, y, 1.0, -v * x, -v * y, v)
        }
        for (c in 0 until 8) {
            var p = c
            for (r in c + 1 until 8) if (abs(a[r][c]) > abs(a[p][c])) p = r
            val tmp = a[c]; a[c] = a[p]; a[p] = tmp
            val d = a[c][c]
            require(abs(d) > 1e-12) { "degenerate quad" }
            for (j in c until 9) a[c][j] /= d
            for (r in 0 until 8) if (r != c) { val f = a[r][c]; if (f != 0.0) for (j in c until 9) a[r][j] -= f * a[c][j] }
        }
        return DoubleArray(8) { a[it][8] }
    }

    // ---------------- 裁掉空白 ----------------

    /**
     * Content bounds l, t, r, b (exclusive) with a margin of 2% of the short side, or null when the content already
     * fills the image (nothing to trim) or there is none. A picture with transparency trims to where alpha > 24
     * (a scanned page); an opaque one to where colour differs from the median border colour by > 48 on some channel
     * — rows/columns count as content only with enough such pixels, so sensor noise and JPEG specks don't hold the
     * box open.
     */
    fun trimBounds(px: IntArray, w: Int, h: Int): IntArray? {
        var transparent = 0
        val step = max(1, (w * h) / 40000)
        var i = 0; var sampled = 0
        while (i < w * h) { if ((px[i] ushr 24) < 250) transparent++; sampled++; i += step }
        val alphaMode = transparent > sampled / 50
        val br: Int; val bgc: Int; val bb: Int
        if (!alphaMode) {
            val rs = ArrayList<Int>(); val gs = ArrayList<Int>(); val bs = ArrayList<Int>()
            fun add(c: Int) { rs.add((c shr 16) and 255); gs.add((c shr 8) and 255); bs.add(c and 255) }
            for (x in 0 until w step max(1, w / 200)) { add(px[x]); add(px[(h - 1) * w + x]) }
            for (y in 0 until h step max(1, h / 200)) { add(px[y * w]); add(px[y * w + w - 1]) }
            rs.sort(); gs.sort(); bs.sort()
            br = rs[rs.size / 2]; bgc = gs[gs.size / 2]; bb = bs[bs.size / 2]
        } else { br = 0; bgc = 0; bb = 0 }
        val rowC = IntArray(h); val colC = IntArray(w)
        for (y in 0 until h) {
            val o = y * w
            for (x in 0 until w) {
                val c = px[o + x]
                val on = if (alphaMode) (c ushr 24) > 24 else
                    abs(((c shr 16) and 255) - br) > 48 || abs(((c shr 8) and 255) - bgc) > 48 || abs((c and 255) - bb) > 48
                if (on) { rowC[y]++; colC[x]++ }
            }
        }
        val minRow = max(1, w / 500); val minCol = max(1, h / 500)
        var t = 0; while (t < h && rowC[t] < minRow) t++
        var b = h - 1; while (b > t && rowC[b] < minRow) b--
        var l = 0; while (l < w && colC[l] < minCol) l++
        var r = w - 1; while (r > l && colC[r] < minCol) r--
        if (t >= h || l >= w) return null
        val pad = (0.02 * min(w, h)).roundToInt() + 2
        val out = intArrayOf(max(0, l - pad), max(0, t - pad), min(w, r + 1 + pad), min(h, b + 1 + pad))
        if (out[0] == 0 && out[1] == 0 && out[2] == w && out[3] == h) return null
        return out
    }

    /** sqrt helper kept public for the view's handle maths. */
    fun dist(ax: Double, ay: Double, bx: Double, by: Double) = sqrt((ax - bx) * (ax - bx) + (ay - by) * (ay - by))
}
