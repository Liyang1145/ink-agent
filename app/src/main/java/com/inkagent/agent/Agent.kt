package com.inkagent.agent

import com.inkagent.llm.*
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

// ---------------------------------------------------------------------------
// Tool registry (dsh core/tools: model-facing schema + execute)
// ---------------------------------------------------------------------------

class ToolResult(val content: List<Block>, val isError: Boolean = false) {
    companion object {
        fun text(t: String) = ToolResult(listOf(Block.Text(t)))
        fun error(t: String) = ToolResult(listOf(Block.Text(t)), true)
    }
}

interface Tool {
    val name: String
    val description: String
    val parameters: JSONObject
    fun execute(args: JSONObject, signal: CancelSignal): ToolResult
    fun schema() = ToolSchema(name, description, parameters)
}

class ToolRegistry {
    private val tools = LinkedHashMap<String, Tool>()
    fun register(t: Tool) { tools[t.name] = t }
    /** Tools hidden from the model right now (e.g. the user switched off canvas access). */
    @Volatile var hidden: (String) -> Boolean = { false }
    /** Non-null = refuse this call with that message (checked after parsing args). */
    @Volatile var deny: (String, JSONObject) -> String? = { _, _ -> null }
    /** A view with some tools left out (sub-agents); hidden/deny follow this registry's live rules. */
    fun without(names: Set<String>): ToolRegistry {
        val parent = this
        return ToolRegistry().also { r ->
            tools.values.filter { it.name !in names }.forEach { r.register(it) }
            r.hidden = { n -> parent.hidden(n) }
            r.deny = { n, a -> parent.deny(n, a) }
        }
    }
    /**
     * v0.6.30: always the full, fixed list in registration order. Tools switched off by the user (canvas access)
     * stay in the list and are refused in [execute]; dropping them from the request changed the tool block, which
     * sits at the very front of the cached prompt, and re-billed the whole conversation as uncached (Codex CLI
     * keeps its tool list stable within a session for the same reason).
     */
    fun schemas() = tools.values.map { it.schema() }
    fun execute(name: String, rawArgs: String, signal: CancelSignal): ToolResult {
        val tool = tools[name] ?: return ToolResult.error("未知工具：$name")
        val args = try { if (rawArgs.isBlank()) JSONObject() else JSONObject(rawArgs) }
            catch (e: Exception) { return ToolResult.error("参数不是合法 JSON：${e.message}") }
        if (hidden(name)) return ToolResult.error("用户已关闭 AI 的画布权限，$name 不可用。直接在对话里回答。")
        deny(name, args)?.let { return ToolResult.error(it) }
        return try { tool.execute(args, signal) } catch (e: InterruptedException) { throw e }
            catch (e: Exception) { ToolResult.error("工具执行出错：${e.message ?: e.javaClass.simpleName}") }
    }
}

// ---------------------------------------------------------------------------
// Agent loop (dsh core/agent-loop): inbox → turn → steps → stream → tools → next step
// ---------------------------------------------------------------------------

/** Identified user input, like dsh UserMessage. */
/** [kind] = null for the user's own words; "subagent" for a sub-agent result injected by [SubAgents]. */
class UserInput(val content: List<Block>, val id: String = "m" + counter.incrementAndGet(), val kind: String? = null) {
    companion object { private val counter = AtomicInteger(0) }
}

interface AgentListener {
    fun onStatus(running: Boolean) {}
    fun onEvent(ev: SessionEvent) {}
    fun onStepStart(turn: Int, step: Int) {}
    fun onChunk(chunk: Chunk) {}
    fun onError(message: String) {}
    /** A transient network failure; the step is being retried ([attempt] of [max]). */
    fun onRetry(attempt: Int, max: Int, message: String) {}
}

