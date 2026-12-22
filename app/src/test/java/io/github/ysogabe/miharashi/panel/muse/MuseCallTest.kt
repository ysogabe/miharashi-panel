package io.github.ysogabe.miharashi.panel.muse

import io.github.ysogabe.miharashi.panel.AmbientLightGate
import io.github.ysogabe.miharashi.panel.AudioSource
import io.github.ysogabe.miharashi.panel.GateVerdict
import io.github.ysogabe.miharashi.panel.MicCue
import io.github.ysogabe.miharashi.panel.MuseEndReason
import io.github.ysogabe.miharashi.panel.Presence
import io.github.ysogabe.miharashi.panel.ReplyPlayer
import io.github.ysogabe.miharashi.panel.SessionWorker
import io.github.ysogabe.miharashi.panel.Sim
import io.github.ysogabe.miharashi.panel.StartReason
import io.github.ysogabe.miharashi.panel.TurnOutcome
import io.github.ysogabe.miharashi.panel.TurnRequest
import io.github.ysogabe.miharashi.panel.TurnTag
import io.github.ysogabe.miharashi.panel.VoiceErrorCode
import io.github.ysogabe.miharashi.panel.VoiceLimits
import io.github.ysogabe.miharashi.panel.VoicePrepPhase
import io.github.ysogabe.miharashi.panel.VoiceSessionListener
import io.github.ysogabe.miharashi.panel.VoiceSnapshot
import io.github.ysogabe.miharashi.panel.VoiceState
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class MuseCallTest {

    private val secretAccess = "CANARY_ACCESS_TOKEN_987"
    private val secretRefresh = "CANARY_REFRESH_TOKEN_654"
    private val secretVmTok = "CANARY_VM_TOKEN_321"
    private val secretText = "CANARY_TRANSCRIPT_TEXT"

    private val defaultPairing = SavedPairing(
        accessToken = secretAccess,
        refreshToken = secretRefresh,
        tokenType = "device",
        apiUrl = "https://api.muse.ai",
        apiUrlV2 = "https://api.muse.ai",
        noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
        accessTokenSavedAt = 1_000L,
        nodeId = "gadget-123456",
        pairingId = "pair-1",
        confirmed = true,
        confirmedAt = 1_000L,
    )

    private val defaultVm = MuseVmEntry(
        vmUrl = "wss://vm1.metaaivm.com",
        vmAuthToken = secretVmTok,
        vmName = "secret-vm-name",
        vmId = "vm-1",
        isDefault = true,
    )

    private class FakeHandle(val log: MutableList<String>) : MuseCallHandle {
        var bargeIns = 0
        val hangups = mutableListOf<String>()
        var onEvent: ((VoiceCallEvent) -> Unit)? = null
        var onFinished: ((MuseCallHandleResult) -> Unit)? = null
        override fun bargeIn() { bargeIns++; log += "bargeIn" }
        override fun hangup(reason: String) { hangups += reason; log += "hangup:$reason" }
    }

    private class FakeAudio(
        val log: MutableList<String>,
        private val onStartHook: (() -> Unit)? = null,
        private val failWith: VoiceErrorCode? = null,
    ) : AudioSource {
        var startCalls = 0
        var stopCalls = 0
        @Volatile override var recording = false
        private var pcmCb: ((ByteArray) -> Unit)? = null

        override fun start(onPcm: (ByteArray) -> Unit, onError: (VoiceErrorCode) -> Unit) =
            start(onPcm, onError) { true }

        override fun start(onPcm: (ByteArray) -> Unit, onError: (VoiceErrorCode) -> Unit, isCurrent: () -> Boolean) {
            startCalls++
            log += "audio.start"
            pcmCb = onPcm
            onStartHook?.invoke()
            if (failWith != null) {
                onError(failWith)
                recording = false
                return
            }
            if (!isCurrent()) {
                recording = false
                return
            }
            recording = true
        }

        override fun stop() {
            stopCalls++
            log += "audio.stop"
            recording = false
        }

        fun emitSound(amp: Short = 600) {
            val bb = ByteBuffer.allocate(1920).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until 960) bb.putShort(if (i % 2 == 0) amp else (-amp).toShort())
            pcmCb?.invoke(bb.array())
        }
    }

    private class FakeSink(val log: MutableList<String>) : VoicePcmSink {
        override val queueCapacityBytes = 240_000
        override var queuedBytes = 0
        var flushes = 0
        override fun writePcm(pcm: ByteArray, responseId: String?): Int {
            queuedBytes += pcm.size
            return queuedBytes
        }
        override fun flushPcm(): Int {
            flushes++
            log += "sink.flush"
            val d = queuedBytes
            queuedBytes = 0
            return d
        }
    }

    private class FakeChime(
        val log: MutableList<String>,
        var autoResult: Boolean? = true,
        var throwsOnPlay: Boolean = false,
    ) : ReplyPlayer {
        var plays = 0
        var stops = 0
        var lastDone: ((Boolean) -> Unit)? = null
        override fun play(wav: ByteArray, onDone: (Boolean) -> Unit) {
            plays++
            log += "chime.play"
            if (throwsOnPlay) throw IllegalStateException("chime boom")
            lastDone = onDone
            autoResult?.let { onDone(it) }
        }
        override fun stop() {
            stops++
            log += "chime.stop"
        }
    }

    private class FakeListener : VoiceSessionListener {
        val snaps = mutableListOf<VoiceSnapshot>()
        val cues = mutableListOf<Pair<Boolean, TurnTag>>()
        val mics = mutableListOf<MicCue>()
        val ends = mutableListOf<Triple<Boolean, String, TurnOutcome>>()
        override fun onSnapshot(snapshot: VoiceSnapshot) { snaps += snapshot }
        override fun onMicOpened(autoStarted: Boolean, follow: Boolean, tag: TurnTag) =
            onMicOpened(autoStarted, follow, tag, MicCue.NONE)
        override fun onMicOpened(autoStarted: Boolean, follow: Boolean, tag: TurnTag, cue: MicCue) { mics += cue }
        override fun onCueStarted(autoStarted: Boolean, tag: TurnTag, greeting: io.github.ysogabe.miharashi.panel.CueChoice?) {
            cues += autoStarted to tag
        }
        override fun onEnded(autoStarted: Boolean, reason: String, outcome: TurnOutcome, tag: TurnTag) {
            ends += Triple(autoStarted, reason, outcome)
        }
    }

    private inner class Rig(
        var audioFactory: (() -> FakeAudio)? = null,
        var chimeAutoResult: Boolean? = true,
        var chimeThrows: Boolean = false,
    ) {
        val sim = Sim()
        val log = mutableListOf<String>()
        val handles = mutableListOf<FakeHandle>()
        val audios = mutableListOf<FakeAudio>()
        val sink = FakeSink(log)
        val chime = FakeChime(log, chimeAutoResult, chimeThrows)
        val listener = FakeListener()
        var presence = GateVerdict(Presence.PRESENT, AmbientLightGate.REASON_BRIGHT)
        var presenceChecks = 0

        var ensureFreshFn: () -> RefreshOutcome = { RefreshOutcome.Fresh(defaultPairing) }
        var forceRefreshFn: (String, String) -> RefreshOutcome = { _, _ -> RefreshOutcome.Fresh(defaultPairing) }
        var storeStateFn: () -> MuseStoreState = { MuseStoreState.Connected(defaultPairing, null) }
        var fetchVmsFn: (String, String) -> Pair<List<MuseVmEntry>, Int?> = { _, _ -> listOf(defaultVm) to 200 }
        var wakeVmFn: (String, String, String) -> WakeVmAnswer = { _, _, _ -> WakeVmAnswer(200) }
        var wakeCalls = 0
        var fetchCalls = 0
        var forceRefreshCalls = 0

        private val syncWorker = object : SessionWorker {
            override fun <T> run(call: () -> T, deliver: (Result<T>) -> Unit) {
                val res = runCatching(call)
                sim.post { deliver(res) }
            }
        }

        val backend = object : MuseCallBackend {
            override fun ensureFreshToken() = ensureFreshFn()
            override fun forceRefreshTokenAfter401(pairingId: String, failedRefreshSha256: String): RefreshOutcome {
                forceRefreshCalls++
                return forceRefreshFn(pairingId, failedRefreshSha256)
            }
            override fun currentStoreState() = storeStateFn()
            override fun fetchVms(accessToken: String, apiRoot: String): Pair<List<MuseVmEntry>, Int?> {
                fetchCalls++
                return fetchVmsFn(accessToken, apiRoot)
            }
            override fun wakeVm(accessToken: String, vmId: String, apiRoot: String): WakeVmAnswer {
                wakeCalls++
                return wakeVmFn(accessToken, vmId, apiRoot)
            }
            override fun openCallHandle(
                pairing: SavedPairing,
                vm: MuseVmEntry,
                deviceId: String,
                source: VoicePcmSource,
                sink: VoicePcmSink,
                onEvent: (VoiceCallEvent) -> Unit,
                onFinished: (MuseCallHandleResult) -> Unit,
                onTransportConnected: () -> Unit,
            ): MuseCallHandle {
                val h = FakeHandle(log)
                h.onEvent = onEvent
                h.onFinished = onFinished
                handles += h
                return h
            }
        }

        val call = MuseCall(
            backend = backend,
            audioSourceFactory = { (audioFactory?.invoke() ?: FakeAudio(log)).also { audios += it } },
            sink = sink,
            chimePlayer = chime,
            clock = sim,
            scheduler = sim,
            worker = syncWorker,
            listener = listener,
            checkPresenceOnMain = { cb -> presenceChecks++; cb(presence) },
            deviceIdProvider = { "hatch-link:02:00:00:00:00:01" },
            chimeWav = { ByteArray(44) },
            wakeBackoffMs = 500L,
            runCleanupAsync = { block -> runBlocking { block() } },
        )

        val audio get() = audios.last()
        val handle get() = handles.last()
        val lastSnap get() = listener.snaps.last()

        fun start(autoStarted: Boolean = false, tag: TurnTag = TurnTag(1, 1)) {
            call.start(TurnRequest(if (autoStarted) StartReason.NOTIFICATION else StartReason.SWIPE, null, autoStarted, tag = tag))
            sim.settle()
        }

        fun ackBrainNotice() {
            val tok = lastSnap.brainAck
            assertNotEquals(0, tok)
            call.brainNoticeDrawn(tok)
            sim.settle()
        }

        fun reachListening(autoStarted: Boolean = false) {
            start(autoStarted)
            handle.onEvent?.invoke(VoiceCallEvent.Ready)
            sim.settle()
            ackBrainNotice()
            sim.advance(VoiceLimits.CUE_ECHO_WAIT_MS)
            assertEquals(VoiceState.LISTENING, lastSnap.state)
            assertTrue(lastSnap.micActive)
        }

        fun doOneReplyTurn(id: String, text: String = "はい、わかりました", audioReply: Boolean = true) {
            handle.onEvent?.invoke(VoiceCallEvent.ResponseCreated(id))
            handle.onEvent?.invoke(VoiceCallEvent.TranscriptDelta(id, text))
            if (audioReply) handle.onEvent?.invoke(VoiceCallEvent.ResponseAudioAccepted(id))
            handle.onEvent?.invoke(VoiceCallEvent.TranscriptDone(id, text))
            handle.onEvent?.invoke(VoiceCallEvent.ResponseDone(id))
            if (audioReply) handle.onEvent?.invoke(VoiceCallEvent.PlaybackDrained(id))
            sim.settle()
        }
    }

    @Test
    fun ac30_fullLifecycleTextOnlyFragmentedWakeAndAuthHandling() {
        // 1. Happy path with VM wake 1x, hearing, transcript, throttled deltas, audio + text-only turn
        val r = Rig()
        r.start()
        assertEquals(VoicePrepPhase.CONNECTING, r.lastSnap.prepPhase)
        assertTrue(r.lastSnap.inCall)
        assertEquals(MuseCall.MUSE_BRAIN, r.lastSnap.brain)

        // First wss attempt returns Unreachable -> WAKING_VM + 1x wakeVm + retry
        r.handle.onFinished?.invoke(MuseCallHandleResult.Unreachable)
        r.sim.settle()
        assertEquals(1, r.wakeCalls)
        assertEquals(VoicePrepPhase.WAKING_VM, r.lastSnap.prepPhase)
        r.sim.advance(500L)
        assertEquals(2, r.handles.size)

        r.handle.onEvent?.invoke(VoiceCallEvent.Ready)
        r.sim.settle()
        r.ackBrainNotice()
        r.sim.advance(VoiceLimits.CUE_ECHO_WAIT_MS)
        assertEquals(VoiceState.LISTENING, r.lastSnap.state)
        assertEquals(listOf(MicCue.HEARD), r.listener.mics)
        assertEquals(1, r.listener.cues.size)

        // Hearing + user transcript
        r.handle.onEvent?.invoke(VoiceCallEvent.SpeechStarted)
        r.handle.onEvent?.invoke(VoiceCallEvent.UserTranscript("こんにちは"))
        r.sim.settle()
        assertEquals(VoiceState.HEARING, r.lastSnap.state)
        assertEquals("こんにちは", r.lastSnap.transcript)

        // Waiting
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseCreated("r1"))
        r.sim.settle()
        assertEquals(VoiceState.WAITING, r.lastSnap.state)
        assertTrue("inCall stays true in WAITING", r.lastSnap.inCall)

        // Throttled deltas (<= 5 Hz): 10 rapid deltas within 100ms emit immediately once on entering REPLYING, then flush at 200ms
        val beforeDelta = r.listener.snaps.size
        repeat(10) { i ->
            r.handle.onEvent?.invoke(VoiceCallEvent.TranscriptDelta("r1", "$i"))
            r.sim.advance(10L)
        }
        val duringThrottle = r.listener.snaps.size - beforeDelta
        assertTrue("delta redraws throttled: $duringThrottle", duringThrottle <= 2)
        r.sim.advance(200L)
        assertEquals("0123456789", r.lastSnap.reply)
        assertTrue("inCall stays true in REPLYING", r.lastSnap.inCall)

        // Audio turn waits for BOTH ResponseDone and PlaybackDrained
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseAudioAccepted("r1"))
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseDone("r1"))
        r.sim.settle()
        assertEquals(VoiceState.REPLYING, r.lastSnap.state)
        r.handle.onEvent?.invoke(VoiceCallEvent.PlaybackDrained("r1"))
        r.sim.settle()
        assertEquals(VoiceState.LISTENING, r.lastSnap.state)

        // Text-only turn advances immediately on ResponseDone
        r.doOneReplyTurn("r2", "文字だけです", audioReply = false)
        assertEquals(VoiceState.LISTENING, r.lastSnap.state)

        // 2. Second Unreachable fails with VM_WAKE
        val rWakeFail = Rig()
        rWakeFail.start()
        rWakeFail.handle.onFinished?.invoke(MuseCallHandleResult.Unreachable)
        rWakeFail.sim.settle()
        rWakeFail.sim.advance(500L)
        rWakeFail.handle.onFinished?.invoke(MuseCallHandleResult.Unreachable)
        rWakeFail.sim.settle()
        assertEquals(1, rWakeFail.wakeCalls)
        assertEquals(MuseErrorKind.VM_WAKE, rWakeFail.lastSnap.museError)
        assertEquals(MuseEndReason.PRE_MIC_ERROR, rWakeFail.listener.ends.single().second)

        // 3. /fetch_vms 401 -> force refresh 401 -> INVALIDATED_24H
        val r401Inv = Rig()
        r401Inv.fetchVmsFn = { _, _ -> emptyList<MuseVmEntry>() to 401 }
        r401Inv.forceRefreshFn = { _, _ -> RefreshOutcome.Invalidated }
        r401Inv.storeStateFn = { MuseStoreState.Invalidated(defaultPairing.copy(invalidated = true), null, within24hOfConfirm = true) }
        r401Inv.start()
        assertEquals(1, r401Inv.forceRefreshCalls)
        assertEquals(MuseErrorKind.INVALIDATED_24H, r401Inv.lastSnap.museError)

        // 4. /fetch_vms 401 -> force refresh NetworkError -> NETWORK (not invalidated)
        val r401Net = Rig()
        r401Net.fetchVmsFn = { _, _ -> emptyList<MuseVmEntry>() to 401 }
        r401Net.forceRefreshFn = { _, _ -> RefreshOutcome.NetworkError }
        r401Net.start()
        assertEquals(1, r401Net.forceRefreshCalls)
        assertEquals(MuseErrorKind.NETWORK, r401Net.lastSnap.museError)

        // 5. wss 401 -> refetch once -> 2nd 401 fails NETWORK (MUST NOT invalidate)
        val rWss401 = Rig()
        rWss401.start()
        rWss401.handle.onFinished?.invoke(MuseCallHandleResult.AuthRejected)
        rWss401.sim.settle()
        assertEquals(2, rWss401.fetchCalls)
        assertEquals(2, rWss401.handles.size)
        rWss401.handle.onFinished?.invoke(MuseCallHandleResult.AuthRejected)
        rWss401.sim.settle()
        assertEquals(0, rWss401.forceRefreshCalls)
        assertEquals(MuseErrorKind.NETWORK, rWss401.lastSnap.museError)
    }

    @Test
    fun ac32_tapInterruptFlushesIgnoresLateAudioAnd5thTurnEndsCall() {
        val r = Rig()
        r.reachListening()

        // Complete 3 normal turns
        r.doOneReplyTurn("r1", "一")
        r.doOneReplyTurn("r2", "二")
        r.doOneReplyTurn("r3", "三")

        // Turn 4: interrupt during REPLYING
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseCreated("r4"))
        r.handle.onEvent?.invoke(VoiceCallEvent.TranscriptDelta("r4", "途中"))
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseAudioAccepted("r4"))
        r.sim.settle()
        assertEquals(VoiceState.REPLYING, r.lastSnap.state)

        // Remote speech_started must NOT discard playback in half-duplex mode
        r.handle.onEvent?.invoke(VoiceCallEvent.SpeechStarted)
        r.sim.settle()
        assertEquals(VoiceState.REPLYING, r.lastSnap.state)
        assertEquals(0, r.handle.bargeIns)

        r.call.interrupt()
        r.sim.settle()
        assertTrue(r.sink.flushes >= 1)
        assertEquals(1, r.handle.bargeIns)
        assertEquals(VoiceState.LISTENING, r.lastSnap.state)

        // Late events for cancelled r4 must be ignored
        val snapsBefore = r.listener.snaps.size
        r.handle.onEvent?.invoke(VoiceCallEvent.TranscriptDelta("r4", "遅れた"))
        r.handle.onEvent?.invoke(VoiceCallEvent.TranscriptDone("r4", "遅れた"))
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseDone("r4"))
        r.handle.onEvent?.invoke(VoiceCallEvent.PlaybackDrained("r4"))
        r.sim.settle()
        assertEquals(VoiceState.LISTENING, r.lastSnap.state)
        assertEquals(snapsBefore, r.listener.snaps.size)

        // Turn 5: interrupt goes straight to DONE (LIMIT_TURNS) without returning to LISTENING
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseCreated("r5"))
        r.handle.onEvent?.invoke(VoiceCallEvent.TranscriptDelta("r5", "五番目"))
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseAudioAccepted("r5"))
        r.sim.settle()
        val snapIdxBeforeEnd = r.listener.snaps.size
        r.call.interrupt()
        r.sim.settle()
        assertFalse(r.listener.snaps.drop(snapIdxBeforeEnd).any { it.state == VoiceState.LISTENING })
        assertEquals(VoiceState.IDLE, r.lastSnap.state)
        assertEquals(MuseEndReason.LIMIT_TURNS, r.listener.ends.single().second)
    }

    @Test
    fun ac33_silenceQuestionWaitingTurnsCapAndRemoteEnd() {
        // Initial 10s no speech (feed room noise amp=40 past the 200ms drop so MIC_SILENT does not preempt NO_SPEECH)
        val rNoSpeech = Rig()
        rNoSpeech.reachListening()
        repeat(8) { rNoSpeech.audio.emitSound(amp = 40) }
        rNoSpeech.sim.advance(9_999L)
        assertEquals(VoiceState.LISTENING, rNoSpeech.lastSnap.state)
        rNoSpeech.sim.advance(1L)
        assertEquals(MuseEndReason.NO_SPEECH, rNoSpeech.listener.ends.single().second)
        assertEquals(1, rNoSpeech.audio.stopCalls)

        // Post-reply silence 15s
        val rFollow = Rig()
        rFollow.reachListening()
        repeat(8) { rFollow.audio.emitSound(amp = 40) }
        rFollow.doOneReplyTurn("r1", "わかりました。")
        rFollow.sim.advance(14_999L)
        assertEquals(VoiceState.LISTENING, rFollow.lastSnap.state)
        rFollow.sim.advance(1L)
        assertEquals(MuseEndReason.DONE, rFollow.listener.ends.single().second)

        // Post-question silence 30s
        val rQ = Rig()
        rQ.reachListening()
        repeat(8) { rQ.audio.emitSound(amp = 40) }
        rQ.doOneReplyTurn("r1", "どちらにしますか？")
        rQ.sim.advance(29_999L)
        assertEquals(VoiceState.LISTENING, rQ.lastSnap.state)
        rQ.sim.advance(1L)
        assertEquals(MuseEndReason.DONE, rQ.listener.ends.single().second)

        // 45s WAITING timeout
        val rWait = Rig()
        rWait.reachListening()
        rWait.handle.onEvent?.invoke(VoiceCallEvent.ResponseCreated("r1"))
        rWait.sim.advance(44_999L)
        assertEquals(VoiceState.WAITING, rWait.lastSnap.state)
        rWait.sim.advance(1L)
        assertEquals(VoiceState.ERROR, rWait.lastSnap.state)
        assertEquals(MuseErrorKind.NETWORK, rWait.lastSnap.museError)

        // 5-minute cap cuts even while server keeps replying
        val rCap = Rig()
        rCap.reachListening()
        rCap.handle.onEvent?.invoke(VoiceCallEvent.SpeechStarted)
        rCap.handle.onEvent?.invoke(VoiceCallEvent.ResponseCreated("r1"))
        rCap.handle.onEvent?.invoke(VoiceCallEvent.TranscriptDelta("r1", "まだ話し中"))
        rCap.sim.advance(MuseCall.CALL_CAP_MS - 1L)
        assertEquals(VoiceState.REPLYING, rCap.lastSnap.state)
        rCap.sim.advance(1L)
        assertEquals(MuseEndReason.LIMIT_DURATION, rCap.listener.ends.single().second)

        // Note: initial 10s no-speech is tested above; remote end without speech
        val rRemNo = Rig()
        rRemNo.reachListening()
        rRemNo.handle.onFinished?.invoke(MuseCallHandleResult.Ended(RealtimeVoiceCall.END_REMOTE))
        rRemNo.sim.settle()
        assertEquals(MuseEndReason.REMOTE_END_NO_SPEECH, rRemNo.listener.ends.single().second)
    }

    @Test
    fun ac34_ac35_brainNoticeGateTimeoutAndLeaveRacesReleaseMicBeforeHangup() {
        // Wrong token ignored & 1.5s timeout opens 0 mics
        val rGate = Rig()
        rGate.start()
        rGate.handle.onEvent?.invoke(VoiceCallEvent.Ready)
        rGate.sim.settle()
        rGate.call.brainNoticeDrawn(rGate.lastSnap.brainAck + 999)
        rGate.sim.settle()
        assertEquals(0, rGate.audio.startCalls)
        rGate.sim.advance(VoiceLimits.BRAIN_NOTICE_DRAW_MS)
        assertEquals(0, rGate.audio.startCalls)
        assertEquals(VoiceErrorCode.MIC_UNAVAILABLE, rGate.lastSnap.error)
        assertEquals(MuseEndReason.PRE_MIC_ERROR, rGate.listener.ends.single().second)

        // Race 1: cancel right after brain ack (before chime completes)
        val rRace1 = Rig(chimeAutoResult = null)
        rRace1.start()
        rRace1.handle.onEvent?.invoke(VoiceCallEvent.Ready)
        rRace1.sim.settle()
        rRace1.ackBrainNotice()
        assertEquals(1, rRace1.chime.plays)
        rRace1.call.cancel()
        rRace1.sim.settle()
        assertEquals(0, rRace1.audio.startCalls)
        assertTrue(rRace1.chime.stops >= 1)
        assertEquals(MuseEndReason.CANCELLED, rRace1.listener.ends.single().second)

        // Race 2: cancel during CUE_GAP
        val rRace2 = Rig(chimeAutoResult = true)
        rRace2.start()
        rRace2.handle.onEvent?.invoke(VoiceCallEvent.Ready)
        rRace2.sim.settle()
        rRace2.ackBrainNotice()
        rRace2.sim.advance(100L)
        rRace2.call.cancel()
        rRace2.sim.advance(500L)
        assertEquals(0, rRace2.audio.startCalls)

        // Race 3: cancel mid-audio.start() stops mic and orders audio.stop BEFORE hangup
        val inStart = CountDownLatch(1)
        val allowExit = CountDownLatch(1)
        val orderLog = mutableListOf<String>()
        val rRace3 = Rig(audioFactory = {
            FakeAudio(orderLog, onStartHook = {
                inStart.countDown()
                allowExit.await(5, TimeUnit.SECONDS)
            })
        })
        rRace3.start()
        rRace3.handle.onEvent?.invoke(VoiceCallEvent.Ready)
        rRace3.sim.settle()
        rRace3.ackBrainNotice()
        val pool = Executors.newSingleThreadExecutor()
        try {
            pool.execute { rRace3.sim.advance(VoiceLimits.CUE_ECHO_WAIT_MS) }
            assertTrue(inStart.await(2, TimeUnit.SECONDS))
            // Synchronous cancel from another thread while startRecording() is blocked
            allowExit.countDown()
            rRace3.call.cancel()
            Thread.sleep(50)
            rRace3.sim.settle()
            assertFalse("mic must not remain recording", rRace3.audio.recording)
            assertTrue("audio.stop must occur", rRace3.audio.stopCalls >= 1)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun ac37_periodicPresenceRecheckEndsAutoOnAbsentOrUnknownAndManualOnlyOnAbsent() {
        // Auto + UNKNOWN -> ends PRESENCE_LOST within 30s (even during WAITING)
        val rAutoUnk = Rig()
        rAutoUnk.reachListening(autoStarted = true)
        rAutoUnk.handle.onEvent?.invoke(VoiceCallEvent.ResponseCreated("r1"))
        rAutoUnk.presence = GateVerdict(Presence.UNKNOWN, "no_lux")
        rAutoUnk.sim.advance(MuseCall.PRESENCE_CHECK_MS)
        assertEquals(MuseEndReason.PRESENCE_LOST, rAutoUnk.listener.ends.single().second)

        // Manual + UNKNOWN -> continues; ABSENT -> ends
        val rMan = Rig()
        rMan.reachListening(autoStarted = false)
        rMan.handle.onEvent?.invoke(VoiceCallEvent.ResponseCreated("r1"))
        rMan.handle.onEvent?.invoke(VoiceCallEvent.TranscriptDelta("r1", "返答中"))
        rMan.presence = GateVerdict(Presence.UNKNOWN, "no_lux")
        rMan.sim.advance(MuseCall.PRESENCE_CHECK_MS)
        assertEquals(VoiceState.REPLYING, rMan.lastSnap.state)
        rMan.presence = GateVerdict(Presence.ABSENT, "dark")
        rMan.sim.advance(MuseCall.PRESENCE_CHECK_MS)
        assertEquals(MuseEndReason.PRESENCE_LOST, rMan.listener.ends.single().second)
    }

    @Test
    fun ac38_ac39_chimeFallbackErrorAutoClearAndNoSecretsInToString() {
        // Chime throws -> MicCue.FAILED (no double cue count)
        val rChimeFail = Rig(chimeThrows = true)
        rChimeFail.start(autoStarted = true)
        rChimeFail.handle.onEvent?.invoke(VoiceCallEvent.Ready)
        rChimeFail.sim.settle()
        rChimeFail.ackBrainNotice()
        assertEquals(1, rChimeFail.listener.cues.size)
        assertEquals(listOf(MicCue.FAILED), rChimeFail.listener.mics)

        // Disconnect shows ERR_DISCONNECTED, clears after 8s with no second onEnded
        val rErr = Rig()
        rErr.reachListening()
        rErr.handle.onFinished?.invoke(MuseCallHandleResult.Ended(RealtimeVoiceCall.END_STREAM_ERROR))
        rErr.sim.settle()
        assertEquals(VoiceState.ERROR, rErr.lastSnap.state)
        assertEquals(MuseErrorKind.DISCONNECTED, rErr.lastSnap.museError)
        rErr.sim.advance(VoiceLimits.ERROR_DISPLAY_MS)
        assertEquals(VoiceState.IDLE, rErr.lastSnap.state)
        assertEquals(1, rErr.listener.ends.size)

        // AC39: zero secrets in toString / snapshots
        val dumped = listOf(
            rErr.call.toString(),
            rErr.backend.toString(),
            rErr.lastSnap.toString(),
            defaultPairing.toString(),
            defaultVm.toString(),
            VoiceCallEvent.UserTranscript(secretText).toString(),
            VoiceCallEvent.TranscriptDelta("r1", secretText).toString(),
            VoiceCallEvent.TranscriptDone("r1", secretText).toString(),
        ).joinToString("\n")
        for (secret in listOf(secretAccess, secretRefresh, secretVmTok, secretText)) {
            assertFalse("Secret leaked: $secret", dumped.contains(secret))
        }
        assertNull(rErr.lastSnap.diagnostics)
    }

    @Test
    fun audioLevelIgnoredDuplicateDoneIgnoredAndUnsolicitedReplyKeepsNoSpeech() {
        val r = Rig()
        r.reachListening()
        // AudioLevel(speaking = true) alone must NOT enter REPLYING or mark hasAudio
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseCreated("r1"))
        r.handle.onEvent?.invoke(VoiceCallEvent.AudioLevel(0, speaking = true))
        r.sim.settle()
        assertEquals(VoiceState.WAITING, r.lastSnap.state)
        // Text-only reply finishes immediately on ResponseDone even though AudioLevel(true) fired
        r.handle.onEvent?.invoke(VoiceCallEvent.TranscriptDone("r1", "文字だけ"))
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseDone("r1"))
        r.sim.settle()
        assertEquals(VoiceState.LISTENING, r.lastSnap.state)
        // Duplicate ResponseDone for r1 must NOT advance turn count
        r.handle.onEvent?.invoke(VoiceCallEvent.ResponseDone("r1"))
        r.sim.settle()
        assertEquals(VoiceState.LISTENING, r.lastSnap.state)
        // Unsolicited reply without any user speech event -> END_REMOTE reports REMOTE_END_NO_SPEECH
        r.handle.onFinished?.invoke(MuseCallHandleResult.Ended(RealtimeVoiceCall.END_REMOTE))
        r.sim.settle()
        assertEquals(MuseEndReason.REMOTE_END_NO_SPEECH, r.listener.ends.single().second)
    }

    @Test
    fun openHandleSyncExceptionMapsToNetworkAndCancelledHandleSkipsRetry() {
        val throwingBackend = object : MuseCallBackend {
            override fun ensureFreshToken() = RefreshOutcome.Fresh(defaultPairing)
            override fun forceRefreshTokenAfter401(pairingId: String, failedRefreshSha256: String) = RefreshOutcome.Fresh(defaultPairing)
            override fun currentStoreState() = MuseStoreState.Connected(defaultPairing, null)
            override fun fetchVms(accessToken: String, apiRoot: String) = listOf(defaultVm) to 200
            override fun wakeVm(accessToken: String, vmId: String, apiRoot: String) = WakeVmAnswer(200)
            override fun openCallHandle(
                pairing: SavedPairing,
                vm: MuseVmEntry,
                deviceId: String,
                source: VoicePcmSource,
                sink: VoicePcmSink,
                onEvent: (VoiceCallEvent) -> Unit,
                onFinished: (MuseCallHandleResult) -> Unit,
                onTransportConnected: () -> Unit,
            ): MuseCallHandle = throw IllegalArgumentException("Invalid link parameters")
        }
        val sim = Sim()
        val listener = FakeListener()
        val call = MuseCall(
            backend = throwingBackend,
            audioSourceFactory = { FakeAudio(mutableListOf()) },
            sink = FakeSink(mutableListOf()),
            chimePlayer = FakeChime(mutableListOf()),
            clock = sim,
            scheduler = sim,
            worker = object : SessionWorker {
                override fun <T> run(call: () -> T, deliver: (Result<T>) -> Unit) {
                    val res = runCatching(call)
                    sim.post { deliver(res) }
                }
            },
            listener = listener,
            checkPresenceOnMain = { cb -> cb(GateVerdict(Presence.PRESENT, "bright")) },
            deviceIdProvider = { "hatch-link:02:00:00:00:00:01" },
            chimeWav = { ByteArray(44) },
            runCleanupAsync = { block -> runBlocking { block() } },
        )
        call.start(TurnRequest(StartReason.SWIPE, null, autoStarted = false, tag = TurnTag(1, 1)))
        sim.settle()
        assertEquals(VoiceState.ERROR, listener.snaps.last().state)
        assertEquals(MuseErrorKind.NETWORK, listener.snaps.last().museError)

        // Cancelled handle finishing later must NOT call wakeVm or fetchVms
        val rCancel = Rig()
        rCancel.start()
        val beforeFetch = rCancel.fetchCalls
        val h = rCancel.handle
        rCancel.call.stopMicNow() // bumps micPermit synchronously before scheduler runs onHandleFinished
        h.onFinished?.invoke(MuseCallHandleResult.Unreachable)
        rCancel.sim.settle()
        assertEquals(0, rCancel.wakeCalls)
        assertEquals(beforeFetch, rCancel.fetchCalls)
        assertEquals(MuseEndReason.CANCELLED, rCancel.listener.ends.single().second)
    }

    @Test
    fun presenceLossDuringPreparingEndsCallBeforeMicOpens() {
        val r = Rig()
        r.start()
        r.ackBrainNotice()
        r.presence = GateVerdict(Presence.ABSENT, "dark")
        r.sim.advance(MuseCall.PRESENCE_CHECK_MS)
        assertEquals(0, r.audios.single().startCalls)
        assertEquals(MuseEndReason.PRESENCE_LOST, r.listener.ends.single().second)
    }
}
