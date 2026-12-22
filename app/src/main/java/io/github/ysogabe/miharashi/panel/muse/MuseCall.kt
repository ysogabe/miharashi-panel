// Muse Direct single-call state machine (docs/muse-direct/design.md §5.4, §5.5, §5.6, §5.8, §7).
package io.github.ysogabe.miharashi.panel.muse

import io.github.ysogabe.miharashi.panel.AudioSource
import io.github.ysogabe.miharashi.panel.BrainEgress
import io.github.ysogabe.miharashi.panel.BrainInfo
import io.github.ysogabe.miharashi.panel.BrainName
import io.github.ysogabe.miharashi.panel.Cancelable
import io.github.ysogabe.miharashi.panel.Clock
import io.github.ysogabe.miharashi.panel.DaidaiText
import io.github.ysogabe.miharashi.panel.GateVerdict
import io.github.ysogabe.miharashi.panel.MicCue
import io.github.ysogabe.miharashi.panel.MuseEndReason
import io.github.ysogabe.miharashi.panel.Presence
import io.github.ysogabe.miharashi.panel.ReplyPlayer
import io.github.ysogabe.miharashi.panel.SessionScheduler
import io.github.ysogabe.miharashi.panel.SessionWorker
import io.github.ysogabe.miharashi.panel.StartChime
import io.github.ysogabe.miharashi.panel.TurnOutcome
import io.github.ysogabe.miharashi.panel.TurnRequest
import io.github.ysogabe.miharashi.panel.TurnTag
import io.github.ysogabe.miharashi.panel.VoiceErrorCode
import io.github.ysogabe.miharashi.panel.VoiceLimits
import io.github.ysogabe.miharashi.panel.VoicePrepPhase
import io.github.ysogabe.miharashi.panel.VoiceSessionListener
import io.github.ysogabe.miharashi.panel.VoiceSnapshot
import io.github.ysogabe.miharashi.panel.VoiceState
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.EnumMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

internal sealed class MuseCallHandleResult {
    data object AuthRejected : MuseCallHandleResult()
    data object Unreachable : MuseCallHandleResult()
    data object Forbidden : MuseCallHandleResult()
    data object NetworkError : MuseCallHandleResult()
    class Ended(val reason: String) : MuseCallHandleResult() {
        override fun toString(): String = "Ended(reason=$reason)"
    }
}

internal interface MuseCallHandle {
    fun bargeIn()
    fun hangup(reason: String)
}

internal interface MuseCallBackend {
    fun ensureFreshToken(): RefreshOutcome
    fun forceRefreshTokenAfter401(pairingId: String, failedRefreshSha256: String): RefreshOutcome
    fun currentStoreState(): MuseStoreState
    fun fetchVms(accessToken: String, apiRoot: String): Pair<List<MuseVmEntry>, Int?>
    fun wakeVm(accessToken: String, vmId: String, apiRoot: String): WakeVmAnswer
    fun openCallHandle(
        pairing: SavedPairing,
        vm: MuseVmEntry,
        deviceId: String,
        source: VoicePcmSource,
        sink: VoicePcmSink,
        onEvent: (VoiceCallEvent) -> Unit,
        onFinished: (MuseCallHandleResult) -> Unit,
        onTransportConnected: () -> Unit = {},
    ): MuseCallHandle
}

