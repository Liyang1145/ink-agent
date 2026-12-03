package com.inkagent.ui

import com.inkagent.AppLog

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import com.inkagent.agent.Session
import com.inkagent.agent.SessionEvent
import com.inkagent.llm.Block
import com.inkagent.llm.Chunk
import org.json.JSONArray
import org.json.JSONObject

/**
 * The agent panel (header, transcript, composer) as one WebView, laid out after dsh's chat UI:
 * work steps grouped per step and folded behind "已完成，用时 …" per the presentation policy.
 */
@SuppressLint("SetJavaScriptEnabled")
class AgentPanel(context: Context, private val host: Host) {
    interface Host {
        fun onSend(text: String): Boolean
        fun onRemoveAttachment(index: Int)
        /** Single tap on a tray thumbnail → the image editor. */
        fun onEditAttachment(index: Int) {}
        fun onOpenModel()
        fun onOpenSessions()
        fun onNewSession()
        fun onOpenSettings()
        fun onStop()
        fun onStopSub(id: String) {}
        fun currentPage(): Int
        fun onCollapse()
        fun onToggleMode()
        fun listSessions(): String
        fun onOpenSession(id: String)
        fun onPinSession(id: String, pinned: Boolean)
        fun onRenameSession(id: String, title: String)
        fun onDeleteSession(id: String)
        fun onConfirmResult(id: String, ok: Boolean)
        /** 「框选截屏」 (overlay window only). */
        fun onCapture() {}
        fun onPickImage() {}
        fun onPickImageFile() {}
        fun onTakePhoto() {}
        fun onOpenLibrary() {}
        fun onExportSession(id: String) {}
        fun canvasAccess(): Boolean = true
        fun onSetCanvasAccess(on: Boolean) {}
        /** Composer focus changed (the overlay window becomes focusable for the IME). */
        fun onInputFocus(focused: Boolean) {}
    }

    val view = WebView(context)
    private val main = Handler(Looper.getMainLooper())
    private var loaded = false
    private val queue = ArrayList<String>()
    private val pendingText = StringBuilder()
    private val pendingReason = StringBuilder()
    private var flushScheduled = false

