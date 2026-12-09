package com.inkagent.image

import java.io.File

/** Non-interactive edits of a picture file (the menu's 裁掉空白, the agent's canvas_image tool). Run off the UI thread. */
object ImagePipeline {
    class Input(val px: IntArray, val w: Int, val h: Int)

    fun load(file: File): Input {
        val b = ImageOps.decode(file) ?: throw IllegalStateException("无法读取图片")
        return Input(ImageOps.pixels(b), b.width, b.height)
    }

    /** 裁掉空白: null when there is nothing to trim. */
    fun trim(file: File): ImageEdit? {
        val i = load(file)
        val tb = ImageGeom.trimBounds(i.px, i.w, i.h) ?: return null
        val c = ImageGeom.crop(i.px, i.w, i.h, tb[0], tb[1], tb[2], tb[3])
        return ImageEdit(ImageOps.encode(c.px, c.w, c.h), "trim", doubleArrayOf(tb[0].toDouble() / i.w, tb[1].toDouble() / i.h, tb[2].toDouble() / i.w, tb[3].toDouble() / i.h), c.w, c.h, i.w, i.h, "trim ${c.w}x${c.h}")
    }

    /** Upright crop to [box] = l, t, r, b in fractions of the picture. */
    fun crop(file: File, box: DoubleArray): ImageEdit {
        val i = load(file)
        val l = (box[0] * i.w).toInt(); val t = (box[1] * i.h).toInt(); val r = Math.ceil(box[2] * i.w).toInt(); val b = Math.ceil(box[3] * i.h).toInt()
        val c = ImageGeom.crop(i.px, i.w, i.h, l, t, r, b)
        return ImageEdit(ImageOps.encode(c.px, c.w, c.h), "crop", doubleArrayOf(l.toDouble() / i.w, t.toDouble() / i.h, (l + c.w).toDouble() / i.w, (t + c.h).toDouble() / i.h), c.w, c.h, i.w, i.h, "crop ${c.w}x${c.h}")
    }

    /** The detected page, perspective-corrected; null when no confident page outline was found. */
    fun autoCrop(file: File): ImageEdit? {
        val i = load(file)
        val q = detect(i) ?: return null
        val c = ImageGeom.warp(i.px, i.w, i.h, q.pts, ImageOps.WORK_CAP)
        val b = ImageGeom.bounds(q.pts)
        return ImageEdit(ImageOps.encode(c.px, c.w, c.h), "perspective", doubleArrayOf(b[0] / i.w, b[1] / i.h, b[2] / i.w, b[3] / i.h), c.w, c.h, i.w, i.h, "perspective ${c.w}x${c.h} $q")
    }

    private fun detect(i: Input): ImageGeom.Quad? {
        // detect on a ≤1400 px copy like the view does
        val s = minOf(1.0, 1400.0 / maxOf(i.w, i.h))
        if (s >= 1.0) return ImageGeom.detectQuad(i.px, i.w, i.h)?.takeIf { it.conf >= ImageToolView.AUTO_CONF }
        val b = android.graphics.Bitmap.createScaledBitmap(ImageOps.bitmap(i.px, i.w, i.h), maxOf(1, (i.w * s).toInt()), maxOf(1, (i.h * s).toInt()), true)
        val q = ImageGeom.detectQuad(ImageOps.pixels(b), b.width, b.height) ?: return null
        if (q.conf < ImageToolView.AUTO_CONF) return null
        val kx = i.w.toDouble() / b.width; val ky = i.h.toDouble() / b.height
        return ImageGeom.Quad(DoubleArray(8) { q.pts[it] * (if (it % 2 == 0) kx else ky) }, q.conf)
    }

    /** 扫描化 (optionally after cropping to the detected page) and 裁掉空白 afterwards. */
    fun scan(file: File, sensitivity: Float, keepColor: Boolean, trim: Boolean, autoPage: Boolean): ImageEdit {
        val i = load(file)
        var box = doubleArrayOf(0.0, 0.0, 1.0, 1.0)
        var img = ImageGeom.Image(i.px, i.w, i.h)
        var detail = ""
        if (autoPage) detect(i)?.let { q ->
            img = ImageGeom.warp(i.px, i.w, i.h, q.pts, ImageOps.WORK_CAP)
            val b = ImageGeom.bounds(q.pts); box = doubleArrayOf(b[0] / i.w, b[1] / i.h, b[2] / i.w, b[3] / i.h)
            detail = "page $q "
        }
        val r = ImageScan.scan(img.px, img.w, img.h, ImageScan.Params(sensitivity, keepColor))
        img = ImageGeom.Image(r.px, r.w, r.h)
        detail += "scan ${r.stats}"
        var op = "scan"
        if (trim) ImageGeom.trimBounds(img.px, img.w, img.h)?.let { tb ->
            val bw = box[2] - box[0]; val bh = box[3] - box[1]
            box = doubleArrayOf(box[0] + bw * tb[0] / img.w, box[1] + bh * tb[1] / img.h, box[0] + bw * tb[2] / img.w, box[1] + bh * tb[3] / img.h)
            img = ImageGeom.crop(img.px, img.w, img.h, tb[0], tb[1], tb[2], tb[3])
            detail += " trim ${img.w}x${img.h}"; op = "scan+trim"
        }
        return ImageEdit(ImageOps.encode(img.px, img.w, img.h), op, box, img.w, img.h, i.w, i.h, detail)
    }
}
