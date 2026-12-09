package com.inkagent.image

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * v0.6.32 扫描化 / 裁剪 on synthetic photos (tools/scan/synth.py): shaded grid paper with handwriting + print, the
 * same page in perspective on a wooden desk, a UI screenshot. Before/after images (scan composited over a
 * checkerboard so the transparency shows) go to app/build/scan-shots/ (uploaded by CI), metrics to metrics.json.
 */
class ImageScanTest {
    private val out = File("build/scan-shots").apply { mkdirs() }
    private val metrics = File(out, "metrics.json")

    private class Img(val px: IntArray, val w: Int, val h: Int)

    /** javax.imageio / java.awt through reflection: the unit-test compile classpath is android.jar (no AWT), the JVM running it has them. */
    private object Awt {
        init { System.setProperty("java.awt.headless", "true") }
        private val io = Class.forName("javax.imageio.ImageIO")
        private val bi = Class.forName("java.awt.image.BufferedImage")
        private val I = Int::class.javaPrimitiveType!!
        fun read(ins: InputStream): Img {
            val b = io.getMethod("read", InputStream::class.java).invoke(null, ins)
            val w = bi.getMethod("getWidth").invoke(b) as Int; val h = bi.getMethod("getHeight").invoke(b) as Int
            val px = bi.getMethod("getRGB", I, I, I, I, IntArray::class.java, I, I).invoke(b, 0, 0, w, h, null, 0, w) as IntArray
            return Img(px, w, h)
        }
        fun write(i: Img, f: File, alpha: Boolean) {
            val b = bi.getConstructor(I, I, I).newInstance(i.w, i.h, if (alpha) 2 else 1)
            bi.getMethod("setRGB", I, I, I, I, IntArray::class.java, I, I).invoke(b, 0, 0, i.w, i.h, i.px, 0, i.w)
            io.getMethod("write", Class.forName("java.awt.image.RenderedImage"), String::class.java, File::class.java).invoke(null, b, "png", f)
        }
    }

    private fun load(name: String): Img = Awt.read(javaClass.getResourceAsStream("/scan/$name") ?: error("missing $name"))

    private fun record(key: String, o: JSONObject) {
        val all = if (metrics.isFile) JSONObject(metrics.readText()) else JSONObject()
        all.put(key, o); metrics.writeText(all.toString(2))
    }

    /** Side-by-side: input | output over a checkerboard, both scaled to [hgt] px high (area average, so thin strokes survive). */
    private fun sideBySide(name: String, a: Img, b: Img, hgt: Int = 900) {
        fun comp(i: Img, checker: Boolean): Img {
            val s = hgt.toDouble() / i.h
            val w = max(1, (i.w * s).toInt())
            val o = IntArray(w * hgt)
            for (y in 0 until hgt) for (x in 0 until w) {
                val x0 = (x / s).toInt(); val x1 = min(i.w, max(x0 + 1, ((x + 1) / s).toInt()))
                val y0 = (y / s).toInt(); val y1 = min(i.h, max(y0 + 1, ((y + 1) / s).toInt()))
                var r = 0.0; var g = 0.0; var bb = 0.0; var n = 0
                val bg = if (((x / 12) + (y / 12)) % 2 == 0) 255.0 else 205.0
                for (yy in y0 until y1) for (xx in x0 until x1) {
                    val c = i.px[yy * i.w + xx]
                    val al = if (checker) (c ushr 24) / 255.0 else 1.0
                    val back = if (checker) bg else 255.0
                    r += ((c shr 16) and 255) * al + back * (1 - al); g += ((c shr 8) and 255) * al + back * (1 - al); bb += (c and 255) * al + back * (1 - al); n++
                }
                o[y * w + x] = (0xFF shl 24) or ((r / n).toInt() shl 16) or ((g / n).toInt() shl 8) or (bb / n).toInt()
            }
            return Img(o, w, hgt)
        }
        val l = comp(a, false); val r = comp(b, true)
        val w = l.w + r.w + 16
        val o = IntArray(w * hgt) { -1 }
        for (y in 0 until hgt) { System.arraycopy(l.px, y * l.w, o, y * w, l.w); System.arraycopy(r.px, y * r.w, o, y * w + l.w + 16, r.w) }
        Awt.write(Img(o, w, hgt), File(out, "$name.png"), false)
    }

