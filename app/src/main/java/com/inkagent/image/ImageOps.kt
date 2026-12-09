package com.inkagent.image

import android.graphics.Bitmap
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest

/** Android glue for [ImageScan] / [ImageGeom]: decode/encode and the edit result the note editor applies. */
object ImageOps {
    /** Longest side the editor works at; a bigger photo is processed downsampled (≈7.7 MP, well under 2 s). */
    const val WORK_CAP = 3200

    fun decode(file: File, cap: Int = WORK_CAP): Bitmap? =
        runCatching { com.xnotes.platform.ImageDecoder.decodeSampledFile(file.path, cap, cap) }.getOrNull()
            ?.let { if (it.config == Bitmap.Config.ARGB_8888) it else it.copy(Bitmap.Config.ARGB_8888, false) }

    fun pixels(b: Bitmap): IntArray = IntArray(b.width * b.height).also { b.getPixels(it, 0, b.width, 0, 0, b.width, b.height) }

    /** ARGB (not premultiplied) pixels → bitmap; Bitmap.createBitmap(int[]) takes unpremultiplied colours. */
    fun bitmap(px: IntArray, w: Int, h: Int): Bitmap = Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)

    fun png(b: Bitmap): ByteArray = ByteArrayOutputStream().use { b.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }

    /** Photos without transparency re-encode as high-quality JPEG would lose nothing visible, but PNG keeps it lossless and simple. */
    fun encode(px: IntArray, w: Int, h: Int): ByteArray = png(bitmap(px, w, h))

    /** Alpha statistics of an image: fraction of fully transparent pixels and the mean RGB darkness of opaque-ish ones. */
    fun alphaStats(px: IntArray): JSONObject {
        var tr = 0; var ink = 0; var dark = 0.0; var hasA = false
        for (c in px) {
            val a = c ushr 24
            if (a < 255) hasA = true
            if (a == 0) tr++
            if (a >= 128) { ink++; dark += 1.0 - (((c shr 16) and 255) + ((c shr 8) and 255) + (c and 255)) / 765.0 }
        }
        return JSONObject().put("hasAlpha", hasA).put("transparent", String.format(java.util.Locale.US, "%.4f", tr.toDouble() / px.size).toDouble())
            .put("ink", String.format(java.util.Locale.US, "%.4f", ink.toDouble() / px.size).toDouble()).put("inkDark", if (ink > 0) String.format(java.util.Locale.US, "%.3f", dark / ink).toDouble() else 0.0)
    }

    fun sha1(bytes: ByteArray): String = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
    fun sha1(f: File): String? = runCatching { sha1(f.readBytes()) }.getOrNull()
}

/**
 * What an image edit produced, in the terms the note editor needs to place it:
 * [box] = the bounding box of the kept region in fractions (l, t, r, b) of the image as it was; [outW]/[outH]
 * the new image's pixels and [baseW]/[baseH] the pixels the edit worked on (so the editor keeps page units per pixel).
 */
class ImageEdit(val png: ByteArray, val op: String, val box: DoubleArray, val outW: Int, val outH: Int, val baseW: Int, val baseH: Int, val detail: String = "")

/**
 * 「恢复原图」 across sessions: the original of every edited note image, keyed by the SHA-1 of the edited file
 * (note bundles copy image files verbatim, so the key survives save/reopen). Chains collapse to the first original:
 * editing an edited image keeps pointing at the photo it all started from, with the geometry to put it back —
 * [ratio] = original width ÷ edited width and [offX]/[offY] = (original centre − edited centre) ÷ edited width,
 * both in the image's own axes.
 */
class ImageOriginals(private val dir: File) {
    class Entry(val blob: File, val ratio: Double, val offX: Double, val offY: Double)
    private val index = File(dir, "index.json")

    @Synchronized private fun load(): JSONObject = runCatching { JSONObject(index.readText()) }.getOrElse { JSONObject() }
    @Synchronized private fun save(o: JSONObject) { dir.mkdirs(); index.writeText(o.toString()) }

    @Synchronized fun lookup(file: File): Entry? {
        val key = ImageOps.sha1(file) ?: return null
        val e = load().optJSONObject(key) ?: return null
        val blob = File(dir, e.optString("blob"))
        return if (blob.isFile) Entry(blob, e.optDouble("ratio", 1.0), e.optDouble("offX", 0.0), e.optDouble("offY", 0.0)) else null
    }

    /**
     * Record that [editedBytes] replaced [oldFile]; [wOld]/[wNew] are their widths and [dx]/[dy] the move of the
     * centre (new − old), all in page units along the image's own axes.
     */
    @Synchronized fun remember(editedBytes: ByteArray, oldFile: File, wOld: Double, wNew: Double, dx: Double, dy: Double) {
        val o = load()
        val prev = lookup(oldFile)
        val ratio: Double; val offX: Double; val offY: Double; val blobName: String
        if (prev != null) {
            // original relative to old, then old relative to new
            ratio = prev.ratio * wOld / wNew
            offX = (prev.offX * wOld - dx) / wNew; offY = (prev.offY * wOld - dy) / wNew
            blobName = prev.blob.name
        } else {
            val bytes = runCatching { oldFile.readBytes() }.getOrNull() ?: return
            blobName = "orig-" + ImageOps.sha1(bytes).take(20) + ".img"
            dir.mkdirs()
            val blob = File(dir, blobName)
            if (!blob.isFile) blob.writeBytes(bytes)
            ratio = wOld / wNew; offX = -dx / wNew; offY = -dy / wNew
        }
        o.put(ImageOps.sha1(editedBytes), JSONObject().put("blob", blobName).put("ratio", ratio).put("offX", offX).put("offY", offY).put("t", System.currentTimeMillis()))
        // keep the newest 400 entries; drop blobs nobody points at
        if (o.length() > 400) {
            val keys = o.keys().asSequence().toList().sortedBy { o.getJSONObject(it).optLong("t") }
            for (k in keys.take(o.length() - 400)) o.remove(k)
            val live = o.keys().asSequence().map { o.getJSONObject(it).optString("blob") }.toSet()
            dir.listFiles()?.filter { it.name.startsWith("orig-") && it.name !in live }?.forEach { it.delete() }
        }
        save(o)
    }
}
