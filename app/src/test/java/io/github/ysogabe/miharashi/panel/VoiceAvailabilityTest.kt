package io.github.ysogabe.miharashi.panel

import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.ViewGroup
import io.github.ysogabe.miharashi.panel.muse.BtNameGuard
import io.github.ysogabe.miharashi.panel.muse.BtNamePort
import io.github.ysogabe.miharashi.panel.muse.BtNameStorage
import io.github.ysogabe.miharashi.panel.muse.MuseApiClient
import io.github.ysogabe.miharashi.panel.muse.MuseCrypto
import io.github.ysogabe.miharashi.panel.muse.MuseErrorKind
import io.github.ysogabe.miharashi.panel.muse.MuseGuideKind
import io.github.ysogabe.miharashi.panel.muse.MuseStore
import io.github.ysogabe.miharashi.panel.muse.MuseStoreState
import io.github.ysogabe.miharashi.panel.muse.MuseTestHooks
import io.github.ysogabe.miharashi.panel.muse.MuseText
import io.github.ysogabe.miharashi.panel.muse.MuseTokenKeeper
import io.github.ysogabe.miharashi.panel.muse.MuseValidation
import io.github.ysogabe.miharashi.panel.muse.SavedPairing
import io.github.ysogabe.miharashi.panel.muse.ServerHosts
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class VoiceAvailabilityTest {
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

    private class FakeRuntime(override val selfPaced: Boolean, val listener: VoiceSessionListener) : VoiceRuntime {
        val calls = mutableListOf<String>()
        var closed = false
        override fun start(reason: StartReason, noticeId: String?, autoStarted: Boolean) { calls += "oldStart" }
        override fun retry() { calls += "oldRetry" }
        override fun start(request: TurnRequest) { calls += "start" }
        override fun retry(request: TurnRequest) { calls += "retry" }
        override fun endConversation(handle: String) { calls += "endConversation" }
        override fun cancel() { calls += "cancel" }
        override fun stopMicNow() { calls += "stopMic" }
        override fun interrupt() { calls += "interrupt" }
        override fun close() { closed = true; calls += "close" }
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
    private val validSdk = "mgst_" + "A".repeat(42) + "0"
    private lateinit var museDir: File
    private lateinit var store: MuseStore
    private lateinit var bridgeServer: MockWebServer
    private lateinit var museServer: MockWebServer
    private val nowSec = AtomicLong(10_000L)
    private val museRuntimes = mutableListOf<FakeRuntime>()
    private val bridgeRuntimes = mutableListOf<FakeRuntime>()
    private val cueCreated = AtomicInteger(0)
    private val cueClosed = AtomicInteger(0)

    @Before
    fun setUp() {
        museDir = Files.createTempDirectory("voice-avail-test").toFile()
        store = MuseStore(museDir, FakeCrypto())
        bridgeServer = MockWebServer().apply { start() }
        museServer = MockWebServer().apply { start() }
        museRuntimes.clear()
        bridgeRuntimes.clear()
        cueCreated.set(0)
        cueClosed.set(0)
        context.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().clear().commit()

        val museApi: MuseApiClient = MuseTestHooks.apiClient(
            MuseTestHooks.defaultTestHttpClient().newBuilder()
                .addInterceptor { chain ->
                    val orig = chain.request()
                    val rewritten = orig.url.newBuilder()
                        .scheme("http")
                        .host(museServer.hostName)
                        .port(museServer.port)
                        .build()
                    chain.proceed(orig.newBuilder().url(rewritten).build())
                }
                .build(),
            enforceAllowlist = false,
        )

        PanelActivity.testMuseStoreFactory = { store }
        PanelActivity.testBtNameGuardFactory = { BtNameGuard(NoOpBtStorage(), NoOpBtPort()) }
        PanelActivity.testMuseTokenKeeperFactory = { st, route, net, onChange ->
            MuseTokenKeeper(
                store = st,
                api = museApi,
                routeProvider = route,
                networkAvailable = { true },
                nowEpochSec = { nowSec.get() },
                onStateChanged = onChange,
                pollIntervalMs = 60_000L,
            )
        }
        PanelActivity.testMuseRuntimeFactory = { l, _ ->
            FakeRuntime(selfPaced = true, listener = l).also { museRuntimes += it }
        }
        PanelActivity.testVoiceRuntimeFactory = VoiceRuntimeFactory { _, l ->
            FakeRuntime(selfPaced = false, listener = l).also { bridgeRuntimes += it }
        }
        PanelActivity.testCueFactory = CueSourceFactory { _ ->
            cueCreated.incrementAndGet()
            object : CueSource {
                override fun get(name: String): ByteArray? = null
                override fun refreshIfDue() {}
                override fun close() { cueClosed.incrementAndGet() }
            }
        }
        PanelActivity.testStartSound = StartSound {}
    }

    @After
    fun tearDown() {
        PanelActivity.testMuseStoreFactory = null
        PanelActivity.testBtNameGuardFactory = null
        PanelActivity.testMuseTokenKeeperFactory = null
        PanelActivity.testMuseRuntimeFactory = null
        PanelActivity.testVoiceRuntimeFactory = null
        PanelActivity.testCueFactory = null
        PanelActivity.testStartSound = null
        bridgeServer.shutdown()
        museServer.shutdown()
        museDir.deleteRecursively()
    }

    private fun seedPairing(
        invalidated: Boolean = false,
        savedAt: Long = 10_000L,
        confirmedAt: Long = 10_000L,
        invalidatedAt: Long = confirmedAt + 60,
        pairingId: String = "pair-1",
    ): SavedPairing {
        val c = store.saveCompletedPairing(
            SavedPairing(
                accessToken = "acc-secret",
                refreshToken = "ref-secret",
                tokenType = "device",
                apiUrl = "https://api.muse.ai",
                apiUrlV2 = "https://api.muse.ai",
                noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
                accessTokenSavedAt = savedAt,
                nodeId = "gadget-abcdef",
                pairingId = pairingId,
            ),
            nowEpochSec = confirmedAt,
        )
        return if (invalidated) {
            store.markInvalidated(c.pairingId, MuseValidation.sha256Hex(c.refreshToken), invalidatedAt)!!
        } else {
            c
        }
    }

    private fun idle(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)

    private class Fixture(val controller: ActivityController<PanelActivity>) {
        val activity: PanelActivity = controller.get()
        val pager = activity.findViewById<ViewGroup>(android.R.id.content).getChildAt(0) as PagerLayout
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
            for (i in 1..steps) {
                shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
                send(MotionEvent.ACTION_MOVE, w * (from + (to - from) * i / steps), y)
            }
            shadowOf(Looper.getMainLooper()).idleFor(stepMs, TimeUnit.MILLISECONDS)
            send(MotionEvent.ACTION_UP, w * to, y)
        }

        fun toB() {
            swipe(0.9f, 0.3f)
            shadowOf(Looper.getMainLooper()).idleFor(400, TimeUnit.MILLISECONDS)
            check(pager.position == 1f) { "B に入れなかった: ${pager.position}" }
        }

        fun tap() {
            val t = SystemClock.uptimeMillis()
            val x = pager.width / 2f
            val y = pager.height / 2f
            pager.dispatchTouchEvent(MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, x, y, 0))
            pager.dispatchTouchEvent(MotionEvent.obtain(t, t + 40, MotionEvent.ACTION_UP, x, y, 0))
        }

        fun draw(): Bitmap {
            val bmp = Bitmap.createBitmap(daidai.width, daidai.height, Bitmap.Config.ARGB_8888)
            daidai.draw(Canvas(bmp))
            return bmp
        }

        fun finish() { controller.pause().stop().destroy() }
    }

    private fun launch(prefs: android.content.SharedPreferences.Editor.() -> Unit): Fixture {
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setKeyguardLocked(true)
        context.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().apply(prefs).commit()
        return Fixture(Robolectric.buildActivity(PanelActivity::class.java).setup())
    }

    private fun bridgeUrl() = bridgeServer.url("").toString().trimEnd('/')

    // ---- Pure evaluate() matrix ----

    @Test
    fun evaluateCoversAllRoutesAndStatesWithoutCallingMuseStateOnBridgeOrOff() {
        val bridgeCfg = DaidaiSettings(url = "http://127.0.0.1:8800", token = "bridge-token-0123456789")
        val bridgeEmpty = DaidaiSettings()
        var museCalls = 0
        val dummyPairing = SavedPairing(
            accessToken = "acc-secret",
            refreshToken = "ref-secret",
            tokenType = "device",
            apiUrl = "https://api.muse.ai",
            apiUrlV2 = "https://api.muse.ai",
            noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
            accessTokenSavedAt = 100L,
            nodeId = "gadget-123456",
            pairingId = "pid-1",
            confirmed = true,
            confirmedAt = 100L,
        )

        // BRIDGE never reads museState
        val bOn = VoiceAvailability.evaluate(VoiceRoute.BRIDGE, bridgeCfg) { museCalls++; MuseStoreState.Unregistered }
        assertTrue(bOn.canStart)
        assertTrue(bOn.shouldFetchGreeting)
        assertNull(bOn.museGuide)
        assertEquals(0, museCalls)

        val bOff = VoiceAvailability.evaluate(VoiceRoute.BRIDGE, bridgeEmpty) { museCalls++; MuseStoreState.Unregistered }
        assertFalse(bOff.canStart)
        assertFalse(bOff.shouldFetchGreeting)
        assertNull(bOff.museGuide)
        assertEquals(0, museCalls)

        // OFF never reads museState
        val off = VoiceAvailability.evaluate(VoiceRoute.OFF, bridgeCfg) { museCalls++; MuseStoreState.Connected(dummyPairing, null) }
        assertFalse(off.canStart)
        assertFalse(off.shouldFetchGreeting)
        assertEquals(MuseGuideKind.ROUTE_OFF, off.museGuide)
        assertEquals(MuseText.GUIDE_ROUTE_OFF, off.guideTitle)
        assertEquals(0, museCalls)

        // MUSE never sets shouldFetchGreeting
        val mUnreg = VoiceAvailability.evaluate(VoiceRoute.MUSE, bridgeCfg) { MuseStoreState.Unregistered }
        assertFalse(mUnreg.canStart)
        assertFalse(mUnreg.shouldFetchGreeting)
        assertEquals(MuseGuideKind.UNREGISTERED, mUnreg.museGuide)

        val mTok = VoiceAvailability.evaluate(VoiceRoute.MUSE, bridgeCfg) { MuseStoreState.TokenRegistered("12345678") }
        assertFalse(mTok.canStart)
        assertEquals(MuseGuideKind.UNREGISTERED, mTok.museGuide)

        val mInv = VoiceAvailability.evaluate(VoiceRoute.MUSE, bridgeCfg) { MuseStoreState.Invalidated(dummyPairing.copy(invalidated = true), null, within24hOfConfirm = false) }
        assertFalse(mInv.canStart)
        assertEquals(MuseGuideKind.INVALIDATED, mInv.museGuide)

        val mInv24 = VoiceAvailability.evaluate(VoiceRoute.MUSE, bridgeCfg) { MuseStoreState.Invalidated(dummyPairing.copy(invalidated = true), null, within24hOfConfirm = true) }
        assertFalse(mInv24.canStart)
        assertEquals(MuseGuideKind.INVALIDATED_24H, mInv24.museGuide)

        val mConn = VoiceAvailability.evaluate(VoiceRoute.MUSE, bridgeEmpty) { MuseStoreState.Connected(dummyPairing, null) }
        assertTrue(mConn.canStart)
        assertFalse(mConn.shouldFetchGreeting)
        assertNull(mConn.museGuide)
        assertFalse(mConn.toString().contains("acc-secret"))
        assertFalse(mConn.toString().contains("ref-secret"))
        assertFalse(bOn.toString().contains("bridge-token-0123456789"))
    }

    // ---- AC29(b): Zero bridge calls on muse / off; zero Muse calls on bridge / off ----

    @Test
    fun ac29b_museRouteWithBridgeSettingsMakesZeroBridgeRequestsIncludingResumeAndRetry() {
        seedPairing(savedAt = nowSec.get())
        val f = launch {
            putString("voice_route", "muse")
            putString("daidai_url", bridgeUrl())
            putString("daidai_token", "bridge-token-0123456789")
        }
        try {
            idle(200)
            f.toB()
            idle(500)
            assertEquals(1, museRuntimes.size)
            assertEquals(0, bridgeRuntimes.size)
            museRuntimes.single().listener.onSnapshot(VoiceSnapshot(state = VoiceState.ERROR, museError = MuseErrorKind.NETWORK))
            idle(50)
            f.tap()
            idle(200)
            assertEquals(1, museRuntimes.single().calls.count { it == "retry" })
            assertEquals("muse 経路ではブリッジの挨拶取り直しを一切作らない", 0, cueCreated.get())
            assertEquals("muse 経路ではブリッジへ 0 回", 0, bridgeServer.requestCount)
        } finally {
            f.finish()
        }
    }

    @Test
    fun ac29b_offRouteMakesZeroBridgeAndZeroMuseCallsEvenWhenStale() {
        seedPairing(savedAt = 0L) // stale (>3h)
        nowSec.set(20_000L)
        val f = launch {
            putString("voice_route", "off")
            putString("daidai_url", bridgeUrl())
            putString("daidai_token", "bridge-token-0123456789")
        }
        try {
            idle(300)
            f.toB()
            idle(600)
            assertEquals(0, museRuntimes.size)
            assertEquals(0, bridgeRuntimes.size)
            assertEquals(0, cueCreated.get())
            assertEquals(0, bridgeServer.requestCount)
            assertEquals(0, museServer.requestCount)
            assertEquals(SetupGuide.NOT_CONFIGURED, f.daidai.uiState.guide)
            assertEquals(MuseGuideKind.ROUTE_OFF, f.daidai.uiState.museGuide)
        } finally {
            f.finish()
        }
    }

    @Test
    fun ac29b_bridgeRouteWithStaleMuseTokenNeverRefreshesMuse() {
        seedPairing(savedAt = 0L) // stale (>3h)
        nowSec.set(20_000L)
        val f = launch {
            putString("voice_route", "bridge")
            putString("daidai_url", bridgeUrl())
            putString("daidai_token", "bridge-token-0123456789")
        }
        try {
            idle(400)
            assertEquals("bridge 経路では MuseTokenKeeper が更新しない", 0, museServer.requestCount)
            assertEquals(1, cueCreated.get())
            f.toB()
            idle(500)
            assertEquals(1, bridgeRuntimes.size)
            assertEquals(0, museRuntimes.size)
            assertEquals(0, museServer.requestCount)
        } finally {
            f.finish()
        }
    }

    // ---- AC29(c) / AC26: Muse guides create 0 runtimes ----

    @Test
    fun ac29c_ac26_museUnavailableStatesShowExactGuideAndCreateZeroRuntimes() {
        val wallNow = System.currentTimeMillis() / 1000L
        val cases = listOf<Triple<String, () -> Unit, MuseGuideKind>>(
            Triple("unregistered", { store.clearAll() }, MuseGuideKind.UNREGISTERED),
            Triple("token_registered", { store.clearAll(); store.saveSdkToken(validSdk) }, MuseGuideKind.UNREGISTERED),
            Triple("invalidated_old", {
                store.clearAll()
                seedPairing(
                    invalidated = true,
                    confirmedAt = wallNow - 200_000L,
                    invalidatedAt = wallNow - 10_000L,
                )
            }, MuseGuideKind.INVALIDATED),
            Triple("invalidated_24h", {
                store.clearAll()
                seedPairing(invalidated = true, confirmedAt = wallNow - 500L)
            }, MuseGuideKind.INVALIDATED_24H),
        )
        for ((name, setupState, expectedGuide) in cases) {
            setupState()
            museRuntimes.clear()
            val f = launch { putString("voice_route", "muse") }
            try {
                f.toB()
                idle(800)
                assertEquals(name, 0, museRuntimes.size)
                assertEquals(name, SetupGuide.NOT_CONFIGURED, f.daidai.uiState.guide)
                assertEquals(name, expectedGuide, f.daidai.uiState.museGuide)
                f.draw().recycle()
            } finally {
                f.finish()
            }
        }
    }

    // ---- AC29(e): Muse error-tap retry works with NO bridge settings ----

    @Test
    fun ac29e_museErrorTapRetriesWithoutBridgeSettings() {
        seedPairing(savedAt = nowSec.get())
        val f = launch { putString("voice_route", "muse") }
        try {
            f.toB()
            idle(500)
            val rt = museRuntimes.single()
            rt.listener.onSnapshot(VoiceSnapshot(state = VoiceState.ERROR, museError = MuseErrorKind.VM_WAKE))
            idle(50)
            f.tap()
            assertEquals(1, rt.calls.count { it == "retry" })
            assertEquals(0, bridgeServer.requestCount)
            assertEquals(0, cueCreated.get())
        } finally {
            f.finish()
        }
    }

    @Test
    fun routeChangeOnResumeDisposesOldRuntimeAndClosesCueSource() {
        seedPairing(savedAt = nowSec.get())
        val f = launch {
            putString("voice_route", "bridge")
            putString("daidai_url", bridgeUrl())
            putString("daidai_token", "bridge-token-0123456789")
        }
        try {
            f.toB()
            idle(500)
            val oldBridge = bridgeRuntimes.single()
            assertEquals(1, cueCreated.get())
            f.controller.pause()
            context.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().putString("voice_route", "muse").commit()
            f.controller.resume()
            idle(200)
            assertTrue(oldBridge.closed)
            assertTrue(cueClosed.get() >= 1)
            f.toB()
            idle(500)
            assertEquals(1, museRuntimes.size)
            assertEquals(1, cueCreated.get())
        } finally {
            f.finish()
        }
    }

    // ---- AC34 / AC38: DaidaiUiState & DaidaiView rendering ----

    @Test
    fun brainNoticeAndInCallAndPrepPhaseAndMuseErrorsRenderSafely() {
        val museBrain = BrainInfo(BrainName.MUSE, BrainEgress.CLOUD)
        assertEquals(MuseText.BRAIN_NOTICE_MUSE, DaidaiText.brainNotice(museBrain))

        // inCall = true keeps brainNotice through WAITING and REPLYING
        assertEquals(
            MuseText.BRAIN_NOTICE_MUSE,
            DaidaiUiState(voice = VoiceState.WAITING, inCall = true, brain = museBrain).brainNotice,
        )
        assertEquals(
            MuseText.BRAIN_NOTICE_MUSE,
            DaidaiUiState(voice = VoiceState.REPLYING, inCall = true, reply = "こんにちは", brain = museBrain).brainNotice,
        )
        // inCall = false preserves bridge behavior (null in WAITING / REPLYING)
        assertNull(DaidaiUiState(voice = VoiceState.WAITING, inCall = false, brain = museBrain).brainNotice)
        assertNull(DaidaiUiState(voice = VoiceState.REPLYING, inCall = false, reply = "こんにちは", brain = museBrain).brainNotice)

        // prepPhase poses
        assertEquals(DaidaiPose.WORKING, DaidaiUiState(voice = VoiceState.IDLE, prepPhase = VoicePrepPhase.CONNECTING).avatarPose)
        assertEquals(DaidaiPose.WORKING, DaidaiUiState(voice = VoiceState.IDLE, prepPhase = VoicePrepPhase.WAKING_VM).avatarPose)

        fun renderPixels(state: DaidaiUiState): IntArray {
            val v = DaidaiView(context).also { it.layout(0, 0, 960, 480) }
            v.render(state)
            val bmp = Bitmap.createBitmap(960, 480, Bitmap.Config.ARGB_8888)
            v.draw(Canvas(bmp))
            return IntArray(960 * 480).also { bmp.getPixels(it, 0, 960, 0, 0, 960, 480); bmp.recycle() }
        }

        // Wide chip for WAKING_VM differs from IDLE & CONNECTING and does not throw
        val idlePx = renderPixels(DaidaiUiState())
        val connPx = renderPixels(DaidaiUiState(prepPhase = VoicePrepPhase.CONNECTING, preparing = true, brain = museBrain))
        val wakePx = renderPixels(DaidaiUiState(prepPhase = VoicePrepPhase.WAKING_VM, preparing = true, brain = museBrain))
        assertTrue(idlePx.indices.count { idlePx[it] != connPx[it] } > 200)
        assertTrue(connPx.indices.count { connPx[it] != wakePx[it] } > 200)

        // REPLYING with inCall=true draws brainNotice band (y 408..440, x 328..936)
        val noNotice = renderPixels(DaidaiUiState(voice = VoiceState.REPLYING, inCall = false, reply = "あ".repeat(120), brain = museBrain))
        val withNotice = renderPixels(DaidaiUiState(voice = VoiceState.REPLYING, inCall = true, reply = "あ".repeat(120), brain = museBrain))
        assertTrue(noNotice.indices.count { noNotice[it] != withNotice[it] } > 100)

        // Long 24h invalidated guide wraps cleanly without throwing
        val guidePx = renderPixels(DaidaiUiState(setup = SetupGuide.NOT_CONFIGURED, museGuide = MuseGuideKind.INVALIDATED_24H))
        assertTrue(guidePx.any { it != PanelView.BASE_BG })

        // MuseErrorKind ignores diagnostics free-form text
        val e1 = renderPixels(DaidaiUiState(voice = VoiceState.ERROR, museError = MuseErrorKind.NETWORK, diagnostics = "SECRET-1"))
        val e2 = renderPixels(DaidaiUiState(voice = VoiceState.ERROR, museError = MuseErrorKind.NETWORK, diagnostics = "SECRET-2"))
        assertTrue(e1.contentEquals(e2))
        val e3 = renderPixels(DaidaiUiState(voice = VoiceState.ERROR, museError = MuseErrorKind.VM_WAKE, diagnostics = "SECRET-2"))
        assertNotEquals(e1.contentHashCode(), e3.contentHashCode())
        assertNotNull(MuseText.errorMessage(MuseErrorKind.DISCONNECTED))
    }

    @Test
    fun museTokenKeeperStartsOnResumeWhenMuseRouteAndTokenIsStale() {
        seedPairing(savedAt = 0L)
        nowSec.set(20_000L)
        museServer.enqueue(
            MockResponse().setResponseCode(200)
                .setBody("""{"access_token":"acc-new","refresh_token":"ref-new"}"""),
        )
        val f = launch { putString("voice_route", "muse") }
        try {
            val req = museServer.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull("muse 経路で古いトークンなら更新が走る", req)
            assertEquals("/device_token/refresh", req!!.path)
        } finally {
            f.finish()
        }
    }
}
