package com.inkagent

/**
 * v0.6.33: eraser timing (user report "橡皮擦在某些位置涂的时候很卡"). One gesture = beginErase..endErase.
 * Every eraseAt() is timed (hit-test, repaint of the page cache + sharp layer, content-changed
 * callback) together with what the eraser was over (pictures / text boxes / a page boundary / how
 * many items it touched); the canvas onDraw time while erasing is timed too. At the end of the
 * gesture one line goes to the app log (tag Ink): "eraser perf …" with p50/p95/max, so an exported
 * session log shows where it was slow on the device. Main-thread only, no allocation per event
 * beyond the sample arrays.
 *
 * [legacy] (debug test hook only) turns the v0.6.33 fixes off so the e2e can measure before/after
 * in the same run on the same emulator.
 */
object EraserPerf {
    @Volatile var legacy = false

    var active = false
        private set
    private var mode = ""
    private var how = ""
    private var t0 = 0L
    private val ev = FloatArray(MAX); private var nEv = 0; private var evDropped = 0
    private val draw = FloatArray(MAX); private var nDraw = 0
    private var scanNs = 0L; private var repairNs = 0L; private var contentNs = 0L
    private var tested = 0L; private var hits = 0; private var repaintItems = 0L
    private var contentCalls = 0
    private var overImage = 0; private var overText = 0; private var boundary = 0; private var maxNear = 0
    private var maxDirtyArea = 0.0
    private var decMiss0 = 0L; private var decHit0 = 0L; private var decNs0 = 0L
    private var zoom = 1.0; private var items = 0

    // per-event scratch
    private var evStart = 0L
    var evOverImage = false
    var evOverText = false

    fun begin(mode: String, how: String, zoom: Double, items: Int) {
        active = true; this.mode = mode; this.how = how; this.zoom = zoom; this.items = items
        t0 = System.nanoTime(); nEv = 0; evDropped = 0; nDraw = 0
        scanNs = 0; repairNs = 0; contentNs = 0; tested = 0; hits = 0; repaintItems = 0; contentCalls = 0
        overImage = 0; overText = 0; boundary = 0; maxNear = 0; maxDirtyArea = 0.0
        decMiss0 = com.xnotes.platform.ImageDecoder.drawMisses; decHit0 = com.xnotes.platform.ImageDecoder.drawHits
        decNs0 = com.xnotes.platform.ImageDecoder.drawDecodeNs
    }

    fun eventStart() { evStart = System.nanoTime(); evOverImage = false; evOverText = false }

    fun eventEnd(pages: Int, near: Int) {
        if (!active) return
        val ms = (System.nanoTime() - evStart) / 1e6f
        if (nEv < MAX) ev[nEv++] = ms else evDropped++
        if (evOverImage) overImage++
        if (evOverText) overText++
        if (pages > 1) boundary++
        if (near > maxNear) maxNear = near
    }

    fun scan(ns: Long, n: Int, h: Int) { scanNs += ns; tested += n; hits += h }
    fun repair(ns: Long, painted: Int, dirtyArea: Double) { repairNs += ns; repaintItems += painted; if (dirtyArea > maxDirtyArea) maxDirtyArea = dirtyArea }
    fun content(ns: Long) { contentNs += ns; contentCalls++ }
    fun onDraw(ns: Long) { if (active && nDraw < MAX) draw[nDraw++] = ns / 1e6f }

    /** Ends the gesture; returns the logged line (null when nothing was timed). */
    fun end(removed: Int, liftStartNs: Long): String? {
        if (!active) return null
        val liftMs = (System.nanoTime() - liftStartNs) / 1e6f
        active = false
        if (nEv == 0) return null
        val d = com.xnotes.platform.ImageDecoder
        val line = buildString {
            append("eraser perf mode=").append(mode).append(" how=").append(how)
            append(" ev=").append(nEv + evDropped)
            append(" p50=").append(f(pct(ev, nEv, 0.5))).append(" p95=").append(f(pct(ev, nEv, 0.95))).append(" max=").append(f(pct(ev, nEv, 1.0)))
            append(" sum=").append(f(sum(ev, nEv))).append("ms lift=").append(f(liftMs))
            append(" scan=").append(f(scanNs / 1e6f)).append(" repair=").append(f(repairNs / 1e6f)).append(" content=").append(f(contentNs / 1e6f)).append("/").append(contentCalls)
            append(" draw p50=").append(f(pct(draw, nDraw, 0.5))).append(" p95=").append(f(pct(draw, nDraw, 0.95))).append(" n=").append(nDraw)
            append(" tested=").append(tested).append(" hits=").append(hits).append(" repaint=").append(repaintItems).append(" removed=").append(removed)
            append(" img miss=").append(d.drawMisses - decMiss0).append(" hit=").append(d.drawHits - decHit0).append(" decode=").append(f((d.drawDecodeNs - decNs0) / 1e6f)).append("ms")
            append(" over img=").append(overImage).append(" text=").append(overText).append(" boundary=").append(boundary).append(" near=").append(maxNear)
            append(" dirty=").append(maxDirtyArea.toLong())
            append(" zoom=").append(f(zoom.toFloat())).append(" items=").append(items)
            if (legacy) append(" legacy")
            append(" dur=").append((System.nanoTime() - t0) / 1_000_000).append("ms")
        }
        // App log (exported with 导出会话日志): every slow gesture, plus one ordinary one a minute as a baseline.
        val slow = pct(ev, nEv, 0.95) > SLOW_P95_MS || pct(ev, nEv, 1.0) > SLOW_MAX_MS || liftMs > SLOW_MAX_MS
        val now = android.os.SystemClock.uptimeMillis()
        if (slow || now - lastLoggedAt > BASELINE_EVERY_MS) {
            lastLoggedAt = now
            InkLog.add(if (slow) "$line SLOW" else line)
        }
        android.util.Log.i("InkAgentTest", line)
        return line
    }

    private fun f(v: Float) = String.format(java.util.Locale.US, "%.1f", v)
    private fun sum(a: FloatArray, n: Int): Float { var s = 0f; for (i in 0 until n) s += a[i]; return s }
    private fun pct(a: FloatArray, n: Int, q: Double): Float {
        if (n == 0) return 0f
        val c = a.copyOf(n); c.sort()
        return c[((n - 1) * q).toInt().coerceIn(0, n - 1)]
    }

    private const val MAX = 4096
    private const val SLOW_P95_MS = 16f
    private const val SLOW_MAX_MS = 50f
    private const val BASELINE_EVERY_MS = 60_000L
    private var lastLoggedAt = -BASELINE_EVERY_MS
}
