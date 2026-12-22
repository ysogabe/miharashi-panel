package io.github.ysogabe.miharashi.panel.muse

import io.github.ysogabe.miharashi.panel.VoiceRoute
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class MuseTokenKeeperTest {

    private class SimpleCrypto : MuseCrypto {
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

    private fun seedConnected(store: MuseStore, baseUrl: String, savedAt: Long): SavedPairing =
        store.saveCompletedPairing(
            SavedPairing(
                accessToken = "acc-initial",
                refreshToken = "ref-initial",
                tokenType = "device",
                apiUrl = baseUrl,
                apiUrlV2 = baseUrl,
                noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
                accessTokenSavedAt = savedAt,
                nodeId = "gadget-abcdef",
            ),
            nowEpochSec = savedAt,
            markPostConfirmRefreshPending = false,
        )

    @Test
    fun ac28_refreshIntervalClockRollbackAndDeviceId() {
        val dir = Files.createTempDirectory("muse-keeper-1").toFile()
        val server = MockWebServer()
        server.start()
        try {
            val base = server.url("").toString().trimEnd('/')
            // Seed with allowlisted URL temporarily, or bypass via TestCrypto raw write
            val crypto = SimpleCrypto()
            val store = MuseStore(dir, crypto)
            val pairing = SavedPairing(
                accessToken = "acc-initial",
                refreshToken = "ref-initial",
                tokenType = "device",
                apiUrl = "https://api.muse.ai",
                apiUrlV2 = "https://api.muse.ai",
                noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
                accessTokenSavedAt = 10_000L,
                nodeId = "gadget-abcdef",
                pairingId = "pair-1",
                confirmed = true,
                confirmedAt = 10_000L,
            )
            // Intercept apiRoot by using api client pointing to MockWebServer URL via reflection-free wrapper:
            // SavedPairing validates apiUrlV2 against allowlist, so keep api.muse.ai and override HTTP call via OkHttp interceptor.
            val http = MuseTestHooks.defaultTestHttpClient().newBuilder()
                .addInterceptor { chain ->
                    val orig = chain.request()
                    val rewritten = orig.url.newBuilder()
                        .scheme("http")
                        .host(server.hostName)
                        .port(server.port)
                        .build()
                    chain.proceed(orig.newBuilder().url(rewritten).build())
                }
                .build()
            val api = MuseTestHooks.apiClient(http, enforceAllowlist = true)
            File(dir, "pairing.bin").writeBytes(crypto.encrypt(pairing.toJson().toString().toByteArray(Charsets.UTF_8)))

            val now = AtomicLong(10_000L + MuseTokenKeeper.REFRESH_INTERVAL_SEC - 1)
            val route = AtomicReference(VoiceRoute.MUSE)
            val stateChanges = AtomicInteger(0)
            val keeper = MuseTokenKeeper(
                store = store,
                api = api,
                routeProvider = { route.get() },
                networkAvailable = { true },
                nowEpochSec = { now.get() },
                onStateChanged = { stateChanges.incrementAndGet() },
            )
            try {
                // Before 3h: 0 requests
                assertTrue(keeper.checkOnce() is RefreshOutcome.Fresh)
                assertEquals(0, server.requestCount)

                // Route BRIDGE / OFF: 0 requests even past 3h
                now.set(10_000L + MuseTokenKeeper.REFRESH_INTERVAL_SEC)
                route.set(VoiceRoute.BRIDGE)
                assertEquals(RefreshOutcome.RouteNotMuse, keeper.checkOnce())
                route.set(VoiceRoute.OFF)
                assertEquals(RefreshOutcome.RouteNotMuse, keeper.checkOnce())
                assertEquals(0, server.requestCount)

                // Route MUSE at 3h: refreshes using device_id == pairing.nodeId
                route.set(VoiceRoute.MUSE)
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"access_token":"acc-2","refresh_token":"ref-2"}"""))
                val res = keeper.checkOnce()
                assertTrue(res is RefreshOutcome.Fresh)
                assertEquals(1, server.requestCount)
                val req = server.takeRequest()
                assertEquals("/device_token/refresh", req.path)
                val body = JSONObject(req.body.readUtf8())
                assertEquals("gadget-abcdef", body.getString("device_id"))
                assertEquals("acc-2", store.loadPairing()!!.accessToken)
                assertEquals("ref-2", store.loadPairing()!!.refreshToken)
                assertFalse(File(dir, "rotation.json").exists())
                assertEquals(1, stateChanges.get())

                // Clock rollback (savedAt > now) triggers refresh
                now.set(5_000L)
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"access_token":"acc-3","refresh_token":"ref-3"}"""))
                assertTrue(keeper.checkOnce() is RefreshOutcome.Fresh)
                assertEquals("acc-3", store.loadPairing()!!.accessToken)
                assertEquals(2, server.requestCount)
            } finally {
                keeper.shutdown()
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun ac28_401Invalidates500KeepsConnectedAndUnconfirmedSendsZero() {
        val dir = Files.createTempDirectory("muse-keeper-2").toFile()
        val server = MockWebServer()
        server.start()
        try {
            val http = MuseTestHooks.defaultTestHttpClient().newBuilder()
                .addInterceptor { chain ->
                    val orig = chain.request()
                    val rewritten = orig.url.newBuilder()
                        .scheme("http")
                        .host(server.hostName)
                        .port(server.port)
                        .build()
                    chain.proceed(orig.newBuilder().url(rewritten).build())
                }
                .build()
            val crypto = SimpleCrypto()
            val store = MuseStore(dir, crypto)
            val api = MuseTestHooks.apiClient(http, enforceAllowlist = true)

            val keeper = MuseTokenKeeper(
                store = store,
                api = api,
                routeProvider = { VoiceRoute.MUSE },
                networkAvailable = { true },
                nowEpochSec = { 20_000L },
            )
            try {
                // No pairing saved (TokenRegistered) -> 0 requests
                assertEquals(RefreshOutcome.NotConnected, keeper.checkOnce())
                assertEquals(0, server.requestCount)

                val saved = store.saveCompletedPairing(
                    SavedPairing(
                        accessToken = "acc-1",
                        refreshToken = "ref-1",
                        tokenType = "device",
                        apiUrl = "https://api.muse.ai",
                        apiUrlV2 = "https://api.muse.ai",
                        noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
                        accessTokenSavedAt = 0L,
                        nodeId = "gadget-112233",
                    ),
                    nowEpochSec = 20_000L,
                )

                // 500 keeps Connected and preserves pairing
                server.enqueue(MockResponse().setResponseCode(500).setBody("err"))
                assertEquals(RefreshOutcome.NetworkError, keeper.forceRefreshAfter401(saved.pairingId))
                assertTrue(store.state(20_000L) is MuseStoreState.Connected)
                assertEquals("ref-1", store.loadPairing()!!.refreshToken)

                // 401 marks Invalidated (preserving file)
                server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
                assertEquals(RefreshOutcome.Invalidated, keeper.forceRefreshAfter401(saved.pairingId))
                val st = store.state(20_000L) as MuseStoreState.Invalidated
                assertTrue(st.within24hOfConfirm)
                assertNotNull(store.loadPairing())
                assertFalse(File(dir, "rotation.json").exists())

                // Subsequent checkOnce on Invalidated sends 0 additional requests
                val countBefore = server.requestCount
                assertEquals(RefreshOutcome.Invalidated, keeper.checkOnce())
                assertEquals(countBefore, server.requestCount)
            } finally {
                keeper.shutdown()
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun ac28_late200AndLate401DiscardedAfterClearAllOrRepair() {
        val dir = Files.createTempDirectory("muse-keeper-3").toFile()
        val server = MockWebServer()
        server.start()
        try {
            val enteredInterceptor = CountDownLatch(1)
            val releaseResponse = CountDownLatch(1)
            val http = MuseTestHooks.defaultTestHttpClient().newBuilder()
                .addInterceptor { chain ->
                    enteredInterceptor.countDown()
                    releaseResponse.await(5, TimeUnit.SECONDS)
                    val orig = chain.request()
                    val rewritten = orig.url.newBuilder()
                        .scheme("http")
                        .host(server.hostName)
                        .port(server.port)
                        .build()
                    chain.proceed(orig.newBuilder().url(rewritten).build())
                }
                .build()
            val crypto = SimpleCrypto()
            val store = MuseStore(dir, crypto)
            val api = MuseTestHooks.apiClient(http, enforceAllowlist = true)
            val oldPairing = store.saveCompletedPairing(
                SavedPairing(
                    accessToken = "acc-old",
                    refreshToken = "ref-old",
                    tokenType = "device",
                    apiUrl = "https://api.muse.ai",
                    apiUrlV2 = "https://api.muse.ai",
                    noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
                    accessTokenSavedAt = 0L,
                    nodeId = "gadget-112233",
                ),
                nowEpochSec = 1_000L,
            )

            val keeper = MuseTokenKeeper(
                store = store,
                api = api,
                routeProvider = { VoiceRoute.MUSE },
                networkAvailable = { true },
                nowEpochSec = { 20_000L },
            )
            val exec = Executors.newSingleThreadExecutor()
            try {
                // Case 1: late 200 after clearAll()
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"access_token":"acc-late","refresh_token":"ref-late"}"""))
                val fut1 = exec.submit<RefreshOutcome> { keeper.forceRefreshAfter401(oldPairing.pairingId) }
                assertTrue(enteredInterceptor.await(5, TimeUnit.SECONDS))
                store.clearAll()
                releaseResponse.countDown()
                assertEquals(RefreshOutcome.Discarded, fut1.get(5, TimeUnit.SECONDS))
                assertEquals(MuseStoreState.Unregistered, store.state(20_000L))
            } finally {
                exec.shutdownNow()
                keeper.shutdown()
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun ac28_late401DiscardedAfterRepair() {
        val dir = Files.createTempDirectory("muse-keeper-4").toFile()
        val server = MockWebServer()
        server.start()
        try {
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val http = MuseTestHooks.defaultTestHttpClient().newBuilder()
                .addInterceptor { chain ->
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    val orig = chain.request()
                    val rewritten = orig.url.newBuilder()
                        .scheme("http")
                        .host(server.hostName)
                        .port(server.port)
                        .build()
                    chain.proceed(orig.newBuilder().url(rewritten).build())
                }
                .build()
            val store = MuseStore(dir, SimpleCrypto())
            val api = MuseTestHooks.apiClient(http, enforceAllowlist = true)
            val oldP = store.saveCompletedPairing(
                SavedPairing("acc-old", "ref-old", "device", "https://api.muse.ai", "https://api.muse.ai",
                    ServerHosts.DEFAULT_NOISE_HOST, 0L, "gadget-112233"),
                nowEpochSec = 1_000L,
            )
            val keeper = MuseTokenKeeper(store, api, { VoiceRoute.MUSE }, { true }, { 20_000L })
            val exec = Executors.newSingleThreadExecutor()
            try {
                server.enqueue(MockResponse().setResponseCode(401).setBody("unauthorized"))
                val fut = exec.submit<RefreshOutcome> { keeper.forceRefreshAfter401(oldP.pairingId) }
                assertTrue(entered.await(5, TimeUnit.SECONDS))
                store.saveCompletedPairing(
                    SavedPairing("acc-new", "ref-new", "device", "https://api.muse.ai", "https://api.muse.ai",
                        ServerHosts.DEFAULT_NOISE_HOST, 20_000L, "gadget-445566"),
                    nowEpochSec = 20_000L,
                )
                release.countDown()
                assertEquals(RefreshOutcome.Discarded, fut.get(5, TimeUnit.SECONDS))
                assertTrue(store.state(20_000L) is MuseStoreState.Connected)
                assertEquals("acc-new", store.loadPairing()!!.accessToken)
            } finally {
                exec.shutdownNow()
                keeper.shutdown()
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun durablePostConfirmRefreshSurvivesNewKeeperInstance() {
        val dir = Files.createTempDirectory("muse-keeper-durable").toFile()
        val server = MockWebServer()
        server.start()
        try {
            val http = MuseTestHooks.defaultTestHttpClient().newBuilder()
                .addInterceptor { chain ->
                    val orig = chain.request()
                    val rewritten = orig.url.newBuilder()
                        .scheme("http")
                        .host(server.hostName)
                        .port(server.port)
                        .build()
                    chain.proceed(orig.newBuilder().url(rewritten).build())
                }
                .build()
            val store = MuseStore(dir, SimpleCrypto())
            val api = MuseTestHooks.apiClient(http, enforceAllowlist = true)
            val saved = store.saveCompletedPairing(
                SavedPairing(
                    accessToken = "acc-initial",
                    refreshToken = "ref-initial",
                    tokenType = "device",
                    apiUrl = "https://api.muse.ai",
                    apiUrlV2 = "https://api.muse.ai",
                    noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
                    accessTokenSavedAt = 20_000L,
                    nodeId = "gadget-778899",
                ),
                nowEpochSec = 20_000L,
            )
            assertFalse("postConfirmRefreshed must start false on disk", saved.postConfirmRefreshed)

            val freshKeeper = MuseTokenKeeper(store, api, { VoiceRoute.MUSE }, { true }, { 20_000L })
            val listenerCalls = AtomicInteger(0)
            freshKeeper.addStateListener { listenerCalls.incrementAndGet() }
            try {
                server.enqueue(MockResponse().setResponseCode(200).setBody("""{"access_token":"acc-rot","refresh_token":"ref-rot"}"""))
                assertTrue(freshKeeper.checkOnce() is RefreshOutcome.Fresh)
                assertEquals(1, server.requestCount)
                assertTrue(store.loadPairing()!!.postConfirmRefreshed)
                assertEquals("acc-rot", store.loadPairing()!!.accessToken)
                assertEquals(1, listenerCalls.get())

                // Second check within 3h skips refresh
                assertTrue(freshKeeper.checkOnce() is RefreshOutcome.Fresh)
                assertEquals(1, server.requestCount)
            } finally {
                freshKeeper.shutdown()
            }
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }
}