internal class RealMuseCallBackend(
    private val store: MuseStore,
    private val tokenKeeper: MuseTokenKeeper,
    private val api: MuseApiClient = MuseApi.client,
    private val clock: Clock,
    private val linkSessionFactory: (
        pairing: SavedPairing,
        vm: MuseVmEntry,
        device: DeviceDescription,
        ownerGuard: () -> Boolean,
    ) -> LinkSession = { pairing, vm, device, ownerGuard ->
        LinkSession(
            noiseHost = ServerHosts.noiseHost(pairing.noiseHost),
            vmId = MuseApi.vmSessionId(vm),
            vmAuthToken = vm.vmAuthToken,
            device = device,
            registerDevice = false,
            appId = "hatch-web",
            ownerGuard = ownerGuard,
        )
    },
) : MuseCallBackend {
    override fun ensureFreshToken(): RefreshOutcome = tokenKeeper.ensureFreshBeforeCall()

    override fun forceRefreshTokenAfter401(pairingId: String, failedRefreshSha256: String): RefreshOutcome =
        tokenKeeper.forceRefreshAfter401(pairingId, failedRefreshSha256)

    override fun currentStoreState(): MuseStoreState = store.state()

    override fun fetchVms(accessToken: String, apiRoot: String): Pair<List<MuseVmEntry>, Int?> =
        api.fetchVmsWithStatus(accessToken, apiRoot)

    override fun wakeVm(accessToken: String, vmId: String, apiRoot: String): WakeVmAnswer =
        api.wakeVm(accessToken, vmId, apiRoot)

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
        val ownerKey = pairing.ownerKey()
        val device = DeviceDescription(
            nodeId = pairing.nodeId,
            displayName = "Echo Show 5",
            version = MuseApi.APP_VERSION,
        )
        val link = linkSessionFactory(pairing, vm, device) { store.pairingMatchesOwner(ownerKey) }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val stopSignal = CompletableDeferred<Unit>()
        val finished = AtomicBoolean(false)
        val lock = Any()
        var activeVoiceCall: RealtimeVoiceCall? = null
        var bargeInJob: Job? = null
        var pendingHangupReason: String? = null
        var closedBeforeReady = false

        fun finishOnce(result: MuseCallHandleResult) {
            if (finished.compareAndSet(false, true)) {
                try {
                    onFinished(result)
                } finally {
                    scope.cancel()
                }
            }
        }

        val linkDeferred = scope.async { link.run(stopSignal) }
        scope.launch {
            try {
                try {
                    link.waitTransportReady(LINK_TRANSPORT_TIMEOUT_MS)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    stopSignal.complete(Unit)
                    val outcome = try {
                        linkDeferred.await()
                    } catch (_: Exception) {
                        LinkOutcome.CLOSED
                    }
                    finishOnce(mapLinkOutcome(outcome))
                    return@launch
                }
                try {
                    onTransportConnected()
                } catch (_: Exception) {
                }

                val voiceCall = RealtimeVoiceCall(
                    session = link,
                    deviceId = deviceId,
                    silenceTimer = CallSilenceTimer {},
                    screen = true,
                    halfDuplex = true,
                    overallTimeoutSec = 3600.0,
                    allowVoiceBargeIn = false,
                    disableInternalSilenceTimeout = true,
                    clockMs = clock::nowMs,
                    onEvent = onEvent,
                    stopInputOnEof = true,
                    onBeforeRemoteCleanup = {
                        (source as? GatedPcmSource)?.let {
                            it.closeNow()
                            it.awaitMicReleased()
                        }
                    },
                )
                val immediateHangup = synchronized(lock) {
                    activeVoiceCall = voiceCall
                    pendingHangupReason ?: if (closedBeforeReady) RealtimeVoiceCall.END_USER_HANGUP else null
                }
                if (immediateHangup != null) {
                    voiceCall.requestHangup(immediateHangup)
                }
                val endReason = try {
                    voiceCall.run(source, sink)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    RealtimeVoiceCall.END_STREAM_ERROR
                } finally {
                    stopSignal.complete(Unit)
                }
                try {
                    linkDeferred.await()
                } catch (_: Exception) {
                }
                finishOnce(MuseCallHandleResult.Ended(endReason))
            } catch (_: CancellationException) {
                stopSignal.complete(Unit)
                scope.cancel()
            } catch (_: Exception) {
                stopSignal.complete(Unit)
                finishOnce(MuseCallHandleResult.NetworkError)
            }
        }

        return object : MuseCallHandle {
            override fun bargeIn() {
                val vc = synchronized(lock) { activeVoiceCall } ?: return
                val openResp = vc.bargeInSync() ?: return
                val job = scope.launch {
                    try {
                        vc.sendCancelResponse(openResp)
                    } catch (_: Exception) {
                    }
                }
                synchronized(lock) { bargeInJob = job }
            }

            override fun hangup(reason: String) {
                val (vc, pendingBargeIn) = synchronized(lock) {
                    pendingHangupReason = reason
                    closedBeforeReady = true
                    activeVoiceCall to bargeInJob
                }
                if (vc != null) {
                    if (pendingBargeIn != null && pendingBargeIn.isActive) {
                        scope.launch {
                            try {
                                withTimeoutOrNull(1_000L) { pendingBargeIn.join() }
                            } finally {
                                vc.requestHangup(reason)
                            }
                        }
                    } else {
                        vc.requestHangup(reason)
                    }
                } else {
                    stopSignal.complete(Unit)
                }
            }
        }
    }

    private fun mapLinkOutcome(outcome: LinkOutcome): MuseCallHandleResult = when (outcome) {
        LinkOutcome.AUTH_REJECTED -> MuseCallHandleResult.AuthRejected
        LinkOutcome.UNREACHABLE -> MuseCallHandleResult.Unreachable
        LinkOutcome.FORBIDDEN -> MuseCallHandleResult.Forbidden
        LinkOutcome.CLOSED, LinkOutcome.UNPAIRED, LinkOutcome.STOPPED -> MuseCallHandleResult.NetworkError
    }

    override fun toString(): String = "RealMuseCallBackend(redacted)"

    private companion object {
        const val LINK_TRANSPORT_TIMEOUT_MS = 25_000L
    }
}

