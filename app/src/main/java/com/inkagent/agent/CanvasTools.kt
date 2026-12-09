package com.inkagent.agent

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import com.inkagent.llm.Block
import com.inkagent.llm.CancelSignal
import com.inkagent.ui.Rasterizer
import com.xnotes.core.geometry.Rect
import com.xnotes.core.model.ImageItem
import com.xnotes.core.model.Page
import com.xnotes.ui.Editor
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.max

private val main = Handler(Looper.getMainLooper())

/** Run on the UI thread and wait for the result (tools run on the agent thread). */
fun <T> onMain(block: () -> T): T {
    if (Looper.myLooper() == Looper.getMainLooper()) return block()
    val latch = CountDownLatch(1)
    var out: Result<T>? = null
    main.post { out = runCatching(block); latch.countDown() }
    if (!latch.await(20, TimeUnit.SECONDS)) throw IllegalStateException("UI 线程超时")
    return out!!.getOrThrow()
}

/** Never report a retryable timeout after an editor write has claimed the UI. */
private fun <T> onMainWrite(block: () -> T): T {
    if (Looper.myLooper() == Looper.getMainLooper()) return block()
    val edit = UiMutation(block)
    check(main.post(edit)) { "UI 已关闭，未写入笔记" }
    return edit.awaitStart(20, TimeUnit.SECONDS)
}

fun savePng(dir: File, bmp: Bitmap, prefix: String = "img"): Block.Image {
    dir.mkdirs()
    val f = File(dir, "$prefix-${System.currentTimeMillis()}-${(Math.random() * 1e6).toInt()}.png")
    FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
    return Block.Image(f.absolutePath, bmp.width, bmp.height)
}

fun savePngBytes(dir: File, bytes: ByteArray, prefix: String = "img"): Block.Image {
    dir.mkdirs()
    val f = File(dir, "$prefix-${System.currentTimeMillis()}-${(Math.random() * 1e6).toInt()}.png")
    f.writeBytes(bytes)
    val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(f.path, o)
    return Block.Image(f.absolutePath, o.outWidth, o.outHeight)
}

internal fun obj(vararg props: Pair<String, JSONObject>, required: List<String> = emptyList()): JSONObject {
    val p = JSONObject(); props.forEach { p.put(it.first, it.second) }
    return JSONObject().put("type", "object").put("properties", p).put("required", JSONArray(required))
}
internal fun t(type: String, desc: String) = JSONObject().put("type", type).put("description", desc)

/**
 * Registry of the images the agent placed on the note ("AI 对象"). Each is an ordinary xnotes image item,
 * so the user can move, resize, select and undo it like anything else; the registry remembers which ones
 * are the agent's by a hash of the image bytes, so canvas_remove still finds them after a restart.
 */
class AiRegistry(private val file: File) {
    class Entry(val id: String, val sha1: String, val kind: String, val source: String)
    private val entries = LinkedHashMap<String, Entry>()
    private val hashCache = HashMap<String, String>()
    private val liveEntries = WeakHashMap<ImageItem, Entry>()

    init {
        runCatching {
            val o = JSONObject(android.util.AtomicFile(file).readFully().toString(Charsets.UTF_8))
            o.keys().forEach { k -> val e = o.getJSONObject(k); entries[k] = Entry(k, e.getString("sha1"), e.optString("kind"), e.optString("source")) }
        }
    }

    private fun commit(next: LinkedHashMap<String, Entry>) {
        val o = JSONObject()
        next.values.forEach { o.put(it.id, JSONObject().put("sha1", it.sha1).put("kind", it.kind).put("source", it.source.take(4000))) }
        file.parentFile?.mkdirs()
        val atomic = android.util.AtomicFile(file)
        val bytes = o.toString().toByteArray(Charsets.UTF_8)
        val out = atomic.startWrite()
        try {
            out.write(bytes)
        } catch (t: Throwable) {
            atomic.failWrite(out)
            throw t
        }
        atomic.finishWrite(out)
        // Android's finishWrite logs (rather than propagates) some rename failures.
        check(atomic.readFully().contentEquals(bytes)) { "AI 对象记录未保存，未修改图片" }
        entries.clear()
        entries.putAll(next)
    }

    fun add(id: String, bytes: ByteArray, kind: String, source: String, item: ImageItem, old: Pair<Entry, ImageItem>? = null) {
        val entry = Entry(id, sha1(bytes), kind, source)
        commit(LinkedHashMap(entries).apply { put(id, entry) })
        old?.let { liveEntries[it.second] = it.first }
        liveEntries[item] = entry
    }

    fun remove(matches: Collection<Pair<Entry, ImageItem>>) {
        commit(LinkedHashMap(entries).apply { matches.forEach { remove(it.first.id) } })
        matches.forEach { liveEntries[it.second] = it.first }
    }

    fun sha1(bytes: ByteArray): String = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun hashOf(item: ImageItem): String? = hashCache.getOrPut(item.image.file.absolutePath) {
        runCatching { sha1(item.image.file.readBytes()) }.getOrNull() ?: return null
    }

    /** The agent's entries present on [items]: entry → the image item carrying it. */
    fun match(items: List<com.xnotes.core.model.CanvasItem>): List<Pair<Entry, ImageItem>> {
        val bySha = entries.values.groupBy { it.sha1 }
        val liveHashes = liveEntries.values.mapTo(HashSet()) { it.sha1 }
        val images = items.filterIsInstance<ImageItem>()
        val unbound = images.filterNot { liveEntries.containsKey(it) }.mapNotNull { img ->
            hashOf(img)?.let { it to img }
        }.groupBy({ it.first }, { it.second })
        return images.mapNotNull { img ->
            liveEntries[img]?.let { return@mapNotNull it to img }
            // Old documents only have hashes. Refuse an ambiguous match instead of picking
            // one of several identical images, or matching a copy of a known live item.
            val hash = hashOf(img) ?: return@mapNotNull null
            if (hash in liveHashes || unbound[hash]?.singleOrNull() !== img) return@mapNotNull null
            bySha[hash]?.singleOrNull()?.let { it to img }
        }
    }
}

private const val MARGIN_FRAC = 0.05 // side/bottom margin, fraction of page width
private const val TOP_FRAC = 0.04    // top margin, fraction of page height
private const val NOTE_CSS_W = 860.0  // css width of a full-text-width text column (same as exam sheets)
// box padding + crop padding around that column: a full-width block's bitmap is up to NOTE_CSS_W + this wide, and
// every text block maps css→page with the same factor maxW / (NOTE_CSS_W + NOTE_CSS_SLACK), never capped per block
private const val NOTE_CSS_SLACK = 24.0
private const val BODY_CSS_PX = 26.0  // raster.html #box.md font-size
private const val GAP_FRAC = 0.015   // clearance kept around existing content, fraction of page width

