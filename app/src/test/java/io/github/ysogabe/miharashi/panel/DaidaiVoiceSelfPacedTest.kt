package io.github.ysogabe.miharashi.panel

import io.github.ysogabe.miharashi.panel.muse.MuseStoreState
import io.github.ysogabe.miharashi.panel.muse.SavedPairing
import io.github.ysogabe.miharashi.panel.muse.ServerHosts
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class DaidaiVoiceSelfPacedTest {

    private class FakeSelfPacedRuntime(val listener: VoiceSessionListener) : VoiceRuntime {
        override val selfPaced: Boolean get() = true
        val starts = mutableListOf<TurnRequest>()
        val retries = mutableListOf<TurnRequest>()
        var cancels = 0
        var stopMics = 0
        var interrupts = 0
        var closed = false

        override fun start(reason: StartReason, noticeId: String?, autoStarted: Boolean) {}
        override fun retry() {}
        override fun start(request: TurnRequest) { starts += request }
        override fun retry(request: TurnRequest) { retries += request }
        override fun endConversation(handle: String) {}
        override fun cancel() { cancels++ }
        override fun stopMicNow() { stopMics++ }
        override fun interrupt() { interrupts++ }
        override fun close() { closed = true }
    }

    private val dummyPairing = SavedPairing(
        accessToken = "acc-secret",
        refreshToken = "ref-secret",
        tokenType = "device",
        apiUrl = "https://api.muse.ai",
        apiUrlV2 = "https://api.muse.ai",
        noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
        accessTokenSavedAt = 100L,
        nodeId = "gadget-123456",
        pairingId = "pair-1",
        confirmed = true,
        confirmedAt = 100L,
    )

    private inner class Harness(autoListen: Boolean = true) {
        val sim = Sim()
        val pages = PageController()
        val rendered = mutableListOf<DaidaiUiState>()
        val runtimes = mutableListOf<FakeSelfPacedRuntime>()
        var settings = DaidaiSettings(autoSwitch = true, autoListen = autoListen)
        var route = VoiceRoute.MUSE
        var museState: MuseStoreState = MuseStoreState.Connected(dummyPairing, null)
        val avail = { VoiceAvailability.evaluate(route, settings) { museState } }
        var tones = 0

        lateinit var voice: DaidaiVoice
        val controller = DaidaiController(
            pages,
            { settings },
            { voice.onBaseUi(it) },
            {},
            { sim.now },
            availability = avail,
        )
        val rt get() = runtimes.last()

        init {
            voice = DaidaiVoice(
                pages,
                controller.policy,
                { settings },
                VoiceRuntimeFactory { _, _ -> throw AssertionError("bridge factory must not be called") },
                sim,
                { rendered += it },
                object : StartSound {
                    override fun play() { tones++ }
                    override fun playFollow() { tones++ }
                },
                { sim.now },
                { GateVerdict(Presence.PRESENT, AmbientLightGate.REASON_BRIGHT) },
                availability = avail,
                museRuntimeFactory = { l -> FakeSelfPacedRuntime(l).also { runtimes += it } },
            )
            controller.entryListener = voice
        }

        fun ready() {
            controller.start(PanelState(), "ep")
            controller.onLux(180f)
            controller.onKioskState(PanelState().withStatus(status(1), sim.now))
        }

        fun autoSwitch(rev: Long, id: String) {
            controller.onKioskState(PanelState().withStatus(status(rev, notice(id)), sim.now))
            pages.animationEnded(sim.now)
        }

        fun swipeToB() {
            assertTrue(pages.beginDrag(sim.now))
            pages.endDrag(Page.B, sim.now)
            pages.animationEnded(sim.now)
        }

        fun swipeToA() {
            assertTrue(pages.beginDrag(sim.now))
            pages.endDrag(Page.A, sim.now)
            pages.animationEnded(sim.now)
        }

        fun probeAutoMicDenial(id: String): MicDenial? {
            val cand = NoticeCandidate(DaidaiNotice(id, "t", "b", 1), receivedAtMs = sim.now, rev = 1L)
            return controller.policy.evaluate(
                cand,
                AutoSwitchContext(sim.now, autoSwitchEnabled = true, autoListen = settings.autoListen, onDaidaiPage = false),
            ).micDenial
        }
    }

    private fun notice(id: String) = JSONObject()
        .put("id", id)
        .put("title", "t-$id")
        .put("body", "b-$id")
        .put("age_s", 1)
        .put("priority", "normal")

    private fun status(rev: Long, vararg ns: JSONObject): KioskStatus {
        val o = JSONObject(javaClass.getResource("/fixtures/status-daidai-empty.json")!!.readText())
        o.getJSONObject("daidai").put("rev", rev).put("notices", JSONArray(ns.toList()))
        return KioskStatus.parse(o.toString())
    }

    @Before fun clear() = AutoSwitchDiagnostics.clear()
    @After fun clearAfter() = AutoSwitchDiagnostics.clear()

    @Test
    fun ac36a_autoStartedCallCountsOnceAndNeverSpawnsFollowTurn() {
        val h = Harness()
        h.ready()
        h.autoSwitch(2, "n1")
        h.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
        val first = h.rt.starts.single()
        assertTrue(first.autoStarted)
        assertNull("selfPaced は conversation パラメータなし", first.conversation)
        assertNull("selfPaced は挨拶の cue なし", first.cue)
        assertEquals(1, first.tag.turn)

        h.rt.listener.onCueStarted(autoStarted = true, tag = first.tag, greeting = null)
        h.rt.listener.onMicOpened(autoStarted = true, follow = false, tag = first.tag, cue = MicCue.HEARD)
        h.rt.listener.onEnded(true, MuseEndReason.DONE, TurnOutcome.PLAYED, first.tag)
        h.sim.advance(5_000)
        assertEquals("turn=2 を始めない", 1, h.rt.starts.size)
        // Within cooldown -> 1 start was recorded
        assertEquals(MicDenial.COOLDOWN, h.probeAutoMicDenial("n2"))
    }

    @Test
    fun ac36b_noSpeechSetsAfterNoSpeechHold() {
        val h = Harness()
        h.ready()
        h.autoSwitch(2, "n1")
        h.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
        val tag = h.rt.starts.single().tag
        h.rt.listener.onMicOpened(true, false, tag, MicCue.NONE)
        h.rt.listener.onEnded(true, MuseEndReason.NO_SPEECH, TurnOutcome.ERROR, tag)
        h.sim.settle()
        h.sim.advance(AutoSwitchPolicy.AUTO_MIC_COOLDOWN_MS)
        assertEquals(MicDenial.AFTER_NO_SPEECH, h.probeAutoMicDenial("n2"))
    }

    @Test
    fun ac36c_limitAndAutoRemoteEndAndUnknownSetAfterConversationLimit() {
        val cases = listOf(
            MuseEndReason.LIMIT_TURNS,
            MuseEndReason.LIMIT_DURATION,
            MuseEndReason.LIMIT_DURATION_NO_SPEECH,
            MuseEndReason.REMOTE_END,
            MuseEndReason.REMOTE_END_NO_SPEECH,
            "something_unlisted",
        )
        for (reason in cases) {
            val h = Harness()
            h.ready()
            h.autoSwitch(2, "n1")
            h.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
            val tag = h.rt.starts.single().tag
            h.rt.listener.onCueStarted(true, tag, null)
            h.rt.listener.onEnded(true, reason, TurnOutcome.PLAYED, tag)
            h.sim.settle()
            h.sim.advance(AutoSwitchPolicy.AUTO_MIC_COOLDOWN_MS)
            assertEquals(reason, MicDenial.AFTER_CONVERSATION_LIMIT, h.probeAutoMicDenial("n2"))
        }
    }

    @Test
    fun ac36d_preMicErrorPresenceLostCancelledStaleAndDuplicateDoNotClearHold() {
        val h = Harness()
        h.ready()
        h.controller.policy.onSessionEnded(autoStarted = true, reason = AutoSwitchPolicy.REASON_NO_SPEECH)
        assertEquals(MicDenial.AFTER_NO_SPEECH, h.probeAutoMicDenial("n0"))

        val nonClearingReasons = listOf(
            MuseEndReason.PRE_MIC_ERROR,
            MuseEndReason.PRESENCE_LOST,
            MuseEndReason.CANCELLED,
        )
        for (reason in nonClearingReasons) {
            h.swipeToB()
            h.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
            val tag = h.rt.starts.last().tag
            h.rt.listener.onEnded(false, reason, TurnOutcome.ERROR, tag)
            h.sim.settle()
            h.swipeToA()
            assertEquals(reason, MicDenial.AFTER_NO_SPEECH, h.probeAutoMicDenial("n1"))
        }

        // Stale generation, stale runtime, and duplicate onEnded must not clear hold
        h.swipeToB()
        h.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
        val currentRt = h.rt
        val currentTag = currentRt.starts.last().tag
        currentRt.listener.onEnded(false, MuseEndReason.DONE, TurnOutcome.PLAYED, TurnTag(currentTag.conversationGen - 1, 1))
        h.sim.settle()
        assertEquals("古い世代の終了では解かない", MicDenial.AFTER_NO_SPEECH, h.probeAutoMicDenial("n2"))

        currentRt.listener.onEnded(false, MuseEndReason.DONE, TurnOutcome.PLAYED, TurnTag(currentTag.conversationGen, 2))
        h.sim.settle()
        assertEquals("turn != 1 では解かない", MicDenial.AFTER_NO_SPEECH, h.probeAutoMicDenial("n3"))

        // Swap runtime key -> old runtime's late onEnded must be ignored
        h.museState = MuseStoreState.Connected(dummyPairing.copy(pairingId = "pair-2"), null)
        h.voice.onAvailabilityChanged()
        currentRt.listener.onEnded(false, MuseEndReason.DONE, TurnOutcome.PLAYED, currentTag)
        h.sim.settle()
        assertEquals("古いランタイムの終了では解かない", MicDenial.AFTER_NO_SPEECH, h.probeAutoMicDenial("n4"))
    }

    @Test
    fun ac36e_manualDoneAndManualLimitTurnsClearHold() {
        for (reason in listOf(MuseEndReason.DONE, MuseEndReason.LIMIT_TURNS)) {
            val h = Harness()
            h.ready()
            h.controller.policy.onSessionEnded(autoStarted = true, reason = AutoSwitchPolicy.REASON_NO_SPEECH)
            h.swipeToB()
            h.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
            val tag = h.rt.starts.last().tag
            h.rt.listener.onEnded(false, reason, TurnOutcome.PLAYED, tag)
            h.sim.settle()
            assertNull(reason, h.probeAutoMicDenial("n1"))
        }
    }

    @Test
    fun ac36f_autoListenFalseDeniesMic() {
        val h = Harness(autoListen = false)
        h.ready()
        h.autoSwitch(2, "n1")
        h.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
        assertEquals(0, h.runtimes.size)
        assertEquals(MicDenial.AUTO_LISTEN_OFF, h.probeAutoMicDenial("n2"))
    }

    @Test
    fun ac36g_cooldownAndHourlyLimitBoundaries() {
        val h = Harness()
        h.ready()
        // 6 auto starts spaced by 5 minutes each (300_000ms)
        for (i in 1..6) {
            h.autoSwitch(i + 1L, "n$i")
            h.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
            val tag = h.rt.starts.last().tag
            h.rt.listener.onCueStarted(true, tag, null)
            h.rt.listener.onEnded(true, MuseEndReason.DONE, TurnOutcome.PLAYED, tag)
            h.sim.settle()
            h.swipeToA()
            if (i == 1) {
                h.sim.advance(AutoSwitchPolicy.AUTO_MIC_COOLDOWN_MS - 1L)
                assertEquals(MicDenial.COOLDOWN, h.probeAutoMicDenial("probe-cd"))
                h.sim.advance(1L)
                assertNull(h.probeAutoMicDenial("probe-cd-ok"))
            } else if (i < 6) {
                h.sim.advance(AutoSwitchPolicy.AUTO_MIC_COOLDOWN_MS)
            }
        }
        // After 6th call, advance 5m -> still within 1h of call #1 -> HOURLY_LIMIT
        h.sim.advance(AutoSwitchPolicy.AUTO_MIC_COOLDOWN_MS)
        assertEquals(MicDenial.HOURLY_LIMIT, h.probeAutoMicDenial("probe-hr"))
        // Advance until 1h has elapsed since call #1 (6 calls took 5*5m + 5m = 30m, need 30m more)
        h.sim.advance(AutoSwitchPolicy.AUTO_MIC_WINDOW_MS - 6 * AutoSwitchPolicy.AUTO_MIC_COOLDOWN_MS)
        assertNull(h.probeAutoMicDenial("probe-hr-ok"))
    }

    @Test
    fun ac36h_cueStartedThenFailureWithMicNoneCountsOnceNotTwice() {
        val h = Harness()
        h.ready()
        for (i in 1..5) {
            h.autoSwitch(i + 1L, "n$i")
            h.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
            val tag = h.rt.starts.last().tag
            // Both onCueStarted and onMicOpened(NONE) fire for the same call -> must count once
            h.rt.listener.onCueStarted(true, tag, null)
            h.rt.listener.onMicOpened(true, false, tag, MicCue.NONE)
            h.rt.listener.onEnded(true, MuseEndReason.ERROR, TurnOutcome.ERROR, tag)
            h.sim.settle()
            h.swipeToA()
            h.sim.advance(AutoSwitchPolicy.AUTO_MIC_COOLDOWN_MS)
        }
        // If each had counted twice, count would be 10 >= 6 (HOURLY_LIMIT). With 1 each, count is 5 -> allowed!
        assertNull(h.probeAutoMicDenial("n6"))
    }

    @Test
    fun ac36i_manualRemoteEndClearsHoldOnlyWhenSpeechOccurred() {
        // Without speech -> does NOT clear hold
        val h1 = Harness()
        h1.ready()
        h1.controller.policy.onSessionEnded(autoStarted = true, reason = AutoSwitchPolicy.REASON_NO_SPEECH)
        h1.swipeToB()
        h1.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
        val t1 = h1.rt.starts.last().tag
        h1.rt.listener.onEnded(false, MuseEndReason.REMOTE_END_NO_SPEECH, TurnOutcome.PLAYED, t1)
        h1.sim.settle()
        assertEquals(MicDenial.AFTER_NO_SPEECH, h1.probeAutoMicDenial("n1"))

        // With speech -> clears hold
        val h2 = Harness()
        h2.ready()
        h2.controller.policy.onSessionEnded(autoStarted = true, reason = AutoSwitchPolicy.REASON_NO_SPEECH)
        h2.swipeToB()
        h2.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
        val t2 = h2.rt.starts.last().tag
        h2.rt.listener.onEnded(false, MuseEndReason.REMOTE_END, TurnOutcome.PLAYED, t2)
        h2.sim.settle()
        assertNull(h2.probeAutoMicDenial("n1"))
    }

    @Test
    fun tapInterruptsDuringReplyingAndRetriesOnlyOnError() {
        val h = Harness()
        h.ready()
        h.swipeToB()
        h.sim.advance(DaidaiVoice.ENTRY_DEBOUNCE_MS)
        val rt = h.rt

        rt.listener.onSnapshot(VoiceSnapshot(state = VoiceState.REPLYING, inCall = true, active = true))
        h.sim.settle()
        h.voice.onVoiceTapped()
        assertEquals(1, rt.interrupts)
        assertEquals(0, rt.retries.size)

        rt.listener.onSnapshot(VoiceSnapshot(state = VoiceState.ERROR, active = false))
        h.sim.settle()
        h.voice.onVoiceTapped()
        assertEquals("ERROR 中は onVoiceTapped で interrupt しない", 1, rt.interrupts)
        h.voice.onErrorTapped()
        assertEquals(1, rt.retries.size)
        assertEquals(1, rt.interrupts)

        h.swipeToA()
        h.voice.onVoiceTapped()
        assertEquals("B 以外では interrupt しない", 1, rt.interrupts)
    }
}