    init {
        view.settings.javaScriptEnabled = true
        view.settings.allowFileAccess = true
        view.settings.textZoom = 100
        @Suppress("DEPRECATION")
        view.settings.allowFileAccessFromFileURLs = true
        view.addJavascriptInterface(object {
            @JavascriptInterface fun send(text: String): Boolean {
                var ok = false
                val latch = java.util.concurrent.CountDownLatch(1)
                main.post { ok = host.onSend(text); latch.countDown() }
                latch.await(2, java.util.concurrent.TimeUnit.SECONDS)
                return ok
            }
            @JavascriptInterface fun removeAttachment(i: Int) { main.post { host.onRemoveAttachment(i) } }
            @JavascriptInterface fun editAttachment(i: Int) { main.post { host.onEditAttachment(i) } }
            @JavascriptInterface fun openModel() { main.post { host.onOpenModel() } }
            @JavascriptInterface fun openSessions() { main.post { host.onOpenSessions() } }
            @JavascriptInterface fun newSession() { main.post { host.onNewSession() } }
            @JavascriptInterface fun openSettings() { main.post { host.onOpenSettings() } }
            @JavascriptInterface fun stop() { main.post { host.onStop() } }
            @JavascriptInterface fun stopSub(id: String) { main.post { host.onStopSub(id) } }
            @JavascriptInterface fun currentPage(): Int = host.currentPage()
            @JavascriptInterface fun collapse() { main.post { host.onCollapse() } }
            @JavascriptInterface fun toggleMode() { main.post { host.onToggleMode() } }
            // v0.6.27: read the session index right here on the JS bridge thread. It used to hop to the main
            // thread and give up after 3 s, and on a cold start (main thread busy) the list came back empty →
            // 「还没有会话」 although there were sessions. SessionStore.infos() is synchronized file IO.
            @JavascriptInterface fun listSessions(): String =
                runCatching { host.listSessions() }.getOrElse { AppLog.w("AgentPanel", "listSessions failed", it); "{\"list\":[],\"error\":true}" }
            @JavascriptInterface fun openSession(id: String) { main.post { host.onOpenSession(id) } }
            @JavascriptInterface fun pinSession(id: String, pinned: Boolean) { main.post { host.onPinSession(id, pinned) } }
            @JavascriptInterface fun renameSession(id: String, title: String) { main.post { host.onRenameSession(id, title) } }
            @JavascriptInterface fun deleteSession(id: String) { main.post { host.onDeleteSession(id) } }
            @JavascriptInterface fun confirmResult(id: String, ok: Boolean) { main.post { host.onConfirmResult(id, ok) } }
            @JavascriptInterface fun capture() { main.post { host.onCapture() } }
            @JavascriptInterface fun animReport(key: String, json: String) = com.inkagent.agent.AnimBridge.report(key, json)
            @JavascriptInterface fun loadOlder() { main.post { this@AgentPanel.loadOlder() } }
            @JavascriptInterface fun pickImage() { main.post { host.onPickImage() } }
            @JavascriptInterface fun pickImageFile() { main.post { host.onPickImageFile() } }
            @JavascriptInterface fun takePhoto() { main.post { host.onTakePhoto() } }
            @JavascriptInterface fun openLibrary() { main.post { host.onOpenLibrary() } }
            @JavascriptInterface fun canvasAccess(): Boolean = host.canvasAccess()
            @JavascriptInterface fun setCanvasAccess(on: Boolean) { main.post { host.onSetCanvasAccess(on) } }
            @JavascriptInterface fun exportSession(id: String) { main.post { host.onExportSession(id) } }
            @JavascriptInterface fun inputFocus(f: Boolean) { main.post { host.onInputFocus(f) } }
        }, "Native")
        view.webChromeClient = object : WebChromeClient() {
            override fun onConsoleMessage(m: ConsoleMessage): Boolean {
                val line = "${m.messageLevel()} ${m.message()} @${m.lineNumber()}"
                if (m.messageLevel() == ConsoleMessage.MessageLevel.ERROR || m.messageLevel() == ConsoleMessage.MessageLevel.WARNING) com.inkagent.AppLog.w("InkPanel", line)
                else Log.i("InkPanel", line)
                return true
            }
        }
        view.webViewClient = object : WebViewClient() {
            override fun onPageFinished(v: WebView?, url: String?) {
                loaded = true
                queue.forEach { view.evaluateJavascript(it, null) }
                queue.clear()
                pushHeight(view.height)
            }
        }
        // Push the real view height into the page on every size change (see setViewH in agent.html).
        view.addOnLayoutChangeListener { v, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) pushHeight(v.height)
        }
        view.loadUrl("file:///android_asset/agent.html")
    }

    private var lastPushedH = -1
    private fun pushHeight(px: Int) {
        if (px <= 2) return
        val css = px / view.resources.displayMetrics.density
        lastPushedH = px
        js("setViewH(${"%.1f".format(java.util.Locale.US, css)})")
    }

    private fun q(s: String?) = if (s == null) "null" else JSONObject.quote(s)

    private fun js(code: String) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { js(code) }; return }
        if (!loaded) queue.add(code) else view.evaluateJavascript(code, null)
    }

    /** Debug only: evaluate [code] in agent.html and hand its (JSON-encoded) result to [cb] on the main thread. */
    fun evalForTest(code: String, cb: (String) -> Unit) {
        if (Looper.myLooper() != Looper.getMainLooper()) { main.post { evalForTest(code, cb) }; return }
        if (!loaded) { cb("\"{\\\"loaded\\\":false}\""); return }
        view.evaluateJavascript(code) { r -> cb(r ?: "null") }
    }

    /** Debug only: put [text] in the composer as if typed (adb `input text` cannot type Chinese). */
    fun setComposerForTest(text: String) =
        js("(function(t){var i=document.getElementById('input');i.value=t;i.dispatchEvent(new Event('input',{bubbles:true}));})(${q(text)})")

    private fun flush() {
        flushScheduled = false
        if (pendingReason.isNotEmpty()) { js("reasoning(${q(pendingReason.toString())})"); pendingReason.setLength(0) }
        if (pendingText.isNotEmpty()) { js("textDelta(${q(pendingText.toString())})"); pendingText.setLength(0) }
    }
    private fun schedule() { if (!flushScheduled) { flushScheduled = true; main.postDelayed({ flush() }, 50) } }

    // ---------------- composer state ----------------
    fun setPolicy(mode: String, timing: String) = js("setPolicy(${q(mode)}, ${q(timing)})")
    fun setRunning(b: Boolean) = js("setRunning($b)")
    /** A retried request: start a fresh step group so the aborted partial output stays separate. */
    fun restartStep() { flush(); js("stepStart()") }
    fun setModel(t: String) = js("setModel(${q(t)})")
    fun setTitle(t: String) = js("setTitle(${q(t)})")
    fun setWindowMode(m: String) = js("setWindowMode(${q(m)})")
    fun setCanvasAccess(on: Boolean) = js("setCanvasAccess($on)")
    /** Follow the app's appearance (xnotes palette: system/dark/light/oled). */
    fun setDark(on: Boolean) {
        view.setBackgroundColor(if (on) 0xFF18191B.toInt() else android.graphics.Color.WHITE)
        js("setDark($on)")
    }
    fun blurInput() = js("(function(){var a=document.activeElement;if(a&&a.blur)a.blur();})()")
    fun setAttachments(paths: List<String>) {
        val a = JSONArray(); paths.forEach { a.put("file://$it") }
        js("setAttachments($a)")
    }
    fun notice(t: String, err: Boolean = false) { flush(); js("notice(${q(t)}, $err)") }
    fun setStats(json: String) = js("setStats($json)")
    fun refreshSessions() = js("refreshSessions()")
    fun openSessions() = js("openSide()")
    fun showConfirm(id: String, title: String, lines: List<Pair<String, String>>) {
        flush()
        val a = JSONArray(); lines.forEach { a.put(JSONArray().put(it.first).put(it.second)) }
        js("showConfirm(${q(id)}, ${q(title)}, $a)")
    }
    fun resolveConfirm(id: String, ok: Boolean) = js("resolveConfirm(${q(id)}, $ok)")

    // ---------------- live stream ----------------
    fun chunk(c: Chunk) = when (c) {
        is Chunk.TextDelta -> { if (pendingReason.isNotEmpty()) flush(); pendingText.append(c.text); schedule() }
        is Chunk.ReasoningDelta -> { if (pendingText.isNotEmpty()) flush(); pendingReason.append(c.text); schedule() }
        is Chunk.ToolCallStart -> { flush(); js("toolStart(${q(c.id)}, ${q(c.name)})") }
        is Chunk.ToolArgsDelta -> { flush(); js("toolArgs(${q(c.id)}, ${q(c.delta)})") }
        is Chunk.Phase -> { flush(); js("callPhase(${q(c.phase)}, ${q(c.info)})") }
    }

    /** Session events drive the transcript structure; live and replayed sessions share this path. */
    fun event(e: SessionEvent, live: Boolean) {
        flush()
        when (e.type) {
            "turn/start" -> js("turnStart(${e.time})")
            "step/start" -> js("stepStart()")
            "user/message" -> {
                val content = Block.listFromJson(e.data.getJSONArray("content"))
                val text = content.filterIsInstance<Block.Text>().joinToString("\n") { it.text }
                val imgs = JSONArray(); content.filterIsInstance<Block.Image>().forEach { imgs.put("file://" + it.path) }
                js("userMessage(${q(text)}, $imgs, ${e.data.optBoolean("steer")}, ${q(e.data.optString("kind"))})")
            }
            "assistant/message" -> {
                val content = Block.listFromJson(e.data.getJSONArray("content"))
                if (!live) for (b in content) when (b) {
                    is Block.Reasoning -> if (b.text.isNotEmpty()) js("reasoning(${q(b.text)})")
                    is Block.Text -> if (b.text.isNotEmpty()) js("textDelta(${q(b.text)})")
                    is Block.ToolCall -> { js("toolStart(${q(b.id)}, ${q(b.name)})"); js("toolArgs(${q(b.id)}, ${q(b.arguments)})") }
                    else -> {}
                }
                js("assistantEnd(${content.any { it is Block.ToolCall }})")
            }
            "tool/result" -> {
                val blocks = Block.listFromJson(e.data.getJSONArray("content"))
                val text = blocks.filterIsInstance<Block.Text>().joinToString("\n") { it.text }
                val img = blocks.filterIsInstance<Block.Image>().firstOrNull()?.path?.let { "file://$it" }
                js("toolResult(${q(e.data.getString("callId"))}, ${q(text)}, ${e.data.optBoolean("isError")}, ${q(img)})")
            }
            "compact/start" -> js("compactStart()")
            "compact/end" -> js("compactEnd(${q(e.data.optString("error"))})")
            "context/compact" -> js("compactDone(${q(e.data.optString("summary"))}, ${e.data.optInt("chars")})")
            "step/end" -> js("stepEnd()")
            "subagent/start" -> js("subStart(${q(e.data.optString("id"))}, ${q(e.data.optString("title"))}, ${q(e.data.optString("task"))}, ${e.time})")
            "subagent/tool" -> js("subTool(${q(e.data.optString("id"))}, ${q(e.data.optString("name"))}, ${q(e.data.optString("args"))})")
            "subagent/anim" -> js("subAnim(${q(e.data.optString("id"))}, ${q(e.data.optString("args"))})")
            "subagent/end" -> js("subEnd(${q(e.data.optString("id"))}, ${q(e.data.optString("result"))}, ${q(e.data.optString("error"))}, ${e.data.optLong("ms")}, ${e.data.optInt("steps")}, $live)")
            "turn/end" -> js("turnEnd(${q(e.data.optString("reason"))}, ${q(e.data.optString("error"))}, ${e.time})")
        }
    }

    // ---------------- history paging (dsh: tail window, older pages prepended on demand) ----------------
    private var shown: Session? = null
    /** Index into [shown].events of the earliest event currently rendered. */
    private var shownFrom = 0

    private fun turnStarts(evs: List<SessionEvent>) = evs.indices.filter { evs[it].type == "turn/start" }

    /** Debug (test_exec): put an animation card in the transcript as if the model had just called show_animation. */
    fun debugAnimCard(rawArgs: String) = js("animCard(${q(rawArgs)}, turn?turn.answer:log)")

    fun replay(session: Session) {
        pendingText.setLength(0); pendingReason.setLength(0)
        js("clearAll()")
        val evs = session.events.toList()
        val starts = turnStarts(evs)
        shown = session
        shownFrom = if (starts.size > HISTORY_PAGE_TURNS) starts[starts.size - HISTORY_PAGE_TURNS] else 0
        for (i in shownFrom until evs.size) event(evs[i], false)
        js("setOlder(${starts.count { it < shownFrom }})")
        // a turn interrupted by an app kill has no turn/end
        val lastStart = evs.indexOfLast { it.type == "turn/start" }
        val lastEnd = evs.indexOfLast { it.type == "turn/end" }
        if (lastStart > lastEnd && lastStart >= shownFrom) js("turnEnd('aborted', '', ${evs.last().time})")
        // sub-agents that never finished (app killed) and are not running any more
        val ended = evs.filter { it.type == "subagent/end" }.map { it.data.optString("id") }.toSet()
        val live = com.inkagent.AgentBridge.controller?.subAgents?.liveIds() ?: emptySet()
        evs.filter { it.type == "subagent/start" }.map { it.data.optString("id") }
            .filter { it !in ended && it !in live }.forEach { js("subEnd(${q(it)}, '', '已中断', 0, 0, false)") }
    }

    /** Prepend the next older page of whole turns above what is shown, keeping the reader's place. */
    fun loadOlder() {
        val s = shown ?: return
        val evs = s.events.toList()
        val starts = turnStarts(evs).filter { it < shownFrom }
        if (starts.isEmpty()) { js("setOlder(0)"); return }
        val from = if (starts.size > HISTORY_PAGE_TURNS) starts[starts.size - HISTORY_PAGE_TURNS] else 0
        flush()
        js("beginOlder()")
        for (i in from until shownFrom) event(evs[i], false)
        shownFrom = from
        js("endOlder(${starts.count { it < from }})")
    }
}

/** Turns rendered when a session opens, and per 「加载更早的对话」. */
private const val HISTORY_PAGE_TURNS = 12
