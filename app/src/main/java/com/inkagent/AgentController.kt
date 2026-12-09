package com.inkagent

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.*
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.inkagent.agent.*
import com.inkagent.llm.*
import com.inkagent.ui.AgentPanel
import com.inkagent.ui.Rasterizer
import com.xnotes.ui.Editor
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Static hooks the xnotes editor calls into (selection → agent tray). */
object AgentBridge {
    @Volatile var controller: AgentController? = null
    /** v0.6.32: the activity the note editor's fullscreen image tool attaches to. */
    @Volatile var activity: java.lang.ref.WeakReference<Activity>? = null
    fun attachPng(bytes: ByteArray) { controller?.addAttachmentPng(bytes) }
}

/** The built-in library and its canvas actions, reachable from LibraryActivity. */
object LibraryBridge {
    @Volatile var library: com.inkagent.library.Library? = null
    @Volatile var tools: com.inkagent.library.LibraryTools? = null
    /** Put [text] in the agent composer (not sent). */
    @Volatile var compose: ((String) -> Unit)? = null
    /** Lay out a paper / problem on the open note (called after the library screen closes). */
    @Volatile var insert: ((String) -> Unit)? = null
    @Volatile private var user: com.inkagent.library.UserLibrary? = null
    /** The user's library (folders, tags, imports), shared by the library screen, home and the agent. */
    @Synchronized fun userLib(ctx: android.content.Context): com.inkagent.library.UserLibrary =
        user ?: com.inkagent.library.UserLibrary(ctx.applicationContext,
            library ?: com.inkagent.library.Library(ctx.applicationContext).also { library = it }).also { user = it }
}

/**
 * Owns the agent side of InkAgent: settings, global sessions, the agent loop and its tools, the
 * dsh-style panel WebView, the settings screen, and the debug hooks the emulator test drives.
 * The editor (xnotes) is reached through [editorRef]; the panel's placement is Compose's job (AgentShell).
 */
class AgentController(private val activity: Activity, private val editorRef: () -> Editor?) {
    val settings = Settings(activity)
    private val store = SessionStore(File(activity.filesDir, "sessions"))
    private val attachDir = File(activity.filesDir, "attachments")
    private val ui = Handler(Looper.getMainLooper())
    val raster = Rasterizer(activity) // before any other WebView: it enables whole-document drawing
    val panel: AgentPanel
    /** The in-app home of the panel WebView (AgentShell composes this); the overlay window borrows the WebView. */
    val panelSlot = FrameLayout(activity)
    /** True while the panel WebView lives in the cross-app overlay window (OverlayService). */
    var overlayActive = false
        private set
    private val tools = ToolRegistry()
    private val registry = AiRegistry(File(activity.filesDir, "ai_items.json"))
    lateinit var agent: Agent
        private set
    lateinit var subAgents: com.inkagent.agent.SubAgents
        private set
    private val attachments = ArrayList<Block.Image>()

    /** Compose-observed agent window state (see AgentShell): mode = ball | window | split. */
    var mode by mutableStateOf(settings.agentMode.takeIf { it in MODES } ?: "window")
        private set
    val collapsed: Boolean get() = mode == "ball"
    /** Floating window geometry in dp (-1 = not placed yet; AgentShell picks a default). */
    var winX by mutableFloatStateOf(settings.winX)
    var winY by mutableFloatStateOf(settings.winY)
    var winW by mutableFloatStateOf(settings.winW)
    var winH by mutableFloatStateOf(settings.winH)
    var ballRight by mutableStateOf(settings.ballRight)
    var ballY by mutableFloatStateOf(settings.ballY)
    var splitLand by mutableFloatStateOf(settings.splitLand)
    var splitPort by mutableFloatStateOf(settings.splitPort)
    /** Debug/test: last laid-out sizes (px) reported by AgentShell. */
    var notesSizePx = intArrayOf(0, 0)
    var panelRectPx = intArrayOf(0, 0, 0, 0)

    private class PendingConfirm(val latch: CountDownLatch) { @Volatile var ok = false }
    private val confirms = HashMap<String, PendingConfirm>()


    private var canvasTools: CanvasTools? = null

    /**
     * v0.6.30 (prompt cache): the system prompt is the same for every request of the app's lifetime — user prompt
     * + env from agent_tools.json, nothing that changes with UI state. Codex CLI keeps its instructions and tool list
     * fixed for the same reason: OpenAI-style prompt caches match the request from the first token, so one changed
     * character near the top makes the whole conversation re-bill as uncached. UI state (canvas access off,
     * floating-window mode) used to be appended here and flipped the prefix every time the user opened the floating
     * ball; it is now told to the model as a 【环境变化】 note appended to the conversation ([contextNote]).
     */
    private fun systemPrompt(): String {
        val user = settings.systemPrompt
        val env = canvasTools?.envPrompt() ?: "你运行在平板笔记应用 InkAgent 里，可以用工具查看和修改用户当前打开的笔记页面（view_page、list_pages、canvas_plot、canvas_write_latex、canvas_draw_svg、canvas_remove），以及管理模型服务商（manage_provider）。用户消息里的 @N 表示引用第 N 页。"
        return if (user.isBlank()) env else "$user\n\n$env"
    }

    /** Current UI state the model must know about: normal | canvas_off | overlay. */
    private fun envState(): String = if (!settings.canvasAccess) "canvas_off" else if (overlayActive) "overlay" else "normal"

    private fun gateText(state: String): String = when (state) {
        "canvas_off" -> "【画布权限已关闭】用户关闭了你查看和写入笔记页面的权限：你看不到用户的笔记，也不能在页面上写字画图（页面工具会被拒绝）。所有内容直接在对话里用 Markdown/LaTeX 回答；需要看用户的东西时，请用户用框选截屏或相册把图片发给你。"
        "overlay" -> "【悬浮窗模式】用户此刻在其他应用里通过悬浮窗和你对话，屏幕上看到的是那个应用，不是笔记。笔记页面工具操作的是 InkAgent 里的笔记，用户现在看不到；除非用户明确要求写到笔记里，否则直接在对话里回答，问题内容以用户发来的截图为准。"
        else -> ""
    }

    /** Sub-agents run one short task: they get the state inside their own (short-lived) system prompt. */
    private fun subAgentSystemPrompt(): String = gateText(envState()).let { g -> if (g.isEmpty()) systemPrompt() else systemPrompt() + "\n\n" + g }

    /**
     * Called by the agent before a new user message is logged: when the UI state differs from the last state the
     * model was told about in this session (default: normal), returns a context/note event body. The note is
     * appended to the history (never edits earlier messages or the system prompt), so the cached prefix survives.
     */
    private fun contextNote(s: com.inkagent.agent.Session): JSONObject? {
        val now = envState()
        val last = s.events.lastOrNull { it.type == "context/note" }?.data?.optString("state")?.ifEmpty { null } ?: "normal"
        if (now == last) return null
        val text = when (now) {
            "normal" -> if (last == "overlay") "【环境变化】用户回到了 InkAgent 笔记界面，悬浮窗模式结束；页面工具照常可用。"
                else "【环境变化】用户重新打开了画布权限，你可以照常查看和写入笔记页面。"
            else -> "【环境变化】" + gateText(now)
        }
        return JSONObject().put("state", now).put("text", text)
    }
    fun isCanvasTool(name: String) = name.startsWith("canvas_") || name == "view_page" || name == "list_pages"
    fun setCanvasAccess(on: Boolean) { settings.canvasAccess = on; panel.setCanvasAccess(on) }