    private fun savePng(name: String, i: Img) = Awt.write(i, File(out, "$name.png"), true)

    private fun scan(i: Img, p: ImageScan.Params = ImageScan.Params()): ImageScan.Result = ImageScan.scan(i.px.copyOf(), i.w, i.h, p)

    @Test fun shadedGridPaper_becomesBlackInkOnTransparent() {
        val src = load("syn_flat.jpg")
        val gt = load("syn_flat_gt.png")
        val r = scan(src)
        val n = src.w * src.h
        var tp = 0; var fp = 0; var fn = 0; var nonBlack = 0; var gridKept = 0; var gridN = 0
        // grid lines of the synthetic page: x = 30 + 44k, y = 30 + 44k (2 px), red margin at x = 110
        fun gtNear(x: Int, y: Int): Boolean {
            for (yy in max(0, y - 6)..min(src.h - 1, y + 6)) for (xx in max(0, x - 6)..min(src.w - 1, x + 6)) if ((gt.px[yy * gt.w + xx] and 255) > 20) return true
            return false
        }
        for (y in 0 until src.h) for (x in 0 until src.w) {
            val i = y * src.w + x
            val a = r.px[i] ushr 24
            val ink = (gt.px[i] and 255) > 127
            if (a >= 128 && ink) tp++ else if (a >= 128) fp++ else if (ink) fn++
            if (a > 0 && (r.px[i] and 0xFFFFFF) != 0) nonBlack++
            val onGrid = ((x - 30) % 44 + 44) % 44 <= 1 || ((y - 30) % 44 + 44) % 44 <= 1 || x in 109..111
            if (onGrid && (x % 7 == 0 || y % 7 == 0) && !gtNear(x, y)) { gridN++; if (a > 0) gridKept++ }
        }
        val precision = tp.toDouble() / max(1, tp + fp); val recall = tp.toDouble() / max(1, tp + fn)
        val res = Img(r.px, r.w, r.h)
        sideBySide("scan_syn_shaded_grid_paper", src, res); savePng("scan_syn_shaded_grid_paper_alpha", res)
        record("shaded_grid_paper", JSONObject().put("stats", r.stats.toString()).put("precision", precision).put("recall", recall)
            .put("gridKeptFrac", gridKept.toDouble() / max(1, gridN)).put("gridSamples", gridN).put("nonBlack", nonBlack))
        println("shaded grid: ${r.stats} precision=$precision recall=$recall grid=${gridKept}/$gridN")
        assertTrue("transparent background ${r.stats.transparentFrac}", r.stats.transparentFrac > 0.85)
        assertTrue("recall $recall", recall > 0.95)
        assertTrue("precision $precision", precision > 0.88)
        assertTrue("grid lines drop out: $gridKept/$gridN", gridKept.toDouble() / max(1, gridN) < 0.01)
        assertEquals("ink is pure black", 0, nonBlack)
        assertTrue(n > 0)
    }

    @Test fun keepColour_keepsBlueInkBlue() {
        val src = load("syn_flat.jpg")
        val r = scan(src, ImageScan.Params(keepColor = true))
        var blue = 0; var ink = 0
        for (c in r.px) if ((c ushr 24) >= 200) { ink++; if ((c and 255) > ((c shr 16) and 255) + 40) blue++ }
        record("keep_colour", JSONObject().put("ink", ink).put("blueFrac", blue.toDouble() / max(1, ink)))
        sideBySide("scan_syn_keep_colour", src, Img(r.px, r.w, r.h))
        assertTrue("some ink stays blue ($blue of $ink)", blue > ink / 5)
    }

