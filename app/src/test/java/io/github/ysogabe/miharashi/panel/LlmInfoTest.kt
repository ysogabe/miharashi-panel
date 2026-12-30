package io.github.ysogabe.miharashi.panel

import android.graphics.Bitmap
import android.graphics.Canvas
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** ローカル LLM の要約(miharashi #55)。読み取り、文言、操作盤への描画。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LlmInfoTest {
    private fun parse(json: String) = LlmInfo.parse(JSONObject("""{"llm":$json}""").opt("llm"))
    private fun summary(json: String) = parse(json)!!.summary()

    @Test fun readsTheBlockFromStatus() {
        assertEquals(LlmInfo(LlmState.OK), KioskStatus.parse(fixture("status-llm.json")).llm)
        assertNull("llm を返さない古い本体", KioskStatus.parse(fixture("status-rotation-off.json")).llm)
        assertNull(parse("null"))
    }

    @Test fun summarizesEachState() {
        assertEquals(LlmSummary("LLM 正常", LlmTone.OK), summary("""{"state":"ok","active":null,"paused":false,"faults":[]}"""))
        assertEquals(
            LlmSummary("LLM 実行中 big-model(常駐は一時停止中)", LlmTone.OK),
            summary("""{"state":"ok","active":"big-model","paused":true,"faults":[]}"""),
        )
        assertEquals(LlmSummary("LLM 実行中 big-model", LlmTone.OK), summary("""{"state":"ok","active":"big-model"}"""))
        assertEquals(
            "予定どおりの一時停止は異常にしない",
            LlmSummary("LLM 常駐は一時停止中", LlmTone.IDLE), summary("""{"state":"ok","paused":true}"""),
        )
        assertEquals(
            LlmSummary("LLM 要確認: 音声・画像・判定・埋め込み・other", LlmTone.WARN),
            summary("""{"state":"warn","faults":["speech","vl","decision","embed","other"]}"""),
        )
        assertEquals(
            LlmSummary("LLM 要確認: 音声  実行中 big-model", LlmTone.WARN),
            summary("""{"state":"warn","active":"big-model","paused":true,"faults":["speech"]}"""),
        )
        assertEquals(LlmSummary("LLM 要確認: 状態が古いか不明", LlmTone.WARN), summary("""{"state":"warn","faults":[]}"""))
        assertEquals(LlmSummary("LLM 取得できない", LlmTone.WARN), summary("""{"state":"unavailable","active":null,"paused":false,"faults":[]}"""))
    }

    @Test fun saysRespondingOnlyWhenTheKioskKnows() {
        fun text(responding: String) = summary("""{"state":"ok","active":"big-model","paused":true$responding}""").text
        assertEquals("LLM 応答中 big-model(常駐は一時停止中)", text(""","responding":["big-model"]"""))
        assertEquals("LLM 待機中 big-model(常駐は一時停止中)", text(""","responding":[]"""))
        assertEquals("別のモデルの応答を、このモデルのものにしない", "LLM 待機中 big-model(常駐は一時停止中)", text(""","responding":["other"]"""))
        for (unknown in listOf("", ""","responding":null""", ""","responding":true"""))
            assertEquals("LLM 実行中 big-model(常駐は一時停止中)", text(unknown))
        assertEquals("LLM 正常", summary("""{"state":"ok","responding":[]}""").text)
    }

    @Test fun brokenBlocksNeverLookHealthyNorBreakTheStatus() {
        for (bad in listOf("\"ok\"", "[]", "3", "{}", """{"state":"great"}""", """{"state":1}""", """{"state":null}""")) {
            assertEquals(bad, LlmInfo(LlmState.UNAVAILABLE), parse(bad))
            val json = fixture("status-llm.json").replace(Regex("\"llm\":\\{[^}]*\\}"), "\"llm\":$bad")
            val s = KioskStatus.parse(json)
            assertEquals(LlmState.UNAVAILABLE, s.llm?.state)
            assertEquals("photo", s.currentScreen?.id)
        }
        assertEquals(
            "型の違う項目は無いものとして扱う",
            LlmInfo(LlmState.WARN, faults = listOf("speech")),
            parse("""{"state":"warn","active":5,"paused":"yes","faults":[1,null,"speech","speech",""]}"""),
        )
        assertEquals("state と食い違っても異常は隠さない", LlmTone.WARN, summary("""{"state":"ok","faults":["vl"]}""").tone)
        val long = parse("""{"state":"warn","active":"a\nb\u202e${"x".repeat(500)}","faults":[${(1..50).joinToString(",") { "\"f$it\"" }}]}""")!!
        assertEquals(LlmInfo.MAX_NAME, long.active!!.length)
        assertTrue(long.active!!.startsWith("abx"))
        assertEquals(LlmInfo.MAX_FAULTS, long.faults.size)
    }

    private val base = KioskStatus.parse(fixture("status-llm.json"))

    /** `LLM_SHOTS` に置き場所を指定すると、描いた画面を PNG でも残す */
    private fun draw(status: KioskStatus, name: String? = null, now: Long = 0, error: String? = null): IntArray {
        val v = PanelView(RuntimeEnvironment.getApplication(), { _, _ -> }, {}, monotonicMs = { now }, epochMs = { 0L })
        v.layout(0, 0, 960, 480)
        v.configured = true
        v.wifi = true
        v.state = PanelState().withStatus(status, 0L).let { s -> error?.let(s::withError) ?: s }
        val bitmap = Bitmap.createBitmap(960, 480, Bitmap.Config.ARGB_8888)
        v.draw(Canvas(bitmap))
        val dir = System.getenv("LLM_SHOTS")
        if (dir != null && name != null) File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        return IntArray(960 * 480).also { bitmap.getPixels(it, 0, 960, 0, 0, 960, 480); bitmap.recycle() }
    }

    @Test fun drawsOnlyInItsOwnLineOfTheCard() {
        val without = draw(base.copy(llm = null))
        val long = "m".repeat(LlmInfo.MAX_NAME)
        val cases = mapOf(
            "ok" to LlmInfo(LlmState.OK),
            "active" to LlmInfo(LlmState.OK, active = "big-model-q4_k_m", paused = true, responding = listOf("big-model-q4_k_m")),
            "paused" to LlmInfo(LlmState.OK, paused = true),
            "warn" to LlmInfo(LlmState.WARN, faults = listOf("speech", "vl")),
            "unavailable" to LlmInfo(LlmState.UNAVAILABLE),
            "long" to LlmInfo(LlmState.WARN, active = long, paused = true, responding = listOf(long), faults = List(LlmInfo.MAX_FAULTS) { "$it$long" }),
        )
        for ((name, llm) in cases) {
            val px = draw(base.copy(llm = llm), name)
            val changed = px.indices.filter { px[it] != without[it] }
            assertTrue("$name: 行が出る", changed.size > 200)
            for (i in changed) assertTrue("$name: 行の外は変わらない(${i % 960},${i / 960})", i % 960 in 232..692 && i / 960 in 164..193)
        }
        // 巡回の一時停止中・巡回なしの本体でも描ける
        draw(base.copy(llm = LlmInfo(LlmState.OK), rotation = null), "no-rotation")
    }

    @Test fun givesWayToErrorsAndTheMenu() {
        val llm = LlmInfo(LlmState.WARN, faults = listOf("speech"))
        assertArrayEquals("メニュー中", draw(base.copy(llm = null, menu = 1)), draw(base.copy(llm = llm, menu = 1)))
        val later = PanelState.STALE_MS + 1
        assertArrayEquals(
            "通信エラー中",
            draw(base.copy(llm = null), now = later, error = "接続できない"), draw(base.copy(llm = llm), "offline", now = later, error = "接続できない"),
        )
    }
}