class Agent(
    var session: Session,
    private val tools: ToolRegistry,
    private val callConfig: () -> CallConfig?,
    private val systemPrompt: () -> String,
    private val listener: AgentListener,
    /** ¥ cost of one call's usage for a model, or null when the model has no price entry. */
    private val pricer: (String, Usage) -> Double? = { _, _ -> null },
    /** UI-state note to append before a new user message (context/note event body), or null when unchanged. */
    private val contextNote: (Session) -> JSONObject? = { null },
    /** prompt_cache_key for OpenAI-style providers; null = derived from the session id (stable for the session). */
    private val cacheKey: (() -> String)? = null,
) {
    /** Codex CLI sends prompt_cache_key = its conversation id so a relay/upstream routes every request of a
     *  conversation to the same cache. Same here: one key per session. */
    private fun withCacheKey(cfg: CallConfig): CallConfig = cfg.copy(cacheKey = cacheKey?.invoke() ?: "inkagent-${session.id}")
    /** dsh Inbox: prompts awaiting their own turn, and steering for the next step. */
    private val nextTurn = ArrayDeque<UserInput>()
    private val nextStep = ArrayDeque<UserInput>()
    private val lock = Object()

    @Volatile var running = false
        private set
    @Volatile private var signal: CancelSignal? = null
    private var maxStepsPerTurn = 40

    /** Queue an ordinary follow-up turn and wake the driver. */
    fun followup(input: UserInput) { synchronized(lock) { nextTurn.addLast(input) }; wake() }

    /** Steer the nearest step: an idle agent starts a turn; a running one consumes it at its next step boundary. */
    fun steer(input: UserInput) { synchronized(lock) { nextStep.addLast(input) }; wake() }

    /** Clear pending input and abort the active turn. */
    fun cancel() {
        synchronized(lock) { nextTurn.clear(); nextStep.clear() }
        signal?.cancel()
    }

    /** /compact: summarise the conversation so far into one context/compact event; later requests send the
     *  summary instead of the full history. Returns false when the agent is busy. [focus] = extra wishes. */
    fun compact(focus: String = ""): Boolean {
        synchronized(lock) { if (running) return false; running = true }
        listener.onStatus(true)
        Thread({
            val sig = CancelSignal(); signal = sig
            try {
                val transcript = session.transcriptForCompact()
                if (transcript.isBlank()) throw LlmException("还没有可压缩的对话")
                emit("compact/start", JSONObject().put("chars", transcript.length))
                val cfg = callConfig() ?: throw LlmException("还没有配置模型")
                // v0.6.30: like Codex CLI, summarise by appending the request to the normal conversation (same system
                // prompt, tools and history), so the summarising call itself reads the whole conversation from the
                // prompt cache. Falls back to the old standalone transcript request if that fails (e.g. too long).
                val wishes = if (focus.isNotBlank()) "\n用户特别要求：$focus" else ""
                var gen: Generated? = null
                var how = "inline"
                runCatching {
                    val hist = session.deriveMessages() + Message(Role.USER, listOf(Block.Text(COMPACT_INLINE + wishes)))
                    val g = Llm.adapter(cfg.provider).generate(withCacheKey(cfg), systemPrompt(), hist, tools.schemas(), sig) { }
                    if (g.content.filterIsInstance<Block.Text>().joinToString("") { it.text }.isNotBlank()) gen = g
                }.onFailure { if (sig.cancelled) throw it; com.inkagent.AppLog.w("InkAgent", "inline compact failed, using transcript: ${it.message}") }
                if (gen == null) {
                    how = "transcript"
                    val ask = "下面是到目前为止的完整对话记录。请按要求压缩成摘要。" + wishes + "\n\n<对话记录>\n$transcript\n</对话记录>"
                    gen = Llm.adapter(cfg.provider).generate(cfg, COMPACT_SYSTEM, listOf(Message(Role.USER, listOf(Block.Text(ask)))), emptyList(), sig) { }
                }
                val g = gen!!
                sig.throwIfCancelled()
                val summary = g.content.filterIsInstance<Block.Text>().joinToString("") { it.text }.trim()
                if (summary.isEmpty()) throw LlmException("模型没有返回摘要")
                val d = JSONObject().put("summary", summary).put("chars", transcript.length).put("model", cfg.model).put("how", how)
                g.usage?.let { u -> d.put("usage", u.toJson()) }
                emit("context/compact", d)
            } catch (e: Exception) {
                val msg = if (sig.cancelled) "已取消" else (e.message ?: e.javaClass.simpleName)
                emit("compact/end", JSONObject().put("error", msg))
            } finally {
                signal = null
                synchronized(lock) { running = false }
                listener.onStatus(false)
                val more = synchronized(lock) { nextTurn.isNotEmpty() || nextStep.isNotEmpty() }
                if (more) wake()
            }
        }, "agent-compact").start()
        return true
    }

    private fun wake() {
        synchronized(lock) { if (running) return; running = true }
        listener.onStatus(true)
        Thread({ drive() }, "agent-driver").start()
    }

    private fun emit(type: String, data: JSONObject) = listener.onEvent(session.append(type, data))

    private fun drive() {
        try {
            while (true) {
                val first: UserInput = synchronized(lock) {
                    nextTurn.removeFirstOrNull() ?: nextStep.removeFirstOrNull()
                } ?: break
                runTurn(first)
            }
        } finally {
            synchronized(lock) { running = false }
            listener.onStatus(false)
            // input that raced the shutdown
            val more = synchronized(lock) { nextTurn.isNotEmpty() || nextStep.isNotEmpty() }
            if (more) wake()
        }
    }

    /** Network hiccups (Wi-Fi handover, screen off, the ROM cutting a background socket) are common on
     *  tablets; retry the request a few times with backoff instead of failing the whole turn. */
    @Volatile private var lastTiming: CallTiming? = null
    private fun generateWithRetry(cfg: CallConfig, sig: CancelSignal): Generated {
        val max = 4
        var attempt = 1
        lastTiming = null
        while (true) {
            try {
                val t = CallTiming { ph, info -> listener.onChunk(Chunk.Phase(ph, info)) }
                Llm.timing.set(t)
                try {
                    val g = Llm.adapter(cfg.provider).generate(withCacheKey(cfg), systemPrompt(), session.deriveMessages(),
                        tools.schemas(), sig) { c ->
                        when (c) {
                            is Chunk.ReasoningDelta -> if (t.firstReason < 0) t.firstReason = t.now()
                            is Chunk.TextDelta -> if (t.firstText < 0) t.firstText = t.now()
                            is Chunk.ToolCallStart -> if (t.firstTool < 0) t.firstTool = t.now()
                            else -> {}
                        }
                        listener.onChunk(c)
                    }
                    t.end = t.now()
                    // v0.6.27: DeepSeek can hold a queued request with keep-alives for ~10 min and then end it with
                    // nothing generated (seen in e2e: 49 keep-alives, 604 s, 0 output tokens). Finishing the step
                    // with that left the user looking at silence; retry it, and if it stays empty the turn errors.
                    if (g.usage?.output == 0 && g.content.none { (it is Block.Text && it.text.isNotBlank()) || it is Block.ToolCall })
                        throw LlmException("服务器排队后没有返回内容（empty response, ${t.keepAlives} keep-alives, ${t.end / 1000}s）")
                    lastTiming = t
                    listener.onChunk(Chunk.Phase("timing", t.toJson().toString()))
                    com.inkagent.AppLog.i("InkAgent", "call timing ${cfg.model}: ${t.toJson()}")
                    return g
                } finally { Llm.timing.set(null) }
            } catch (e: Exception) {
                if (sig.cancelled || attempt >= max || !isTransient(e)) throw e
                val wait = longArrayOf(2_000, 5_000, 12_000)[attempt - 1]
                com.inkagent.AppLog.w("InkAgent", "request failed (attempt $attempt/$max), retry in ${wait}ms: ${e.message}", e)
                attempt++
                listener.onRetry(attempt, max, e.message ?: e.javaClass.simpleName)
                var waited = 0L
                while (waited < wait) { sig.throwIfCancelled(); Thread.sleep(200); waited += 200 }
            }
        }
    }

    private fun isTransient(e: Throwable): Boolean {
        var c: Throwable? = e
        while (c != null) {
            if (c is java.io.IOException) return true
            val m = (c.message ?: "").lowercase()
            if (listOf("timeout", "timed out", "connection abort", "broken pipe", "connection reset", "failed to connect",
                    "unexpected end of stream", "empty response", "http 429", "http 500", "http 502", "http 503", "http 504", "overloaded").any { it in m }) return true
            c = c.cause
        }
        return false
    }

    private fun runTurn(first: UserInput) {
        val sig = CancelSignal(); signal = sig
        val turn = session.nextTurn()
        emit("turn/start", JSONObject().put("turn", turn))
        var claimed = mutableListOf(first)
        var reason = "completed"
        var step = 0
        var errorText: String? = null
        try {
            while (true) {
                step++
                // pre-step: drain steering into this step's batch
                synchronized(lock) { while (nextStep.isNotEmpty()) claimed.add(nextStep.removeFirst()) }
                emit("step/start", JSONObject().put("turn", turn).put("step", step))
                listener.onStepStart(turn, step)
                if (claimed.any { it.kind == null }) runCatching { contextNote(session) }.getOrNull()?.let { emit("context/note", it) }
                for (m in claimed) emit("user/message", JSONObject().put("id", m.id).put("steer", step > 1).put("content", Block.listToJson(m.content))
                    .apply { m.kind?.let { put("kind", it) } })
                claimed = mutableListOf()

                val cfg = callConfig() ?: throw LlmException("还没有配置模型：请在设置里添加服务商并选择模型")
                emit("request/header", JSONObject().put("provider", cfg.provider.name).put("model", cfg.model)
                    .put("effort", cfg.reasoningEffort ?: ""))
                val gen = generateWithRetry(cfg, sig)
                sig.throwIfCancelled()
                val am = JSONObject().put("turn", turn).put("step", step)
                    .put("content", Block.listToJson(gen.content)).put("finish", gen.finish.name).put("model", cfg.model)
                gen.usage?.let { u -> am.put("usage", u.toJson()); pricer(cfg.model, u)?.let { am.put("cost", it) } }
                lastTiming?.let { am.put("timing", it.toJson()) }
                emit("assistant/message", am)

                val calls = gen.content.filterIsInstance<Block.ToolCall>()
                for (c in calls) {
                    sig.throwIfCancelled()
                    val r = tools.execute(c.name, c.arguments, sig)
                    emit("tool/result", JSONObject().put("turn", turn).put("step", step).put("callId", c.id)
                        .put("name", c.name).put("content", Block.listToJson(r.content)).put("isError", r.isError))
                }
                emit("step/end", JSONObject().put("turn", turn).put("step", step))

                if (gen.finish == Finish.MAX_TOKENS && calls.isEmpty()) { reason = "max-tokens"; break }
                val steering = synchronized(lock) { nextStep.isNotEmpty() }
                if (calls.isEmpty() && !steering) break
                if (step >= maxStepsPerTurn) { reason = "max-steps"; break }
            }
        } catch (e: InterruptedException) {
            reason = "aborted"
        } catch (e: Exception) {
            if (sig.cancelled) reason = "aborted"
            else { reason = "error"; com.inkagent.AppLog.e("InkAgent", "turn failed", e); errorText = e.message; listener.onError(e.message ?: e.javaClass.simpleName) }
        } finally {
            val endData = JSONObject().put("turn", turn).put("reason", reason)
            if (errorText != null) endData.put("error", errorText)
            emit("turn/end", endData)
            signal = null
        }
    }
}