class CanvasTools(
    private val editor: () -> Editor?,
    private val raster: Rasterizer,
    private val attachDir: File,
    private val registry: AiRegistry,
) {
    private fun ed(): Editor = editor()?.takeIf { it.noteOpen } ?: throw IllegalStateException("当前没有打开的笔记")

    private fun pageIndex(args: JSONObject): Int {
        val e = ed()
        val count = onMain { e.pageCount }
        val n = if (args.has("page")) args.getInt("page") - 1 else onMain { e.agentCurrentPage() }
        if (n !in 0 until count) throw IllegalArgumentException("没有第 ${n + 1} 页（共 $count 页）")
        return n
    }

    private data class WriteTarget(
        val editor: Editor,
        val document: Any,
        val index: Int,
        val page: Page,
        val activePage: Page?,
        val implicit: Boolean,
        val signal: CancelSignal?,
    )

    private fun writeTarget(args: JSONObject, signal: CancelSignal? = null): WriteTarget = onMain {
        signal?.throwIfCancelled()
        val e = ed()
        val active = e.agentCurrentPage()
        val implicit = !args.has("page")
        val index = if (implicit) active else args.getInt("page") - 1
        val page = e.pageAt(index)
            ?: throw IllegalArgumentException("没有第 ${index + 1} 页（共 ${e.pageCount} 页）")
        WriteTarget(e, e.agentDocumentIdentity(), index, page, e.pageAt(active), implicit, signal)
    }

    private fun resolve(target: WriteTarget): Page {
        target.signal?.throwIfCancelled()
        check(editor() === target.editor && target.editor.noteOpen &&
            target.editor.agentDocumentIdentity() === target.document &&
            target.editor.pageAt(target.index) === target.page &&
            (!target.implicit || target.editor.pageAt(target.editor.agentCurrentPage()) === target.activePage)) {
            "笔记或目标页已更改，本次未写入该页"
        }
        return target.page
    }

    private fun showWriteResult(write: WriteTarget, index: Int) {
        val e = write.editor
        val active = e.agentCurrentPage()
        if (active != index && e.pageAt(active) === write.activePage) e.goToPage(index)
    }

    private fun newId(): String = "ai" + UUID.randomUUID().toString()

    private fun describePage(e: Editor, i: Int): String {
        val p = e.pageAt(i) ?: return ""
        val kinds = p.items.groupingBy { it.kind }.eachCount()
        val sb = StringBuilder("第 ${i + 1} 页：${p.width.toInt()}x${p.height.toInt()}")
        val strokes = p.items.filter { it.kind == "stroke" }
        sb.append("，笔画 ${strokes.size} 条")
        if (strokes.isNotEmpty()) {
            var b = strokes.first().bounds(); strokes.forEach { b = b.union(it.bounds()) }
            sb.append("（范围 x ${b.left.toInt()}–${b.right.toInt()}，y ${b.top.toInt()}–${b.bottom.toInt()}）")
            val off = strokes.count { val r = it.bounds(); r.left < -1 || r.top < -1 || r.right > p.width + 1 || r.bottom > p.height + 1 }
            if (off > 0) sb.append("，其中 $off 条有部分超出页面边界（view_page 会把超出的部分一起画出来）")
        }
        kinds.filterKeys { it != "stroke" }.forEach { (k, v) -> sb.append("，$k $v 个") }
        val ai = registry.match(p.items)
        if (ai.isNotEmpty()) {
            sb.append("\n  AI 对象：")
            ai.forEach { (en, img) ->
                val r = img.bounds()
                sb.append("\n  - id=${en.id} ${en.kind} 位置(${r.left.toInt()},${r.top.toInt()}) 尺寸${r.w.toInt()}x${r.h.toInt()} ${en.source.replace('\n', ' ').take(60)}")
            }
        }
        return sb.toString()
    }

    /**
     * Where to put a [w]x[h] object on [page] so it stays inside the page margins and overlaps nothing
     * already there. With a preferred (x, y) the nearest free spot at or below it wins (then above it);
     * without one, the spot just below the lowest existing content, else the first free region from the top.
     * Returns null when no free spot exists at this size.
     */
    internal fun findSpot(pageW: Double, pageH: Double, obstacles: List<Rect>, w: Double, h: Double, prefX: Double?, prefY: Double?): Rect? {
        val m = pageW * MARGIN_FRAC
        val gap = pageW * GAP_FRAC
        val minX = m; val maxX = pageW - m - w
        val minY = pageH * TOP_FRAC; val maxY = pageH - m - h
        if (maxX < minX - 0.5 || maxY < minY - 0.5) return null
        val obs = obstacles.map { it.outset(gap) }
        fun free(x: Double, y: Double): Boolean { val r = Rect(x, y, w, h); return obs.none { it.intersects(r) } }
        val xs = (listOf(minX, maxX) + obs.map { it.right } + obs.map { it.left - w })
            .filter { it >= minX - 0.5 && it <= maxX + 0.5 }.map { it.coerceIn(minX, maxOf(minX, maxX)) }.distinct()
        val step = maxOf(6.0, pageH / 300.0)
        fun scan(y0: Double, y1: Double, order: List<Double>): Rect? {
            var y = y0
            while (y <= y1 + 0.01) {
                for (x in order) if (free(x, y)) return Rect(x, y, w, h)
                y += step
            }
            return null
        }
        if (prefX == null && prefY == null) {
            val lowest = obstacles.maxOfOrNull { it.bottom }
            val belowY = if (lowest == null) minY else maxOf(minY, lowest + gap * 1.5)
            if (belowY <= maxY && free(minX, belowY)) return Rect(minX, belowY, w, h)
            return scan(minY, maxY, xs.sorted())
        }
        val px = (prefX ?: minX).coerceIn(minX, maxOf(minX, maxX))
        val py = (prefY ?: minY).coerceIn(minY, maxOf(minY, maxY))
        val order = (listOf(px) + xs).distinct().sortedBy { kotlin.math.abs(it - px) }
        return scan(py, maxY, order) ?: scan(minY, py, order)
    }

    /**
     * Put a rendered object on the targeted page. With args.replace = an AI object id on that page, the old object is
     * removed and the new one takes its place (same top-left, same width unless given) and keeps its id.
     * Returns the model-facing report: where it went, what the renderer fixed by itself, and any warnings.
     */
    private fun place(write: WriteTarget, kind: String, source: String, args: JSONObject, r: Rasterizer.Result, widthPage: Double?): String {
        val e = write.editor
        val idx = write.index
        val bytes = ByteArrayOutputStream().use { r.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }
        val replaceId = args.optString("replace", "").trim()
        var id = newId()
        val msg = onMainWrite {
            val page = resolve(write)
            val old = if (replaceId.isEmpty()) null else registry.match(page.items).filter { it.first.id == replaceId }.singleOrNull()
                ?: throw IllegalArgumentException("第 ${idx + 1} 页上没有 id=$replaceId 的 AI 对象（用 list_pages 查看现有 id）")
            val oldRect = old?.second?.bounds()
            if (old != null) id = old.first.id
            val unit = page.width / 1000.0
            val aspect = r.bitmap.height.toDouble() / r.bitmap.width.coerceAtLeast(1)
            val maxW = page.width * (1 - 2 * MARGIN_FRAC)
            val asked = if (args.has("width")) args.optDouble("width").takeIf { it > 1 } else null
            val base = asked ?: (if (oldRect != null && kind != "latex" && kind != "note") oldRect.w else null) ?: widthPage
                ?: (r.cssWidth * 0.75 * unit * args.optDouble("scale", 1.0))
            var w = base.coerceIn(page.width * 0.04, maxW)
            // keep SVG labels legible: smallest text at least ~1.6% of the page width (≈ small handwriting)
            val minText = page.width * 0.016
            val bodyFont = BODY_CSS_PX * maxW / (NOTE_CSS_W + NOTE_CSS_SLACK)
            val lo = r.diag.optDouble("minFontFrac", 0.0); val hi = r.diag.optDouble("maxFontFrac", 0.0)
            if (kind == "svg" && hi > 0) {
                // a drawing's labels are set in the note's type scale whatever width/scale was asked: largest ≤ 1.0×
                // body, smallest ≥ 0.75× body (a `width` that would make them tiny or huge is overridden)
                if (w * hi > bodyFont * 1.0) w = maxOf(page.width * 0.12, bodyFont * 1.0 / hi)
                if (w * lo < bodyFont * 0.75) w = minOf(maxW, bodyFont * 0.75 / lo)
            } else if (asked == null && r.minTextFrac > 0 && w * r.minTextFrac < minText) w = minOf(maxW, minText / r.minTextFrac)
            val maxH = page.height * (1 - TOP_FRAC - MARGIN_FRAC)
            if (w * aspect > maxH) w = maxH / aspect
            val obstacles = page.items.filter { old == null || it !== old.second }.map { it.bounds() }
            val prefX = if (args.has("x")) args.optDouble("x") else oldRect?.x
            val prefY = if (args.has("y")) args.optDouble("y") else oldRect?.y
            var spot: Rect? = null
            var shrink = 1.0
            var target = idx
            if (kind == "note") {
                // text keeps its size: if it doesn't fit here, continue below the content of the next page
                // (a new page at the end if needed) instead of shrinking or squeezing beside other content
                spot = findSpot(page.width, page.height, obstacles, w, w * aspect, prefX, prefY)
                // in place: same top-left, but never past the right margin (a wider block replacing a narrow one)
                if (spot == null && old != null) spot = Rect(oldRect!!.x.coerceAtMost(page.width * (1 - MARGIN_FRAC) - w).coerceAtLeast(page.width * MARGIN_FRAC), oldRect.y, w, w * aspect)
                    .takeIf { it.bottom <= page.height - page.width * MARGIN_FRAC }
                while (spot == null && old == null && target < idx + 20) {
                    target += 1
                    if (target >= e.pageCount) e.addPageAtEnd()
                    val pg = e.pageAt(target) ?: break
                    spot = findSpot(pg.width, pg.height, pg.items.map { it.bounds() }, w, w * aspect, null, null)
                }
            }
            // never shrink text to squeeze it in: a figure may give up 20% (its labels stay ≥ 0.6× body), then it
            // goes to the next page at full size like text does
            val floor = if (kind == "note") 0.39 else 0.79
            while (spot == null && shrink > floor) {
                spot = findSpot(page.width, page.height, obstacles, w * shrink, w * shrink * aspect, prefX, prefY)
                if (spot == null) shrink -= 0.1
            }
            if (spot == null && kind != "note" && old == null) {
                shrink = 1.0
                while (spot == null && target < idx + 20) {
                    target += 1
                    if (target >= e.pageCount) e.addPageAtEnd()
                    val pg = e.pageAt(target) ?: break
                    spot = findSpot(pg.width, pg.height, pg.items.map { it.bounds() }, w, w * aspect, null, null)
                }
            }
            val note = StringBuilder()
            val rect = spot ?: run {
                val ww = w * 0.6; val hh = ww * aspect
                val y = ((obstacles.maxOfOrNull { it.bottom } ?: 0.0) + page.width * GAP_FRAC).coerceAtMost(page.height - hh).coerceAtLeast(0.0)
                note.append("页面已没有足够空白，可能与已有内容重叠，建议换一页（page 参数）或先删除旧对象。")
                Rect(page.width * MARGIN_FRAC, y, ww, hh)
            }
            if (spot != null && shrink < 0.999) note.append("空白不足，已缩小到 ${(shrink * 100).toInt()}%。")
            if (spot != null && (prefX != null || prefY != null) && old == null &&
                (kotlin.math.abs(rect.x - (prefX ?: rect.x)) > 1 || kotlin.math.abs(rect.y - (prefY ?: rect.y)) > 1))
                note.append("指定位置会与已有内容重叠或超出页面，已挪到最近的空白处。")
            if (target != idx) note.append("第 ${idx + 1} 页剩余空白放不下，已接着写到第 ${target + 1} 页（字号不变）。")
            e.agentInsertImage(target, bytes, rect, replacing = old?.second) { item ->
                registry.add(id, bytes, kind, source, item, old)
            }
            showWriteResult(write, target)
            logTypo(id, kind, target, rect, page.width, r)
            val verb = if (old != null && target == idx) "已原位替换" else "已放到"
            "$verb 第 ${target + 1} 页：id=$id，位置 (${rect.x.toInt()}, ${rect.y.toInt()})，尺寸 ${rect.w.toInt()}x${rect.h.toInt()}（页面 ${page.width.toInt()}x${page.height.toInt()}）。$note"
        }
        val sb = StringBuilder(msg)
        r.notes.forEach { sb.append("\n· ").append(it) }
        if (r.warnings.isEmpty()) sb.append("\n渲染正常：尺寸、位置和防截断都已自动处理，不需要再用 view_page 检查。")
        else {
            r.warnings.forEach { sb.append("\n⚠ ").append(it) }
            sb.append("\n如需修正，调用同一工具并传 replace=\"$id\" 原位替换（不要先删再画）。")
        }
        return sb.toString()
    }

    /** Ink height (bitmap px) of the sample body / heading CJK glyph raster.html reported in diag.probe. */
    private fun inkHeights(r: Rasterizer.Result): Map<String, Double> {
        val pr = r.diag.optJSONObject("probe") ?: return emptyMap()
        val out = LinkedHashMap<String, Double>()
        for (key in listOf("body", "head")) {
            val a = pr.optJSONArray(key) ?: continue
            val f = r.pxPerViewCss.takeIf { it > 0 } ?: continue
            val x0 = (a.getDouble(0) * f - r.cropLeft).toInt().coerceIn(0, r.bitmap.width - 1)
            val x1 = ((a.getDouble(0) + a.getDouble(2)) * f - r.cropLeft).toInt().coerceIn(x0 + 1, r.bitmap.width)
            val y0 = (a.getDouble(1) * f - r.cropTop).toInt().coerceIn(0, r.bitmap.height - 1)
            val y1 = ((a.getDouble(1) + a.getDouble(3)) * f - r.cropTop).toInt().coerceIn(y0 + 1, r.bitmap.height)
            var top = -1; var bot = -1
            val row = IntArray(x1 - x0)
            for (y in y0 until y1) {
                r.bitmap.getPixels(row, 0, row.size, x0, y, row.size, 1)
                if (row.any { p -> (p ushr 24) > 60 && (((p shr 16) and 0xff) < 200 || (p and 0xff) < 200 || ((p shr 8) and 0xff) < 200) }) { if (top < 0) top = y; bot = y }
            }
            if (top >= 0) out[key] = (bot - top + 1).toDouble()
        }
        return out
    }

    /**
     * One line per placed object (AppLog tag InkTypo) with its text sizes in PAGE units, read by the e2e typography
     * check: body = prose font sizes, math = inline KaTeX, disp = display formulas' scale vs body math (1 = same),
     * svgFont = label font sizes; right = right edge vs the page's right margin.
     */
    private fun logTypo(id: String, kind: String, pageIdx: Int, rect: Rect, pageW: Double, r: Rasterizer.Result) = runCatching {
        fun rng(a: org.json.JSONArray?, k: Double) = if (a == null || a.length() < 2) "-" else "%.1f-%.1f".format(a.getDouble(0) * k, a.getDouble(1) * k)
        val cssPainted = if (r.pxPerCss > 0) r.bitmap.width / r.pxPerCss else r.cssWidth.toDouble()
        val sb = StringBuilder("id=$id kind=$kind page=${pageIdx + 1} rect=${rect.x.toInt()},${rect.y.toInt()},${rect.w.toInt()},${rect.h.toInt()} pageW=${pageW.toInt()} right=${(rect.right).toInt()}/${(pageW * (1 - MARGIN_FRAC)).toInt()}")
        val t = r.diag.optJSONObject("typo")
        if (t != null && cssPainted > 0) {
            val k = rect.w / cssPainted
            sb.append(" body=").append(rng(t.optJSONArray("body"), k)).append(" head=").append(rng(t.optJSONArray("head"), k)).append(" math=").append(rng(t.optJSONArray("math"), k))
                .append(" disp=").append(rng(t.optJSONArray("disp"), 1.0)).append(" squash=").append(t.optInt("squash", 0)).append(" bodyRef=").append("%.1f".format(BODY_CSS_PX * pageW * (1 - 2 * MARGIN_FRAC) / (NOTE_CSS_W + NOTE_CSS_SLACK)))
            // what was really painted: ink height of one body / heading CJK glyph in the captured pixels, page units
            val kp = rect.w / r.bitmap.width.coerceAtLeast(1)
            inkHeights(r).forEach { (key, px) -> sb.append(" ink").append(key.replaceFirstChar { it.uppercase() }).append("=%.1f".format(px * kp)) }
        }
        if (r.rulerPxPerCss > 0 || r.assumedPxPerCss > 0) sb.append(" px=%.3f/%.3f".format(r.rulerPxPerCss, r.assumedPxPerCss))
        if (r.diag.has("maxFontFrac")) sb.append(" svgFont=%.1f-%.1f".format(r.diag.optDouble("minFontFrac") * rect.w, r.diag.optDouble("maxFontFrac") * rect.w))
        val want = if (r.cssWidth > 0) r.cssHeight.toDouble() / r.cssWidth else 0.0
        sb.append(" aspect=%.3f".format(r.bitmap.height.toDouble() / r.bitmap.width.coerceAtLeast(1))).append(if (want > 0) "/%.3f".format(want) else "")
        com.inkagent.AppLog.i("InkTypo", sb.toString())
    }

    class Block2(val md: String, val spaceAfter: Double, val center: Boolean = false)

    /**
     * Wrapped text block (markdown + math) at the one fixed text size shared with exam sheets: the column is
     * [NOTE_CSS_W] css px across the full text width, so 26px css text is always ~34 page units tall
     * regardless of content. A narrower `width` wraps sooner instead of shrinking the text.
     */
    private fun writeNote(write: WriteTarget, md: String, args: JSONObject, source: String): String {
        val pageW = onMain { resolve(write).width }
        val maxW = pageW * (1 - 2 * MARGIN_FRAC)
        val colW = (if (args.has("width")) args.optDouble("width") else maxW).coerceIn(maxW * 0.3, maxW)
        val perCss = maxW / (NOTE_CSS_W + NOTE_CSS_SLACK)
        val cssW = (colW / perCss - NOTE_CSS_SLACK).toInt()
        val r = raster.render("note", md, cssW)
        // ONE constant per page: page units per css px = maxW / (column + slack), applied to the measured css→pixel
        // factor of this capture. Never fit-to-box: a block's scale doesn't depend on its width, height or content.
        val pxCss = if (r.pxPerCss > 0) r.pxPerCss else 1.0
        val k = perCss / pxCss // page units per bitmap px
        val w = r.bitmap.width * k
        if (w > maxW + 1) com.inkagent.AppLog.i("InkTypo", "note overflow css=${(r.bitmap.width / pxCss).toInt()} col=$cssW (kept at the page scale)")
        val a = JSONObject(args.toString()); a.remove("width"); a.remove("scale")
        // taller than what's left of this page: cut the one rendering between lines/blocks and continue on the next page(s)
        if (!args.has("replace") && !args.has("x") && !args.has("y")) {
            val room = onMain {
                val pg = resolve(write)
                pg.height - pg.width * MARGIN_FRAC - nextTop(pg)
            }
            if (r.bitmap.height * k > room + 0.5) return flowNote(write, r, k, source)
        }
        return place(write, "note", source, a, r, minOf(w, maxW))
    }

    /** Top of free space below everything on [page] (same clearance findSpot keeps below the lowest item). */
    private fun nextTop(page: Page): Double {
        val low = page.items.maxOfOrNull { it.bounds().bottom }
        return if (low == null) page.height * TOP_FRAC else low + page.width * GAP_FRAC * 1.5
    }

    /** Rows [y0, y1) of [b] without the fully blank rows at both ends. */
    private fun trimRows(b: Bitmap, y0: Int, y1: Int): Pair<Int, Int> {
        val row = IntArray(b.width)
        fun blank(y: Int): Boolean { b.getPixels(row, 0, b.width, 0, y, b.width, 1)
            return row.none { p -> (p ushr 24) >= 10 && !(((p shr 16) and 0xff) > 245 && ((p shr 8) and 0xff) > 245 && (p and 0xff) > 245) } }
        var a = y0; var z = y1
        while (a < z - 1 && blank(a)) a++
        while (z - 1 > a && blank(z - 1)) z--
        return (maxOf(y0, a - 4)) to minOf(y1, z + 4)
    }

    /**
     * Flow one rendered text block over pages at its fixed scale [k] (page units per bitmap px): each page takes the
     * longest run of whole lines/blocks that fits below its content (cut rows from raster.html), the rest continues
     * at the top of the next page (a new page at the end if needed). Every piece has the same text size.
     */
    private fun flowNote(write: WriteTarget, r: Rasterizer.Result, k: Double, source: String): String {
        val e = write.editor
        val bmp = r.bitmap
        val cuts = r.cutRows().sorted()
        val ids = ArrayList<String>()
        var idx = write.index
        val first = idx
        var y0 = 0
        var guard = 0
        while (y0 < bmp.height - 2 && guard++ < 40) {
            val placed = onMainWrite {
                resolve(write)
                val page = e.pageAt(idx) ?: error("第 ${idx + 1} 页不存在")
                val top = nextTop(page)
                val availRows = ((page.height - page.width * MARGIN_FRAC - top) / k).toInt()
                val empty = page.items.isEmpty() || top <= page.height * TOP_FRAC + 1
                val rest = bmp.height - y0
                var end: Int? = if (rest <= availRows) bmp.height else cuts.filter { it > y0 + 8 && it - y0 <= availRows }.maxOrNull()
                // a single line taller than a whole empty page can't happen at this scale; cut it anyway, never shrink
                if (end == null && empty) end = (y0 + availRows).coerceAtMost(bmp.height)
                if (end == null || end <= y0) return@onMainWrite false
                val (s0, s1) = trimRows(bmp, y0, end)
                val slice = Bitmap.createBitmap(bmp, 0, s0, bmp.width, (s1 - s0).coerceAtLeast(1))
                val bytes = ByteArrayOutputStream().use { slice.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }
                val rect = Rect(page.width * MARGIN_FRAC, top, slice.width * k, slice.height * k)
                val id = newId()
                val src = if (ids.isEmpty()) source else "（续）" + source
                e.agentInsertImage(idx, bytes, rect) { item -> registry.add(id, bytes, "note", src, item) }
                logTypo(id, "note", idx, rect, page.width, r)
                ids.add(id)
                y0 = end
                true
            }
            if (y0 < bmp.height - 2 || !placed) onMainWrite {
                resolve(write)
                if (idx >= e.pageCount - 1) e.addPageAtEnd()
                idx += 1
            }
        }
        if (ids.isNotEmpty()) runCatching { onMainWrite { resolve(write); if (e.pageAt(first) != null) showWriteResult(write, first) } }
        val pages = if (idx == first) "第 ${first + 1} 页" else "第 ${first + 1}–${idx + 1} 页"
        return "已写到$pages（当前页放不下，按行续排到下一页，字号不变）：各块 id：${ids.joinToString("、")}" +
            "（要改某一段就 replace 那一块；整段删掉用 canvas_remove ids）。" +
            (if (r.warnings.isEmpty()) "\n渲染正常：尺寸、位置和防截断都已自动处理，不需要再用 view_page 检查。" else r.warnings.joinToString("") { "\n⚠ $it" })
    }

    /** Split markdown at blank lines outside $$…$$; a short heading stays with what follows it. */
    fun splitMd(md: String): List<String> {
        val parts = ArrayList<String>(); val cur = StringBuilder(); var inDisp = false
        for (line in md.split("\n")) {
            if (Regex("\\$\\$").findAll(line).count() % 2 == 1) inDisp = !inDisp
            if (line.isBlank() && !inDisp) { if (cur.isNotBlank()) parts.add(cur.toString().trim()); cur.setLength(0) }
            else cur.append(line).append('\n')
        }
        if (cur.isNotBlank()) parts.add(cur.toString().trim())
        val out = ArrayList<String>()
        var carry: String? = null
        for (p in parts) {
            val q = if (carry != null) carry + "\n\n" + p else p
            carry = null
            if (q.startsWith("#") && !q.contains('\n') && q.length < 80) carry = q else out.add(q)
        }
        carry?.let { out.add(it) }
        return out
    }

    /** LaTeX with Chinese \text{…} → markdown: \text runs become prose, the rest inline math; pure-math lines stay display. */
    fun latexToNote(src: String): String? {
        if (!CJK_IDEO.containsMatchIn(src)) return null
        return src.split(Regex(if (src.contains("\\begin")) "\n\\s*\n" else "\n\\s*\n|\\\\\\\\(\\[[^\\]]*\\])?")).map { it.trim() }.filter { it.isNotEmpty() }.joinToString("\n\n") { line ->
            // a line without Chinese stays a display formula; Chinese inside \text{}/\textbf{}/\mbox{}… or bare in
            // math mode becomes paragraph text (bold for \textbf/\mathbf) with the math between it inline — one text
            // size and normal wrapping instead of a KaTeX line that can't wrap (same rules as mdmath.js texProse)
            if (!CJK_ANY.containsMatchIn(line)) return@joinToString "$$$line$$"
            val out = StringBuilder(); val math = StringBuilder(); var i = 0
            fun flush() {
                val pad = Regex("""^(\\[ ,;:!]|\\q?quad|~|\s)+|(\\[ ,;:!]|\\q?quad|~|\s)+$""")
                val m = math.toString().replace(pad, "")
                if (m.isNotEmpty()) out.append('$').append(m).append('$')
                math.setLength(0)
            }
            while (i < line.length) {
                val cmd = PROSE_CMD.find(line.substring(i))
                if (cmd != null) {
                    val rest = line.substring(i)
                    var d = 1; var j = cmd.value.length
                    while (j < rest.length && d > 0) { if (rest[j] == '{') d++ else if (rest[j] == '}') d--; if (d > 0) j++ }
                    val inner = rest.substring(cmd.value.length, minOf(j, rest.length))
                    val bold = cmd.groupValues[1].endsWith("bf")
                    if (CJK_ANY.containsMatchIn(inner) || inner.isBlank()) {
                        flush()
                        val t = inner.replace("\\quad", "　").replace("\\ ", " ").replace("\\,", " ")
                        out.append(if (bold && t.isNotBlank()) t.takeWhile { it.isWhitespace() } + "**${t.trim()}**" + t.takeLastWhile { it.isWhitespace() } else t)
                    } else math.append(rest, 0, minOf(j + 1, rest.length))
                    i += j + 1
                } else if (line.startsWith("\\quad", i) || line.startsWith("\\qquad", i)) {
                    val q = line.startsWith("\\qquad", i)
                    if (math.isNotBlank()) math.append(if (q) "\\qquad" else "\\quad") else out.append("　")
                    i += if (q) 6 else 5
                } else if (CJK_ANY.matches(line[i].toString())) { flush(); out.append(line[i]); i++ }
                else { math.append(line[i]); i++ }
            }
            // **A**$m$**B** → **A$m$B**: one bold run across the inline math between bold pieces
            flush(); proseTidy(out.toString())
        }
    }
    /** **A** $m$ **B** → **A $m$ B**, and a space between a Chinese character and inline math (mdmath.js proseTidy). */
    fun proseTidy(s: String): String = s.replace(Regex(" {2,}"), " ").replace("****", "")
        .replace(Regex("""\*\*(\s*(?:\$[^$]+\$\s*)+)\*\*"""), "$1")
        .replace(Regex("""([\u4e00-\u9fff])\$(?=[^$\s][^$]*\$)"""), "$1 \\$")
        .replace(Regex("""(\$[^$\s][^$]*\$)(?=[\u4e00-\u9fff])"""), "$1 ")
        .replace(Regex(" {2,}"), " ").trim()
    private val CJK_IDEO = Regex("[\u4e00-\u9fff]")
    private val CJK_ANY = Regex("[\u3000-\u303f\u4e00-\u9fff\uff00-\uffef]")
    private val PROSE_CMD = Regex("^\\\\(text|textrm|textnormal|textsf|textit|textbf|mbox|hbox|mathrm|mathbf|mathsf|mathit)\\s*\\{")

    /**
     * Lay out markdown blocks (problems, a title…) top to bottom as an exam sheet: full text width, each block
     * followed by [Block2.spaceAfter] page units of blank answer space, flowing onto new pages as needed.
     * Starts on a fresh page at the end of the note when [newPage], else below the content of [startPage].
     * Must run off the main thread. Returns a short report.
     */
    fun layoutBlocks(blocks: List<Block2>, newPage: Boolean, startPage: Int?, kind: String = "md"): String {
        val args = JSONObject()
        if (startPage != null) args.put("page", startPage + 1)
        return layoutBlocks(blocks, newPage, writeTarget(args), kind)
    }

    private fun layoutBlocks(blocks: List<Block2>, newPage: Boolean, write: WriteTarget, kind: String): String {
        val e = write.editor
        val cssW = 860
        var idx = write.index
        var first = idx
        var current = write
        var y: Double? = null
        val ids = ArrayList<String>()
        fun nextTop(page: Page): Double {
            val low = page.items.maxOfOrNull { it.bounds().bottom }
            return if (low == null) page.height * TOP_FRAC else low + page.width * GAP_FRAC * 2
        }
        for (b in blocks) {
            if (b.md.isBlank()) continue
            val id = newId()
            try {
                val r = raster.render(kind, b.md, cssW)
                val bytes = ByteArrayOutputStream().use { r.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }
                val aspect = r.bitmap.height.toDouble() / r.bitmap.width.coerceAtLeast(1)
                onMainWrite {
                    resolve(write)
                    var page = resolve(current)
                    if (newPage && ids.isEmpty()) {
                        e.addPageAtEnd()
                        idx = e.pageCount - 1
                        first = idx
                        page = e.pageAt(idx) ?: error("新页面不存在")
                        current = write.copy(index = idx, page = page, implicit = false)
                    }
                    var top = maxOf(y ?: 0.0, nextTop(page))
                    // One fixed scale for every block. Recalculate if the next page has another size.
                    fun measure(pg: Page): Pair<Double, Double> {
                        val maxW = pg.width * (1 - 2 * MARGIN_FRAC)
                        val cssPainted = if (r.pxPerCss > 0) r.bitmap.width / r.pxPerCss else r.cssWidth.toDouble()
                        val w = minOf(maxW, cssPainted * maxW / (cssW + NOTE_CSS_SLACK))
                        val maxH = pg.height * (1 - TOP_FRAC) - pg.width * MARGIN_FRAC
                        val h = minOf(w * aspect, maxH)
                        return (h / aspect) to h
                    }
                    var (w, h) = measure(page)
                    if (top + h > page.height - page.width * MARGIN_FRAC) {
                        if (idx >= e.pageCount - 1) e.addPageAtEnd()
                        idx += 1
                        page = e.pageAt(idx) ?: error("下一页不存在")
                        current = write.copy(index = idx, page = page, implicit = false)
                        top = nextTop(page)
                        val size = measure(page)
                        w = size.first
                        h = size.second
                    }
                    val m = page.width * MARGIN_FRAC
                    val maxW = page.width - 2 * m
                    val rect = Rect(if (b.center) m + (maxW - w) / 2 else m, top, w, h)
                    e.agentInsertImage(idx, bytes, rect) { item ->
                        registry.add(id, bytes, kind, b.md.take(400), item)
                    }
                    logTypo(id, kind, idx, rect, page.width, r)
                    y = top + h + b.spaceAfter
                }
            } catch (ex: Exception) {
                if (ids.isEmpty()) throw ex
                return "排版中止，已成功写入 ${ids.size} 块（id：${ids.joinToString("、")}）。" +
                    "不要重复提交已完成的块。原因：${ex.message ?: ex.javaClass.simpleName}"
            }
            ids.add(id)
        }
        // Page navigation after a successful write is optional; losing the target or a
        // busy dispatcher must not turn a completed write into a retryable failure.
        if (ids.isNotEmpty()) runCatching {
            onMainWrite {
                resolve(write)
                resolve(current)
                if (e.pageAt(first) != null) showWriteResult(write, first)
            }
        }
        val pages = if (idx == first) "第 ${first + 1} 页" else "第 ${first + 1}–${idx + 1} 页"
        return "已排版 ${ids.size} 块内容到$pages（每题下方留了作答空白）。" +
            (if (kind == "note") "各块 id：${ids.joinToString("、")}（要改某一段就 replace 那一块；要整段删掉用 canvas_remove 列出这些 id）。" else "")
    }

    /** Model-facing tool texts (assets/agent_tools.json), shared with the offline tool-UX harness. */
    private val specs: JSONObject = runCatching {
        JSONObject(raster.view.context.assets.open("agent_tools.json").bufferedReader().use { it.readText() })
    }.getOrElse { JSONObject() }

    /** The system-prompt paragraph describing the canvas tools and drawing rules. */
    fun envPrompt(): String? = specs.optString("env").takeIf { it.isNotBlank() }

    fun register(outer: ToolRegistry, tavilyKey: () -> String) {
        // tools named in agent_tools.json take their description and schema from there
        val reg = object {
            fun register(t: Tool) {
                val sp = specs.optJSONObject("tools")?.optJSONObject(t.name)
                outer.register(if (sp == null) t else object : Tool {
                    override val name = t.name
                    override val description = sp.optString("description", t.description)
                    override val parameters = sp.optJSONObject("parameters") ?: t.parameters
                    override fun execute(args: JSONObject, signal: CancelSignal) = t.execute(args, signal)
                })
            }
        }
        reg.register(object : Tool {
            override val name = "list_pages"
            override val description = "列出当前笔记的所有页面：尺寸（页面像素，原点左上角）、手写笔画数量和范围、其他对象，以及你放上去的 AI 对象（id）。也告诉你用户当前在第几页。"
            override val parameters = obj()
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val e = ed()
                return onMain {
                    val vis = e.agentVisiblePages()
                    val sb = StringBuilder("笔记「${e.title}」共 ${e.pageCount} 页，用户当前在第 ${e.agentCurrentPage() + 1} 页")
                    if (vis.size > 1) sb.append("；屏幕上同时能看到第 ${vis.joinToString("、") { (it + 1).toString() }} 页")
                    sb.append("。\n")
                    for (i in 0 until e.pageCount) sb.append(describePage(e, i)).append('\n')
                    ToolResult.text(sb.toString())
                }
            }
        })
        reg.register(object : Tool {
            override val name = "view_page"
            override val description = "查看画布：把某一页（默认用户当前页）渲染成图片返回，包括手写笔迹和所有对象。可用 region 只看局部以获得更清晰的细节（页面像素坐标）。"
            override val parameters = obj(
                "page" to t("integer", "页码，从 1 开始；省略表示当前页"),
                "region" to JSONObject().put("type", "object").put("description", "可选局部区域（页面像素）")
                    .put("properties", JSONObject().put("x", t("number", "")).put("y", t("number", ""))
                        .put("width", t("number", "")).put("height", t("number", ""))),
            )
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                // No page given and several pages on screen (two-up / landscape): show them all,
                // the user may be writing on any of them.
                if (!args.has("page") && args.optJSONObject("region") == null) {
                    val e0 = ed()
                    val vis = onMain { e0.agentVisiblePages() }.take(3)
                    if (vis.size > 1) {
                        val blocks = ArrayList<Block>()
                        blocks.add(Block.Text("屏幕上同时显示着 ${vis.size} 页（第 ${vis.joinToString("、") { (it + 1).toString() }} 页），逐页给出："))
                        for (i in vis) {
                            val one = execute(JSONObject(args.toString()).put("page", i + 1), signal)
                            blocks.addAll(one.content)
                        }
                        return ToolResult(blocks)
                    }
                }
                val idx = pageIndex(args)
                val e = ed()
                val bmp = onMain {
                    val reg = args.optJSONObject("region")
                    val rect = reg?.let { Rect(it.optDouble("x", 0.0), it.optDouble("y", 0.0), it.optDouble("width", 400.0), it.optDouble("height", 400.0)) }
                    e.agentRenderPage(idx, 1600, rect, args.optBoolean("grid", false))
                } ?: return ToolResult.error("渲染失败")
                val img = savePng(attachDir, bmp, "page")
                val size = onMain { e.pageAt(idx)?.let { "${it.width.toInt()}x${it.height.toInt()}" } }
                val layout = onMain { describePage(e, idx) }
                val gridNote = if (args.optBoolean("grid", false)) "；图上的浅蓝网格线每 100 个页面单位一条，边上标着页面坐标，用来确定批改标记的位置" else ""
                return ToolResult(listOf(Block.Text("第 ${idx + 1} 页的画面（图片 ${bmp.width}x${bmp.height}px；页面坐标系 $size$gridNote）\n$layout\n（上面列出的 AI 对象是你之前画/写的，不是用户的手写；批改只针对手写笔画。）"), img))
            }
        })
        reg.register(object : Tool {
            override val name = "canvas_write_latex"
            override val description = "在笔记页面上写一段排版好的 LaTeX 公式（KaTeX 渲染，蓝色），作为一个图片对象放到页面上。用空行分隔可写多行公式。通常不要传坐标：系统自动放在已有内容下方的空白处，不会遮挡笔迹，并缩放到页宽以内。传了 x/y/width 也会被限制在页面内、避开已有内容。"
            override val parameters = obj(
                "latex" to t("string", "LaTeX 源码，不要带 $ 或 \\[ \\] 定界符"),
                "page" to t("integer", "页码，从 1 开始；省略表示当前页"),
                "x" to t("number", "可选：期望的左上角 x（页面像素）"),
                "y" to t("number", "可选：期望的左上角 y（页面像素）"),
                "width" to t("number", "可选：页面上的宽度（页面像素），不超过页宽减页边距"),
                "scale" to t("number", "缩放，默认 1（约等于正常手写大小）"),
                required = listOf("latex"),
            )
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val write = writeTarget(args, signal)
                val src = args.getString("latex")
                // Chinese sentences inside \text{} can't wrap in KaTeX and force the whole block to shrink:
                // route them through the wrapping text renderer so the size stays uniform.
                latexToNote(src)?.let { return ToolResult.text(writeNote(write, it, args, src)) }
                // Pure formulas go through the same text renderer too: one body size for everything the AI writes
                // (the old standalone 40px LaTeX blocks came out bigger than the notes around them).
                val md = src.split(Regex(if (src.contains("\\begin")) "\n\\s*\n" else "\n\\s*\n")).map { it.trim() }
                    .filter { it.isNotEmpty() }.joinToString("\n\n") { "$$$it$$" }
                return ToolResult.text(writeNote(write, md, args, src))
            }
        })
        reg.register(object : Tool {
            override val name = "canvas_write_text"
            override val description = "在页面上写一段文字（Markdown，公式用 \$...\$ / \$\$...\$\$），自动换行，字号固定统一。"
            override val parameters = obj(
                "text" to t("string", "Markdown 文本"),
                "page" to t("integer", "页码"), "x" to t("number", "x"), "y" to t("number", "y"),
                "width" to t("number", "栏宽"), "replace" to t("string", "替换的 id"),
                required = listOf("text"),
            )
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val write = writeTarget(args, signal)
                val md = args.optString("text")
                if (md.isBlank()) return ToolResult.error("text 不能为空")
                return ToolResult.text(writeNote(write, md, args, md))
            }
        })
        reg.register(object : Tool {
            override val name = "canvas_plot"
            override val description = "在页面上画坐标系图像或数轴（函数、点、线段、圆、区间）。"
            override val parameters = obj("functions" to t("array", "函数列表"), "x_range" to t("array", "x 范围"))
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val write = writeTarget(args, signal)
                val spec = JSONObject(args.toString())
                listOf("page", "width", "replace", "x", "y", "scale").forEach { spec.remove(it) }
                val pageW = onMain { resolve(write).width }
                val r = raster.render("plot", spec.toString(), 0)
                return ToolResult.text(place(write, "plot", spec.toString(), args, r, pageW * 0.5 * args.optDouble("scale", 1.0)))
            }
        })
        // declarative figures rendered by raster.html (plane geometry / solids)
        fun figureTool(toolName: String, kind: String, frac: Double) = reg.register(object : Tool {
            override val name = toolName
            override val description = toolName
            override val parameters = obj()
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val write = writeTarget(args, signal)
                val spec = JSONObject(args.toString())
                listOf("page", "width", "replace", "x", "y", "scale").forEach { spec.remove(it) }
                val pageW = onMain { resolve(write).width }
                val r = raster.render(kind, spec.toString(), 0)
                return ToolResult.text(place(write, kind, spec.toString(), args, r, pageW * frac * args.optDouble("scale", 1.0)))
            }
        })
        figureTool("canvas_geometry", "geometry", 0.42)
        figureTool("canvas_solid", "solid", 0.40)
        reg.register(object : Tool {
            override val name = "canvas_annotate"
            override val description = "canvas_annotate"
            override val parameters = obj()
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val write = writeTarget(args, signal)
                val spec = JSONObject(args.toString()); spec.remove("page")
                val r = raster.render("marks", spec.toString(), 0)
                val box = r.box ?: return ToolResult.error("批改标记渲染失败")
                val e = write.editor
                val idx = write.index
                val bytes = ByteArrayOutputStream().use { r.bitmap.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }
                // the bitmap is the marks' box plus the crop padding (6 device px each side, see Rasterizer.cropToContent)
                val s = (r.bitmap.width - 12).coerceAtLeast(1) / box[2]
                val rect = Rect(box[0] - 6 / s, box[1] - 6 / s, r.bitmap.width / s, r.bitmap.height / s)
                val id = newId()
                val msg = onMainWrite {
                    val page = resolve(write)
                    e.agentInsertImage(idx, bytes, rect) { item ->
                        registry.add(id, bytes, "annotate", spec.toString(), item)
                    }
                    showWriteResult(write, idx)
                    val off = rect.x < 0 || rect.y < 0 || rect.right > page.width || rect.bottom > page.height
                    "已在第 ${idx + 1} 页加上批改标记：id=$id，覆盖区域 (${rect.x.toInt()}, ${rect.y.toInt()}) ${rect.w.toInt()}x${rect.h.toInt()}。" +
                        (if (off) "⚠ 有标记超出页面范围，检查坐标是否用的是页面坐标。" else "") +
                        "标记直接叠在笔迹上，用户可以移动或撤销；canvas_remove 可删除。"
                }
                val sb = StringBuilder(msg); r.warnings.forEach { sb.append("\n⚠ ").append(it) }
                return ToolResult.text(sb.toString())
            }
        })
        reg.register(object : Tool {
            override val name = "canvas_draw_svg"
            override val description = "在笔记页面上画一张 SVG 图（函数图像、几何图形、示意图等），作为图片对象放到页面上。传完整的 <svg> 元素，建议带 viewBox。通常不要传坐标：系统自动放在已有内容下方的空白处、不遮挡笔迹；width 可选（页面像素），会被限制在页宽以内。"
            override val parameters = obj(
                "svg" to t("string", "完整 SVG 源码"),
                "page" to t("integer", "页码，从 1 开始；省略表示当前页"),
                "x" to t("number", "可选：期望的左上角 x（页面像素）"),
                "y" to t("number", "可选：期望的左上角 y（页面像素）"),
                "width" to t("number", "可选：页面上的宽度（页面像素），默认约为页宽的 45%"),
                required = listOf("svg"),
            )
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val write = writeTarget(args, signal)
                val src = args.getString("svg")
                val pageW = onMain { resolve(write).width }
                val r = raster.render("svg", src, 600)
                // ~45% of the page for a drawing that fills its own viewBox; wider when content spilled past it
                return ToolResult.text(place(write, "svg", src, args, r, pageW * 0.45 * r.contentFrac.coerceIn(0.6, 1.6)))
            }
        })
        reg.register(object : Tool {
            override val name = "canvas_remove"
            override val description = "删除你放到页面上的 AI 对象：传 id 删除一个，或 all=true 删除该页所有 AI 对象。不会动用户的手写笔迹和用户自己的对象。可撤销。"
            override val parameters = obj(
                "id" to t("string", "对象 id"),
                "ids" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "一次删除多个对象的 id"),
                "all" to t("boolean", "删除该页所有 AI 对象"),
                "page" to t("integer", "页码，从 1 开始；省略表示当前页"),
            )
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val write = writeTarget(args, signal)
                val e = write.editor
                val idx = write.index
                val multi = args.has("ids") && !args.has("page") && !args.optBoolean("all")
                if (multi) return onMainWrite {
                    resolve(write)
                    val want = HashSet<String>().apply { args.optJSONArray("ids")?.let { a -> for (k in 0 until a.length()) add(a.optString(k)) }; args.optString("id").takeIf { it.isNotBlank() }?.let { add(it) } }
                    val locations = (0 until e.pageCount).flatMap { pi ->
                        e.pageAt(pi)?.let { page ->
                            registry.match(page.items).filter { it.first.id in want }.map { pi to it }
                        }.orEmpty()
                    }.groupBy { it.second.first.id }
                    // A legacy hash match may name more than one page. Do not guess which to delete.
                    val picks = locations.values.mapNotNull { it.singleOrNull() }.filterNot { it.second.second.locked }
                    if (picks.isEmpty()) return@onMainWrite ToolResult.error("没有找到可唯一识别且未锁定的 AI 对象")
                    registry.remove(picks.map { it.second })
                    for ((pi, pagePicks) in picks.groupBy { it.first }) e.agentRemoveItems(pi, pagePicks.map { it.second.second })
                    ToolResult.text("删除了 ${picks.size} 个对象")
                }
                return onMainWrite {
                    val page = resolve(write)
                    val found = registry.match(page.items).filterNot { it.second.locked }
                    val want = HashSet<String>().apply { args.optString("id").takeIf { it.isNotBlank() }?.let { add(it) }; args.optJSONArray("ids")?.let { a -> for (k in 0 until a.length()) add(a.optString(k)) } }
                    val pick = if (args.optBoolean("all")) found else found.filter { it.first.id in want }
                    if (pick.isEmpty()) return@onMainWrite ToolResult.error("第 ${idx + 1} 页上没有找到要删除的 AI 对象")
                    registry.remove(pick)
                    e.agentRemoveItems(idx, pick.map { it.second })
                    ToolResult.text("删除了 ${pick.size} 个对象")
                }
            }
        })
        reg.register(object : Tool {
            override val name = "canvas_image"
            override val description = "处理笔记页面上的图片（用户插入的照片/截图、AI 图块）：list 列出该页图片；scan 扫描化（纸张/屏幕照片→透明底黑色墨迹，去阴影、去浅色格线，可选 keep_color 保留墨水颜色）；crop 裁剪（rect=[l,t,r,b]，0–1 比例）；auto_crop 自动识别纸张四边形并透视矫正；trim 裁掉空白；revert 恢复原图。只在用户要求时使用。可撤销。"
            override val parameters = obj(
                "action" to t("string", "list | scan | crop | auto_crop | trim | revert"),
                "index" to t("integer", "第几张图片（list 返回的序号，从 1 开始）；省略表示选中的图片，否则该页最后一张"),
                "page" to t("integer", "页码，从 1 开始；省略表示当前页"),
                "sensitivity" to t("number", "scan：灵敏度 -1…1，正值保留更淡的笔迹，默认 0"),
                "keep_color" to t("boolean", "scan：保留墨水原色（默认纯黑）"),
                "trim" to t("boolean", "scan：完成后裁掉空白（默认 true）"),
                "auto_page" to t("boolean", "scan：先自动识别纸张并透视矫正（默认 true，识别不到就整张处理）"),
                "rect" to JSONObject().put("type", "array").put("items", JSONObject().put("type", "number")).put("description", "crop：[l,t,r,b] 0–1 比例"),
                required = listOf("action"),
            )
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val write = writeTarget(args, signal)
                val e = write.editor
                val idx = write.index
                val action = args.optString("action")
                val (items, sel) = onMain {
                    resolve(write)
                    val list = e.agentImages(idx)
                    list to list.indexOfFirst { it === (e.controller.selectedItems().singleOrNull()?.item) }
                }
                if (action == "list") {
                    if (items.isEmpty()) return ToolResult.text("第 ${idx + 1} 页没有图片")
                    return ToolResult.text(items.mapIndexed { i, it ->
                        "${i + 1}. ${it.image.width}×${it.image.height}px 位置(${it.rect.left.toInt()},${it.rect.top.toInt()}) 尺寸${it.rect.w.toInt()}×${it.rect.h.toInt()}" +
                            (if (i == sel) " [选中]" else "") + (if (it.locked) " [锁定]" else "") + (if (onMain { e.agentHasOriginal(it) }) " [已编辑，可恢复原图]" else "")
                    }.joinToString("\n"))
                }
                val n = if (args.has("index")) args.getInt("index") - 1 else if (sel >= 0) sel else items.lastIndex
                val item = items.getOrNull(n) ?: return ToolResult.error("第 ${idx + 1} 页没有第 ${n + 1} 张图片（共 ${items.size} 张）")
                if (item.locked) return ToolResult.error("这张图片已锁定")
                val f = item.image.file
                if (action == "revert") return onMainWrite {
                    resolve(write)
                    val r = e.revertImage(idx, item) ?: return@onMainWrite ToolResult.error("没有找到这张图片的原图")
                    ToolResult.text("已恢复原图 ${r.image.width}×${r.image.height}px（可撤销）")
                }
                val t0 = System.currentTimeMillis()
                val edit = when (action) {
                    "scan" -> com.inkagent.image.ImagePipeline.scan(f, args.optDouble("sensitivity", 0.0).toFloat(), args.optBoolean("keep_color", false), args.optBoolean("trim", true), args.optBoolean("auto_page", true))
                    "trim" -> com.inkagent.image.ImagePipeline.trim(f) ?: return ToolResult.text("没有可裁掉的空白，未修改")
                    "auto_crop" -> com.inkagent.image.ImagePipeline.autoCrop(f) ?: return ToolResult.error("没有识别到清晰的纸张边界，未修改（可用 crop 指定 rect）")
                    "crop" -> {
                        val a = args.optJSONArray("rect") ?: return ToolResult.error("crop 需要 rect=[l,t,r,b]")
                        val b = DoubleArray(4) { a.optDouble(it, if (it < 2) 0.0 else 1.0).coerceIn(0.0, 1.0) }
                        if (b[2] - b[0] < 0.01 || b[3] - b[1] < 0.01) return ToolResult.error("rect 太小")
                        com.inkagent.image.ImagePipeline.crop(f, b)
                    }
                    else -> return ToolResult.error("未知 action：$action")
                }
                val ms = System.currentTimeMillis() - t0
                return onMainWrite {
                    resolve(write)
                    val r = e.replaceImageWithEdit(idx, item, edit) ?: return@onMainWrite ToolResult.error("替换图片失败")
                    ToolResult.text("已${when (edit.op) { "trim" -> "裁掉空白"; "crop" -> "裁剪"; "perspective" -> "透视矫正"; else -> "扫描化" }}：${item.image.width}×${item.image.height} → ${r.image.width}×${r.image.height}px，用时 ${ms}ms（可撤销）。${edit.detail}")
                }
            }
        })
        reg.register(object : Tool {
            override val name = "web_search"
            override val description = "联网搜索（Tavily），返回标题、链接和摘要。"
            override val parameters = obj(
                "query" to t("string", "搜索词"),
                "max_results" to t("integer", "结果数，默认 5"),
                required = listOf("query"),
            )
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val key = tavilyKey()
                if (key.isBlank()) return ToolResult.error("没有配置 Tavily API Key（设置里填写）")
                val body = JSONObject().put("query", args.getString("query")).put("max_results", args.optInt("max_results", 5))
                val conn = URL("https://api.tavily.com/search").openConnection() as HttpURLConnection
                conn.requestMethod = "POST"; conn.doOutput = true; conn.connectTimeout = 20_000; conn.readTimeout = 40_000
                conn.setRequestProperty("Content-Type", "application/json")
                conn.setRequestProperty("Authorization", "Bearer $key")
                conn.outputStream.use { it.write(body.toString().toByteArray()) }
                if (conn.responseCode !in 200..299) return ToolResult.error("Tavily HTTP ${conn.responseCode}: " +
                    (conn.errorStream?.bufferedReader()?.readText()?.take(300) ?: ""))
                val o = JSONObject(conn.inputStream.bufferedReader().readText())
                val a = o.optJSONArray("results") ?: JSONArray()
                val sb = StringBuilder()
                for (i in 0 until a.length()) {
                    val r = a.getJSONObject(i)
                    sb.append("${i + 1}. ${r.optString("title")}\n${r.optString("url")}\n${r.optString("content").take(500)}\n\n")
                }
                return ToolResult.text(sb.toString().ifEmpty { "没有结果" })
            }
        })
        reg.register(object : Tool {
            override val name = "web_fetch"
            override val description = "抓取一个公开网页并返回纯文本（截断到约 15000 字）。"
            override val parameters = obj("url" to t("string", "http(s) 链接"), required = listOf("url"))
            override fun execute(args: JSONObject, signal: CancelSignal): ToolResult {
                val url = args.getString("url")
                if (!url.startsWith("http://") && !url.startsWith("https://")) return ToolResult.error("只支持 http(s) 链接")
                val conn = URL(url).openConnection() as HttpURLConnection
                conn.connectTimeout = 20_000; conn.readTimeout = 30_000
                conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) InkAgent/0.4")
                if (conn.responseCode !in 200..299) return ToolResult.error("HTTP ${conn.responseCode}")
                val raw = conn.inputStream.bufferedReader().use { it.readText() }
                val text = if ((conn.contentType ?: "").contains("html")) htmlToText(raw) else raw
                return ToolResult.text(text.take(15_000))
            }
        })
    }

    private fun htmlToText(html: String): String = html
        .replace(Regex("(?is)<(script|style|noscript|svg)[^>]*>.*?</\\1>"), " ")
        .replace(Regex("(?i)<br\\s*/?>|</(p|div|li|h[1-6]|tr)>"), "\n")
        .replace(Regex("<[^>]+>"), " ")
        .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace(Regex("[ \\t]+"), " ")
        .replace(Regex("\\n\\s*\\n+"), "\n\n")
        .trim()
}