internal class MuseCall(
    private val backend: MuseCallBackend,
    private val audioSourceFactory: () -> AudioSource,
    private val sink: VoicePcmSink,
    private val chimePlayer: ReplyPlayer,
    private val clock: Clock,
    private val scheduler: SessionScheduler,
    private val worker: SessionWorker,
    private val listener: VoiceSessionListener,
    private val checkPresenceOnMain: ((GateVerdict) -> Unit) -> Unit,
    private val deviceIdProvider: () -> String,
    private val chimeWav: () -> ByteArray = { StartChime.wav() },
    private val wakeBackoffMs: Long = WAKE_BACKOFF_MS,
    private val runCleanupAsync: (suspend () -> Unit) -> Unit = { block ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope.launch {
            try {
                block()
            } finally {
                scope.cancel()
            }
        }
    },
) {
    private enum class Phase { IDLE, PREPARING, LISTENING, HEARING, WAITING, REPLYING, ERROR }

    private enum class Timer {
        PREPARING_TOTAL,
        LINK_READY,
        BRAIN_NOTICE,
        CHIME,
        CUE_GAP,
        CALL_CAP,
        SILENCE,
        WAITING,
        MIC_SILENT,
        PRESENCE,
        SUBTITLE_FLUSH,
        ERROR_CLEAR,
        MIC_START_CHECK,
    }

    private val micPermit = AtomicInteger(0)
    private val brainAckSeq = AtomicInteger(0)
    private val timers = EnumMap<Timer, Cancelable>(Timer::class.java)

    @Volatile
    private var activeSource: GatedPcmSource? = null

    @Volatile
    private var currentPhase: Phase = Phase.IDLE

    private var gen = 0
    private var openPermit = -1
    private var tag = TurnTag.NONE
    private var autoStarted = false
    private var currentPairing: SavedPairing? = null
    private var activeHandle: MuseCallHandle? = null

    private var prepPhase = VoicePrepPhase.NONE
    private var prepStartedAtMs = 0L
    private var fetchAuthRetried = false
    private var wssAuthRetried = false
    private var vmWakeAttempted = false
    private var linkReady = false

    private var brainAckToken = 0
    private var brainAckDrawn = false
    private var brainGateHolding = false

    private var cuePlaying = false
    private var cueStartedNotified = false
    private var cueResult = MicCue.NONE
    private var dropInitialMs = VoiceLimits.CUE_GUARD_MS

    private var micEverOpened = false
    private var micOpen = false
    private var hadSpeech = false
    private var completedTurns = 0
    private var lastReplyWasQuestion = false

    private var syntheticResponseSeq = 0
    private var activeResponseId: String? = null
    private var activeResponseDone = false
    private var activeResponseHasAudio = false
    private var activeResponseDrained = false
    private val cancelledResponseIds = LinkedHashSet<String>()
    private val completedResponseIds = LinkedHashSet<String>()

    private var transcript = ""
    private val replyBuf = StringBuilder()
    private var replySnapshotText = ""
    private var subtitleDirty = false
    private var errorCode: VoiceErrorCode? = null
    private var museError: MuseErrorKind? = null

    private var lastSnapshot: VoiceSnapshot? = null

    // ---- Public thread-safe API ----

    fun start(request: TurnRequest) {
        val permit = micPermit.get()
        scheduler.post { doStart(request, permit) }
    }

    fun retry(request: TurnRequest) {
        val permit = micPermit.get()
        scheduler.post {
            if (currentPhase == Phase.ERROR) doStart(request, permit)
        }
    }

    fun brainNoticeDrawn(token: Int) {
        scheduler.post { doBrainNoticeDrawn(token) }
    }

    fun interrupt() {
        if (currentPhase == Phase.REPLYING) {
            try {
                sink.flushPcm()
            } catch (_: Exception) {
            }
        }
        scheduler.post { doInterrupt() }
    }

    fun cancel() {
        micPermit.incrementAndGet()
        activeSource?.closeNow()
        try {
            sink.flushPcm()
        } catch (_: Exception) {
        }
        try {
            chimePlayer.stop()
        } catch (_: Exception) {
        }
        scheduler.post { doCancel() }
    }

    fun stopMicNow() {
        micPermit.incrementAndGet()
        activeSource?.closeNow()
        try {
            sink.flushPcm()
        } catch (_: Exception) {
        }
        try {
            chimePlayer.stop()
        } catch (_: Exception) {
        }
    }

    // ---- Serialized state machine (scheduler thread only) ----

    private fun isActive(): Boolean = currentPhase != Phase.IDLE && currentPhase != Phase.ERROR

    private fun isPostMicActive(): Boolean =
        currentPhase == Phase.LISTENING ||
            currentPhase == Phase.HEARING ||
            currentPhase == Phase.WAITING ||
            currentPhase == Phase.REPLYING

    private fun isPermitCurrent(): Boolean = micPermit.get() == openPermit

    private fun doStart(request: TurnRequest, permit: Int) {
        if (isActive()) return
        if (micPermit.get() != permit) return
        resetForNewCall()
        openPermit = permit
        tag = request.tag
        autoStarted = request.autoStarted
        currentPhase = Phase.PREPARING
        prepPhase = VoicePrepPhase.CONNECTING
        prepStartedAtMs = clock.nowMs()
        brainAckToken = brainAckSeq.incrementAndGet().let { if (it == 0) brainAckSeq.incrementAndGet() else it }
        val g = gen
        arm(Timer.PREPARING_TOTAL, PREPARING_TOTAL_MS) {
            if (g == gen && currentPhase == Phase.PREPARING) {
                failCall(
                    code = VoiceErrorCode.TIMEOUT,
                    museErr = if (prepPhase == VoicePrepPhase.WAKING_VM) MuseErrorKind.VM_WAKE else MuseErrorKind.NETWORK,
                )
            }
        }
        arm(Timer.BRAIN_NOTICE, VoiceLimits.BRAIN_NOTICE_DRAW_MS) {
            if (g == gen && currentPhase == Phase.PREPARING && !brainAckDrawn) {
                brainGateHolding = false
                failCall(VoiceErrorCode.MIC_UNAVAILABLE, museErr = null)
            }
        }
        armPresenceTimer(g)
        emit()
        val source = GatedPcmSource(audioSourceFactory())
        activeSource = source
        worker.run(
            call = { backend.ensureFreshToken() },
            deliver = { res -> onTokenEnsured(g, res) },
        )
    }

    private fun doCancel() {
        if (isActive()) {
            finishDone(MuseEndReason.CANCELLED, TurnOutcome.CANCELLED, RealtimeVoiceCall.END_USER_HANGUP)
            return
        }
        gen++
        cancelAllTimers()
        val src = activeSource
        activeSource = null
        val handle = activeHandle
        activeHandle = null
        releaseMicAndHangup(src, handle, RealtimeVoiceCall.END_USER_HANGUP)
        clearTransientState()
        currentPhase = Phase.IDLE
        emit()
    }

    private fun resetForNewCall() {
        gen++
        cancelAllTimers()
        currentPairing = null
        activeHandle = null
        activeSource = null
        prepPhase = VoicePrepPhase.NONE
        prepStartedAtMs = 0L
        fetchAuthRetried = false
        wssAuthRetried = false
        vmWakeAttempted = false
        linkReady = false
        brainAckToken = 0
        brainAckDrawn = false
        brainGateHolding = false
        cuePlaying = false
        cueStartedNotified = false
        cueResult = MicCue.NONE
        dropInitialMs = VoiceLimits.CUE_GUARD_MS
        micEverOpened = false
        micOpen = false
        hadSpeech = false
        completedTurns = 0
        lastReplyWasQuestion = false
        activeResponseId = null
        activeResponseDone = false
        activeResponseHasAudio = false
        activeResponseDrained = false
        cancelledResponseIds.clear()
        completedResponseIds.clear()
        clearTransientState()
    }

    private fun clearTransientState() {
        transcript = ""
        replyBuf.setLength(0)
        replySnapshotText = ""
        subtitleDirty = false
        errorCode = null
        museError = null
        cuePlaying = false
        micOpen = false
        prepPhase = VoicePrepPhase.NONE
        brainAckToken = 0
    }

    // ---- Preparing: token -> fetch_vms -> wss -> (optional 1x wake) -> brainAck -> chime -> mic ----

    private fun onTokenEnsured(g: Int, result: Result<RefreshOutcome>) {
        if (g != gen || currentPhase != Phase.PREPARING || !isPermitCurrent()) {
            if (!isPermitCurrent() && g == gen && currentPhase == Phase.PREPARING) {
                finishDone(MuseEndReason.CANCELLED, TurnOutcome.CANCELLED, RealtimeVoiceCall.END_USER_HANGUP)
            }
            return
        }
        val outcome = result.getOrNull() ?: RefreshOutcome.NetworkError
        when (outcome) {
            is RefreshOutcome.Fresh -> {
                currentPairing = outcome.pairing
                fetchVms(g, outcome.pairing)
            }
            RefreshOutcome.Invalidated -> failCall(VoiceErrorCode.DAIDAI_UNAVAILABLE, invalidatedErrorKind())
            RefreshOutcome.NotConnected, RefreshOutcome.RouteNotMuse -> failCall(VoiceErrorCode.NOT_CONFIGURED, MuseErrorKind.INVALIDATED)
            RefreshOutcome.NetworkError, RefreshOutcome.Discarded -> failCall(VoiceErrorCode.DAIDAI_UNAVAILABLE, MuseErrorKind.NETWORK)
        }
    }

    private fun fetchVms(g: Int, pairing: SavedPairing) {
        val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
        worker.run(
            call = { backend.fetchVms(pairing.accessToken, apiRoot) },
            deliver = { res -> onVmsFetched(g, pairing, res) },
        )
    }

    private fun onVmsFetched(g: Int, pairing: SavedPairing, result: Result<Pair<List<MuseVmEntry>, Int?>>) {
        if (g != gen || currentPhase != Phase.PREPARING || !isPermitCurrent()) return
        val (vms, status) = result.getOrNull() ?: (emptyList<MuseVmEntry>() to null)
        if (status == 401) {
            if (!fetchAuthRetried) {
                fetchAuthRetried = true
                val refreshSha = MuseValidation.sha256Hex(pairing.refreshToken)
                worker.run(
                    call = { backend.forceRefreshTokenAfter401(pairing.pairingId, refreshSha) },
                    deliver = { refRes ->
                        if (g != gen || currentPhase != Phase.PREPARING || !isPermitCurrent()) return@run
                        when (val out = refRes.getOrNull() ?: RefreshOutcome.NetworkError) {
                            is RefreshOutcome.Fresh -> {
                                currentPairing = out.pairing
                                fetchVms(g, out.pairing)
                            }
                            RefreshOutcome.Invalidated -> failCall(VoiceErrorCode.DAIDAI_UNAVAILABLE, invalidatedErrorKind())
                            else -> failCall(VoiceErrorCode.DAIDAI_UNAVAILABLE, MuseErrorKind.NETWORK)
                        }
                    },
                )
            } else {
                failCall(VoiceErrorCode.DAIDAI_UNAVAILABLE, MuseErrorKind.NETWORK)
            }
            return
        }
        val selected = MuseApi.selectVm(vms, pairing.preferredVmId)
        if (selected == null) {
            val err = if (status in 200..299) MuseErrorKind.VM_WAKE else MuseErrorKind.NETWORK
            failCall(VoiceErrorCode.DAIDAI_UNAVAILABLE, err)
            return
        }
        openHandle(g, pairing, selected)
    }

    private fun openHandle(g: Int, pairing: SavedPairing, vm: MuseVmEntry) {
        val src = activeSource ?: return
        armLinkReadyTimer(g)
        val handle = try {
            backend.openCallHandle(
                pairing = pairing,
                vm = vm,
                deviceId = try { deviceIdProvider() } catch (_: Exception) { "hatch-link:unknown" },
                source = src,
                sink = sink,
                onEvent = { ev -> scheduler.post { onCallEvent(g, ev) } },
                onFinished = { res -> scheduler.post { onHandleFinished(g, vm, res) } },
                onTransportConnected = { scheduler.post { onTransportConnected(g) } },
            )
        } catch (_: Exception) {
            failCall(VoiceErrorCode.DAIDAI_UNAVAILABLE, MuseErrorKind.NETWORK)
            return
        }
        if (g != gen || !isActive() || !isPermitCurrent()) {
            handle.hangup(RealtimeVoiceCall.END_USER_HANGUP)
            return
        }
        activeHandle = handle
    }

    private fun armLinkReadyTimer(g: Int) {
        cancelTimer(Timer.LINK_READY)
        arm(Timer.LINK_READY, LINK_READY_TIMEOUT_MS) {
            if (g == gen && currentPhase == Phase.PREPARING && !linkReady) {
                failCall(
                    VoiceErrorCode.TIMEOUT,
                    if (prepPhase == VoicePrepPhase.WAKING_VM) MuseErrorKind.VM_WAKE else MuseErrorKind.NETWORK,
                )
            }
        }
    }

    private fun onTransportConnected(g: Int) {
        if (g != gen || currentPhase != Phase.PREPARING || linkReady || !isPermitCurrent()) return
        armLinkReadyTimer(g)
    }

    private fun onHandleFinished(g: Int, vm: MuseVmEntry, result: MuseCallHandleResult) {
        if (g != gen || !isActive()) return
        activeHandle = null
        if (!isPermitCurrent()) {
            finishDone(MuseEndReason.CANCELLED, TurnOutcome.CANCELLED, RealtimeVoiceCall.END_USER_HANGUP)
            return
        }
        val pairing = currentPairing
        if (currentPhase == Phase.PREPARING && !linkReady) {
            cancelTimer(Timer.LINK_READY)
            when (result) {
                MuseCallHandleResult.AuthRejected -> {
                    // §5.4: wss 401 MUST NOT invalidate pairing; refetch /fetch_vms once then fail NETWORK.
                    if (!wssAuthRetried && pairing != null) {
                        wssAuthRetried = true
                        fetchVms(g, pairing)
                    } else {
                        failCall(VoiceErrorCode.DAIDAI_UNAVAILABLE, MuseErrorKind.NETWORK)
                    }
                }
                MuseCallHandleResult.Unreachable -> {
                    if (!vmWakeAttempted && pairing != null) {
                        wakeAndRetry(g, pairing, vm)
                    } else {
                        failCall(VoiceErrorCode.DAIDAI_UNAVAILABLE, MuseErrorKind.VM_WAKE)
                    }
                }
                MuseCallHandleResult.Forbidden, MuseCallHandleResult.NetworkError -> {
                    failCall(VoiceErrorCode.DAIDAI_UNAVAILABLE, MuseErrorKind.NETWORK)
                }
                is MuseCallHandleResult.Ended -> {
                    failCall(
                        VoiceErrorCode.DAIDAI_UNAVAILABLE,
                        if (vmWakeAttempted) MuseErrorKind.VM_WAKE else MuseErrorKind.NETWORK,
                    )
                }
            }
            return
        }

        // Active post-mic call ended from backend
        when (result) {
            is MuseCallHandleResult.Ended -> when (result.reason) {
                RealtimeVoiceCall.END_REMOTE, RealtimeVoiceCall.END_REMOTE_STOP -> {
                    val reason = if (hadSpeech) MuseEndReason.REMOTE_END else MuseEndReason.REMOTE_END_NO_SPEECH
                    finishDone(reason, TurnOutcome.PLAYED, result.reason)
                }
                RealtimeVoiceCall.END_OVERALL_TIMEOUT -> {
                    val reason = if (hadSpeech) MuseEndReason.LIMIT_DURATION else MuseEndReason.LIMIT_DURATION_NO_SPEECH
                    finishDone(reason, if (hadSpeech) TurnOutcome.PLAYED else TurnOutcome.ERROR, result.reason)
                }
                RealtimeVoiceCall.END_IDLE_TIMEOUT -> {
                    val reason = if (completedTurns == 0 && !hadSpeech) MuseEndReason.NO_SPEECH else MuseEndReason.DONE
                    finishDone(reason, if (reason == MuseEndReason.NO_SPEECH) TurnOutcome.ERROR else TurnOutcome.PLAYED, result.reason)
                }
                RealtimeVoiceCall.END_USER_HANGUP -> finishDone(MuseEndReason.CANCELLED, TurnOutcome.CANCELLED, result.reason)
                else -> failCall(VoiceErrorCode.SESSION_LOST, MuseErrorKind.DISCONNECTED)
            }
            else -> failCall(VoiceErrorCode.SESSION_LOST, MuseErrorKind.DISCONNECTED)
        }
    }

    private fun wakeAndRetry(g: Int, pairing: SavedPairing, vm: MuseVmEntry) {
        vmWakeAttempted = true
        prepPhase = VoicePrepPhase.WAKING_VM
        emit()
        val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
        val vmId = MuseApi.vmSessionId(vm)
        worker.run(
            call = { backend.wakeVm(pairing.accessToken, vmId, apiRoot) },
            deliver = {
                if (g != gen || currentPhase != Phase.PREPARING || !isPermitCurrent()) return@run
                val elapsed = clock.nowMs() - prepStartedAtMs
                val remaining = maxOf(0L, PREPARING_TOTAL_MS - elapsed)
                val waitMs = minOf(wakeBackoffMs, remaining)
                arm(Timer.LINK_READY, waitMs) {
                    if (g == gen && currentPhase == Phase.PREPARING && isPermitCurrent()) {
                        fetchVms(g, pairing)
                    }
                }
            },
        )
    }

    private fun doBrainNoticeDrawn(token: Int) {
        if (token == 0 || token != brainAckToken || currentPhase != Phase.PREPARING) return
        brainAckDrawn = true
        cancelTimer(Timer.BRAIN_NOTICE)
        if (!brainGateHolding) return
        brainGateHolding = false
        if (linkReady && !cueStartedNotified) {
            startChime(gen)
        }
    }

    private fun onCallReady(g: Int) {
        if (g != gen || currentPhase != Phase.PREPARING || linkReady) return
        linkReady = true
        cancelTimer(Timer.LINK_READY)
        if (!isPermitCurrent()) {
            finishDone(MuseEndReason.CANCELLED, TurnOutcome.CANCELLED, RealtimeVoiceCall.END_USER_HANGUP)
            return
        }
        if (!brainAckDrawn) {
            brainGateHolding = true
            if (!timers.containsKey(Timer.BRAIN_NOTICE)) {
                arm(Timer.BRAIN_NOTICE, VoiceLimits.BRAIN_NOTICE_DRAW_MS) {
                    if (g == gen && currentPhase == Phase.PREPARING && !brainAckDrawn) {
                        brainGateHolding = false
                        failCall(VoiceErrorCode.MIC_UNAVAILABLE, museErr = null)
                    }
                }
            }
            return
        }
        startChime(g)
    }

    private fun startChime(g: Int) {
        if (g != gen || currentPhase != Phase.PREPARING || cueStartedNotified) return
        if (!isPermitCurrent()) {
            finishDone(MuseEndReason.CANCELLED, TurnOutcome.CANCELLED, RealtimeVoiceCall.END_USER_HANGUP)
            return
        }
        cueStartedNotified = true
        cuePlaying = true
        emit()
        try {
            listener.onCueStarted(autoStarted, tag, null)
        } catch (_: Exception) {
        }
        val timeoutMs = StartChime.DURATION_MS + VoiceLimits.CUE_PLAYBACK_MARGIN_MS
        arm(Timer.CHIME, timeoutMs) {
            if (g == gen && currentPhase == Phase.PREPARING && cuePlaying) {
                onChimeFinished(g, ok = false)
            }
        }
        try {
            chimePlayer.play(chimeWav()) { ok -> scheduler.post { onChimeFinished(g, ok) } }
        } catch (_: Exception) {
            onChimeFinished(g, ok = false)
        }
    }

    private fun onChimeFinished(g: Int, ok: Boolean) {
        if (g != gen || currentPhase != Phase.PREPARING || !cuePlaying) return
        cancelTimer(Timer.CHIME)
        cuePlaying = false
        if (!isPermitCurrent()) {
            try {
                chimePlayer.stop()
            } catch (_: Exception) {
            }
            finishDone(MuseEndReason.CANCELLED, TurnOutcome.CANCELLED, RealtimeVoiceCall.END_USER_HANGUP)
            return
        }
        if (ok) {
            cueResult = MicCue.HEARD
            dropInitialMs = VoiceLimits.CUE_GUARD_MS
            emit()
            arm(Timer.CUE_GAP, VoiceLimits.CUE_ECHO_WAIT_MS) {
                openMic(g)
            }
        } else {
            try {
                chimePlayer.stop()
            } catch (_: Exception) {
            }
            cueResult = MicCue.FAILED
            dropInitialMs = VoiceLimits.START_TONE_GUARD_MS
            emit()
            openMic(g)
        }
    }

    private fun openMic(g: Int) {
        if (g != gen || currentPhase != Phase.PREPARING) return
        if (!isPermitCurrent()) {
            finishDone(MuseEndReason.CANCELLED, TurnOutcome.CANCELLED, RealtimeVoiceCall.END_USER_HANGUP)
            return
        }
        if (!brainAckDrawn) {
            brainGateHolding = true
            if (!timers.containsKey(Timer.BRAIN_NOTICE)) {
                arm(Timer.BRAIN_NOTICE, VoiceLimits.BRAIN_NOTICE_DRAW_MS) {
                    if (g == gen && currentPhase == Phase.PREPARING && !brainAckDrawn) {
                        brainGateHolding = false
                        failCall(VoiceErrorCode.MIC_UNAVAILABLE, museErr = null)
                    }
                }
            }
            return
        }
        val src = activeSource ?: return failCall(VoiceErrorCode.MIC_UNAVAILABLE, museErr = null)
        cancelTimer(Timer.PREPARING_TOTAL)
        val started = src.openGate(dropInitialMs) { code -> scheduler.post { onMicError(g, code) } }
        if (!isPermitCurrent()) {
            finishDone(MuseEndReason.CANCELLED, TurnOutcome.CANCELLED, RealtimeVoiceCall.END_USER_HANGUP)
            return
        }
        if (!started || !src.isRecording) {
            // Allow any synchronous/posted onMicError(MIC_PERMISSION) to win before fallback MIC_UNAVAILABLE.
            arm(Timer.MIC_START_CHECK, 0L) {
                if (g == gen && currentPhase == Phase.PREPARING) {
                    failCall(VoiceErrorCode.MIC_UNAVAILABLE, museErr = null)
                }
            }
            return
        }
        micEverOpened = true
        micOpen = true
        prepPhase = VoicePrepPhase.NONE
        currentPhase = Phase.LISTENING
        arm(Timer.CALL_CAP, CALL_CAP_MS) {
            if (g == gen && isActive()) {
                val reason = if (hadSpeech) MuseEndReason.LIMIT_DURATION else MuseEndReason.LIMIT_DURATION_NO_SPEECH
                finishDone(reason, if (hadSpeech) TurnOutcome.PLAYED else TurnOutcome.ERROR, RealtimeVoiceCall.END_OVERALL_TIMEOUT)
            }
        }
        armSilenceTimer(g, INITIAL_NO_SPEECH_MS)
        arm(Timer.MIC_SILENT, dropInitialMs + VoiceLimits.MIC_SILENT_WINDOW_MS) {
            if (g == gen && (currentPhase == Phase.LISTENING || currentPhase == Phase.HEARING)) {
                if (activeSource?.heardNonSilentMic != true) {
                    failCall(VoiceErrorCode.MIC_SILENT, museErr = null)
                }
            }
        }
        armPresenceTimer(g)
        emit()
        if (!isPostMicActive() || g != gen) return
        try {
            listener.onMicOpened(autoStarted, follow = false, tag = tag, cue = cueResult)
        } catch (_: Exception) {
            failCall(VoiceErrorCode.MIC_UNAVAILABLE, museErr = null)
        }
    }

    private fun onMicError(g: Int, code: VoiceErrorCode) {
        if (g != gen || !isActive()) return
        cancelTimer(Timer.MIC_START_CHECK)
        failCall(code, museErr = null)
    }

    // ---- Active call events ----

    private fun isRetiredResponse(id: String?): Boolean =
        id != null && (id in cancelledResponseIds || id in completedResponseIds)

    private fun onCallEvent(g: Int, event: VoiceCallEvent) {
        if (g != gen || !isActive()) return
        when (event) {
            VoiceCallEvent.Ready -> onCallReady(g)
            VoiceCallEvent.SpeechStarted -> {
                if (currentPhase == Phase.LISTENING || currentPhase == Phase.HEARING) {
                    hadSpeech = true
                    cancelTimer(Timer.SILENCE)
                    if (currentPhase != Phase.HEARING) {
                        currentPhase = Phase.HEARING
                        emit()
                    }
                }
                // §3.6 / §5.5: ignored during REPLYING (no voice barge-in in v1)
            }
            VoiceCallEvent.LocalSpeechDetected -> {
                if (currentPhase == Phase.LISTENING || currentPhase == Phase.HEARING) {
                    hadSpeech = true
                    cancelTimer(Timer.SILENCE)
                }
            }
            is VoiceCallEvent.UserTranscript -> {
                if (!isPostMicActive()) return
                val clean = DaidaiText.clean(event.text, DaidaiText.MAX_TRANSCRIPT, keepNewlines = false)
                if (clean.isNotEmpty()) {
                    if (currentPhase == Phase.LISTENING || currentPhase == Phase.HEARING) {
                        hadSpeech = true
                        cancelTimer(Timer.SILENCE)
                    }
                    if (clean != transcript) {
                        transcript = clean
                        emit()
                    }
                }
            }
            is VoiceCallEvent.WorkingChanged -> {
                if (event.working && (currentPhase == Phase.LISTENING || currentPhase == Phase.HEARING)) {
                    hadSpeech = true
                    cancelTimer(Timer.SILENCE)
                    enterWaiting(g)
                }
            }
            is VoiceCallEvent.ResponseCreated -> {
                val id = event.responseId
                if (isRetiredResponse(id)) return
                val assigned = id ?: "anon-${++syntheticResponseSeq}"
                activeResponseId = assigned
                activeResponseDone = false
                activeResponseHasAudio = false
                activeResponseDrained = false
                replyBuf.setLength(0)
                replySnapshotText = ""
                subtitleDirty = false
                cancelTimer(Timer.SUBTITLE_FLUSH)
                if (currentPhase == Phase.LISTENING || currentPhase == Phase.HEARING) {
                    cancelTimer(Timer.SILENCE)
                    enterWaiting(g)
                }
            }
            is VoiceCallEvent.TranscriptDelta -> {
                if (!isPostMicActive()) return
                if (isRetiredResponse(event.responseId)) return
                if (activeResponseId == null && event.responseId != null) {
                    activeResponseId = event.responseId
                    activeResponseDone = false
                    activeResponseHasAudio = false
                    activeResponseDrained = false
                }
                val enteringReplying = currentPhase != Phase.REPLYING
                if (enteringReplying) {
                    cancelTimer(Timer.SILENCE)
                    cancelTimer(Timer.WAITING)
                    currentPhase = Phase.REPLYING
                }
                if (replyBuf.length < DaidaiText.MAX_REPLY) {
                    replyBuf.append(event.text)
                }
                replySnapshotText = DaidaiText.clean(replyBuf.toString(), DaidaiText.MAX_REPLY, keepNewlines = true)
                if (enteringReplying) {
                    subtitleDirty = false
                    cancelTimer(Timer.SUBTITLE_FLUSH)
                    emit()
                } else {
                    scheduleSubtitleFlush(g)
                }
            }
            is VoiceCallEvent.TranscriptDone -> {
                if (!isPostMicActive()) return
                if (isRetiredResponse(event.responseId)) return
                if (activeResponseId == null && event.responseId != null) {
                    activeResponseId = event.responseId
                    activeResponseDone = false
                    activeResponseHasAudio = false
                    activeResponseDrained = false
                }
                cancelTimer(Timer.SILENCE)
                cancelTimer(Timer.WAITING)
                currentPhase = Phase.REPLYING
                replyBuf.setLength(0)
                replyBuf.append(event.text)
                replySnapshotText = DaidaiText.clean(event.text, DaidaiText.MAX_REPLY, keepNewlines = true)
                subtitleDirty = false
                cancelTimer(Timer.SUBTITLE_FLUSH)
                emit()
            }
            is VoiceCallEvent.ResponseAudioAccepted -> {
                if (!isPostMicActive()) return
                val id = event.responseId
                if (isRetiredResponse(id)) return
                if (id != null && activeResponseId != null && id != activeResponseId) return
                if (activeResponseId == null && id != null) {
                    activeResponseId = id
                    activeResponseDone = false
                    activeResponseHasAudio = false
                    activeResponseDrained = false
                }
                activeResponseHasAudio = true
                if (currentPhase != Phase.REPLYING) {
                    cancelTimer(Timer.SILENCE)
                    cancelTimer(Timer.WAITING)
                    currentPhase = Phase.REPLYING
                    emit()
                }
            }
            is VoiceCallEvent.AudioLevel -> Unit
            is VoiceCallEvent.ResponseDone -> {
                if (!isPostMicActive()) return
                val id = event.responseId
                if (isRetiredResponse(id)) return
                val cur = activeResponseId ?: return
                if (id != null && id != cur) return
                activeResponseDone = true
                flushSubtitleNow()
                if (!activeResponseHasAudio || activeResponseDrained) {
                    completeTurn(g)
                }
            }
            is VoiceCallEvent.PlaybackDrained -> {
                if (!isPostMicActive()) return
                val id = event.responseId
                if (isRetiredResponse(id)) return
                val cur = activeResponseId ?: return
                if (id != null && id != cur) return
                activeResponseDrained = true
                if (activeResponseDone) {
                    completeTurn(g)
                }
            }
            VoiceCallEvent.PlaybackFlushed, VoiceCallEvent.InputSuppressed -> Unit
        }
    }

    private fun enterWaiting(g: Int) {
        currentPhase = Phase.WAITING
        arm(Timer.WAITING, WAITING_TIMEOUT_MS) {
            if (g == gen && currentPhase == Phase.WAITING) {
                failCall(VoiceErrorCode.TIMEOUT, MuseErrorKind.NETWORK)
            }
        }
        emit()
    }

    private fun scheduleSubtitleFlush(g: Int) {
        subtitleDirty = true
        if (timers.containsKey(Timer.SUBTITLE_FLUSH)) return
        arm(Timer.SUBTITLE_FLUSH, SUBTITLE_THROTTLE_MS) {
            if (g == gen && subtitleDirty) {
                subtitleDirty = false
                emit()
            }
        }
    }

    private fun flushSubtitleNow() {
        cancelTimer(Timer.SUBTITLE_FLUSH)
        if (subtitleDirty) {
            subtitleDirty = false
            emit()
        }
    }

    private fun doInterrupt() {
        if (currentPhase != Phase.REPLYING) return
        val g = gen
        cancelTimer(Timer.SUBTITLE_FLUSH)
        cancelTimer(Timer.WAITING)
        subtitleDirty = false
        activeResponseId?.let {
            cancelledResponseIds.add(it)
            if (cancelledResponseIds.size > MAX_CANCELLED_IDS) {
                cancelledResponseIds.remove(cancelledResponseIds.first())
            }
        }
        try {
            sink.flushPcm()
        } catch (_: Exception) {
        }
        activeHandle?.bargeIn()
        completeTurn(g)
    }

    private fun completeTurn(g: Int) {
        if (g != gen || !isPostMicActive()) return
        cancelTimer(Timer.WAITING)
        cancelTimer(Timer.SUBTITLE_FLUSH)
        subtitleDirty = false
        completedTurns += 1
        lastReplyWasQuestion = isQuestion(replySnapshotText)
        activeResponseId?.let {
            completedResponseIds.add(it)
            if (completedResponseIds.size > MAX_CANCELLED_IDS) {
                completedResponseIds.remove(completedResponseIds.first())
            }
        }
        activeResponseId = null
        activeResponseDone = false
        activeResponseHasAudio = false
        activeResponseDrained = false
        if (completedTurns >= MAX_TURNS) {
            finishDone(MuseEndReason.LIMIT_TURNS, TurnOutcome.PLAYED, RealtimeVoiceCall.END_USER_HANGUP)
            return
        }
        currentPhase = Phase.LISTENING
        armSilenceTimer(g, if (lastReplyWasQuestion) QUESTION_SILENCE_MS else FOLLOW_SILENCE_MS)
        emit()
        requestPresenceCheck(g)
    }

    private fun armSilenceTimer(g: Int, delayMs: Long) {
        arm(Timer.SILENCE, delayMs) {
            if (g == gen && (currentPhase == Phase.LISTENING || currentPhase == Phase.HEARING)) {
                val reason = if (completedTurns == 0 && !hadSpeech) MuseEndReason.NO_SPEECH else MuseEndReason.DONE
                val outcome = if (reason == MuseEndReason.NO_SPEECH) TurnOutcome.ERROR else TurnOutcome.PLAYED
                finishDone(reason, outcome, RealtimeVoiceCall.END_IDLE_TIMEOUT)
            }
        }
    }

    private fun armPresenceTimer(g: Int) {
        arm(Timer.PRESENCE, PRESENCE_CHECK_MS) {
            if (g == gen && isActive()) {
                armPresenceTimer(g)
                requestPresenceCheck(g)
            }
        }
    }

    private fun requestPresenceCheck(g: Int) {
        try {
            checkPresenceOnMain { verdict ->
                scheduler.post { onPresenceResult(g, verdict) }
            }
        } catch (_: Exception) {
        }
    }

    private fun onPresenceResult(g: Int, verdict: GateVerdict) {
        if (g != gen || !isActive()) return
        val allowed = when (verdict.presence) {
            Presence.PRESENT -> true
            Presence.ABSENT -> false
            Presence.UNKNOWN -> !autoStarted
        }
        if (!allowed) {
            finishDone(MuseEndReason.PRESENCE_LOST, TurnOutcome.CANCELLED, RealtimeVoiceCall.END_USER_HANGUP)
        }
    }

    // ---- Completion & cleanup ----

    private fun finishDone(endReason: String, outcome: TurnOutcome, hangupReason: String) {
        if (!isActive() && currentPhase != Phase.ERROR) return
        val callTag = tag
        val callAuto = autoStarted
        gen++
        cancelAllTimers()
        val src = activeSource
        activeSource = null
        val handle = activeHandle
        activeHandle = null
        releaseMicAndHangup(src, handle, hangupReason)
        clearTransientState()
        currentPhase = Phase.IDLE
        emit()
        try {
            listener.onEnded(callAuto, endReason, outcome, callTag)
        } catch (_: Exception) {
        }
    }

    private fun failCall(code: VoiceErrorCode, museErr: MuseErrorKind?) {
        if (!isActive()) return
        val callTag = tag
        val callAuto = autoStarted
        val wasMicEverOpened = micEverOpened
        gen++
        cancelAllTimers()
        val src = activeSource
        activeSource = null
        val handle = activeHandle
        activeHandle = null
        releaseMicAndHangup(src, handle, RealtimeVoiceCall.END_USER_HANGUP)
        micOpen = false
        cuePlaying = false
        prepPhase = VoicePrepPhase.NONE
        brainAckToken = 0
        errorCode = code
        museError = museErr
        currentPhase = Phase.ERROR
        val g = gen
        arm(Timer.ERROR_CLEAR, VoiceLimits.ERROR_DISPLAY_MS) {
            if (g == gen && currentPhase == Phase.ERROR) {
                clearTransientState()
                currentPhase = Phase.IDLE
                emit()
            }
        }
        emit()
        val endReason = if (wasMicEverOpened) MuseEndReason.ERROR else MuseEndReason.PRE_MIC_ERROR
        try {
            listener.onEnded(callAuto, endReason, TurnOutcome.ERROR, callTag)
        } catch (_: Exception) {
        }
    }

    private fun releaseMicAndHangup(src: GatedPcmSource?, handle: MuseCallHandle?, hangupReason: String) {
        src?.closeNow()
        try {
            sink.flushPcm()
        } catch (_: Exception) {
        }
        try {
            chimePlayer.stop()
        } catch (_: Exception) {
        }
        if (handle != null) {
            runCleanupAsync {
                try {
                    src?.awaitMicReleased()
                } catch (_: Exception) {
                } finally {
                    handle.hangup(hangupReason)
                }
            }
        }
    }

    private fun invalidatedErrorKind(): MuseErrorKind = when (val st = backend.currentStoreState()) {
        is MuseStoreState.Invalidated -> if (st.within24hOfConfirm) MuseErrorKind.INVALIDATED_24H else MuseErrorKind.INVALIDATED
        else -> MuseErrorKind.INVALIDATED
    }

    private fun emit() {
        val voiceState = when (currentPhase) {
            Phase.IDLE, Phase.PREPARING -> VoiceState.IDLE
            Phase.LISTENING -> VoiceState.LISTENING
            Phase.HEARING -> VoiceState.HEARING
            Phase.WAITING -> VoiceState.WAITING
            Phase.REPLYING -> VoiceState.REPLYING
            Phase.ERROR -> VoiceState.ERROR
        }
        val active = isActive()
        val preparing = currentPhase == Phase.PREPARING
        val inCall = active
        val micNow = micOpen && activeSource?.isRecording == true
        val snap = VoiceSnapshot(
            state = voiceState,
            transcript = transcript,
            reply = replySnapshotText,
            error = if (currentPhase == Phase.ERROR) errorCode else null,
            diagnostics = null,
            micActive = micNow,
            noticePose = null,
            active = active,
            cuePlaying = cuePlaying,
            brain = if (active) MUSE_BRAIN else null,
            preparing = preparing,
            brainAck = if (preparing) brainAckToken else 0,
            prepPhase = if (preparing) prepPhase else VoicePrepPhase.NONE,
            inCall = inCall,
            museError = if (currentPhase == Phase.ERROR) museError else null,
        )
        if (snap == lastSnapshot) return
        lastSnapshot = snap
        try {
            listener.onSnapshot(snap)
        } catch (_: Exception) {
        }
    }

    private fun arm(timer: Timer, delayMs: Long, task: () -> Unit) {
        cancelTimer(timer)
        timers[timer] = scheduler.postDelayed({
            timers.remove(timer)
            task()
        }, maxOf(0L, delayMs))
    }

    private fun cancelTimer(timer: Timer) {
        timers.remove(timer)?.cancel()
    }

    private fun cancelAllTimers() {
        for (c in timers.values) c.cancel()
        timers.clear()
    }

    private fun isQuestion(text: String): Boolean {
        val end = text.trimEnd { it.isWhitespace() || it in "。.!！…」』）”" }
        return end.endsWith('?') || end.endsWith('？') || end.endsWith("ですか") ||
            end.endsWith("ますか") || end.endsWith("しょうか")
    }

    override fun toString(): String = "MuseCall(redacted)"

    companion object {
        val MUSE_BRAIN = BrainInfo(BrainName.MUSE, BrainEgress.CLOUD)
        const val PREPARING_TOTAL_MS = 60_000L
        const val LINK_READY_TIMEOUT_MS = 35_000L
        const val INITIAL_NO_SPEECH_MS = 10_000L
        const val FOLLOW_SILENCE_MS = 15_000L
        const val QUESTION_SILENCE_MS = 30_000L
        const val WAITING_TIMEOUT_MS = 45_000L
        const val CALL_CAP_MS = 300_000L
        const val PRESENCE_CHECK_MS = 30_000L
        const val SUBTITLE_THROTTLE_MS = 200L
        const val WAKE_BACKOFF_MS = 2_000L
        const val MAX_TURNS = 5
        private const val MAX_CANCELLED_IDS = 128
    }
}