private const val COMPACT_INLINE = """【压缩上下文】这是系统请求，不是用户的新问题。不要调用任何工具，也不要回答之前的问题。请把到目前为止的整段对话压缩成一份摘要，之后对话里只保留这份摘要，你要只看摘要也能无缝继续。
要求：
- 保留：用户的目标、偏好和明确要求；正在讨论的题目（题干要点、已知条件）；已经得出的结论、答案、关键推导；用户犯过的错误及纠正；尚未完成的事项。
- 保留画布状态：你在第几页写/画了什么，对象 id（如 replace 用到的 id），位置大意。
- 公式用 LaTeX（$...$）。中文书写，分小标题和要点，紧凑，不寒暄，不评价对话本身。
- 不要编造没有的内容；图片只写「用户发了图片（内容见描述）」。
- 长度一般 200～800 字，内容多时可更长。只输出摘要本身。"""

private const val COMPACT_SYSTEM = """你是对话压缩器。把用户与「手写数学笔记 AI 助手」的对话记录压缩成一份摘要，让助手只看摘要也能无缝继续。
要求：
- 保留：用户的目标、偏好和明确要求；正在讨论的题目（题干要点、已知条件）；已经得出的结论、答案、关键推导；用户犯过的错误及纠正；尚未完成的事项。
- 保留画布状态：助手在第几页写/画了什么，对象 id（如 replace 用到的 id），位置大意。
- 公式用 LaTeX（$...$）。中文书写，分小标题和要点，紧凑，不寒暄，不评价对话本身。
- 不要编造记录里没有的内容；图片只能写「用户发了图片（内容见上下文描述）」。
- 长度一般 200～800 字，内容多时可更长。"""
