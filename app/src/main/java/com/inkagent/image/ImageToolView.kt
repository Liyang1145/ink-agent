package com.inkagent.image

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * v0.6.32 fullscreen 「图片处理」 for one picture: two tabs over the same image —
 *  裁剪: four corner handles + four edge handles (drag a corner = free quadrilateral → perspective correction;
 *        an edge moves both its corners; drag inside moves the whole frame), a magnifier while dragging,
 *        自动识别纸张 (ImageGeom.detectQuad), 全图, 裁掉空白 (ImageGeom.trimBounds);
 *  扫描化: live preview over a checkerboard (transparent background visible), 灵敏度, 墨色 黑/原色,
 *        完成后裁掉空白, hold 对比 to see the input.
 * 完成 does the real work at full working resolution off the UI thread and hands an [ImageEdit] to the host; the
 * note editor turns it into one undoable replacement (the original is kept for 恢复原图). Nothing is written
 * before 完成; 取消 / back leaves the note untouched.
 */
@SuppressLint("ViewConstructor", "ClickableViewAccessibility")
class ImageToolView(ctx: Context, private val base: Bitmap, startMode: String, private val host: Host) : FrameLayout(ctx) {
    interface Host {
        fun onApply(edit: ImageEdit)
        fun onClose()
        fun toast(s: String)
    }

    private val d = resources.displayMetrics.density
    private fun dp(v: Float) = (v * d).toInt()
    private val ui = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val bw = base.width
    private val bh = base.height

    // ---------------- state ----------------
    var mode = if (startMode == "scan") "scan" else "crop"; private set
    /** The crop frame TL, TR, BR, BL in base pixels. */
    private val quad = doubleArrayOf(0.0, 0.0, bw.toDouble(), 0.0, bw.toDouble(), bh.toDouble(), 0.0, bh.toDouble())
    private var auto: ImageGeom.Quad? = null
    private var autoDone = false
    private var sens = 0f
    private var keepColor = false
    private var trimAfter = true
    private var comparing = false
    private var busy = false
    var lastAction = ""; private set
    private var lastStats = ""
    private var gen = 0
    private var preview: Bitmap? = null      // scan preview (or cropped input while it computes)
    private var previewIn: Bitmap? = null    // cropped input at preview size (对比)
    private val small: Bitmap by lazy {      // ≤1400 px copy for live previews
        val s = min(1.0, 1400.0 / max(bw, bh))
        if (s >= 1.0) base else Bitmap.createScaledBitmap(base, max(1, (bw * s).toInt()), max(1, (bh * s).toInt()), true)
    }

    // ---------------- views ----------------
    private val stage = Stage(ctx)
    private val named = LinkedHashMap<String, View>()
    private val tabCrop: TextView
    private val tabScan: TextView
    private val cropBar = LinearLayout(ctx)
    private val scanBar = LinearLayout(ctx)
    private val status = TextView(ctx)
    private val sensBar = SeekBar(ctx)
    private val inkBtn: TextView
    private val trimBtn: TextView

