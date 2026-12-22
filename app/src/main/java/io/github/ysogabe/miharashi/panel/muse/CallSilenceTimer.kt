// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45, MIT License).
// See THIRD_PARTY_NOTICES.md for license details and docs/muse-direct/design.md §3.6 for Panel-specific changes.
package io.github.ysogabe.miharashi.panel.muse

/** One timer per call. Only the watchdog publishes countdown changes. */
internal class CallSilenceTimer(private val onCountdown: (Int) -> Unit) {
    private var timeoutMs = 7_000L
    private var sinceMs: Long? = null
    private var displayed = 0

    @Synchronized
    fun speech() {
        timeoutMs = 15_000L
        sinceMs = null
    }

    @Synchronized
    fun reply(text: String) {
        val end = text.trimEnd { it.isWhitespace() || it in "。.!！…」』）”" }
        timeoutMs = if (end.endsWith('?') || end.endsWith('？') || end.endsWith("ですか") ||
            end.endsWith("ますか") || end.endsWith("しょうか")) 30_000L else 15_000L
        sinceMs = null
    }

    @Synchronized
    fun expired(busy: Boolean, nowMs: Long = System.nanoTime() / 1_000_000): Boolean {
        if (busy) {
            sinceMs = null
            if (timeoutMs == 7_000L) timeoutMs = 15_000L
        } else if (sinceMs == null) {
            sinceMs = nowMs
        }
        val remaining = timeoutMs - (nowMs - (sinceMs ?: nowMs))
        val seconds = if (remaining in 1..5_000L) ((remaining + 999) / 1000).toInt() else 0
        if (seconds != displayed && remaining > 0) {
            displayed = seconds
            onCountdown(seconds)
        }
        return remaining <= 0
    }
}
