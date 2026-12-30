package io.github.ysogabe.miharashi.panel

import org.json.JSONArray
import org.json.JSONObject

/** `llm.state`。知らない値と壊れたブロックは UNAVAILABLE(「正常」に倒さない)。 */
enum class LlmState { OK, WARN, UNAVAILABLE }

/** 要約の色分け。IDLE は異常ではない一時停止 */
enum class LlmTone { OK, IDLE, WARN }

/** 操作盤に 1 行で出す要約 */
data class LlmSummary(val text: String, val tone: LlmTone)

/**
 * status の任意の `llm` ブロック(ローカル LLM の要約。miharashi #55)。表示だけに使い、パネルからは操作しない。
 * 外部入力なので、名前は制御文字を除いて長さを切ってある。
 */
data class LlmInfo(
    val state: LlmState,
    /** 動いているオンデマンドのモデルの id。無ければ null */
    val active: String? = null,
    /** GPU を譲るために止めてある常駐があるか(予定どおりの停止で、異常ではない) */
    val paused: Boolean = false,
    /** 異常のある id */
    val faults: List<String> = emptyList(),
    /** 応答している最中のモデルの id。本体が分からない(古い本体を含む)ときは null で、「応答中」とも「待機中」とも言わない */
    val responding: List<String>? = null,
) {
    /** 大事なものを先に置く(幅に収まらないときは後ろから切れる) */
    fun summary(): LlmSummary {
        if (state == LlmState.UNAVAILABLE) return LlmSummary("LLM 取得できない", LlmTone.WARN)
        val running = active?.let {
            when (responding?.contains(it)) {
                true -> "応答中 $it"
                false -> "待機中 $it"
                null -> "実行中 $it"
            }
        }
        if (state == LlmState.WARN || faults.isNotEmpty()) {
            // 異常の id が無い warn は、値が古いか、状態の分からない常駐があるとき
            val what = if (faults.isEmpty()) "状態が古いか不明" else faults.joinToString("・") { PURPOSES[it] ?: it }
            return LlmSummary("LLM 要確認: $what" + (running?.let { "  $it" } ?: ""), LlmTone.WARN)
        }
        return when {
            running != null -> LlmSummary("LLM $running" + if (paused) "(常駐は一時停止中)" else "", LlmTone.OK)
            paused -> LlmSummary("LLM 常駐は一時停止中", LlmTone.IDLE)
            else -> LlmSummary("LLM 正常", LlmTone.OK)
        }
    }

    companion object {
        const val MAX_NAME = 64
        const val MAX_FAULTS = 8

        /** 常駐の用途の名前。本体の LOCAL LLM の画面と同じ。知らない id はそのまま出す */
        private val PURPOSES = mapOf("speech" to "音声", "vl" to "画像", "decision" to "判定", "embed" to "埋め込み")

        /** `llm` の値を読む。無い(古い本体か、本体で無効)なら null。壊れていれば UNAVAILABLE で、status 全体は失敗させない */
        fun parse(value: Any?): LlmInfo? {
            if (value == null || value == JSONObject.NULL) return null
            val o = value as? JSONObject
            val state = when (o?.opt("state")) {
                "ok" -> LlmState.OK
                "warn" -> LlmState.WARN
                else -> null
            }
            if (o == null || state == null) return LlmInfo(LlmState.UNAVAILABLE)
            return LlmInfo(
                state = state,
                active = name(o.opt("active")),
                paused = o.opt("paused") == true,
                faults = names(o.opt("faults")) ?: emptyList(),
                responding = names(o.opt("responding")),
            )
        }

        /** 配列でなければ null */
        private fun names(v: Any?): List<String>? = (v as? JSONArray)?.let { a ->
            (0 until minOf(a.length(), MAX_FAULTS)).mapNotNull { name(a.opt(it)) }.distinct()
        }

        private fun name(v: Any?): String? =
            DaidaiInfo.sanitize(v as? String, MAX_NAME, keepNewlines = false).ifEmpty { null }
    }
}
