// Production VoiceRuntime for Muse Direct (docs/muse-direct/design.md §3.2, §4.1, §5.5).
package io.github.ysogabe.miharashi.panel.muse

import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import io.github.ysogabe.miharashi.panel.Clock
import io.github.ysogabe.miharashi.panel.ExecutorSessionWorker
import io.github.ysogabe.miharashi.panel.GateVerdict
import io.github.ysogabe.miharashi.panel.HandlerScheduler
import io.github.ysogabe.miharashi.panel.MicAudioSource
import io.github.ysogabe.miharashi.panel.StartReason
import io.github.ysogabe.miharashi.panel.TurnRequest
import io.github.ysogabe.miharashi.panel.VoiceRuntime
import io.github.ysogabe.miharashi.panel.VoiceSessionListener
import io.github.ysogabe.miharashi.panel.WavPlayer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MuseVoiceRuntime(
    context: Context,
    private val store: MuseStore,
    tokenKeeper: MuseTokenKeeper,
    listener: VoiceSessionListener,
    private val presenceEvaluator: (Long) -> GateVerdict,
    private val mainHandler: Handler,
) : VoiceRuntime {
    override val selfPaced: Boolean get() = true

    private val appContext = context.applicationContext
    private val thread = HandlerThread("muse-call").also { it.start() }
    private val scheduler = HandlerScheduler(Handler(thread.looper))
    private val executor: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "muse-io").apply { isDaemon = true }
    }
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val clock = Clock { SystemClock.elapsedRealtime() }
    private val player = PcmStreamPlayer(appContext)
    private val chimePlayer = WavPlayer(appContext)
    private val closed = AtomicBoolean(false)

    private val call = MuseCall(
        backend = RealMuseCallBackend(
            store = store,
            tokenKeeper = tokenKeeper,
            clock = clock,
        ),
        audioSourceFactory = {
            MicAudioSource(
                context = appContext,
                sampleRateHz = RealtimeVoiceCall.SAMPLE_RATE,
                chunkSamples = RealtimeVoiceCall.FRAME_SAMPLES,
            )
        },
        sink = player,
        chimePlayer = chimePlayer,
        clock = clock,
        scheduler = scheduler,
        worker = ExecutorSessionWorker(executor, scheduler),
        listener = listener,
        checkPresenceOnMain = { callback ->
            mainHandler.post {
                val verdict = try {
                    presenceEvaluator(clock.nowMs())
                } catch (_: Exception) {
                    GateVerdict(io.github.ysogabe.miharashi.panel.Presence.UNKNOWN, "error")
                }
                callback(verdict)
            }
        },
        deviceIdProvider = { store.loadOrCreateIdentity().deviceId },
        runCleanupAsync = { block ->
            cleanupScope.launch {
                try {
                    block()
                } catch (_: Exception) {
                }
            }
        },
    )

    override fun start(reason: StartReason, noticeId: String?, autoStarted: Boolean) {
        if (closed.get()) return
        call.start(TurnRequest(reason, noticeId, autoStarted))
    }

    override fun retry() {
        if (closed.get()) return
        call.retry(TurnRequest(StartReason.SWIPE, null, autoStarted = false))
    }

    override fun start(request: TurnRequest) {
        if (closed.get()) return
        call.start(request)
    }

    override fun retry(request: TurnRequest) {
        if (closed.get()) return
        call.retry(request)
    }

    override fun endConversation(handle: String) {
        // Muse Direct manages single-call lifetime directly; no bridge conversation handle.
    }

    override fun brainNoticeDrawn(token: Int) {
        if (closed.get()) return
        call.brainNoticeDrawn(token)
    }

    override fun interrupt() {
        if (closed.get()) return
        call.interrupt()
    }

    override fun cancel() {
        if (closed.get()) return
        call.cancel()
    }

    override fun stopMicNow() {
        call.stopMicNow()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        call.cancel()
        call.stopMicNow()
        player.close()
        chimePlayer.stop()
        scheduler.postDelayed(
            {
                cleanupScope.cancel()
                executor.shutdown()
                thread.quitSafely()
            },
            CLEANUP_GRACE_MS,
        )
    }

    override fun toString(): String = "MuseVoiceRuntime(redacted)"

    private companion object {
        const val CLEANUP_GRACE_MS = 7_000L
    }
}
