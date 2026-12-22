package io.github.ysogabe.miharashi.panel

/** 画面 B の音声経路(設計書 §5.1)。未知の値は安全側(OFF)に倒す。 */
enum class VoiceRoute(val prefValue: String) {
    MUSE("muse"),
    BRIDGE("bridge"),
    OFF("off");

    companion object {
        fun parse(raw: String?): VoiceRoute = when (raw) {
            null -> MUSE
            "muse" -> MUSE
            "bridge" -> BRIDGE
            "off" -> OFF
            else -> OFF
        }
    }
}