    init {
        setBackgroundColor(0xFF0E0F11.toInt()); isClickable = true; isFocusableInTouchMode = true
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        addView(col, LayoutParams(-1, -1))
        // top: 取消 · [裁剪 | 扫描化] · 完成
        val top = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(0xFF17181B.toInt()); setPadding(dp(8f), 0, dp(8f), 0) }
        top.addView(button("取消", false) { close() }, LinearLayout.LayoutParams(-2, dp(40f)))
        top.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        tabCrop = tab("裁剪") { setMode("crop") }
        tabScan = tab("扫描化") { setMode("scan") }
        top.addView(tabCrop, LinearLayout.LayoutParams(-2, dp(36f)))
        top.addView(tabScan, LinearLayout.LayoutParams(-2, dp(36f)).apply { marginStart = dp(6f) })
        top.addView(View(ctx), LinearLayout.LayoutParams(0, 1, 1f))
        top.addView(button("完成", true) { apply() }, LinearLayout.LayoutParams(-2, dp(38f)))
        col.addView(top, LinearLayout.LayoutParams(-1, dp(56f)))
        col.addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
        status.apply { setTextColor(0xFFBFC3CA.toInt()); textSize = 12f; gravity = Gravity.CENTER; setPadding(dp(12f), dp(4f), dp(12f), dp(4f)) }
        col.addView(status, LinearLayout.LayoutParams(-1, -2))
        // crop options
        cropBar.apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER; setPadding(dp(8f), dp(6f), dp(8f), dp(10f)) }
        cropBar.addView(button("自动识别纸张", false) { autoDetect(true) }, chipLp())
        cropBar.addView(button("全图", false) { resetQuad() }, chipLp())
        cropBar.addView(button("裁掉空白", false) { trimFrame() }, chipLp())
        // scan options
        scanBar.apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(dp(12f), dp(6f), dp(12f), dp(10f)) }
        scanBar.addView(TextView(ctx).apply { text = "灵敏度"; setTextColor(0xFFE6E6E6.toInt()); textSize = 13f }, LinearLayout.LayoutParams(-2, -2))
        sensBar.apply {
            max = 20; progress = 10; contentDescription = "灵敏度"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) { sens = (p - 10) / 10f; if (fromUser) refreshScan(180) }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) { refreshScan(0) }
            })
        }
        named["灵敏度"] = sensBar
        scanBar.addView(sensBar, LinearLayout.LayoutParams(dp(200f), -2))
        inkBtn = button("墨色：黑", false) { keepColor = !keepColor; refreshChrome(); refreshScan(0) }
        trimBtn = button("完成后裁掉空白 ✓", false) { trimAfter = !trimAfter; refreshChrome() }
        scanBar.addView(inkBtn, chipLp())
        scanBar.addView(trimBtn, chipLp())
        val cmp = button("按住对比", false) {}
        cmp.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { comparing = true; stage.invalidate(); v.isPressed = true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { comparing = false; stage.invalidate(); v.isPressed = false }
            }
            true
        }
        scanBar.addView(cmp, chipLp())
        val bars = FrameLayout(ctx).apply { setBackgroundColor(0xFF17181B.toInt()) }
        bars.addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; addView(cropBar, LayoutParams(-1, -2)) }, LayoutParams(-1, -2))
        bars.addView(HorizontalScrollView(ctx).apply { isHorizontalScrollBarEnabled = false; isFillViewport = true; addView(scanBar, LayoutParams(-1, -2)) }, LayoutParams(-1, -2))
        col.addView(bars, LinearLayout.LayoutParams(-1, -2))
        setOnApplyWindowInsetsListener { v, ins ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = ins.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                @Suppress("DEPRECATION") v.setPadding(ins.systemWindowInsetLeft, ins.systemWindowInsetTop, ins.systemWindowInsetRight, ins.systemWindowInsetBottom)
            }
            ins
        }
        // page detection runs once in the background; the 裁剪 tab adopts a confident result on its own
        worker.execute {
            val px = ImageOps.pixels(small)
            val q = runCatching { ImageGeom.detectQuad(px, small.width, small.height) }.getOrNull()
            val k = bw.toDouble() / small.width
            val scaled = q?.let { ImageGeom.Quad(DoubleArray(8) { i -> it.pts[i] * (if (i % 2 == 0) k else bh.toDouble() / small.height) }, it.conf) }
            ui.post {
                auto = scaled; autoDone = true
                com.inkagent.AppLog.i("InkImage", "detect ${scaled ?: "none"}")
                // a confident page outline is taken right away, in either tab (a desk photo scans as just the page)
                if (scaled != null && scaled.conf >= AUTO_CONF && isFullFrame()) { adoptAuto(); if (mode == "scan") refreshScan(0) }
                refreshChrome()
            }
        }
        refreshChrome()
        if (mode == "scan") refreshScan(0)
    }

    override fun onAttachedToWindow() { super.onAttachedToWindow(); current = this; requestApplyInsets(); requestFocus() }
    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); if (current === this) current = null; worker.shutdown() }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_BACK) { if (event.action == KeyEvent.ACTION_UP) close(); return true }
        return super.dispatchKeyEvent(event)
    }

    fun close() { if (busy) return; lastAction = "cancel"; host.onClose() }

    // ---------------- chrome ----------------
    private fun chipLp() = LinearLayout.LayoutParams(-2, dp(38f)).apply { marginStart = dp(6f); marginEnd = dp(6f) }

    private fun button(t: String, primary: Boolean, onClick: () -> Unit) = TextView(context).apply {
        text = t; textSize = 14f; gravity = Gravity.CENTER; contentDescription = t; isClickable = true; maxLines = 1
        setPadding(dp(14f), 0, dp(14f), 0)
        if (primary) { setTextColor(Color.WHITE); typeface = Typeface.DEFAULT_BOLD; background = GradientDrawable().apply { cornerRadius = dp(19f).toFloat(); setColor(ACCENT) } }
        else { setTextColor(0xFFE6E6E6.toInt()); background = GradientDrawable().apply { cornerRadius = dp(19f).toFloat(); setColor(0xFF2A2C31.toInt()); setStroke(dp(1f), 0xFF44474E.toInt()) } }
        setOnClickListener { onClick() }
        named[t] = this
    }

    private fun tab(t: String, onClick: () -> Unit) = TextView(context).apply {
        text = t; textSize = 15f; gravity = Gravity.CENTER; contentDescription = t; isClickable = true
        setPadding(dp(16f), 0, dp(16f), 0); setOnClickListener { onClick() }
        background = GradientDrawable().apply { cornerRadius = dp(18f).toFloat() }
        named[t] = this
    }

    private fun refreshChrome() {
        fun style(v: TextView, on: Boolean) {
            v.setTextColor(if (on) Color.WHITE else 0xFFBFC3CA.toInt()); v.typeface = if (on) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
            (v.background as GradientDrawable).setColor(if (on) 0x552F7BF6 else Color.TRANSPARENT)
            v.isSelected = on; v.contentDescription = if (on) "${v.text}（当前）" else v.text
        }
        style(tabCrop, mode == "crop"); style(tabScan, mode == "scan")
        (cropBar.parent as View).visibility = if (mode == "crop") View.VISIBLE else View.GONE
        (scanBar.parent as View).visibility = if (mode == "scan") View.VISIBLE else View.GONE
        inkBtn.text = if (keepColor) "墨色：原色" else "墨色：黑"; inkBtn.contentDescription = inkBtn.text
        trimBtn.text = if (trimAfter) "完成后裁掉空白 ✓" else "完成后裁掉空白 ✗"; trimBtn.contentDescription = trimBtn.text
        status.text = when {
            busy -> "处理中…"
            mode == "crop" -> {
                val a = auto
                val tail = if (!autoDone) "正在识别纸张边界…" else if (a != null && a.conf >= AUTO_CONF) "已识别纸张边界，可拖动四角微调" else "拖动四角/四边调整范围；四角不成矩形时自动透视矫正"
                "${outSizeText()} · $tail"
            }
            else -> "黑色墨迹 + 透明背景（棋盘格表示透明）" + (if (lastStats.isNotEmpty()) " · $lastStats" else "")
        }
        stage.invalidate()
    }

    private fun outSizeText(): String {
        if (ImageGeom.isAxisRect(quad)) { val b = ImageGeom.bounds(quad); return "${(b[2] - b[0]).toInt()}×${(b[3] - b[1]).toInt()}" }
        val s = ImageGeom.warpSize(quad, bw, bh); return "透视矫正 ${s[0]}×${s[1]}"
    }

    private fun setMode(m: String) {
        if (busy || m == mode) return
        mode = m; lastAction = "tab:$m"
        refreshChrome()
        if (m == "scan") refreshScan(0)
    }

    // ---------------- crop frame ----------------
    private fun isFullFrame(q: DoubleArray = quad) = q[0] <= 0.5 && q[1] <= 0.5 && q[4] >= bw - 0.5 && q[5] >= bh - 0.5 && ImageGeom.isAxisRect(q)

    private fun adoptAuto() { auto?.let { System.arraycopy(it.pts, 0, quad, 0, 8); lastAction = "auto" }; refreshChrome() }

    fun autoDetect(userAsked: Boolean) {
        val a = auto
        when {
            !autoDone -> host.toast("还在识别，请稍候")
            a == null || a.conf < AUTO_CONF -> { if (userAsked) host.toast("没有找到清晰的纸张边界，请手动拖动四角"); lastAction = "auto:none" }
            else -> adoptAuto()
        }
    }

    private fun resetQuad() {
        quad[0] = 0.0; quad[1] = 0.0; quad[2] = bw.toDouble(); quad[3] = 0.0; quad[4] = bw.toDouble(); quad[5] = bh.toDouble(); quad[6] = 0.0; quad[7] = bh.toDouble()
        lastAction = "full"; refreshChrome()
    }

    /** 裁掉空白 in the 裁剪 tab: frame = content bounds of the current crop (an upright crop of what is inside it). */
    private fun trimFrame() {
        val px = ImageOps.pixels(small)
        val k = bw.toDouble() / small.width
        val b = ImageGeom.bounds(quad)
        val l = (b[0] / k).toInt(); val t = (b[1] * small.height / bh).toInt(); val r = (b[2] / k).toInt(); val bb = (b[3] * small.height / bh).toInt()
        val c = ImageGeom.crop(px, small.width, small.height, l, t, r, bb)
        val tb = ImageGeom.trimBounds(c.px, c.w, c.h)
        if (tb == null) { host.toast("没有可裁掉的空白"); lastAction = "trim:none"; return }
        val x0 = (l + tb[0]) * k; val y0 = (t + tb[1]) * bh.toDouble() / small.height
        val x1 = (l + tb[2]) * k; val y1 = (t + tb[3]) * bh.toDouble() / small.height
        quad[0] = x0; quad[1] = y0; quad[2] = x1.coerceAtMost(bw.toDouble()); quad[3] = y0; quad[4] = quad[2]; quad[5] = y1.coerceAtMost(bh.toDouble()); quad[6] = x0; quad[7] = quad[5]
        lastAction = "trim"; refreshChrome()
    }

    /** The current frame applied to [src] (base or the preview copy): plain crop or perspective warp. */
    private fun cropped(src: Bitmap, frame: DoubleArray): ImageGeom.Image {
        val p = ImageOps.pixels(src)
        val kx = src.width.toDouble() / bw; val ky = src.height.toDouble() / bh
        val q = DoubleArray(8) { frame[it] * (if (it % 2 == 0) kx else ky) }
        if (isFullFrame(frame)) return ImageGeom.Image(p, src.width, src.height)
        return if (ImageGeom.isAxisRect(q)) {
            val b = ImageGeom.bounds(q)
            ImageGeom.crop(p, src.width, src.height, Math.round(b[0]).toInt(), Math.round(b[1]).toInt(), Math.round(b[2]).toInt(), Math.round(b[3]).toInt())
        } else ImageGeom.warp(p, src.width, src.height, q, ImageOps.WORK_CAP)
    }

    // ---------------- scan preview ----------------
    private val refreshTask = Runnable { runPreview() }

    private fun refreshScan(delay: Long) {
        ui.removeCallbacks(refreshTask)
        if (delay <= 0) runPreview() else ui.postDelayed(refreshTask, delay)
    }

    private fun runPreview() {
        val g = ++gen
        val q = quad.copyOf(); val s = sens; val kc = keepColor
        worker.execute {
            if (g != gen) return@execute
            val inp = cropped(small, q)
            val inBmp = ImageOps.bitmap(inp.px.copyOf(), inp.w, inp.h)
            val r = ImageScan.scan(inp.px, inp.w, inp.h, ImageScan.Params(s, kc))
            val bmp = ImageOps.bitmap(r.px, r.w, r.h)
            ui.post {
                if (g != gen) return@post
                previewIn = inBmp; preview = bmp
                lastStats = "透明 ${(r.stats.transparentFrac * 100).toInt()}% · ${r.stats.ms} ms（预览）"
                com.inkagent.AppLog.i("InkImage", "preview ${r.w}x${r.h} ${r.stats}")
                refreshChrome()
            }
        }
    }

    // ---------------- 完成 ----------------
    fun apply() {
        if (busy) return
        val doScan = mode == "scan"
        if (!doScan && isFullFrame(quad)) { lastAction = "noop"; host.onClose(); return }
        busy = true; refreshChrome()
        val q = quad.copyOf(); val s = sens; val kc = keepColor; val trim = trimAfter
        worker.execute {
            val res = runCatching {
                val t0 = System.currentTimeMillis()
                var img = cropped(base, q)
                val box = ImageGeom.bounds(q).let { doubleArrayOf(it[0] / bw, it[1] / bh, it[2] / bw, it[3] / bh) }
                var detail = if (isFullFrame(q)) "" else if (ImageGeom.isAxisRect(q)) "crop ${img.w}x${img.h}" else "perspective ${img.w}x${img.h}"
                var op = if (doScan) "scan" else "crop"
                if (doScan) {
                    val r = ImageScan.scan(img.px, img.w, img.h, ImageScan.Params(s, kc))
                    img = ImageGeom.Image(r.px, r.w, r.h)
                    detail = (detail + " scan ${r.stats}").trim()
                    if (trim) ImageGeom.trimBounds(img.px, img.w, img.h)?.let { tb ->
                        val bwid = box[2] - box[0]; val bhei = box[3] - box[1]
                        val nb = doubleArrayOf(box[0] + bwid * tb[0] / img.w, box[1] + bhei * tb[1] / img.h, box[0] + bwid * tb[2] / img.w, box[1] + bhei * tb[3] / img.h)
                        System.arraycopy(nb, 0, box, 0, 4)
                        img = ImageGeom.crop(img.px, img.w, img.h, tb[0], tb[1], tb[2], tb[3])
                        detail += " trim ${img.w}x${img.h}"
                        op = "scan+trim"
                    }
                }
                val png = ImageOps.encode(img.px, img.w, img.h)
                detail += " total=${System.currentTimeMillis() - t0}ms"
                ImageEdit(png, op, box, img.w, img.h, bw, bh, detail)
            }
            ui.post {
                busy = false
                res.onSuccess { e ->
                    lastAction = "apply:${e.op}"
                    com.inkagent.AppLog.i("InkImage", "apply ${e.op} ${e.outW}x${e.outH} base=${bw}x$bh box=${e.box.joinToString(",") { "%.3f".format(it) }} ${e.detail}")
                    host.onApply(e)
                }.onFailure { t ->
                    lastAction = "apply:error"
                    com.inkagent.AppLog.e("InkImage", "apply failed", t)
                    host.toast("处理失败：${t.javaClass.simpleName}"); refreshChrome()
                }
            }
        }
    }

    fun debugJson(): JSONObject {
        val o = JSONObject().put("open", isAttachedToWindow).put("mode", mode).put("busy", busy).put("lastAction", lastAction)
            .put("base", JSONArray().put(bw).put(bh)).put("quad", JSONArray(quad.map { Math.round(it) }))
            .put("auto", auto?.let { JSONObject().put("quad", JSONArray(it.pts.map { v -> Math.round(v) })).put("conf", "%.2f".format(it.conf).toDouble()) } ?: JSONObject.NULL)
            .put("autoDone", autoDone).put("status", status.text.toString()).put("preview", preview != null)
        val r = stage.imageRect()
        o.put("imgRect", JSONArray().put(r.left.toInt()).put(r.top.toInt()).put(r.right.toInt()).put(r.bottom.toInt()))
        // screen positions of the four corner handles (e2e drags them)
        val loc = IntArray(2); stage.getLocationOnScreen(loc)
        val hs = JSONArray()
        for (i in 0 until 4) { val p = stage.toView(quad[2 * i], quad[2 * i + 1]); hs.put(JSONArray().put(loc[0] + p[0].toInt()).put(loc[1] + p[1].toInt())) }
        o.put("handles", hs)
        val b = JSONObject()
        named.forEach { (k, v) -> if (v.isShown && v.width > 0) { val l = IntArray(2); v.getLocationOnScreen(l); b.put(k, JSONArray().put(l[0] + v.width / 2).put(l[1] + v.height / 2)) } }
        return o.put("buttons", b)
    }

    // ---------------- stage ----------------
    inner class Stage(ctx: Context) : View(ctx) {
        private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
        private val shade = Paint().apply { color = 0x99000000.toInt() }
        private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT_LIGHT; style = Paint.Style.STROKE; strokeWidth = 2.2f * d }
        private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF; strokeWidth = 1f * d }
        private val knob = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        private val knobRing = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = ACCENT; style = Paint.Style.STROKE; strokeWidth = 2.5f * d }
        private val checker: Paint by lazy {
            val c = dp(10f).coerceAtLeast(4)
            val t = Bitmap.createBitmap(2 * c, 2 * c, Bitmap.Config.ARGB_8888)
            val cv = Canvas(t); cv.drawColor(0xFFFFFFFF.toInt())
            val p = Paint().apply { color = 0xFFCDCDD2.toInt() }
            cv.drawRect(0f, 0f, c.toFloat(), c.toFloat(), p); cv.drawRect(c.toFloat(), c.toFloat(), 2f * c, 2f * c, p)
            Paint().apply { shader = BitmapShader(t, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT) }
        }
        private var drag = -1      // 0..3 corner, 4..7 edge (i → side i..i+1), 8 move, -1 none
        private var lastX = 0f; private var lastY = 0f
        private var touchX = 0f; private var touchY = 0f

        /** Where the base image sits in the view (crop mode) — fit with a margin for the handles. */
        fun imageRect(): RectF = fit(bw, bh)

        private fun fit(w: Int, h: Int): RectF {
            val m = dp(28f).toFloat()
            val aw = (width - 2 * m).coerceAtLeast(1f); val ah = (height - 2 * m).coerceAtLeast(1f)
            val s = min(aw / w, ah / h)
            val l = (width - w * s) / 2f; val t = (height - h * s) / 2f
            return RectF(l, t, l + w * s, t + h * s)
        }

        fun toView(x: Double, y: Double): FloatArray { val r = imageRect(); return floatArrayOf(r.left + (x / bw * r.width()).toFloat(), r.top + (y / bh * r.height()).toFloat()) }
        private fun toImg(x: Float, y: Float): DoubleArray { val r = imageRect(); return doubleArrayOf(((x - r.left) / r.width() * bw).toDouble(), ((y - r.top) / r.height() * bh).toDouble()) }

        override fun onDraw(c: Canvas) {
            if (mode == "scan") { drawScan(c); return }
            val r = imageRect()
            c.drawBitmap(small, null, r, bmpPaint)
            val pts = (0 until 4).map { toView(quad[2 * it], quad[2 * it + 1]) }
            val path = Path().apply { moveTo(pts[0][0], pts[0][1]); for (i in 1 until 4) lineTo(pts[i][0], pts[i][1]); close() }
            val outside = Path().apply { addRect(r, Path.Direction.CW); addPath(path); fillType = Path.FillType.EVEN_ODD }
            c.drawPath(outside, shade)
            // thirds inside the frame
            for (k in 1..2) {
                val f = k / 3f
                c.drawLine(lerp(pts[0][0], pts[3][0], f), lerp(pts[0][1], pts[3][1], f), lerp(pts[1][0], pts[2][0], f), lerp(pts[1][1], pts[2][1], f), grid)
                c.drawLine(lerp(pts[0][0], pts[1][0], f), lerp(pts[0][1], pts[1][1], f), lerp(pts[3][0], pts[2][0], f), lerp(pts[3][1], pts[2][1], f), grid)
            }
            c.drawPath(path, line)
            for (i in 0 until 4) {
                val j = (i + 1) % 4
                val mx = (pts[i][0] + pts[j][0]) / 2; val my = (pts[i][1] + pts[j][1]) / 2
                c.drawCircle(mx, my, 6f * d, knob); c.drawCircle(mx, my, 6f * d, knobRing)
            }
            for (p in pts) { c.drawCircle(p[0], p[1], 11f * d, knob); c.drawCircle(p[0], p[1], 11f * d, knobRing) }
            if (drag in 0..7) drawLoupe(c, r)
        }

        private fun drawLoupe(c: Canvas, r: RectF) {
            val rad = 64f * d
            val cx = if (touchX < width / 2f) width - rad - 12f * d else rad + 12f * d
            val cy = rad + 12f * d
            val zoom = 2.5f
            c.save()
            val clip = Path().apply { addCircle(cx, cy, rad, Path.Direction.CW) }
            c.clipPath(clip)
            c.drawColor(0xFF0E0F11.toInt())
            c.translate(cx - touchX * zoom, cy - touchY * zoom); c.scale(zoom, zoom)
            c.drawBitmap(small, null, r, bmpPaint)
            c.restore()
            c.drawCircle(cx, cy, rad, line)
            c.drawLine(cx - 10 * d, cy, cx + 10 * d, cy, line); c.drawLine(cx, cy - 10 * d, cx, cy + 10 * d, line)
        }

        private fun drawScan(c: Canvas) {
            val p = preview
            val show = if (comparing) previewIn ?: p else p
            if (show == null) {
                c.drawBitmap(small, null, imageRect(), bmpPaint)
                return
            }
            val r = fit(show.width, show.height)
            if (!comparing) c.drawRect(r, checker)
            c.drawBitmap(show, null, r, bmpPaint)
        }

        private fun lerp(a: Float, b: Float, f: Float) = a + (b - a) * f

        override fun onTouchEvent(e: MotionEvent): Boolean {
            if (mode != "crop" || busy) return true
            touchX = e.x; touchY = e.y
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    drag = pick(e.x, e.y); lastX = e.x; lastY = e.y
                    parent?.requestDisallowInterceptTouchEvent(true)
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> if (drag >= 0) {
                    val a = toImg(lastX, lastY); val b = toImg(e.x, e.y)
                    move(drag, b[0] - a[0], b[1] - a[1], b)
                    lastX = e.x; lastY = e.y
                    refreshChrome()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { if (drag >= 0) lastAction = "drag:$drag"; drag = -1; refreshChrome() }
            }
            return true
        }

        private fun pick(x: Float, y: Float): Int {
            val pts = (0 until 4).map { toView(quad[2 * it], quad[2 * it + 1]) }
            val reach = 30f * d
            var best = -1; var bd = reach
            for (i in 0 until 4) { val dd = hypot(x - pts[i][0], y - pts[i][1]); if (dd < bd) { bd = dd; best = i } }
            if (best >= 0) return best
            bd = reach * 0.9f
            for (i in 0 until 4) {
                val j = (i + 1) % 4
                val dd = hypot(x - (pts[i][0] + pts[j][0]) / 2, y - (pts[i][1] + pts[j][1]) / 2)
                if (dd < bd) { bd = dd; best = 4 + i }
            }
            if (best >= 0) return best
            val path = Path().apply { moveTo(pts[0][0], pts[0][1]); for (i in 1 until 4) lineTo(pts[i][0], pts[i][1]); close() }
            val rb = RectF(); path.computeBounds(rb, true)
            val reg = android.graphics.Region().apply { setPath(path, android.graphics.Region(rb.left.toInt(), rb.top.toInt(), rb.right.toInt() + 1, rb.bottom.toInt() + 1)) }
            return if (reg.contains(x.toInt(), y.toInt())) 8 else -1
        }

        private fun move(h: Int, dx: Double, dy: Double, at: DoubleArray) {
            fun clampX(v: Double) = v.coerceIn(0.0, bw.toDouble())
            fun clampY(v: Double) = v.coerceIn(0.0, bh.toDouble())
            when (h) {
                in 0..3 -> { quad[2 * h] = clampX(at[0]); quad[2 * h + 1] = clampY(at[1]) }
                in 4..7 -> {
                    val i = h - 4; val j = (i + 1) % 4
                    // along the side's normal only
                    val ex = quad[2 * j] - quad[2 * i]; val ey = quad[2 * j + 1] - quad[2 * i + 1]
                    val len = hypot(ex, ey).coerceAtLeast(1e-6)
                    val nx = -ey / len; val ny = ex / len
                    val k = dx * nx + dy * ny
                    for (v in intArrayOf(i, j)) { quad[2 * v] = clampX(quad[2 * v] + k * nx); quad[2 * v + 1] = clampY(quad[2 * v + 1] + k * ny) }
                    // nearly axis-aligned sides snap, so a straight drag stays a plain crop
                    if (abs(ex) < 1.5 || abs(ey) < 1.5) snapAxis()
                }
                8 -> {
                    val b = ImageGeom.bounds(quad)
                    val mx = dx.coerceIn(-b[0], bw - b[2]); val my = dy.coerceIn(-b[1], bh - b[3])
                    for (v in 0 until 4) { quad[2 * v] += mx; quad[2 * v + 1] += my }
                }
            }
        }

        private fun snapAxis() {
            if (abs(quad[1] - quad[3]) < 1.5 && abs(quad[5] - quad[7]) < 1.5 && abs(quad[0] - quad[6]) < 1.5 && abs(quad[2] - quad[4]) < 1.5) {
                val t = (quad[1] + quad[3]) / 2; val b = (quad[5] + quad[7]) / 2; val l = (quad[0] + quad[6]) / 2; val r = (quad[2] + quad[4]) / 2
                quad[0] = l; quad[1] = t; quad[2] = r; quad[3] = t; quad[4] = r; quad[5] = b; quad[6] = l; quad[7] = b
            }
        }
    }

    companion object {
        @Volatile var current: ImageToolView? = null
            private set
        const val AUTO_CONF = 0.5
        const val ACCENT = 0xFF2F7BF6.toInt()
        const val ACCENT_LIGHT = 0xFF5B9BFF.toInt()
    }
}