    @Test fun deskPhoto_detectsPage_warps_scans_trims() {
        val src = load("syn_desk.jpg")
        val truth = JSONObject(javaClass.getResourceAsStream("/scan/syn_desk_quad.json")!!.bufferedReader().readText()).getJSONArray("quad")
        val t0 = System.currentTimeMillis()
        val q = ImageGeom.detectQuad(src.px, src.w, src.h)
        val tDetect = System.currentTimeMillis() - t0
        assertNotNull(q); q!!
        val diag = hypot(src.w.toDouble(), src.h.toDouble())
        var worst = 0.0
        for (i in 0 until 4) { val p = truth.getJSONArray(i); worst = max(worst, hypot(q.x(i) - p.getDouble(0), q.y(i) - p.getDouble(1))) }
        val warped = ImageGeom.warp(src.px, src.w, src.h, q.pts)
        val aspect = warped.w.toDouble() / warped.h
        val r = scan(Img(warped.px, warped.w, warped.h))
        val tb = ImageGeom.trimBounds(r.px, r.w, r.h)
        assertNotNull("scanned page trims", tb); tb!!
        val trimmed = ImageGeom.crop(r.px, r.w, r.h, tb[0], tb[1], tb[2], tb[3])
        // draw the detected quad on the input for the shot
        val marked = src.px.copyOf()
        for (i in 0 until 4) {
            val ax = q.x(i); val ay = q.y(i); val bx = q.x((i + 1) % 4); val by = q.y((i + 1) % 4)
            val steps = hypot(bx - ax, by - ay).toInt()
            for (s in 0..steps) { val x = (ax + (bx - ax) * s / steps).toInt(); val y = (ay + (by - ay) * s / steps).toInt()
                for (dy in -3..3) for (dx in -3..3) { val xx = x + dx; val yy = y + dy; if (xx in 0 until src.w && yy in 0 until src.h) marked[yy * src.w + xx] = 0xFF00E000.toInt() } }
        }
        sideBySide("crop_syn_desk_detected_quad", Img(marked, src.w, src.h), Img(warped.px, warped.w, warped.h))
        sideBySide("scan_syn_desk_after_perspective", Img(warped.px, warped.w, warped.h), Img(trimmed.px, trimmed.w, trimmed.h))
        record("desk", JSONObject().put("quad", q.toString()).put("worstCornerPx", worst).put("diag", diag).put("detectMs", tDetect)
            .put("warp", "${warped.w}x${warped.h}").put("aspect", aspect).put("scan", r.stats.toString()).put("trim", "${trimmed.w}x${trimmed.h}"))
        println("desk: $q worst=$worst warp=${warped.w}x${warped.h} ${r.stats} trim=${trimmed.w}x${trimmed.h}")
        assertTrue("confident ${q.conf}", q.conf >= 0.5)
        assertTrue("corners within 1.5% of the diagonal (worst $worst px)", worst < 0.015 * diag)
        assertTrue("page aspect ~1400:1900 ($aspect)", kotlin.math.abs(aspect - 1400.0 / 1900) < 0.06)
        assertTrue("desk edge does not survive the scan ${r.stats}", r.stats.transparentFrac > 0.85)
        assertTrue("trim shrinks", trimmed.w < r.w && trimmed.h < r.h)
    }

    @Test fun pageFillingThePhoto_isNotACrop() {
        val src = load("syn_flat.jpg")
        val q = ImageGeom.detectQuad(src.px, src.w, src.h)
        record("flat_detect", JSONObject().put("quad", q?.toString() ?: "null"))
        assertTrue("no confident crop when the page fills the photo: $q", q == null || q.conf < 0.5)
    }

