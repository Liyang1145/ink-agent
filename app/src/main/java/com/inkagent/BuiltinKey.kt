package com.inkagent

/**
 * Built-in ClinePass key (v0.6.27). CI injects it from a repository secret at build time (never committed);
 * it is stored XOR-masked in BuildConfig and only unmasked in memory when a request is made. In settings
 * the provider shows as 「内置 ClinePass（已预填）」 and the key itself is never displayed or exported.
 */
object BuiltinKey {
    /** Stored in place of a real key in the provider's apiKey field (prefs hold only this marker). */
    const val MARKER = "builtin:clinepass"
    const val LABEL = "内置 ClinePass（已预填）"
    const val MODEL = "cline-pass/deepseek-v4.1-flash-1017"

    private val key: String by lazy {
        runCatching {
            val a = hex(com.xnotes.BuildConfig.BK_A); val b = hex(com.xnotes.BuildConfig.BK_B)
            if (a.isEmpty() || a.size != b.size) "" else String(ByteArray(a.size) { (a[it].toInt() xor b[it].toInt()).toByte() }, Charsets.UTF_8)
        }.getOrDefault("")
    }

    val available: Boolean get() = key.isNotBlank()

    /** The key to send for a provider's stored apiKey: the marker resolves to the built-in key. */
    fun resolve(apiKey: String): String = if (apiKey.trim() == MARKER) key else apiKey.trim()

    fun isMarker(apiKey: String) = apiKey.trim() == MARKER

    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
}
