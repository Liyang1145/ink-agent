package com.inkagent

/**
 * Built-in provider keys. CI injects them from repository secrets at build time (never committed);
 * each is stored XOR-masked in BuildConfig and only unmasked in memory when a request is made. In settings
 * the provider shows as 「内置 …（已预填）」 and the key itself is never displayed or exported.
 *  - ClinePass (v0.6.27): secret CLINE_KEY → BK_A/BK_B, marker builtin:clinepass
 *  - BearLab AI (v0.6.30): secret BEARLAB_KEY → BL_A/BL_B, marker builtin:bearlab
 */
object BuiltinKey {
    /** Stored in place of a real key in the provider's apiKey field (prefs hold only this marker). */
    const val MARKER = "builtin:clinepass"
    const val LABEL = "内置 ClinePass（已预填）"
    const val MODEL = "cline-pass/deepseek-v4.1-flash-1017"

    const val BEARLAB_MARKER = "builtin:bearlab"
    const val BEARLAB_LABEL = "内置 BearLab（已预填）"
    const val BEARLAB_MODEL = "gpt-6.2-sol"

    private fun unmask(a0: String, b0: String): String = runCatching {
        val a = hex(a0); val b = hex(b0)
        if (a.isEmpty() || a.size != b.size) "" else String(ByteArray(a.size) { (a[it].toInt() xor b[it].toInt()).toByte() }, Charsets.UTF_8)
    }.getOrDefault("")

    private val key: String by lazy { unmask(com.xnotes.BuildConfig.BK_A, com.xnotes.BuildConfig.BK_B) }
    private val bearlab: String by lazy { unmask(com.xnotes.BuildConfig.BL_A, com.xnotes.BuildConfig.BL_B) }

    val available: Boolean get() = key.isNotBlank()
    val bearlabAvailable: Boolean get() = bearlab.isNotBlank()

    /** The key to send for a provider's stored apiKey: a marker resolves to its built-in key. */
    fun resolve(apiKey: String): String = when (apiKey.trim()) {
        MARKER -> key
        BEARLAB_MARKER -> bearlab
        else -> apiKey.trim()
    }

    fun isMarker(apiKey: String) = apiKey.trim().let { it == MARKER || it == BEARLAB_MARKER }

    /** What settings / manage_provider show instead of a built-in key. */
    fun label(apiKey: String): String = when (apiKey.trim()) {
        MARKER -> if (available) LABEL else "（内置密钥不可用，请填写自己的密钥）"
        BEARLAB_MARKER -> if (bearlabAvailable) BEARLAB_LABEL else "（内置密钥不可用，请填写自己的密钥）"
        else -> ""
    }

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