    // ---------------- panel placement (read by AgentShell) ----------------
    fun changeMode(m: String) {
        if (m !in MODES || m == mode) return
        mode = m; settings.agentMode = m
        panel.setWindowMode(m)
    }
    /** Minimise to the ball, or reopen as the floating window. */
    fun updateCollapsed(b: Boolean) = changeMode(if (b) "ball" else if (mode == "ball") "window" else mode)
    fun commitWindow() { settings.winX = winX; settings.winY = winY; settings.winW = winW; settings.winH = winH }
    fun commitBall() { settings.ballRight = ballRight; settings.ballY = ballY }
    fun commitSplit() { settings.splitLand = splitLand; settings.splitPort = splitPort }

    // ---------------- live resize without re-flowing the transcript ----------------
    // Resizing the panel host every frame made the WebView re-flow the whole transcript (markdown + KaTeX) per frame.
    // While a resize gesture runs, the WebView is pinned at a fixed pixel size (the host clips / pads it); when the hand
    // pauses for a moment it catches up once at the current size, and the gesture end lays it out for good.
    private val freezeHandler = Handler(Looper.getMainLooper())
    private var panelFrozen = false
    private val catchUp = Runnable { setPanelFrozen(false) }
    private fun setPanelFrozen(on: Boolean) {
        val v = panel.view
        if (on == panelFrozen) return
        if (on) {
            if (v.width <= 0 || v.height <= 0 || v.parent == null) return
            v.layoutParams = android.widget.FrameLayout.LayoutParams(v.width, v.height)
        } else v.layoutParams = android.widget.FrameLayout.LayoutParams(-1, -1)
        panelFrozen = on
    }
    /** Call on every move of a resize gesture. */
    fun panelResizeMove() { setPanelFrozen(true); freezeHandler.removeCallbacks(catchUp); freezeHandler.postDelayed(catchUp, 260) }
    /** Call when a resize gesture ends (or is cancelled). */
    fun panelResizeEnd() { freezeHandler.removeCallbacks(catchUp); setPanelFrozen(false) }

    // ---------------- cross-app overlay (OverlayService) ----------------
    /** Move the one panel WebView (same page, same session) into the overlay window. */
    fun attachPanelToOverlay(parent: ViewGroup) {
        val v = panel.view
        (v.parent as? ViewGroup)?.removeView(v)
        parent.addView(v, ViewGroup.LayoutParams(-1, -1))
        overlayActive = true
        panel.setWindowMode("overlay")
    }

    /** Give the panel WebView back to the app (its slot in AgentShell). */
    fun returnPanelFromOverlay() {
        if (!overlayActive) return
        val v = panel.view
        (v.parent as? ViewGroup)?.removeView(v)
        panelSlot.addView(v, ViewGroup.LayoutParams(-1, -1))
        overlayActive = false
        panel.setWindowMode(mode)
    }

