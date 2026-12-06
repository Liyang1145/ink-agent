package com.inkagent

import android.content.Context
import com.inkagent.llm.CallConfig
import com.inkagent.llm.Protocol
import com.inkagent.llm.Provider
import org.json.JSONArray

/**
 * Model settings in the dsh shape: a list of providers (each with its own models), plus the
 * default selection (provider, model, reasoning effort, optional max tokens). No temperature.
 */
class Settings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    init { runCatching { seedBuiltin() }; runCatching { seedBearlab() } }

    /**
     * v0.6.30: the user asked for a build preconfigured with their BearLab AI key and model gpt-6.2-sol.
     * When this build carries the built-in BearLab key: give the BearLab provider the marker (unless the user
     * already typed their own BearLab key there) and select BearLab + gpt-6.2-sol, once. Other providers and
     * their keys (DeepSeek, ClinePass, custom) are left untouched, so the user can switch back in 设置.
     */
    private fun seedBearlab() {
        if (prefs.getBoolean(SEED_BEARLAB, false) || !BuiltinKey.bearlabAvailable) return
        val list = providers
        prefs.edit().putBoolean(SEED_BEARLAB, true).apply()
        val base = list.firstOrNull { it.id == "bearlab" } ?: defaults().first { it.id == "bearlab" }
        val key = if (base.apiKey.isBlank() || BuiltinKey.isMarker(base.apiKey)) BuiltinKey.BEARLAB_MARKER else base.apiKey
        val bl = base.copy(apiKey = key, models = listOf(BuiltinKey.BEARLAB_MODEL) + base.models.filter { it != BuiltinKey.BEARLAB_MODEL })
        providers = if (list.any { it.id == "bearlab" }) list.map { if (it.id == "bearlab") bl else it } else listOf(bl) + list
        providerId = "bearlab"; model = BuiltinKey.BEARLAB_MODEL; effort = "default"
        AppLog.i("Settings", "built-in BearLab key prefilled and selected (${BuiltinKey.BEARLAB_MODEL}); other providers kept")
    }

    /**
     * v0.6.27: works out of the box with the built-in ClinePass key. Only when the user has no key on any
     * provider (fresh install, or an upgrade that never got configured): point the ClinePass provider at the
     * built-in key marker and select it. Never touches a provider that already has the user's own key.
     * Runs once (flag set only when a built-in key was available in this build).
     */
    private fun seedBuiltin() {
        if (prefs.getBoolean(SEED_BUILTIN, false) || !BuiltinKey.available) return
        val list = providers
        prefs.edit().putBoolean(SEED_BUILTIN, true).apply()
        if (list.any { it.apiKey.isNotBlank() }) return
        val base = list.firstOrNull { it.id == "clinepass" } ?: defaults().first { it.id == "clinepass" }
        val cp = base.copy(apiKey = BuiltinKey.MARKER, models = listOf(BuiltinKey.MODEL) + base.models.filter { it != BuiltinKey.MODEL })
        providers = if (list.any { it.id == "clinepass" }) list.map { if (it.id == "clinepass") cp else it } else list + cp
        providerId = "clinepass"; model = BuiltinKey.MODEL; effort = "default"
        AppLog.i("Settings", "built-in ClinePass key prefilled (no user key was configured)")
    }

    /** The selected provider runs on the built-in key (settings shows 「内置 ClinePass（已预填）」). */
    fun usingBuiltin(): Boolean = provider()?.apiKey?.let { BuiltinKey.isMarker(it) } == true

    var providers: List<Provider>
        get() {
            val raw = prefs.getString("providers", null) ?: return defaults()
            val list = try { val a = JSONArray(raw); (0 until a.length()).map { Provider.fromJson(a.getJSONObject(it)) } }
                catch (_: Exception) { return defaults() }
            // one-time: add presets introduced after the user saved their list (they can delete them afterwards)
            if (!prefs.getBoolean("seed_clinepass", false)) {
                prefs.edit().putBoolean("seed_clinepass", true).apply()
                if (list.none { it.id == "clinepass" }) {
                    val out = list + defaults().filter { it.id == "clinepass" }
                    providers = out; return out
                }
            }
            // one-time (v0.6.30): BearLab AI preset (OpenAI-compatible relay at bearlab.ai/v1)
            if (!prefs.getBoolean("seed_bearlab", false)) {
                prefs.edit().putBoolean("seed_bearlab", true).apply()
                if (list.none { it.id == "bearlab" }) {
                    val out = defaults().filter { it.id == "bearlab" } + list
                    providers = out; return out
                }
            }
            // one-time (v0.6.15): ClinePass subscription models need the cline-pass/ slug; the bare deepseek/… ids bill
            // pay-as-you-go Cline credits instead (→ "insufficient_credits" on a pass-only account).
            if (!prefs.getBoolean("seed_clinepass2", false)) {
                prefs.edit().putBoolean("seed_clinepass2", true).apply()
                val cp = list.firstOrNull { it.id == "clinepass" }
                if (cp != null) {
                    val passIds = PASS_MODELS
                    val out = list.map { if (it.id == "clinepass") it.copy(models = passIds + it.models.filter { m -> m !in passIds && !m.startsWith("deepseek/deepseek-v4.1-flash") }) else it }
                    providers = out
                    if (providerId == "clinepass" && model.startsWith("deepseek/deepseek-v4.1-flash")) model = passIds.first()
                    return out
                }
            }
            return list
        }
        set(v) { prefs.edit().putString("providers", JSONArray().also { a -> v.forEach { a.put(it.toJson()) } }.toString()).apply() }

    var providerId: String
        get() = prefs.getString("providerId", "deepseek") ?: "deepseek"
        set(v) = prefs.edit().putString("providerId", v).apply()
    var model: String
        get() = prefs.getString("model", "deepseek-flash") ?: ""
        set(v) = prefs.edit().putString("model", v).apply()
    var effort: String
        get() = prefs.getString("effort", "high") ?: "high"
        set(v) = prefs.edit().putString("effort", v).apply()
    var maxTokens: Int?
        get() = prefs.getInt("maxTokens", 0).takeIf { it > 0 }
        set(v) = prefs.edit().putInt("maxTokens", v ?: 0).apply()
    var systemPrompt: String
        get() = prefs.getString("systemPrompt", "") ?: ""
        set(v) = prefs.edit().putString("systemPrompt", v).apply()
    var tavilyKey: String
        get() = prefs.getString("tavilyKey", "") ?: ""
        set(v) = prefs.edit().putString("tavilyKey", v).apply()
    var fingerDraw: Boolean
        get() = prefs.getBoolean("finger", false)
        set(v) = prefs.edit().putBoolean("finger", v).apply()
    /** dsh 工作步骤展示: compact | standard | detailed | verbose */
    var transcriptMode: String
        get() = prefs.getString("transcriptMode", "compact") ?: "compact"
        set(v) = prefs.edit().putString("transcriptMode", v).apply()
    /** dsh 工作步骤收起时机: completion | next-input */
    var collapseTiming: String
        get() = prefs.getString("collapseTiming", "completion") ?: "completion"
        set(v) = prefs.edit().putString("collapseTiming", v).apply()
    var sessionId: String?
        get() = prefs.getString("sessionId", null)
        set(v) = prefs.edit().putString("sessionId", v).apply()

    /**
     * Per-model price table, ¥ per million tokens, editable in settings. Each entry: hit/miss/out as
     * [空闲, 高峰] pairs, plus ctx = context window in tokens. Defaults are DeepSeek's official prices
     * (api-docs.deepseek.com/zh-cn/quick_start/pricing, fetched 2026-10-22).
     */
    var pricingJson: String
        get() = prefs.getString("pricing", null) ?: DEFAULT_PRICING
        set(v) = prefs.edit().putString("pricing", v).apply()

    fun pricing(): org.json.JSONObject = runCatching { org.json.JSONObject(pricingJson) }.getOrElse { org.json.JSONObject(DEFAULT_PRICING) }

    /** ¥ for [u] on [model] at the current Beijing time, or null if the model is not in the table. */
    fun cost(model: String, u: com.inkagent.llm.Usage, now: java.util.Calendar = beijingNow()): Double? {
        val e = pricing().optJSONObject(model) ?: return null
        val i = if (isPeak(now)) 1 else 0
        fun price(k: String) = e.optJSONArray(k)?.optDouble(i, 0.0) ?: e.optDouble(k, 0.0)
        return (u.cacheHit * price("hit") + u.cacheMiss * price("miss") + u.output * price("out")) / 1_000_000.0
    }

    fun contextWindow(model: String): Int = pricing().optJSONObject(model)?.optInt("ctx", 0)?.takeIf { it > 0 } ?: 128_000

    fun providerStatus(id: String): String = prefs.getString("status_$id", "unknown") ?: "unknown"
    fun setProviderStatus(id: String, st: String) = prefs.edit().putString("status_$id", st).apply()

    /**
     * Agent window placement. mode: ball (minimised to the floating ball) | window (floating window over the
     * notes) | split (「划分领土」: docked right in landscape, bottom in portrait). Geometry is in dp; -1 = unset.
     */
    var agentMode: String
        get() = prefs.getString("agentMode", null) ?: if (prefs.getBoolean("panelCollapsed", false)) "ball" else "window"
        set(v) = prefs.edit().putString("agentMode", v).apply()
    var winX: Float get() = prefs.getFloat("winX", -1f); set(v) = prefs.edit().putFloat("winX", v).apply()
    var winY: Float get() = prefs.getFloat("winY", -1f); set(v) = prefs.edit().putFloat("winY", v).apply()
    var winW: Float get() = prefs.getFloat("winW", -1f); set(v) = prefs.edit().putFloat("winW", v).apply()
    var winH: Float get() = prefs.getFloat("winH", -1f); set(v) = prefs.edit().putFloat("winH", v).apply()
    /** Floating ball: which edge it is snapped to and its vertical position (dp from top). */
    var ballRight: Boolean get() = prefs.getBoolean("ballRight", true); set(v) = prefs.edit().putBoolean("ballRight", v).apply()
    var ballY: Float get() = prefs.getFloat("ballY", -1f); set(v) = prefs.edit().putFloat("ballY", v).apply()
    /** Split mode: the agent's share of the screen (width in landscape, height in portrait). */
    var splitLand: Float get() = prefs.getFloat("splitLand", 0.36f); set(v) = prefs.edit().putFloat("splitLand", v).apply()
    var splitPort: Float get() = prefs.getFloat("splitPort", 0.42f); set(v) = prefs.edit().putFloat("splitPort", v).apply()

    /** 「在其他应用上显示悬浮球」: cross-app overlay ball + window (OverlayService). */
    /** AI may look at / write on the note pages (canvas + view tools). User switch, default on. */
    var canvasAccess: Boolean get() = prefs.getBoolean("canvasAccess", true); set(v) = prefs.edit().putBoolean("canvasAccess", v).apply()
    var overlayEnabled: Boolean get() = prefs.getBoolean("overlayEnabled", false); set(v) = prefs.edit().putBoolean("overlayEnabled", v).apply()
    /** Cross-app overlay geometry in screen px (-1 = unset). */
    var ovBallRight: Boolean get() = prefs.getBoolean("ovBallRight", true); set(v) = prefs.edit().putBoolean("ovBallRight", v).apply()
    var ovBallY: Int get() = prefs.getInt("ovBallY", -1); set(v) = prefs.edit().putInt("ovBallY", v).apply()
    var ovWinX: Int get() = prefs.getInt("ovWinX", -1); set(v) = prefs.edit().putInt("ovWinX", v).apply()
    var ovWinY: Int get() = prefs.getInt("ovWinY", -1); set(v) = prefs.edit().putInt("ovWinY", v).apply()
    var ovWinW: Int get() = prefs.getInt("ovWinW", -1); set(v) = prefs.edit().putInt("ovWinW", v).apply()
    var ovWinH: Int get() = prefs.getInt("ovWinH", -1); set(v) = prefs.edit().putInt("ovWinH", v).apply()

    fun provider(): Provider? = providers.firstOrNull { it.id == providerId } ?: providers.firstOrNull()

    fun callConfig(): CallConfig? {
        val p = provider() ?: return null
        val m = effectiveModel(p)
        if (m.isBlank()) return null
        val e = effort.takeIf { it in p.efforts() } ?: p.efforts().first()
        return CallConfig(p, m, e, maxTokens)
    }

    /**
     * The saved model, unless it belongs to another provider's catalog and not this one's (e.g. the provider
     * was switched but the model was left at cline-pass/… → DeepSeek answers HTTP 400): then this provider's
     * first model. Custom model ids that no catalog lists are kept as typed.
     */
    fun effectiveModel(p: Provider): String {
        val m = model
        if (m.isBlank() || p.models.isEmpty() || m in p.models) return m
        return if (providers.any { it.id != p.id && m in it.models }) p.models.first() else m
    }

    fun label(): String {
        val p = provider() ?: return "未配置模型"
        val e = effort.takeIf { it in p.efforts() } ?: p.efforts().first()
        return "${effectiveModel(p).ifBlank { "未选模型" }} (${p.name}) · ${EFFORT_LABEL[e] ?: e}"
    }

    companion object {
        const val DEFAULT_PRICING = """{
  "deepseek-flash": {"hit": [0.02, 0.04], "miss": [1, 2], "out": [4, 8], "ctx": 1000000},
  "deepseek-v4-pro": {"hit": [0.15, 0.30], "miss": [4.5, 9.0], "out": [13.5, 27.0], "ctx": 1000000}
}"""

        fun beijingNow(): java.util.Calendar = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("Asia/Shanghai"))

        /** DeepSeek peak hours: Mon–Fri 9:00–12:00 and 14:00–18:00 Beijing time (public holidays not modelled). */
        fun isPeak(c: java.util.Calendar): Boolean {
            val d = c.get(java.util.Calendar.DAY_OF_WEEK)
            if (d == java.util.Calendar.SATURDAY || d == java.util.Calendar.SUNDAY) return false
            val h = c.get(java.util.Calendar.HOUR_OF_DAY)
            return h in 9..11 || h in 14..17
        }

        val EFFORT_LABEL = mapOf("off" to "不思考", "low" to "低", "medium" to "中", "high" to "高", "max" to "最高", "default" to "默认")
        /** dsh llm-deepseek defaults: Anthropic Messages at api.deepseek.com/anthropic. */
        /** dsh adapter default model catalog, by provider id (恢复默认模型). */
        fun defaultModels(id: String): List<String> = defaults().firstOrNull { it.id == id }?.models ?: emptyList()

        fun defaults() = listOf(
            // BearLab AI (bearlab.ai, OpenAI-compatible relay; GPT-6.x "sol/astra/terra" models). v0.6.30 builds carry
            // the user's key built in (marker builtin:bearlab) and select gpt-6.2-sol.
            Provider("bearlab", "BearLab AI", Protocol.OPENAI_CHAT, "https://bearlab.ai/v1", "", BEARLAB_MODELS),
            Provider("deepseek", "DeepSeek", Protocol.ANTHROPIC_MESSAGES, "https://api.deepseek.com/anthropic", "",
                listOf("deepseek-flash", "deepseek-v4-pro")),
            // ClinePass (api.cline.bot, OpenAI-compatible): fill in your key in 模型设置; dsf = DeepSeek V4.1 Flash
            Provider("clinepass", "ClinePass", Protocol.OPENAI_CHAT, "https://api.cline.bot/api/v1", "",
                PASS_MODELS),
        )
        const val SEED_BUILTIN = "seed_builtin_clinepass_v0627"
        const val SEED_BEARLAB = "seed_builtin_bearlab_v0630"
        val BEARLAB_MODELS = listOf("gpt-6.2-sol", "gpt-6.2-astra", "gpt-6.1-sol", "gpt-6.1-terra", "gpt-6-sol", "gpt-6-astra", "gpt-5.6-sol", "gpt-5.6-terra")
        val PASS_MODELS = listOf("cline-pass/deepseek-v4.1-flash-1017", "cline-pass/deepseek-v4.1-flash", "cline-pass/deepseek-v4-pro", "cline-pass/glm-5.3", "cline-pass/kimi-k3")
    }
}
