package com.inkagent.image

import android.app.Activity
import android.view.ViewGroup
import android.widget.Toast
import java.io.File

/** Shows [ImageToolView] fullscreen over the activity for one note picture and reports the edit back. */
object NoteImageTool {
    private var open: ImageToolView? = null
    private var back: androidx.activity.OnBackPressedCallback? = null

    val isOpen: Boolean get() = open != null

    fun open(activity: Activity, file: File, mode: String, onApply: (ImageEdit) -> Unit): Boolean {
        if (open != null) return false
        val bmp = ImageOps.decode(file) ?: run { Toast.makeText(activity, "无法读取这张图片", Toast.LENGTH_SHORT).show(); return false }
        lateinit var v: ImageToolView
        v = ImageToolView(activity, bmp, mode, object : ImageToolView.Host {
            override fun onApply(edit: ImageEdit) { close(); onApply(edit) }
            override fun onClose() = close()
            override fun toast(s: String) { Toast.makeText(activity, s, Toast.LENGTH_SHORT).show() }
        })
        open = v
        (activity.window.decorView as ViewGroup).addView(v, ViewGroup.LayoutParams(-1, -1))
        (activity as? androidx.activity.ComponentActivity)?.let { ca ->
            val cb = object : androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() { open?.close() } }
            ca.onBackPressedDispatcher.addCallback(cb); back = cb
        }
        com.inkagent.AppLog.i("InkImage", "tool open mode=$mode ${bmp.width}x${bmp.height} file=${file.name}")
        return true
    }

    fun close() {
        val v = open ?: return
        open = null
        back?.remove(); back = null
        (v.parent as? ViewGroup)?.removeView(v)
    }
}
