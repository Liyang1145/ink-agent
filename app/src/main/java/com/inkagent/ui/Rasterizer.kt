package com.inkagent.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Off-screen KaTeX / SVG renderer for the AI layer. Lives behind the page view
 * (fully covered), renders HTML, then captures its pixels with View.draw().
 */
@SuppressLint("SetJavaScriptEnabled")
class Rasterizer(context: Context) {
    val view: WebView
    private val main = Handler(Looper.getMainLooper())
    private var ready = CountDownLatch(1)
    private class Pending(val id: String, val active: AtomicBoolean, val capture: (Int, Int, Float, String) -> Unit)
    // pending is only read or written on main; the blocking caller can expire its job immediately.
    private var pending: Pending? = null
    private var nextId = 0L // incremented only while holding lock
    private val lock = Object()

    private val appCtx = context.applicationContext
    private val debuggable = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
    private var dumpN = 0

    init {
        WebView.enableSlowWholeDocumentDraw()
        view = WebView(context)
        view.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        view.setBackgroundColor(Color.TRANSPARENT)
        view.settings.javaScriptEnabled = true
        view.settings.allowFileAccess = true
        // no font boosting / text zoom: CJK text must paint at the size the layout measured
        view.settings.textZoom = 100
        @Suppress("DEPRECATION") run { view.settings.layoutAlgorithm = android.webkit.WebSettings.LayoutAlgorithm.NORMAL }
        view.settings.useWideViewPort = false
        view.settings.loadWithOverviewMode = false
        view.isVerticalScrollBarEnabled = false
        view.addJavascriptInterface(object {
            @JavascriptInterface fun done(id: String, w: Int, h: Int, dpr: Float, diag: String) {
                main.post {
                    val job = pending
                    if (job != null && job.id == id && job.active.get()) {
                        pending = null
                        job.capture(w, h, dpr, diag)
                    }
                }
            }
        }, "Raster")
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView?, url: String?) { ready.countDown() }
        }
        view.loadUrl("file:///android_asset/raster.html")
    }

    /**
     * Bounding box of pixels that are not transparent and not near-white. [keepLeft]: text blocks keep their left
     * edge at the layout box (x=0), so an indented display formula stays indented even when it is the whole block.
     */
    private fun cropToContent(b: Bitmap, keepLeft: Boolean = false): Bitmap {
        val w = b.width; val h = b.height
        val px = IntArray(w * h); b.getPixels(px, 0, w, 0, 0, w, h)
        var l = w; var t = h; var r = -1; var bt = -1
        for (y in 0 until h) { val row = y * w
            for (x in 0 until w) { val p = px[row + x]
                val a = p ushr 24
                if (a < 10) continue
                val rr = (p shr 16) and 0xff; val gg = (p shr 8) and 0xff; val bb = p and 0xff
                if (rr > 245 && gg > 245 && bb > 245) continue
                if (x < l) l = x; if (x > r) r = x; if (y < t) t = y; if (y > bt) bt = y
            } }
        if (r < 0) throw IllegalStateException("渲染结果为空（公式可能有语法错误）")
        val pad = 6
        l = if (keepLeft) 0 else (l - pad).coerceAtLeast(0); t = (t - pad).coerceAtLeast(0)
        r = (r + pad).coerceAtMost(w - 1); bt = (bt + pad).coerceAtMost(h - 1)
        return Bitmap.createBitmap(b, l, t, r - l + 1, bt - t + 1)
    }

    /**
     * Result in CSS px (pre-dpr) so callers can map to page units. [notes]: automatic fixes the renderer made
     * (e.g. viewBox widened so nothing is clipped); [warnings]: problems worth a fix (overlapping labels…);
     * [contentFrac]: drawn width ÷ the SVG's own viewBox width (≈1 when the drawing fills its viewBox).
     */
    class Result(val bitmap: Bitmap, val cssWidth: Int, val cssHeight: Int,
                 val notes: List<String> = emptyList(), val warnings: List<String> = emptyList(), val contentFrac: Double = 1.0,
                 /** smallest text height ÷ drawn width (0 = no text) */ val minTextFrac: Double = 0.0,
                 /** marks: [x, y, w, h] of the drawn box in page units */ val box: DoubleArray? = null,
                 /** bitmap pixels per CSS px of the source layout (density × fit) */ val pxPerCss: Double = 0.0,
                 /** the renderer's raw diagnostics (typo: note font sizes; minFontFrac/maxFontFrac: SVG label sizes) */
                 val diag: JSONObject = JSONObject())

    /** Vertical correction for this device's capture (1.0 = square pixels), measured once with a square. */
    @Volatile private var yScale: Double? = null

    /**
     * Some WebViews (seen on a HONOR tablet, density 2.25) capture with non-square scaling, which squashed
     * every formula vertically. Render a 300×300 css square once and measure what really lands in the bitmap.
     */
    private fun calibrate() {
        if (yScale != null) return
        val r = runCatching { renderOnce("calib", "", 0) }.getOrNull() ?: return
        val w = r.bitmap.width - 12; val h = r.bitmap.height - 12
        if (w < 20 || h < 20) { yScale = 1.0; return }
        val ratio = h.toDouble() / w
        yScale = if (kotlin.math.abs(ratio - 1.0) > 0.02) 1.0 / ratio else 1.0
        com.inkagent.AppLog.i("InkRaster", "calibration square ${w}x$h → yScale=${"%.3f".format(yScale)} view=${view.width}x${view.height} density=${appCtx.resources.displayMetrics.density}")
    }

    /** Blocking; must be called off the main thread. */
    fun render(kind: String, source: String, widthCssPx: Int = 0): Result {
        synchronized(lock) {
            // No pixel calibration: on the HONOR HEY3 the one-off 300×300 square captured as 226×642 (a bad
            // first frame), which then squashed every render to 35% height. Captures themselves are square;
            // log css-vs-bitmap aspect instead so a real distortion would show up in applog.
            return renderOnce(kind, source, widthCssPx).also { r ->
                if (r.cssWidth > 0 && r.cssHeight > 0 && r.bitmap.width > 20) {
                    val want = r.cssHeight.toDouble() / r.cssWidth; val got = r.bitmap.height.toDouble() / r.bitmap.width
                    if (kotlin.math.abs(got / want - 1) > 0.25) com.inkagent.AppLog.i("InkRaster", "aspect check kind=$kind css=${r.cssWidth}x${r.cssHeight} bmp=${r.bitmap.width}x${r.bitmap.height}")
                }
            }
        }
    }

    private fun renderOnce(kind: String, source: String, widthCssPx: Int): Result {
        run<Unit> {
            if (!ready.await(15, TimeUnit.SECONDS)) throw IllegalStateException("渲染器未就绪")
            val id = (++nextId).toString()
            val active = AtomicBoolean(true)
            val latch = CountDownLatch(1)
            var out: Result? = null
            var err: Throwable? = null
            main.post {
                if (!active.get()) return@post
                pending = Pending(id, active) { w, h, dpr, diagRaw ->
                    try {
                        val diag = runCatching { JSONObject(diagRaw) }.getOrElse { JSONObject() }
                        if (diag.has("error")) throw IllegalArgumentException(diag.getString("error"))
                        fun list(k: String) = diag.optJSONArray(k)?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
                        val vw = view.width.coerceAtLeast(1)
                        val dn = appCtx.resources.displayMetrics.density
                        // text blocks (md/note) are laid out at full size even when taller than the view; draw the whole document
                        val vh = if (kind == "md" || kind == "note") maxOf(view.height, ((h * dpr + 24) * dn).toInt()).coerceAtMost(14000)
                            else view.height.coerceAtLeast(1)
                        val full = Bitmap.createBitmap(vw, vh, Bitmap.Config.ARGB_8888)
                        val c = Canvas(full)
                        c.translate(-view.scrollX.toFloat(), -view.scrollY.toFloat())
                        view.draw(c)
                        var cropped = cropToContent(full, keepLeft = kind == "md" || kind == "note")
                        // undo this device's non-square capture (see calibrate)
                        val sy = yScale
                        if (sy != null && kotlin.math.abs(sy - 1.0) > 0.02 && kind != "calib")
                            cropped = Bitmap.createScaledBitmap(cropped, cropped.width, (cropped.height * sy).toInt().coerceAtLeast(1), true)
                        Log.i("InkRaster", "kind=$kind css=${w}x$h view=${vw}x$vh crop=${cropped.width}x${cropped.height}")
                        if (debuggable) runCatching {
                            val dir = java.io.File(appCtx.getExternalFilesDir(null), "raster").apply { mkdirs() }
                            java.io.File(dir, "%03d_%s.png".format(++dumpN, kind)).outputStream().use { cropped.compress(Bitmap.CompressFormat.PNG, 100, it) }
                            java.io.File(dir, "%03d_%s.txt".format(dumpN, kind)).writeText("css=${w}x$h fit=$dpr density=${appCtx.resources.displayMetrics.density} view=${vw}x$vh crop=${cropped.width}x${cropped.height}\n$source")
                        }
                        out = Result(cropped, w, h, list("notes"), list("warnings"), diag.optDouble("contentFrac", 1.0), diag.optDouble("minTextFrac", 0.0),
                            diag.optJSONArray("box")?.let { a -> DoubleArray(4) { a.getDouble(it) } },
                            appCtx.resources.displayMetrics.density.toDouble() * dpr, diag)
                    } catch (t: Throwable) { Log.e("InkRaster", "capture failed", t); err = t }
                    latch.countDown()
                }
                val dens = appCtx.resources.displayMetrics.density.coerceAtLeast(1f)
                val js = "render(${JSONObject.quote(id)}, ${JSONObject.quote(kind)}, ${JSONObject.quote(source)}, $widthCssPx, ${(view.width / dens).toInt()}, ${(view.height / dens).toInt()})"
                view.evaluateJavascript(js, null)
            }
            try {
                if (!latch.await(20, TimeUnit.SECONDS)) throw IllegalStateException("渲染超时")
            } finally {
                active.set(false)
                main.post { if (pending?.id == id) pending = null }
            }
            err?.let { throw it }
            return out!!
        }
        throw IllegalStateException("unreachable")
    }
}