    @Test fun screenshot_cleanText_and_darkMode() {
        val src = load("syn_screen.png")
        val r = scan(src)
        var dark = 0; var darkKept = 0; var bar = 0; var barKept = 0
        for (y in 0 until src.h) for (x in 0 until src.w) {
            val c = src.px[y * src.w + x]
            val g = (((c shr 16) and 255) + ((c shr 8) and 255) + (c and 255)) / 3
            val a = r.px[y * src.w + x] ushr 24
            if (g < 90) { dark++; if (a >= 128) darkKept++ }
            if (y in 4..56 && x in 700..1270) { bar++; if (a > 0) barKept++ }
        }
        sideBySide("scan_syn_screenshot", src, Img(r.px, r.w, r.h), 640)
        // dark mode: the same screenshot inverted
        val inv = IntArray(src.px.size) { src.px[it] xor 0x00FFFFFF }
        val ri = scan(Img(inv, src.w, src.h))
        var darkKeptInv = 0
        for (y in 0 until src.h) for (x in 0 until src.w) {
            val c = src.px[y * src.w + x]
            if ((((c shr 16) and 255) + ((c shr 8) and 255) + (c and 255)) / 3 < 90 && (ri.px[y * src.w + x] ushr 24) >= 128) darkKeptInv++
        }
        sideBySide("scan_syn_screenshot_darkmode", Img(inv, src.w, src.h), Img(ri.px, ri.w, ri.h), 640)
        record("screenshot", JSONObject().put("stats", r.stats.toString()).put("textKept", darkKept.toDouble() / dark).put("toolbarKept", barKept.toDouble() / bar)
            .put("darkMode", ri.stats.toString()).put("darkModeTextKept", darkKeptInv.toDouble() / dark))
        println("screen: ${r.stats} text=$darkKept/$dark bar=$barKept/$bar dark=${ri.stats} $darkKeptInv")
        assertTrue("text kept ${darkKept}/$dark", darkKept > 0.97 * dark)
        assertTrue("toolbar grey dropped ${barKept}/$bar", barKept < 0.01 * bar)
        assertTrue("dark mode detected", ri.stats.inverted)
        assertTrue("dark-mode text kept $darkKeptInv/$dark", darkKeptInv > 0.95 * dark)
    }

    @Test fun sensitivity_movesThresholds() {
        val src = load("syn_flat.jpg")
        val a = scan(src, ImageScan.Params(sensitivity = -1f)); val b = scan(src, ImageScan.Params(sensitivity = 1f))
        record("sensitivity", JSONObject().put("minus", a.stats.toString()).put("plus", b.stats.toString()))
        assertTrue(a.stats.high > b.stats.high && a.stats.low > b.stats.low)
        assertTrue("more ink at +1", b.stats.inkFrac >= a.stats.inkFrac)
    }

    @Test fun speed_eightMegapixel() {
        val src = load("syn_flat.jpg")
        // upscale 1400×1900 → 2400×3257 (7.8 MP), nearest
        val w = 2400; val h = 3257
        val px = IntArray(w * h) { val x = (it % w) * src.w / w; val y = (it / w) * src.h / h; src.px[y * src.w + x] }
        val t0 = System.nanoTime()
        val r = ImageScan.scan(px, w, h)
        val ms = (System.nanoTime() - t0) / 1_000_000
        record("speed", JSONObject().put("mp", w * h / 1e6).put("ms", ms).put("stats", r.stats.toString()))
        println("speed: ${w}x$h ${ms}ms")
        assertTrue("7.8 MP in ${ms} ms on the JVM", ms < 6000)
    }

    @Test fun geometry_basics() {
        // homography of a unit square onto itself is the identity
        val sq = doubleArrayOf(0.0, 0.0, 10.0, 0.0, 10.0, 10.0, 0.0, 10.0)
        val hm = ImageGeom.homography(sq, sq)
        val id = doubleArrayOf(1.0, 0.0, 0.0, 0.0, 1.0, 0.0, 0.0, 0.0)
        for (i in 0 until 8) assertEquals(id[i], hm[i], 1e-9)
        // warping an axis rectangle equals cropping it
        val w = 50; val h = 40
        val px = IntArray(w * h) { (0xFF shl 24) or ((it % w) * 5 shl 16) or ((it / w) * 6 shl 8) }
        val q = doubleArrayOf(10.0, 5.0, 30.0, 5.0, 30.0, 25.0, 10.0, 25.0)
        assertTrue(ImageGeom.isAxisRect(q))
        val a = ImageGeom.warp(px, w, h, q); val b = ImageGeom.crop(px, w, h, 10, 5, 30, 25)
        assertEquals(b.w, a.w); assertEquals(b.h, a.h)
        for (i in a.px.indices) assertEquals(b.px[i], a.px[i])
        // 8-connected labelling: a diagonal is one component, two blobs are two
        val m = BooleanArray(25); for (i in 0 until 5) m[i * 5 + i] = true; m[4] = true
        assertEquals(2, Components.label(m, 5, 5, true).count)
        assertEquals(6, Components.label(m, 5, 5, false).count)
        // nothing to trim in a full-bleed image
        assertNull(ImageGeom.trimBounds(IntArray(100) { 0xFF000000.toInt() }, 10, 10))
    }
}
