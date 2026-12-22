package io.github.ysogabe.miharashi.panel

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import io.github.ysogabe.miharashi.panel.muse.BtNameGuard
import io.github.ysogabe.miharashi.panel.muse.BtNamePort
import io.github.ysogabe.miharashi.panel.muse.BtNameStorage
import io.github.ysogabe.miharashi.panel.muse.MuseCall
import io.github.ysogabe.miharashi.panel.muse.MuseCallBackend
import io.github.ysogabe.miharashi.panel.muse.MuseCallHandle
import io.github.ysogabe.miharashi.panel.muse.MuseCallHandleResult
import io.github.ysogabe.miharashi.panel.muse.MuseCrypto
import io.github.ysogabe.miharashi.panel.muse.MuseErrorKind
import io.github.ysogabe.miharashi.panel.muse.MuseStore
import io.github.ysogabe.miharashi.panel.muse.MuseStoreState
import io.github.ysogabe.miharashi.panel.muse.MuseTestHooks
import io.github.ysogabe.miharashi.panel.muse.MuseText
import io.github.ysogabe.miharashi.panel.muse.MuseTokenKeeper
import io.github.ysogabe.miharashi.panel.muse.MuseVmEntry
import io.github.ysogabe.miharashi.panel.muse.RefreshOutcome
import io.github.ysogabe.miharashi.panel.muse.SavedPairing
import io.github.ysogabe.miharashi.panel.muse.ServerHosts
import io.github.ysogabe.miharashi.panel.muse.VoiceCallEvent
import io.github.ysogabe.miharashi.panel.muse.VoicePcmSink
import io.github.ysogabe.miharashi.panel.muse.VoicePcmSource
import io.github.ysogabe.miharashi.panel.muse.WakeVmAnswer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Robolectric integration test for Muse Direct through real PanelActivity + real DaidaiView + MuseCall.
 * Covers AC29(a), AC34 (real onDraw brainNotice ack + stays visible in WAITING/REPLYING),
 * AC35 (all 5 leave paths synchronously stop mic), and AC38 (right-swipe from ERROR).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PanelActivityMuseVoiceTest {

    private class FakeCrypto : MuseCrypto {
        private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val rng = SecureRandom()
        override fun encrypt(plaintext: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            return byteArrayOf(0x01) + iv + c.doFinal(plaintext)
        }
        override fun decrypt(blob: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob.copyOfRange(1, 13)))
            return c.doFinal(blob, 13, blob.size - 13)
        }
        override fun deleteKey() {}
    }

    private class RecordingAudio : AudioSource {
        var starts = 0
        var stops = 0
        @Volatile override var recording = false
        override fun start(onPcm: (ByteArray) -> Unit, onError: (VoiceErrorCode) -> Unit) = start(onPcm, onError) { true }
        override fun start(onPcm: (ByteArray) -> Unit, onError: (VoiceErrorCode) -> Unit, isCurrent: () -> Boolean) {
            starts++
            if (!isCurrent()) return
            recording = true
        }
        override fun stop() {
            stops++
            recording = false
        }
    }

    private class NoOpBtStorage : BtNameStorage {
        override fun getBackup(): String? = null
        override fun saveBackupSync(name: String): Boolean = true
        override fun clearBackupSync(): Boolean = true
    }

    private class NoOpBtPort : BtNamePort {
        override fun isEnabled(): Boolean = false
        override fun readName(): String? = null
        override fun writeName(name: String): Boolean = false
    }

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val sensor: Sensor = ShadowSensor.newInstance(Sensor.TYPE_LIGHT)
    private val manager get() = shadowOf(context.getSystemService(SensorManager::class.java))
    private lateinit var museDir: File
    private lateinit var store: MuseStore
    private lateinit var pairing: SavedPairing
    private val audios = mutableListOf<RecordingAudio>()
    private var lastEventCb: ((VoiceCallEvent) -> Unit)? = null
    private var lastFinishedCb: ((MuseCallHandleResult) -> Unit)? = null
    private var bargeIns = 0
    private var hangups = 0
    private var sinkFlushes = 0

    @Before
    fun setUp() {
        museDir = Files.createTempDirectory("panel-muse-voice").toFile()
        store = MuseStore(museDir, FakeCrypto())
        val nowSec = System.currentTimeMillis() / 1000L
        pairing = store.saveCompletedPairing(
            SavedPairing(
                accessToken = "acc-muse",
                refreshToken = "ref-muse",
                tokenType = "device",
                apiUrl = "https://api.muse.ai",
                apiUrlV2 = "https://api.muse.ai",
                noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
                accessTokenSavedAt = nowSec,
                nodeId = "gadget-123456",
                pairingId = "pair-1",
            ),
            nowEpochSec = nowSec,
        )
        audios.clear()
        lastEventCb = null
        lastFinishedCb = null
        bargeIns = 0
        hangups = 0
        sinkFlushes = 0
        manager.addSensor(sensor)
        context.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().clear().commit()

        PanelActivity.testMuseStoreFactory = { store }
        PanelActivity.testBtNameGuardFactory = { BtNameGuard(NoOpBtStorage(), NoOpBtPort()) }
        PanelActivity.testMuseTokenKeeperFactory = { st, route, _, onChange ->
            MuseTokenKeeper(
                store = st,
                api = MuseTestHooks.apiClient(enforceAllowlist = false),
                routeProvider = route,
                networkAvailable = { false },
                nowEpochSec = { nowSec },
                onStateChanged = onChange,
            )
        }
        PanelActivity.testStartSound = StartSound {}
        PanelActivity.testMuseRuntimeFactory = { listener, presenceEval ->
            val main = android.os.Handler(Looper.getMainLooper())
            val scheduler = HandlerScheduler(main)
            val backend = object : MuseCallBackend {
                override fun ensureFreshToken() = RefreshOutcome.Fresh(pairing)
                override fun forceRefreshTokenAfter401(pairingId: String, failedRefreshSha256: String) = RefreshOutcome.NetworkError
                override fun currentStoreState() = store.state()
                override fun fetchVms(accessToken: String, apiRoot: String) =
                    listOf(MuseVmEntry("wss://vm1.metaaivm.com", "vm-tok", "vm", "vm-1", true)) to 200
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
                ): MuseCallHandle {
                    lastEventCb = onEvent
                    lastFinishedCb = onFinished
                    return object : MuseCallHandle {
                        override fun bargeIn() { bargeIns++ }
                        override fun hangup(reason: String) { hangups++ }
                    }
                }
            }
            val sink = object : VoicePcmSink {
                override val queueCapacityBytes = 240_000
                override var queuedBytes = 0
                override fun writePcm(pcm: ByteArray, responseId: String?): Int = 0
                override fun flushPcm(): Int { sinkFlushes++; return 0 }
            }
            val call = MuseCall(
                backend = backend,
                audioSourceFactory = { RecordingAudio().also { audios += it } },
                sink = sink,
                chimePlayer = object : ReplyPlayer {
                    override fun play(wav: ByteArray, onDone: (Boolean) -> Unit) { onDone(true) }
                    override fun stop() {}
                },
                clock = { SystemClock.elapsedRealtime() },
                scheduler = scheduler,
                worker = object : SessionWorker {
                    override fun <T> run(call: () -> T, deliver: (Result<T>) -> Unit) {
                        val r = runCatching(call)
                        scheduler.post { deliver(r) }
                    }
                },
                listener = listener,
                checkPresenceOnMain = { cb -> cb(presenceEval(SystemClock.elapsedRealtime())) },
                deviceIdProvider = { "hatch-link:02:00:00:00:00:01" },
                chimeWav = { ByteArray(44) },
                runCleanupAsync = { block -> kotlinx.coroutines.runBlocking { block() } },
            )
            object : VoiceRuntime {
                override val selfPaced = true
                override fun start(reason: StartReason, noticeId: String?, autoStarted: Boolean) {}
                override fun retry() {}
                override fun start(request: TurnRequest) = call.start(request)
                override fun retry(request: TurnRequest) = call.retry(request)
                override fun endConversation(handle: String) {}
                override fun brainNoticeDrawn(token: Int) = call.brainNoticeDrawn(token)
                override fun interrupt() = call.interrupt()
                override fun cancel() = call.cancel()
                override fun stopMicNow() = call.stopMicNow()
                override fun close() = call.cancel()
            }
        }
    }

    @After
    fun tearDown() {
        PanelActivity.testMuseStoreFactory = null
        PanelActivity.testBtNameGuardFactory = null
        PanelActivity.testMuseTokenKeeperFactory = null
        PanelActivity.testMuseRuntimeFactory = null
        PanelActivity.testStartSound = null
        museDir.deleteRecursively()
    }

    private fun idleFor(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private class Fixture(val controller: ActivityController<PanelActivity>) {
        val activity: PanelActivity = controller.get()
        val pager = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as PagerLayout
        val panel = pager.pageA as PanelView
        val daidai = pager.pageB as DaidaiView
        private var down = 0L

        private fun send(action: Int, x: Float, y: Float) {
            val e = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0)
            pager.dispatchTouchEvent(e)
            e.recycle()
        }

        fun swipe(from: Float, to: Float, steps: Int = 6, stepMs: Long = 20) {
            val w = pager.width.toFloat()
            val y = pager.height / 2f
            down = SystemClock.uptimeMillis()
            send(MotionEvent.ACTION_DOWN, w * from, y)
            for (i in 1..steps) { shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS); send(MotionEvent.ACTION_MOVE, w * (from + (to - from) * i / steps), y) }
            shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
            send(MotionEvent.ACTION_UP, w * to, y)
        }

        fun toB() { swipe(0.9f, 0.3f); shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS); check(pager.position == 1f) }
        fun toA() { swipe(0.3f, 0.9f); shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS); check(pager.position == 0f) }

        fun tap() {
            val t = SystemClock.uptimeMillis()
            val x = pager.width / 2f
            val y = pager.height / 2f
            pager.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
            pager.dispatchTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, x, y, 0))
        }

        fun drawDaidai() {
            val bmp = Bitmap.createBitmap(daidai.width, daidai.height, Bitmap.Config.ARGB_8888)
            daidai.draw(Canvas(bmp))
            bmp.recycle()
        }

        fun openSettings() {
            val f = PanelView::class.java.getDeclaredField("onSettings").apply { isAccessible = true }
            @Suppress("UNCHECKED_CAST")
            (f.get(panel) as () -> Unit)()
        }

        fun deliver(status: KioskStatus) {
            val m = PanelActivity::class.java.getDeclaredMethod("onKioskState", PanelState::class.java).apply { isAccessible = true }
            m.invoke(activity, PanelState().withStatus(status, SystemClock.elapsedRealtime()))
        }

        fun injectIdleSync() {
            val f = PanelActivity::class.java.getDeclaredField("sync").apply { isAccessible = true }
            f.set(activity, KioskSync(KioskClient("http://127.0.0.1:9", "panel-token-0123456789"), PanelState()) { })
        }

        fun finish() { controller.pause().stop().destroy() }
    }

    private fun startActiveMuseCall(): Fixture {
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        context.getSharedPreferences("panel", Context.MODE_PRIVATE).edit()
            .putString("voice_route", "muse")
            // NO bridge URL or token (AC29a)
            .commit()
        val f = Fixture(Robolectric.buildActivity(PanelActivity::class.java).setup())
        f.toB()
        idleFor(500)
        assertNotNull("handle should be created with no bridge config (AC29a)", lastEventCb)
        lastEventCb!!.invoke(VoiceCallEvent.Ready)
        idleFor(50)
        assertEquals("mic must not start before real DaidaiView.draw()", 0, audios.single().starts)
        f.drawDaidai()
        idleFor(500)
        assertEquals("mic starts after real DaidaiView.draw() ack", 1, audios.single().starts)
        assertTrue(audios.single().recording)
        return f
    }

    @Test
    fun ac29a_ac34_ac38_realViewAckKeepsNoticeInWaitingReplyingTapInterruptAndRightSwipeOnError() {
        val f = startActiveMuseCall()
        try {
            // WAITING keeps brainNotice
            lastEventCb!!.invoke(VoiceCallEvent.ResponseCreated("r1"))
            idleFor(50)
            assertEquals(VoiceState.WAITING, f.daidai.uiState.voice)
            assertEquals(MuseText.BRAIN_NOTICE_MUSE, f.daidai.uiState.brainNotice)
            f.drawDaidai()

            // REPLYING keeps brainNotice and tap interrupts
            lastEventCb!!.invoke(VoiceCallEvent.TranscriptDelta("r1", "こんにちは"))
            lastEventCb!!.invoke(VoiceCallEvent.ResponseAudioAccepted("r1"))
            idleFor(50)
            assertEquals(VoiceState.REPLYING, f.daidai.uiState.voice)
            assertEquals(MuseText.BRAIN_NOTICE_MUSE, f.daidai.uiState.brainNotice)
            f.drawDaidai()
            f.tap()
            idleFor(50)
            assertTrue(sinkFlushes >= 1)
            assertEquals(1, bargeIns)
            assertEquals(VoiceState.LISTENING, f.daidai.uiState.voice)

            // Disconnect shows ERROR bubble and right-swipe returns to A (AC38)
            lastFinishedCb!!.invoke(MuseCallHandleResult.Ended(io.github.ysogabe.miharashi.panel.muse.RealtimeVoiceCall.END_STREAM_ERROR))
            idleFor(50)
            assertEquals(VoiceState.ERROR, f.daidai.uiState.voice)
            assertEquals(MuseErrorKind.DISCONNECTED, f.daidai.uiState.museError)
            f.toA()
            assertEquals(0f, f.pager.position, 0f)
        } finally {
            f.finish()
        }
    }

    @Test
    fun ac35_allFiveLeavePathsSynchronouslyStopMic() {
        val leavePaths: List<Pair<String, (Fixture) -> Unit>> = listOf(
            "back_to_a" to { f -> f.toA() },
            "pause" to { f -> f.controller.pause() },
            "standby_clock" to { f -> f.panel.onSleepChanged(true) },
            "settings" to { f -> f.openSettings() },
            "dark_off" to { f ->
                // Keep call alive in WAITING (45s) past the 30s darkness threshold while mic stays open.
                lastEventCb!!.invoke(VoiceCallEvent.ResponseCreated("r-dark"))
                idleFor(50)
                f.injectIdleSync()
                val display = KioskStatus.parse(javaClass.getResource("/fixtures/status-display.json")!!.readText())
                    .copy(display = DisplayInfo(true, "auto", true))
                manager.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(sensor).setValues(floatArrayOf(0f)).build(), sensor)
                idleFor(27_000)
                f.deliver(display)
                idleFor(3_500)
            },
        )
        for ((name, leave) in leavePaths) {
            audios.clear()
            hangups = 0
            val f = startActiveMuseCall()
            try {
                val audio = audios.single()
                assertTrue(name, audio.recording)
                leave(f)
                assertFalse("$name must stop mic synchronously", audio.recording)
                assertTrue("$name must call audio.stop()", audio.stops >= 1)
                idleFor(50)
                assertTrue("$name must hang up after mic release", hangups >= 1)
            } finally {
                f.finish()
            }
        }
    }
}