    /** Settings toggle 「在其他应用上显示悬浮球」. Returns "ok", or "need_permission" when the system screen was opened. */
    fun setOverlayEnabled(on: Boolean): String {
        settings.overlayEnabled = on
        if (!on) { com.inkagent.overlay.OverlayService.stop(activity); return "ok" }
        if (android.os.Build.VERSION.SDK_INT >= 33 &&
            activity.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED)
            activity.requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 7301)
        if (!com.inkagent.overlay.OverlayService.canDraw(activity)) {
            runCatching {
                activity.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:" + activity.packageName)))
            }
            return "need_permission"
        }
        com.inkagent.overlay.OverlayService.start(activity)
        return "ok"
    }

    /** MainActivity.onResume: (re)start the overlay service when enabled and permitted (e.g. back from the permission screen). */
    fun onActivityResumed() {
        if (settings.overlayEnabled && com.inkagent.overlay.OverlayService.canDraw(activity)) com.inkagent.overlay.OverlayService.start(activity)
        settingsWeb?.evaluateJavascript("(function(){try{var n=JSON.parse(Settings.getState());if(S){S.overlayEnabled=n.overlayEnabled;S.overlayPermission=n.overlayPermission;syncOverlay();}}catch(e){}})()", null)
    }

    private fun openAppThen(action: (() -> Unit)?) {
        com.inkagent.overlay.OverlayService.instance?.openApp()
        if (action != null) ui.postDelayed({ action() }, 800)
    }

    // ---------------- agent events → UI ----------------
    private val listener = object : AgentListener {
        override fun onStatus(running: Boolean) { ui.post { panel.setRunning(running); updateHeader(); pushStats() } }
        override fun onChunk(chunk: Chunk) { ui.post { panel.chunk(chunk) } }
        override fun onRetry(attempt: Int, max: Int, message: String) {
            ui.post { panel.notice("网络中断（${message.take(60)}），自动重试 $attempt/$max…"); panel.restartStep() }
        }
        override fun onEvent(ev: SessionEvent) {
            ui.post {
                panel.event(ev, true)
                if (ev.type == "user/message") updateHeader()
                if (ev.type == "assistant/message" || ev.type == "turn/end") pushStats()
            }
        }
    }

    /** Footer numbers like dsh: this turn, the whole session, context use, ¥. */
    fun pushStats() {
        val s = agent.session
        val all = s.stats()
        val lastTurn = s.events.indexOfLast { it.type == "turn/start" }
        val turn = if (lastTurn >= 0) s.stats(lastTurn) else null
        fun u(st: Session.Stats) = JSONObject().put("input", st.usage.input).put("output", st.usage.output)
            .put("cacheHit", st.usage.cacheHit).put("cost", if (st.calls > 0 && (st.cost > 0 || st.costKnown)) st.cost else JSONObject.NULL).put("known", st.costKnown)
        val o = JSONObject().put("calls", all.calls).put("session", u(all)).put("context", all.lastInput)
            .put("window", settings.contextWindow(settings.model))
        if (turn != null && turn.calls > 0) o.put("turn", u(turn))
        o.put("turns", all.turns).put("steps", turn?.calls ?: 0)
        // output speed of the latest turn: output tokens ÷ (last assistant message − turn start)
        if (turn != null && turn.calls > 0 && lastTurn >= 0) {
            val t0 = s.events[lastTurn].time
            val t1 = s.events.lastOrNull { it.type == "assistant/message" }?.time ?: t0
            if (t1 > t0) o.put("tps", turn.usage.output * 1000.0 / (t1 - t0))
        }
        panel.setStats(o.toString())
    }

    private val host = object : AgentPanel.Host {
        override fun onSend(text: String) = send(text)
        override fun onRemoveAttachment(index: Int) { if (index in attachments.indices) { attachments.removeAt(index); renderTray() } }
        override fun onEditAttachment(index: Int) = openImageEditor(index)
        override fun onOpenModel() { if (overlayActive) openAppThen { modelDialog() } else modelDialog() }
        override fun onOpenSessions() { panel.refreshSessions() }
        override fun onNewSession() = switchTo(store.create())
        override fun onOpenSettings() { if (overlayActive) openAppThen { openSettings() } else openSettings() }
        override fun onStop() { agent.cancel(); subAgents.cancelAll() }
        override fun onStopSub(id: String) = subAgents.cancel(id)
        override fun currentPage() = (editorRef()?.agentCurrentPage() ?: 0) + 1
        override fun onCollapse() {
            if (overlayActive) com.inkagent.overlay.OverlayService.instance?.collapseWindow() else updateCollapsed(true)
        }
        override fun onToggleMode() {
            if (overlayActive) openAppThen(null) else changeMode(if (mode == "split") "window" else "split")
        }
        override fun onOpenLibrary() { if (overlayActive) openAppThen { openLibrary() } else openLibrary() }
        override fun onPickImage() { activity.startActivity(android.content.Intent(activity, com.inkagent.ui.PickImageActivity::class.java).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        override fun onPickImageFile() { activity.startActivity(android.content.Intent(activity, com.inkagent.ui.PickImageActivity::class.java).putExtra(com.inkagent.ui.PickImageActivity.EXTRA_FILES, true).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        override fun onTakePhoto() { activity.startActivity(android.content.Intent(activity, com.inkagent.ui.PickImageActivity::class.java).putExtra(com.inkagent.ui.PickImageActivity.EXTRA_CAMERA, true).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
        override fun onCapture() {
            if (overlayActive) com.inkagent.overlay.OverlayService.instance?.startCapture() ?: toast("请先在设置里开启「在其他应用上显示悬浮球」")
            else captureInApp()
        }
        override fun canvasAccess(): Boolean = settings.canvasAccess
        override fun onSetCanvasAccess(on: Boolean) = setCanvasAccess(on)
        override fun onExportSession(id: String) = exportSession(id.ifEmpty { agent.session.id })
        override fun onInputFocus(focused: Boolean) { com.inkagent.overlay.OverlayService.instance?.onInputFocus(focused) }
        override fun listSessions(): String {
            val a = JSONArray()
            // may run off the main thread, and before the agent exists on a cold start
            val cur = if (this@AgentController::agent.isInitialized) agent.session.id else (settings.sessionId ?: "")
            store.infos().filter { it.hasContent || it.id == cur }.forEach {
                a.put(JSONObject().put("id", it.id).put("title", it.title).put("time", it.lastTime).put("pinned", it.pinned))
            }
            return JSONObject().put("current", cur).put("list", a).toString()
        }
        override fun onOpenSession(id: String) { if (id != agent.session.id) switchTo(store.open(id)) }
        override fun onPinSession(id: String, pinned: Boolean) {
            (if (id == agent.session.id) agent.session else store.open(id)).setPinned(pinned); panel.refreshSessions()
        }
        override fun onRenameSession(id: String, title: String) {
            (if (id == agent.session.id) agent.session else store.open(id)).rename(title); panel.refreshSessions(); updateHeader()
        }
        override fun onDeleteSession(id: String) {
            if (id == agent.session.id && agent.running) { toast("先停止当前回答"); return }
            store.delete(id)
            if (id == agent.session.id) switchTo(store.create())
            panel.refreshSessions()
        }
        override fun onConfirmResult(id: String, ok: Boolean) {
            val p = synchronized(confirms) { confirms.remove(id) } ?: return
            p.ok = ok; p.latch.countDown(); panel.resolveConfirm(id, ok)
        }
    }

    /** Called on the agent thread by provider tools: show a confirm card and wait for the user's answer. */
    private fun confirmBlocking(title: String, lines: List<Pair<String, String>>): Boolean {
        val id = "c" + System.nanoTime().toString(36)
        val p = PendingConfirm(CountDownLatch(1))
        synchronized(confirms) { confirms[id] = p }
        ui.post { if (collapsed && !overlayActive) updateCollapsed(false); panel.showConfirm(id, title, lines) }
        val answered = p.latch.await(10, TimeUnit.MINUTES)
        if (!answered) { synchronized(confirms) { confirms.remove(id) }; ui.post { panel.resolveConfirm(id, false) } }
        return answered && p.ok
    }

    // ---------------- in-app 框选截屏 (no MediaProjection: copy our own window) ----------------
    private var inAppSelector: com.inkagent.overlay.CaptureSelectView? = null
    private fun captureInApp() {
        if (inAppSelector != null) return
        val win = activity.window ?: return
        val decor = win.decorView as? ViewGroup ?: return
        val w = decor.width; val h = decor.height
        if (w <= 0 || h <= 0) return
        // a floating agent window would cover the note: hide it for the shot (split mode keeps its pane)
        val hide = mode == "window"
        if (hide) panelSlot.visibility = View.INVISIBLE
        ui.postDelayed({
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            fun restore() { if (hide) panelSlot.visibility = View.VISIBLE }
            val onShot: (Boolean) -> Unit = { ok ->
                restore()
                if (!ok) { bmp.recycle(); toast("截屏失败") }
                else {
                    val v = com.inkagent.overlay.CaptureSelectView(activity, bmp) { crop ->
                        inAppSelector?.let { (it.parent as? ViewGroup)?.removeView(it) }
                        inAppSelector = null
                        if (crop != null) {
                            val bos = java.io.ByteArrayOutputStream()
                            crop.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, bos); crop.recycle()
                            addAttachmentPng(bos.toByteArray())
                            if (collapsed) updateCollapsed(false)
                        }
                        bmp.recycle()
                    }
                    v.isFocusableInTouchMode = true
                    v.setOnKeyListener { _, code, ev -> if (code == android.view.KeyEvent.KEYCODE_BACK && ev.action == android.view.KeyEvent.ACTION_UP) { v.finish(false); true } else code == android.view.KeyEvent.KEYCODE_BACK }
                    inAppSelector = v
                    decor.addView(v, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
                    v.elevation = 1000f
                    v.requestFocus()
                }
            }
            try {
                android.view.PixelCopy.request(win, bmp, { r -> onShot(r == android.view.PixelCopy.SUCCESS) }, ui)
            } catch (e: Exception) {
                com.inkagent.AppLog.w("InkAgent", "PixelCopy failed, falling back to draw", e)
                runCatching { decor.draw(android.graphics.Canvas(bmp)) }.fold({ onShot(true) }, { onShot(false) })
            }
        }, 120)
    }

    // ---------------- 导出会话日志 ----------------
    /** Zip of one session (jsonl + the images it references) + app logcat + device/app info; no API keys. */
    private fun exportSession(id: String) {
        val s = if (id == agent.session.id) agent.session else store.open(id)
        toast("正在打包日志…")
        Thread {
            try {
                val dir = File(activity.cacheDir, "export").apply { mkdirs(); listFiles()?.forEach { it.delete() } }
                val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmss", java.util.Locale.US).format(java.util.Date())
                val zipF = File(dir, "inkagent-log-$stamp.zip")
                val sessFile = File(File(activity.filesDir, "sessions"), "$id.jsonl")
                val text = if (sessFile.exists()) sessFile.readText() else ""
                java.util.zip.ZipOutputStream(zipF.outputStream().buffered()).use { z ->
                    fun put(name: String, bytes: ByteArray) { z.putNextEntry(java.util.zip.ZipEntry(name)); z.write(bytes); z.closeEntry() }
                    put("session.jsonl", text.toByteArray())
                    // images referenced by path in the log
                    Regex("[\\w./-]*?/(?:attachments|files)/[\\w./-]+?\\.(?:png|jpg|jpeg|webp)").findAll(text.replace("\\/", "/")).map { it.value }.distinct().forEach { path ->
                        val f = File(path).takeIf { it.isFile } ?: File(attachDir, File(path).name).takeIf { it.isFile } ?: return@forEach
                        if (f.length() < 8_000_000) put("images/" + f.name, f.readBytes())
                    }
                    val pi = activity.packageManager.getPackageInfo(activity.packageName, 0)
                    val info = JSONObject()
                        .put("app", pi.versionName).put("versionCode", if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong())
                        .put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).put("android", android.os.Build.VERSION.RELEASE).put("sdk", android.os.Build.VERSION.SDK_INT)
                        .put("display", activity.resources.displayMetrics.let { "${it.widthPixels}x${it.heightPixels} density=${it.density}" })
                        .put("mode", mode).put("overlay", overlayActive).put("session", id).put("title", s.title)
                        .put("exportedAt", stamp)
                    put("info.json", info.toString(2).toByteArray())
                    val log = runCatching {
                        val p = ProcessBuilder("logcat", "-d", "-v", "time", "-t", "6000").redirectErrorStream(true).start()
                        p.inputStream.readBytes().also { p.waitFor() }
                    }.getOrElse { ("logcat failed: " + it).toByteArray() }
                    put("logcat.txt", redact(String(log)).toByteArray())
                    put("applog.txt", redact(String(AppLog.bytes())).toByteArray())
                    runCatching {
                        java.io.File(activity.getExternalFilesDir(null), "raster").listFiles()?.sortedByDescending { it.lastModified() }?.take(16)
                            ?.forEach { f -> if (f.length() < 3_000_000) put("raster/" + f.name, f.readBytes()) }
                    }
                    val crash = File(activity.filesDir, "crash.txt"); if (crash.isFile) put("crash.txt", crash.readBytes())
                }
                saveToDownloads(zipF)
                val uri = androidx.core.content.FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", zipF)
                ui.post {
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).setType("application/zip")
                        .putExtra(android.content.Intent.EXTRA_STREAM, uri).putExtra(android.content.Intent.EXTRA_SUBJECT, zipF.name)
                        .addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    runCatching { activity.startActivity(android.content.Intent.createChooser(send, "导出会话日志").addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
            } catch (e: Exception) {
                com.inkagent.AppLog.w("InkAgent", "export failed", e); ui.post { toast("导出失败：${e.message}") }
            }
        }.start()
    }

    /** App/device/layout state for app_debug (no keys). */
    private fun debugInfo(): JSONObject {
        val pi = activity.packageManager.getPackageInfo(activity.packageName, 0)
        val o = JSONObject().put("app", pi.versionName)
            .put("device", android.os.Build.MANUFACTURER + " " + android.os.Build.MODEL).put("android", android.os.Build.VERSION.RELEASE)
            .put("display", activity.resources.displayMetrics.let { "${it.widthPixels}x${it.heightPixels} density=${it.density}" })
            .put("orientation", if (activity.resources.configuration.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE) "landscape" else "portrait")
            .put("panelMode", mode).put("panelCollapsed", collapsed).put("overlay", overlayActive)
            .put("provider", settings.provider()?.name ?: "").put("model", settings.model).put("hasKey", !settings.provider()?.apiKey.isNullOrBlank())
            .put("attachmentsInTray", attachments.size).put("agentRunning", agent.running)
        runCatching { editorRef()?.let { o.put("editor", it.agentDebugState()) } }
        return o
    }

    /** Strip anything key-shaped from text leaving the device. */
    private fun redact(t: String) = t
        .replace(Regex("(?i)(bearer\\s+)[A-Za-z0-9._\\-]{12,}"), "$1***")
        .replace(Regex("\\b(sk|tvly|ak|key)[-_][A-Za-z0-9_\\-]{12,}"), "$1-***")

    /** Also keep a copy in 下载/InkAgent so it survives even if the share sheet is dismissed. */
    private fun saveToDownloads(f: File) {
        if (android.os.Build.VERSION.SDK_INT < 29) return
        runCatching {
            val cv = android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, f.name)
                put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, android.os.Environment.DIRECTORY_DOWNLOADS + "/InkAgent")
            }
            val r = activity.contentResolver
            val u = r.insert(android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return
            r.openOutputStream(u)?.use { o -> f.inputStream().use { it.copyTo(o) } }
            ui.post { toast("已保存到 下载/InkAgent/${f.name}") }
        }.onFailure { com.inkagent.AppLog.w("InkAgent", "downloads copy failed", it) }
    }

    // ---------------- sending ----------------
    private fun send(raw: String): Boolean {
        val text = raw.trim()
        // /compact [要求]: summarise the context instead of sending a message
        Regex("^/compact(?:\\s+([\\s\\S]*))?$").matchEntire(text)?.let { m ->
            if (!agent.compact(m.groupValues.getOrElse(1) { "" }.trim())) { toast("正在回答中，结束后再压缩"); return false }
            return true
        }
        val content = ArrayList<Block>()
        content.addAll(attachments)
        val ed = editorRef()
        if (ed != null && ed.noteOpen) Regex("@(\\d+)").findAll(text).map { it.groupValues[1].toInt() }.distinct().forEach { n ->
            val bmp = ed.agentRenderPage(n - 1, 1600) ?: return@forEach
            content.add(Block.Text("[第${n}页]"))
            content.add(savePng(attachDir, bmp, "ref"))
        }
        if (text.isNotEmpty()) content.add(Block.Text(text))
        if (content.isEmpty()) return false
        attachments.clear(); renderTray()
        val msg = UserInput(content)
        if (agent.running) agent.steer(msg) else agent.followup(msg)
        return true
    }

    fun addAttachmentPng(bytes: ByteArray) {
        ui.post {
            attachments.add(savePngBytes(attachDir, bytes, "sel"))
            renderTray()
            if (collapsed && !overlayActive) updateCollapsed(false)
        }
    }

    private fun renderTray() { panel.setAttachments(attachments.map { it.path }) }

    // ---------------- attachment image editor (QQ-style) ----------------
    private var editorView: com.inkagent.ui.ImageEditorView? = null
    private var editorInOverlay = false
    private var editorBack: androidx.activity.OnBackPressedCallback? = null
    var lastClipUri = ""; private set
    var lastSavedUri = ""; private set

    /** Single tap on a tray thumbnail: open that image fullscreen in the editor (in the app, or over other apps). */
    fun openImageEditor(index: Int) {
        if (editorView != null) return
        val target = attachments.getOrNull(index) ?: return
        val bmp = runCatching { android.graphics.BitmapFactory.decodeFile(target.path) }.getOrNull()
        if (bmp == null) { toast("无法打开这张图片"); return }
        val inOverlay = overlayActive && com.inkagent.overlay.OverlayService.instance != null
        val ctx: android.content.Context = if (inOverlay) com.inkagent.overlay.OverlayService.instance!!.uiContext() else activity
        lateinit var ev: com.inkagent.ui.ImageEditorView
        ev = com.inkagent.ui.ImageEditorView(ctx, bmp, object : com.inkagent.ui.ImageEditorView.Host {
            override fun onReplace(png: ByteArray) {
                val img = savePngBytes(attachDir, png, "edit")
                val i = attachments.indexOf(target)
                if (i >= 0) attachments[i] = img else attachments.add(img)
                renderTray(); closeImageEditor(); toast("已替换原附件")
            }
            override fun onAddNew(png: ByteArray) {
                attachments.add(savePngBytes(attachDir, png, "edit"))
                renderTray(); closeImageEditor(); toast("已添加为新附件")
            }
            override fun onCopy(png: ByteArray): String = copyImageToClipboard(png)
            override fun onSaveToGallery(png: ByteArray): String = saveImageToGallery(png)
            override fun onClose() = closeImageEditor()
            override fun toast(s: String) = this@AgentController.toast(s)
        })
        editorView = ev; editorInOverlay = inOverlay
        if (inOverlay) {
            com.inkagent.overlay.OverlayService.instance!!.showEditor(ev)
        } else {
            val decor = activity.window.decorView as ViewGroup
            decor.addView(ev, ViewGroup.LayoutParams(-1, -1))
            (activity as? androidx.activity.ComponentActivity)?.let { ca ->
                val cb = object : androidx.activity.OnBackPressedCallback(true) { override fun handleOnBackPressed() { editorView?.handleBack() } }
                ca.onBackPressedDispatcher.addCallback(cb); editorBack = cb
            }
        }
    }

    fun closeImageEditor() {
        val ev = editorView ?: return
        editorView = null
        editorBack?.remove(); editorBack = null
        if (editorInOverlay) com.inkagent.overlay.OverlayService.instance?.removeEditor(ev)
        (ev.parent as? ViewGroup)?.removeView(ev)
    }

    private fun copyImageToClipboard(png: ByteArray): String {
        val dir = File(activity.cacheDir, "clipboard").apply { mkdirs() }
        dir.listFiles()?.filter { it.name.startsWith("edit-") }?.forEach { it.delete() }
        val f = File(dir, "edit-${System.currentTimeMillis()}.png").apply { writeBytes(png) }
        val uri = androidx.core.content.FileProvider.getUriForFile(activity, activity.packageName + ".fileprovider", f)
        val cm = activity.getSystemService(android.content.ClipboardManager::class.java)
        cm.setPrimaryClip(android.content.ClipData.newUri(activity.contentResolver, "InkAgent 图片", uri))
        lastClipUri = uri.toString()
        return "已复制到剪贴板"
    }

    private fun saveImageToGallery(png: ByteArray): String {
        val name = "InkAgent_" + java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US).format(java.util.Date()) + ".png"
        val cr = activity.contentResolver
        if (android.os.Build.VERSION.SDK_INT >= 29) {
            val cv = android.content.ContentValues().apply {
                put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name)
                put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, "Pictures/InkAgent")
                put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
            }
            val uri = cr.insert(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return "保存失败"
            cr.openOutputStream(uri)?.use { it.write(png) } ?: return "保存失败"
            cv.clear(); cv.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
            cr.update(uri, cv, null, null)
            lastSavedUri = uri.toString()
        } else {
            if (activity.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                if (!overlayActive) activity.requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 7302)
                return "需要存储权限，授权后再点一次「保存到相册」"
            }
            @Suppress("DEPRECATION")
            val dir = File(android.os.Environment.getExternalStoragePublicDirectory(android.os.Environment.DIRECTORY_PICTURES), "InkAgent").apply { mkdirs() }
            val f = File(dir, name).apply { writeBytes(png) }
            android.media.MediaScannerConnection.scanFile(activity, arrayOf(f.path), arrayOf("image/png"), null)
            lastSavedUri = f.path
        }
        return "已保存到相册（Pictures/InkAgent）"
    }

    /** Debug (TEST_INPUT add_test_attachment): a small synthetic image in the tray. */
    fun addTestAttachment() {
        val b = android.graphics.Bitmap.createBitmap(640, 400, android.graphics.Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(b); c.drawColor(Color.WHITE)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF333333.toInt(); textSize = 48f }
        c.drawText("x² − 4 = 0", 60f, 140f, p)
        p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = 4f; c.drawLine(60f, 200f, 560f, 200f, p)
        attachments.add(savePng(attachDir, b, "test")); b.recycle(); renderTray()
    }

    // ---------------- sessions ----------------
    private fun updateHeader() {
        panel.setTitle(agent.session.title)
        panel.setModel(settings.label())
    }

    /** Home screen: recent conversations, without loading their histories. */
    fun recentSessions(n: Int): List<com.inkagent.agent.SessionStore.Info> = store.infos().filter { it.hasContent }.take(n)

    /** Home screen: open a conversation in the panel. */
    fun openSessionFromHome(id: String) {
        if (id != agent.session.id) switchTo(store.open(id))
        if (collapsed) updateCollapsed(false)
    }

    /** Home screen: is the agent answering right now (suggestions wait for idle). */
    fun agentBusy(): Boolean = agent.running

    /** Home screen: start a new conversation with [text] already sent. */
    fun askFromHome(text: String) {
        ui.post {
            if (agent.running) { toast("先停止当前回答"); return@post }
            switchTo(store.create())
            if (collapsed) updateCollapsed(false)
            send(text)
        }
    }

    /** Home suggestions: a compact picture of recent study activity (conversations, notes, library). */
    fun suggestionContext(): String {
        val sb = StringBuilder()
        val fmt = java.text.SimpleDateFormat("M月d日 HH:mm", java.util.Locale.CHINA)
        store.infos().filter { it.hasContent }.take(4).forEachIndexed { i, info ->
            val t = runCatching { store.open(info.id).transcriptForCompact(300) }.getOrDefault("")
            sb.append("【对话${i + 1}】${info.title}（${fmt.format(java.util.Date(info.lastTime))}）\n")
            sb.append(if (t.length > 1400) "…" + t.takeLast(1400) else t).append("\n\n")
        }
        runCatching {
            val ed = editorRef()
            val root = ed?.browseRoot
            if (ed != null && root != null) {
                val rec = ed.recentEntries(root).take(6)
                if (rec.isNotEmpty()) sb.append("【最近打开的笔记】").append(rec.joinToString("；") { it.entry.name.removeSuffix(".xnote") + "（" + fmt.format(java.util.Date(it.opened)) + "）" }).append("\n")
            }
        }
        runCatching {
            val lib = LibraryBridge.userLib(activity)
            lib.ensure()
            val news = synchronized(lib) { lib.items.values.filter { it.added > 0 }.sortedByDescending { it.added }.take(6).map { it.title + (if (it.tags.isNotEmpty()) " #" + it.tags.joinToString(" #") else "") } }
            if (news.isNotEmpty()) sb.append("【最近加入资料库】").append(news.joinToString("；")).append("\n")
        }
        return sb.toString().trim()
    }

    /** Home screen: a fresh conversation in the panel. */
    fun newSessionFromHome() { host.onNewSession(); if (collapsed) updateCollapsed(false) }

    private fun switchTo(s: Session) {
        if (agent.running) { toast("先停止当前回答"); return }
        agent.session = s; settings.sessionId = s.id
        panel.replay(s); updateHeader(); pushStats()
    }

    // ---------------- model selection (dsh ui-model-selection) ----------------
    private fun dp(v: Int) = (v * activity.resources.displayMetrics.density).toInt()

    private fun modelDialog() {
        val providers = settings.providers
        if (providers.isEmpty()) { openSettings(); return }
        val form = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(20), dp(8), dp(20), dp(8)) }
        fun label(t: String) = TextView(activity).apply { text = t; setTextColor(Color.GRAY); setPadding(0, dp(8), 0, 0) }
        val pSpin = Spinner(activity).apply { adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, providers.map { it.name }) }
        val modelEdit = AutoCompleteTextView(activity).apply { threshold = 0; setText(settings.model); hint = "模型 ID" }
        val effSpin = Spinner(activity)
        val maxTok = EditText(activity).apply { inputType = InputType.TYPE_CLASS_NUMBER; hint = "留空使用提供商默认值"; setText(settings.maxTokens?.toString() ?: "") }
        var effIds = listOf<String>()
        fun refresh(p: Provider, keepModel: Boolean) {
            modelEdit.setAdapter(ArrayAdapter(activity, android.R.layout.simple_dropdown_item_1line, p.models))
            if (!keepModel) modelEdit.setText(p.models.firstOrNull() ?: "")
            effIds = p.efforts()
            effSpin.adapter = ArrayAdapter(activity, android.R.layout.simple_spinner_dropdown_item, effIds.map { Settings.EFFORT_LABEL[it] ?: it })
            effSpin.setSelection(effIds.indexOf(settings.effort).coerceAtLeast(0))
        }
        val startIdx = providers.indexOfFirst { it.id == settings.providerId }.coerceAtLeast(0)
        pSpin.setSelection(startIdx)
        refresh(providers[startIdx], true)
        pSpin.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            var first = true
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) { refresh(providers[pos], first); first = false }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        modelEdit.setOnClickListener { modelEdit.showDropDown() }
        form.addView(label("服务商")); form.addView(pSpin)
        form.addView(label("模型")); form.addView(modelEdit)
        form.addView(label("推理强度")); form.addView(effSpin)
        form.addView(label("最大输出 token 数")); form.addView(maxTok)
        AlertDialog.Builder(activity).setTitle("选择模型").setView(form)
            .setPositiveButton("使用") { _, _ ->
                val p = providers[pSpin.selectedItemPosition]
                settings.providerId = p.id
                settings.model = modelEdit.text.toString().trim()
                settings.effort = effIds.getOrNull(effSpin.selectedItemPosition) ?: p.efforts().first()
                settings.maxTokens = maxTok.text.toString().toIntOrNull()
                updateHeader(); pushStats()
            }
            .setNeutralButton("管理服务商") { _, _ -> openSettings() }
            .setNegativeButton("取消", null).show()
    }

    // ---------------- settings screen (dsh ui-settings-models port, WebView) ----------------
    private var settingsDialog: Dialog? = null
    private var settingsWeb: WebView? = null

    private fun stateJson(): String {
        val ps = JSONArray()
        settings.providers.forEach { p ->
            ps.put(JSONObject().put("id", p.id).put("name", p.name).put("protocol", p.protocol.name).put("baseUrl", p.baseUrl)
                .put("keySet", p.apiKey.isNotBlank()).put("keyMasked", maskKey(p.apiKey)).put("builtin", BuiltinKey.isMarker(p.apiKey)).put("models", JSONArray(p.models))
                .put("efforts", JSONArray(p.efforts())).put("status", settings.providerStatus(p.id)))
        }
        val labels = JSONObject(); Settings.EFFORT_LABEL.forEach { (k, v) -> labels.put(k, v) }
        return JSONObject().put("providers", ps).put("providerId", settings.providerId).put("model", settings.model)
            .put("effort", settings.effort).put("maxTokens", settings.maxTokens ?: JSONObject.NULL).put("effortLabels", labels)
            .put("transcriptMode", settings.transcriptMode).put("collapseTiming", settings.collapseTiming)
            .put("systemPrompt", settings.systemPrompt).put("tavilySet", settings.tavilyKey.isNotBlank()).put("tavilyMasked", maskKey(settings.tavilyKey))
            .put("pricing", settings.pricingJson).put("defaultPricing", Settings.DEFAULT_PRICING)
            .put("overlayEnabled", settings.overlayEnabled).put("overlayPermission", com.inkagent.overlay.OverlayService.canDraw(activity)).toString()
    }

    private fun providerFrom(o: JSONObject): Provider {
        val old = settings.providers.firstOrNull { it.id == o.optString("id") }
        val a = o.optJSONArray("models")
        return Provider(
            old?.id ?: ("p" + System.currentTimeMillis().toString(36)),
            o.optString("name").trim().ifEmpty { o.optString("baseUrl").substringAfter("://").substringBefore('/') },
            runCatching { Protocol.valueOf(o.optString("protocol")) }.getOrDefault(Protocol.OPENAI_CHAT),
            o.optString("baseUrl").trim(),
            o.optString("newKey").trim().ifEmpty { old?.apiKey ?: "" },
            a?.let { (0 until it.length()).map { i -> it.getString(i) } } ?: old?.models ?: emptyList(),
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    fun openSettings() {
        if (settingsDialog?.isShowing == true) return
        val web = WebView(activity)
        web.settings.javaScriptEnabled = true
        web.settings.textZoom = 100
        web.webChromeClient = WebChromeClient()
        web.addJavascriptInterface(object {
            @JavascriptInterface fun getState(): String = onMain { stateJson() }
            @JavascriptInterface fun defaultModels(id: String): String = JSONArray(Settings.defaultModels(id)).toString()
            @JavascriptInterface fun saveProvider(json: String): String = onMain {
                runCatching {
                    val p = providerFrom(JSONObject(json))
                    if (!p.baseUrl.startsWith("http")) return@onMain "请输入合法的 HTTP 或 HTTPS 地址。"
                    val list = settings.providers.toMutableList()
                    val i = list.indexOfFirst { it.id == p.id }
                    if (i >= 0) list[i] = p else list.add(p)
                    settings.providers = list
                    if (settings.provider()?.id == p.id && settings.model.isBlank()) settings.model = p.models.firstOrNull() ?: ""
                    updateHeader()
                    Thread { runCatching { Llm.listModels(p); settings.setProviderStatus(p.id, "ok") }.onFailure { settings.setProviderStatus(p.id, "error") } }.start()
                    "ok"
                }.getOrElse { "保存失败：${it.message}" }
            }
            @JavascriptInterface fun deleteProvider(id: String) { onMain { settings.providers = settings.providers.filter { it.id != id }; updateHeader() } }
            @JavascriptInterface fun fetchModels(json: String, cb: String) {
                val p = onMain { providerFrom(JSONObject(json)) }
                Thread {
                    val r = runCatching { Llm.listModels(p) }
                    if (settings.providers.any { it.id == p.id }) settings.setProviderStatus(p.id, if (r.isSuccess) "ok" else "error")
                    ui.post {
                        val err = r.exceptionOrNull()?.let { JSONObject.quote(it.message ?: "失败") } ?: "null"
                        val data = r.getOrNull()?.let { JSONObject.quote(JSONArray(it).toString()) } ?: "null"
                        web.evaluateJavascript("onModels(${JSONObject.quote(cb)}, $err, $data)", null)
                    }
                }.start()
            }
            @JavascriptInterface fun saveDefault(json: String): String = onMain {
                val o = JSONObject(json)
                settings.providerId = o.optString("providerId", settings.providerId)
                settings.model = o.optString("model", settings.model)
                settings.effort = o.optString("effort", settings.effort)
                settings.maxTokens = o.optString("maxTokens").toIntOrNull()
                updateHeader(); pushStats(); "ok"
            }
            @JavascriptInterface fun saveGeneral(json: String): String = onMain {
                val o = JSONObject(json)
                if (o.has("pricing")) {
                    if (runCatching { JSONObject(o.getString("pricing")) }.isFailure) return@onMain "价格表不是合法的 JSON"
                    settings.pricingJson = o.getString("pricing")
                }
                if (o.has("transcriptMode")) settings.transcriptMode = o.getString("transcriptMode")
                if (o.has("collapseTiming")) settings.collapseTiming = o.getString("collapseTiming")
                if (o.has("systemPrompt")) settings.systemPrompt = o.getString("systemPrompt")
                if (o.has("tavilyKey")) settings.tavilyKey = o.getString("tavilyKey").trim()
                if (o.has("transcriptMode") || o.has("collapseTiming")) {
                    panel.setPolicy(settings.transcriptMode, settings.collapseTiming); panel.replay(agent.session)
                }
                pushStats(); "ok"
            }
            @JavascriptInterface fun setOverlay(on: Boolean): String = onMain { setOverlayEnabled(on) }
            @JavascriptInterface fun close() { ui.post { settingsDialog?.dismiss() } }
        }, "Settings")
        web.loadUrl("file:///android_asset/settings.html")
        val d = Dialog(activity, android.R.style.Theme_Material_Light_NoActionBar)
        d.setContentView(web, ViewGroup.LayoutParams(-1, -1))
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        d.setOnDismissListener { settingsDialog = null; settingsWeb = null; updateHeader(); web.destroy() }
        settingsWeb = web
        settingsDialog = d
        d.show()
    }

    // Runs last: every property above (host, listener, …) is initialised by now.
    init {
        AppLog.init(activity.applicationContext)
        panel = AgentPanel(activity, host)
        panelSlot.addView(panel.view, ViewGroup.LayoutParams(-1, -1))
        canvasTools = CanvasTools(editorRef, raster, attachDir, registry).also { it.register(tools) { settings.tavilyKey } }
        tools.hidden = { n -> !settings.canvasAccess && isCanvasTool(n) }
        tools.deny = { n, a -> if (!settings.canvasAccess && n == "library" && a.optString("action") == "insert") "用户已关闭 AI 的画布权限，不能插入到页面。把内容直接写在对话里。" else null }
        ProviderTools(settings, ::confirmBlocking) { ui.post { updateHeader() } }.register(tools)
        DebugTools(activity, editorRef, attachDir, { agent.session }, { debugInfo() }).register(tools)
        val lib = com.inkagent.library.Library(activity.applicationContext)
        val libTools = com.inkagent.library.LibraryTools(lib) { canvasTools?.takeIf { editorRef()?.noteOpen == true } }
        libTools.register(tools)
        tools.register(com.inkagent.agent.AnimTool(java.io.File(activity.cacheDir, "anim")))
        com.inkagent.agent.AppTools(activity, editorRef, { LibraryBridge.userLib(activity) }, ::confirmBlocking).register(tools)
        LibraryBridge.library = lib; LibraryBridge.tools = libTools
        LibraryBridge.compose = { t -> ui.post { if (collapsed) updateCollapsed(false); panel.setComposerForTest(t) } }
        LibraryBridge.insert = { id ->
            ui.postDelayed({
                if (editorRef()?.noteOpen != true) { toast("先打开一个笔记，再从资料库放题"); return@postDelayed }
                toast("正在排版…")
                Thread {
                    val msg = runCatching { libTools.insert(id) }.getOrElse { AppLog.w("Library", "insert failed", it); "排版失败：${it.message}" }
                    ui.post { toast(msg) }
                }.start()
            }, 700)
        }
        subAgents = com.inkagent.agent.SubAgents(java.io.File(activity.filesDir, "subagents"), tools, { settings.callConfig() }, { subAgentSystemPrompt() },
            { m, u -> settings.cost(m, u) }, { agent }) { s, ev ->
            ui.post { if (s === agent.session) { panel.event(ev, true); if (ev.type == "subagent/end") pushStats() } }
        }
        subAgents.register(tools)
        val session = settings.sessionId?.let { store.open(it) } ?: store.create().also { settings.sessionId = it.id }
        agent = Agent(session, tools, { settings.callConfig() }, { systemPrompt() }, listener, { m, u -> settings.cost(m, u) }, contextNote = ::contextNote)
        panel.setPolicy(settings.transcriptMode, settings.collapseTiming)
        panel.setWindowMode(mode)
        panel.replay(session)
        updateHeader(); pushStats()
        if (settings.provider()?.apiKey.isNullOrBlank()) panel.notice("先点右上角设置，给服务商填 API 密钥（默认 DeepSeek）。也可以把密钥和 API 地址直接发给我，我来帮你配置。")
        AgentBridge.controller = this
        AgentBridge.activity = java.lang.ref.WeakReference(activity)
        onActivityResumed()
    }

    // ---------------- debug hooks for tests/e2e.py ----------------
    /** v0.6.32 e2e: the note editor (insert a test picture, select it). */
    fun testEditor(): Editor? = editorRef()

    fun applyTestExtras(i: android.content.Intent?) {
        if (activity.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        i ?: return
        val testBase = i.getStringExtra("test_base")
        i.getStringExtra("test_key")?.let { key ->
            if (testBase != null) {
                // e2e: an OpenAI-compatible gateway (e.g. ClinePass) as its own provider
                val p = com.inkagent.llm.Provider("test", i.getStringExtra("test_provider") ?: "Test", com.inkagent.llm.Protocol.OPENAI_CHAT,
                    testBase, key, listOfNotNull(i.getStringExtra("test_model")))
                settings.providers = settings.providers.filter { it.id != "test" } + p
                settings.providerId = "test"
            } else {
                settings.providers = settings.providers.map { if (it.id == "deepseek") it.copy(apiKey = key) else it }
                settings.providerId = "deepseek"
            }
        }
        i.getStringExtra("test_model")?.let { settings.model = it }
        // e2e (v0.6.27): switch back to the built-in ClinePass provider (prefilled on a fresh install)
        if (i.getBooleanExtra("test_use_builtin", false) && settings.providers.any { it.id == "clinepass" && BuiltinKey.isMarker(it.apiKey) }) {
            settings.providerId = "clinepass"; settings.model = BuiltinKey.MODEL; settings.effort = "default"
        }
        // e2e (v0.6.30): switch to the built-in BearLab provider (prefilled when the build carries BEARLAB_KEY)
        if (i.getBooleanExtra("test_use_bearlab", false) && settings.providers.any { it.id == "bearlab" && BuiltinKey.isMarker(it.apiKey) }) {
            settings.providerId = "bearlab"; settings.model = BuiltinKey.BEARLAB_MODEL; settings.effort = "default"
        }
        i.getStringExtra("test_effort")?.let { settings.effort = it }
        i.getStringExtra("test_mode")?.let { settings.transcriptMode = it; panel.setPolicy(it, settings.collapseTiming); panel.replay(agent.session) }
        if (i.hasExtra("test_collapsed")) updateCollapsed(i.getBooleanExtra("test_collapsed", false))
        i.getStringExtra("test_agent_mode")?.let { changeMode(it) }
        if (i.hasExtra("test_overlay")) setOverlayEnabled(i.getBooleanExtra("test_overlay", false))
        if (i.getBooleanExtra("test_settings", false)) ui.postDelayed({ openSettings() }, 500)
        if (i.getBooleanExtra("test_sessions", false)) ui.postDelayed({ panel.openSessions() }, 500)
        if (i.hasExtra("test_canvas")) setCanvasAccess(i.getBooleanExtra("test_canvas", true))
        if (i.getBooleanExtra("test_library", false)) ui.postDelayed({ openLibrary() }, 500)
        // test_exec: base64 JSON {"tool": name, "args": {...}} — run one tool directly (no model) and log the result
        i.getStringExtra("test_exec")?.let { b64 ->
            Thread {
                val res = runCatching {
                    val o = JSONObject(String(android.util.Base64.decode(b64, android.util.Base64.DEFAULT)))
                    // show_animation renders as a card from the call's arguments (normally on assistantEnd)
                    if (o.optString("tool") == "show_animation") panel.debugAnimCard(o.optJSONObject("args")?.toString() ?: "{}")
                    val r = tools.execute(o.getString("tool"), o.optJSONObject("args")?.toString() ?: "{}", CancelSignal())
                    (if (r.isError) "ERROR " else "OK ") + r.content.filterIsInstance<Block.Text>().joinToString(" | ") { it.text }
                }.getOrElse { "EXC $it" }
                AppLog.i("InkAgentTest", "exec: " + res.replace('\n', ' '))
            }.start()
        }
        updateHeader(); pushStats()
    }

    /** Debug (TEST_STATE): ask agent.html for its state and log it as one JSON line under [tag]. */
    fun logTestState(tag: String, slim: Boolean = false) {
        val js = "(function(){var s=document.getElementById('side');var l=document.getElementById('log');" +
            "return JSON.stringify({jsVisible:window.innerWidth>0&&window.innerHeight>0&&document.visibilityState==='visible'," +
            "sidebarOpen:!!(s&&s.classList.contains('open')),stats:(document.getElementById('stats')||{}).textContent||'',statsMore:(document.getElementById('statsMore')||{}).textContent||'',sideTitles:Array.prototype.map.call(document.querySelectorAll('#slist .st'),function(e){return e.textContent;}),messageCount:l?l.querySelectorAll('.user,.md').length:0," +
            "userCount:l?l.querySelectorAll('.user').length:0,turnCount:l?l.querySelectorAll('.turn').length:0,innerWidth:window.innerWidth," +
            "layout:(typeof layoutState==='function'?layoutState():null),trayCount:document.querySelectorAll('#tray .att').length," +
            "dataMode:document.body.getAttribute('data-mode'),rail:(typeof railState==='function'?railState():null),rects:(function(){var o={};['input','modeBtn','capBtn','send'].forEach(function(id){var e=document.getElementById(id);" +
            "if(e){var r=e.getBoundingClientRect();o[id]=[r.left,r.top,r.width,r.height,getComputedStyle(e).display!=='none'&&r.width>0];}});return o;})()," +
            "trayRects:Array.prototype.map.call(document.querySelectorAll('#tray .att img'),function(e){var r=e.getBoundingClientRect();return [r.left,r.top,r.width,r.height];})});})()"
        panel.evalForTest(js) { raw ->
            val o = runCatching { JSONObject(JSONArray("[$raw]").getString(0)) }.getOrElse { JSONObject().put("raw", raw) }
            val v = panel.view
            val visible = (overlayActive || !collapsed) && v.isShown && v.width > 0 && v.height > 0 && o.optBoolean("jsVisible", false)
            o.put("panelVisible", visible).put("collapsed", collapsed).put("viewWidth", v.width).put("viewHeight", v.height)
            o.put("mode", mode).put("notesWidth", notesSizePx[0]).put("notesHeight", notesSizePx[1])
                .put("panelX", panelRectPx[0]).put("panelY", panelRectPx[1]).put("panelW", panelRectPx[2]).put("panelH", panelRectPx[3])
                .put("splitLand", splitLand.toDouble()).put("splitPort", splitPort.toDouble())
            val loc = IntArray(2); v.getLocationOnScreen(loc)
            o.put("overlayActive", overlayActive).put("attachments", attachments.size).put("viewScreenX", loc[0]).put("viewScreenY", loc[1])
                .put("density", activity.resources.displayMetrics.density.toDouble())
            com.inkagent.overlay.OverlayService.instance?.let { o.put("overlay", it.debugJson()) }
            val ai = JSONArray()
            attachments.forEach { a ->
                val f = File(a.path)
                val md5 = runCatching { java.security.MessageDigest.getInstance("MD5").digest(f.readBytes()).joinToString("") { "%02x".format(it) } }.getOrDefault("")
                ai.put(JSONObject().put("name", f.name).put("size", f.length()).put("w", a.width).put("h", a.height).put("md5", md5))
            }
            o.put("attachInfo", ai)
            o.put("editor", editorView?.debugJson()?.put("host", if (editorInOverlay) "overlay" else "app") ?: JSONObject().put("open", false))
            o.put("lastClipUri", lastClipUri).put("lastSavedUri", lastSavedUri)
            // v0.6.32: note pictures on the current page and the 图片处理 view
            runCatching { editorRef()?.let { ed -> o.put("noteImages", ed.debugImages()).put("canEditImage", ed.canEditSelectedImage()).put("canRevertImage", ed.canRevertSelectedImage()).put("selMenu", ed.selectionMenu != null) } }
            o.put("imageTool", com.inkagent.image.ImageToolView.current?.debugJson() ?: JSONObject().put("open", false))
            runCatching { o.put("sessions", JSONObject(host.listSessions())) }
            o.put("providerId", settings.providerId).put("providerName", settings.provider()?.name ?: "").put("model", settings.model)
                .put("builtinKey", settings.usingBuiltin()).put("builtinAvailable", BuiltinKey.available)
                .put("builtinSeeded", settings.providers.any { it.id == "clinepass" && BuiltinKey.isMarker(it.apiKey) })
                .put("bearlabAvailable", BuiltinKey.bearlabAvailable)
                .put("bearlabSeeded", settings.providers.any { it.id == "bearlab" && BuiltinKey.isMarker(it.apiKey) })
                .put("providerIds", JSONArray(settings.providers.map { it.id }))
            runCatching {
                val clip = activity.getSystemService(android.content.ClipboardManager::class.java).primaryClip
                if (clip != null && clip.itemCount > 0) o.put("clip", JSONObject().put("mime", clip.description.getMimeType(0)).put("uri", clip.getItemAt(0).uri?.toString() ?: ""))
            }
            if (!slim) runCatching {
                val ed = editorRef()
                if (ed != null) o.put("selectRect", ed.selectRect).put("tool", ed.tool.name)
                if (ed != null && ed.noteOpen) {
                    val idx = ed.agentCurrentPage()
                    val page = ed.pageAt(idx)
                    if (page != null) {
                        val items = JSONArray()
                        page.items.forEach { it2 ->
                            val b = it2.bounds()
                            items.put(JSONObject().put("kind", it2.kind).put("x", b.x).put("y", b.y).put("w", b.w).put("h", b.h))
                        }
                        o.put("page", JSONObject().put("index", idx).put("width", page.width).put("height", page.height).put("items", items))
                    }
                }
            }
            logChunked(tag, o.toString())
        }
    }

    /**
     * Logcat cuts a line at ~4 KB, so a big state (3 attachments + editor buttons + clipboard) arrived
     * truncated and unparseable (the v0.6.26 "5 known harness fails"). Long JSON goes out as numbered
     * chunks `@@CH <id> <k>/<n> <part>` that tests/e2e.py reassembles.
     */
    private fun logChunked(tag: String, s: String) {
        if (s.length <= 1000) { android.util.Log.i(tag, s); return }
        val id = java.lang.Long.toString(System.nanoTime(), 36)
        val parts = s.chunked(1000)
        parts.forEachIndexed { k, part -> android.util.Log.i(tag, "@@CH $id ${k + 1}/${parts.size} $part") }
    }

    companion object { val MODES = setOf("ball", "window", "split") }

    private fun openLibrary() {
        activity.startActivity(android.content.Intent(activity, com.inkagent.library.LibraryActivity::class.java))
    }

    private fun toast(s: String) = Toast.makeText(activity, s, Toast.LENGTH_SHORT).show()
}
