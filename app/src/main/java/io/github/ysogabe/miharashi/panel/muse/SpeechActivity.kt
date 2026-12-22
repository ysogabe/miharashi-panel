// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45, MIT License).
// See THIRD_PARTY_NOTICES.md for license details and docs/muse-direct/design.md §3.6 for Panel-specific changes.
package io.github.ysogabe.miharashi.panel.muse

// Only controls call timeouts. Never discard quiet PCM based on this estimate.
internal class SpeechActivity(private val frameMs: Long) {
    private var durationMs = 0L

    fun update(rms: Int): Boolean {
        // Echo Show 5: idle RMS around 20–60, quiet speech around 150–250.
        durationMs = if (rms >= 120) durationMs + frameMs else 0L
        return durationMs >= 80
    }

    fun reset() {
        durationMs = 0
    }
}
