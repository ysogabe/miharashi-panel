package io.github.ysogabe.miharashi.panel.muse

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class BleGattPairingGateTest {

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

    private val sdkToken = "mgst_" + "A".repeat(42) + "0"

    private class Harness(
        val store: MuseStore,
        val gate: BlePairingSessionGate,
        val sent: CopyOnWriteArrayList<Pair<String, String>>,
        val cancelled: CopyOnWriteArrayList<String>,
        val ended: CopyOnWriteArrayList<PairingEndReason>,
        val counts: CopyOnWriteArrayList<Int>,
        val stoppedHardware: IntArray,
        val server: MockWebServer,
    ) {
        val assembler = BleFraming.ChunkAssembler()
        val mobileKp = PairingV5.generateP256KeyPair()
        val mobilePub = PairingV5.encodeUncompressedP256PublicKey(mobileKp.public)
        val mobileNonce = ByteArray(16) { (it + 5).toByte() }
        var sid = ""
        lateinit var keys: PairingV5.DerivedSessionKeys
        var txCounter = 0L

        fun sendHello(addr: String) {
            val hello = JSONObject()
                .put("action", "pairing_client_hello")
                .put("version", 5)
                .put("pairing_auth", "none")
                .put("pairing_policy", "confirm_app")
                .put("mobile_pub", PairingV5.b64UrlEncode(mobilePub))
                .put("mobile_nonce", PairingV5.b64UrlEncode(mobileNonce))
            gate.onCharacteristicWrite(addr, true, hello.toString().toByteArray(Charsets.UTF_8))
        }

        fun deriveFromLastReady() {
            val ready = JSONObject(sent.last().second)
            sid = ready.getString("session_id")
            val thash = PairingV5.b64UrlDecode(ready.getString("transcript_hash"))
            val devPub = PairingV5.b64UrlDecode(ready.getString("device_pub"))
            val devNonce = PairingV5.b64UrlDecode(ready.getString("device_nonce"))
            val ecdh = PairingV5.computeP256Ecdh(mobileKp.private, devPub)
            keys = PairingV5.deriveSessionKeys(ecdh, mobileNonce, devNonce, thash)
        }

        fun encryptToDevice(obj: JSONObject): ByteArray {
            val c = txCounter++
            val (ct, tag) = PairingV5.aesGcmEncrypt(
                keys.mobileTxKey,
                PairingV5.recordNonce(PairingV5.DIRECTION_TO_DEVICE, c),
                obj.toString().toByteArray(Charsets.UTF_8),
                PairingV5.recordAad(sid, PairingV5.DIRECTION_TO_DEVICE, c),
            )
            return JSONObject()
                .put("action", "pairing_encrypted")
                .put("session_id", sid)
                .put("counter", c.toString())
                .put("ciphertext", PairingV5.b64UrlEncode(ct))
                .put("tag", PairingV5.b64UrlEncode(tag))
                .toString()
                .toByteArray(Charsets.UTF_8)
        }

        fun provisionJson(): JSONObject = JSONObject()
            .put("action", "provision_v2")
            .put("ssid", "home-wifi")
            .put("password", "secret-pass")
            .put("access_token", "acc-tok-123")
            .put("refresh_token", "ref-tok-123")
            .put("token_type", "device")
            .put("username", "ble-untrusted-user")
            .put("api_url", "https://api.muse.ai")
            .put("api_url_v2", "https://api.muse.ai")
            .put("noise_host", "hatch.metaaivm.com")
    }

    private fun newHarness(): Harness {
        val dir = Files.createTempDirectory("ble-gate-test").toFile()
        val store = MuseStore(dir, SimpleCrypto())
        store.saveSdkToken(sdkToken)
        val server = MockWebServer().apply { start() }
        val http = MuseTestHooks.defaultTestHttpClient().newBuilder()
            .addInterceptor { chain ->
                val o = chain.request()
                val rw = o.url.newBuilder().scheme("http").host(server.hostName).port(server.port).build()
                chain.proceed(o.newBuilder().url(rw).build())
            }
            .build()
        val api = MuseTestHooks.apiClient(http, enforceAllowlist = true)
        val sent = CopyOnWriteArrayList<Pair<String, String>>()
        val cancelled = CopyOnWriteArrayList<String>()
        val ended = CopyOnWriteArrayList<PairingEndReason>()
        val counts = CopyOnWriteArrayList<Int>()
        val stopped = intArrayOf(0)
        val asm = BleFraming.ChunkAssembler()
        val gate = BlePairingSessionGate(
            store = store,
            identity = store.loadOrCreateIdentity(),
            sdkToken = sdkToken,
            api = api,
            network = object : BleSetupNetwork {
                override fun isOnlineNow(): Boolean = true
                override fun cachedOnline(): Boolean = true
                override fun currentSsid(): String? = "REAL_SSID"
            },
            nowEpochSec = { 1_000L },
            onSendPackets = { addr, pkts ->
                for (p in pkts) {
                    val full = asm.feed(p)
                    if (full != null) sent.add(addr to String(full, Charsets.UTF_8))
                }
            },
            onCancelConnection = { cancelled.add(it) },
            onStopHardware = { stopped[0] += 1 },
            onConnectedCountChanged = { counts.add(it) },
            onEnded = { ended.add(it) },
            synchronousDispatch = true,
        )
        return Harness(store, gate, sent, cancelled, ended, counts, stopped, server)
    }

    @Test
    fun ac25_m0PreAdvConnectedIgnoredAndNormalPairingCompletesImmediately() {
        val h = newHarness()
        try {
            // M0 MR-17: existing BT device fires STATE_CONNECTED BEFORE onStartSuccess -> ignored!
            h.gate.onDeviceConnected("PRE_ADV_DEV")
            assertEquals(0, h.gate.connectedCount())

            h.gate.onAdvertisingStarted()
            h.gate.onDeviceConnected("PHONE")
            assertEquals(1, h.gate.connectedCount())

            val vmsBody = JSONObject().put("vm_list", JSONArray().put(
                JSONObject().put("vm_ws_url", "wss://hatch.metaaivm.com/ws").put("vm_auth_token", "vmtok").put("vm_id", "vm1").put("vm_name", "MyHome")
            ))
            h.server.enqueue(MockResponse().setResponseCode(200).setBody(vmsBody.toString()))

            h.gate.onDescriptorWrite("PHONE", isCccd = true, notifying = true)
            h.sendHello("PHONE")
            h.deriveFromLastReady()
            h.gate.onCharacteristicWrite("PHONE", true, h.encryptToDevice(JSONObject().put("action", "pairing_client_finished")))
            assertTrue(h.gate.controller.sdkTokenSent)

            // Non-locked device read returns empty bytes
            assertEquals(0, h.gate.onCharacteristicRead("OTHER").size)

            h.gate.onCharacteristicWrite("PHONE", true, h.encryptToDevice(h.provisionJson()))
            val deadline = System.currentTimeMillis() + 5000L
            while (h.ended.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(10L)

            assertEquals(listOf<PairingEndReason>(PairingEndReason.Completed), h.ended)
            assertEquals(1, h.stoppedHardware[0])
            val st = h.store.state(1_000L) as MuseStoreState.Connected
            assertEquals("MyHome", st.pairing.vmName)
            assertTrue(st.pairing.confirmed)
            assertFalse(st.pairing.postConfirmRefreshed)

            // Locked peer can still read last TX packet during completion grace window; non-locked gets empty
            assertTrue(h.gate.onCharacteristicRead("PHONE").isNotEmpty())
            assertEquals(0, h.gate.onCharacteristicRead("OTHER").size)

            // Post-completion writes are ignored
            h.gate.onCharacteristicWrite("PHONE", true, """{"action":"get_device_info"}""".toByteArray())
            h.gate.onCharacteristicWrite("ATTACKER", true, """{"action":"get_device_info"}""".toByteArray())
            assertEquals(1, h.ended.size)
        } finally {
            h.server.shutdown()
        }
    }

    @Test
    fun ac25_secondDeviceBeforeHelloOrAfterDisconnectAborts() {
        // Case 1: pre-hello write by A, then B writes RX -> abort
        val h1 = newHarness()
        try {
            h1.gate.onAdvertisingStarted()
            h1.gate.onCharacteristicWrite("DEV_A", true, """{"action":"get_device_info"}""".toByteArray())
            h1.gate.onCharacteristicWrite("DEV_B", true, """{"action":"get_device_info"}""".toByteArray())
            assertEquals(listOf<PairingEndReason>(PairingEndReason.SecondDeviceAbort), h1.ended)
            assertNull(h1.store.loadPairing())
        } finally {
            h1.server.shutdown()
        }

        // Case 2: A writes RX, disconnects before SDK token, then B writes RX -> still locked -> abort
        val h2 = newHarness()
        try {
            h2.gate.onAdvertisingStarted()
            h2.gate.onCharacteristicWrite("DEV_A", true, """{"action":"get_device_info"}""".toByteArray())
            h2.gate.onDeviceDisconnected("DEV_A")
            h2.gate.onCharacteristicWrite("DEV_B", true, """{"action":"get_device_info"}""".toByteArray())
            assertEquals(listOf<PairingEndReason>(PairingEndReason.SecondDeviceAbort), h2.ended)
            assertNull(h2.store.loadPairing())
        } finally {
            h2.server.shutdown()
        }
    }

    @Test
    fun ac25_disconnectAfterSdkTokenSentAbortsWithLeakWarningAndSavesNothing() {
        val h = newHarness()
        try {
            h.gate.onAdvertisingStarted()
            h.sendHello("PHONE")
            h.deriveFromLastReady()
            h.gate.onCharacteristicWrite("PHONE", true, h.encryptToDevice(JSONObject().put("action", "pairing_client_finished")))
            assertTrue(h.gate.controller.sdkTokenSent)

            h.gate.onDeviceDisconnected("PHONE")
            assertEquals(listOf<PairingEndReason>(PairingEndReason.SdkTokenLeakAbort), h.ended)
            assertNull(h.store.loadPairing())
        } finally {
            h.server.shutdown()
        }
    }

    @Test
    fun ac25_stopBeforeLateProvisionSavesNothing() {
        val h = newHarness()
        val enteredFetch = CountDownLatch(1)
        val dir = Files.createTempDirectory("ble-gate-stop").toFile()
        val store = MuseStore(dir, SimpleCrypto())
        store.saveSdkToken(sdkToken)
        val ended = CopyOnWriteArrayList<PairingEndReason>()
        val server = MockWebServer().apply { start() }
        val http = MuseTestHooks.defaultTestHttpClient().newBuilder()
            .addInterceptor { chain ->
                enteredFetch.countDown()
                Thread.sleep(200L)
                val o = chain.request()
                val rw = o.url.newBuilder().scheme("http").host(server.hostName).port(server.port).build()
                chain.proceed(o.newBuilder().url(rw).build())
            }
            .build()
        val api = MuseTestHooks.apiClient(http, enforceAllowlist = true)
        val asm = BleFraming.ChunkAssembler()
        val sent = CopyOnWriteArrayList<String>()
        val gate = BlePairingSessionGate(
            store = store,
            identity = store.loadOrCreateIdentity(),
            sdkToken = sdkToken,
            api = api,
            network = object : BleSetupNetwork {
                override fun isOnlineNow(): Boolean = true
                override fun cachedOnline(): Boolean = true
                override fun currentSsid(): String? = null
            },
            onSendPackets = { _, pkts -> pkts.forEach { asm.feed(it)?.let { b -> sent.add(String(b)) } } },
            onCancelConnection = {},
            onStopHardware = {},
            onEnded = { ended.add(it) },
            synchronousDispatch = true,
        )
        try {
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"vm_list":[{"vm_ws_url":"wss://hatch.metaaivm.com/ws","vm_auth_token":"t","vm_id":"v1"}]}"""))
            gate.onAdvertisingStarted()
            val mobileKp = PairingV5.generateP256KeyPair()
            val mobilePub = PairingV5.encodeUncompressedP256PublicKey(mobileKp.public)
            val mNonce = ByteArray(16) { 1 }
            gate.onCharacteristicWrite("P", true, JSONObject().put("action", "pairing_client_hello").put("version", 5)
                .put("pairing_auth", "none").put("pairing_policy", "confirm_app")
                .put("mobile_pub", PairingV5.b64UrlEncode(mobilePub)).put("mobile_nonce", PairingV5.b64UrlEncode(mNonce)).toString().toByteArray())
            val ready = JSONObject(sent.last())
            val sid = ready.getString("session_id")
            val ecdh = PairingV5.computeP256Ecdh(mobileKp.private, PairingV5.b64UrlDecode(ready.getString("device_pub")))
            val keys = PairingV5.deriveSessionKeys(ecdh, mNonce, PairingV5.b64UrlDecode(ready.getString("device_nonce")), PairingV5.b64UrlDecode(ready.getString("transcript_hash")))
            var c = 0L
            fun enc(o: JSONObject): ByteArray {
                val n = c++
                val (ct, tag) = PairingV5.aesGcmEncrypt(keys.mobileTxKey, PairingV5.recordNonce(0, n), o.toString().toByteArray(), PairingV5.recordAad(sid, 0, n))
                return JSONObject().put("action", "pairing_encrypted").put("session_id", sid).put("counter", n.toString())
                    .put("ciphertext", PairingV5.b64UrlEncode(ct)).put("tag", PairingV5.b64UrlEncode(tag)).toString().toByteArray()
            }
            gate.onCharacteristicWrite("P", true, enc(JSONObject().put("action", "pairing_client_finished")))
            gate.onCharacteristicWrite("P", true, enc(h.provisionJson()))
            assertTrue(enteredFetch.await(5, TimeUnit.SECONDS))
            gate.stopOrAbort(PairingEndReason.Cancelled)
            Thread.sleep(350L)
            assertNull("stop() before provision commit must save nothing", store.loadPairing())
            assertEquals(listOf<PairingEndReason>(PairingEndReason.SdkTokenLeakAbort), ended)
        } finally {
            server.shutdown()
            h.server.shutdown()
            dir.deleteRecursively()
        }
    }

    @Test
    fun postSdkTokenSentAbortAlwaysRaisesSdkTokenLeakAbort() {
        // Case 1: second device writes RX after sdkTokenSent
        val h1 = newHarness()
        try {
            h1.gate.onAdvertisingStarted()
            h1.sendHello("PHONE")
            h1.deriveFromLastReady()
            h1.gate.onCharacteristicWrite("PHONE", true, h1.encryptToDevice(JSONObject().put("action", "pairing_client_finished")))
            assertTrue(h1.gate.controller.sdkTokenSent)
            h1.gate.onCharacteristicWrite("ATTACKER", true, """{"action":"get_device_info"}""".toByteArray())
            assertEquals(listOf<PairingEndReason>(PairingEndReason.SdkTokenLeakAbort), h1.ended)
            assertNull(h1.store.loadPairing())
        } finally {
            h1.server.shutdown()
        }

        // Case 2: timeout after sdkTokenSent
        val h2 = newHarness()
        try {
            h2.gate.onAdvertisingStarted()
            h2.sendHello("PHONE")
            h2.deriveFromLastReady()
            h2.gate.onCharacteristicWrite("PHONE", true, h2.encryptToDevice(JSONObject().put("action", "pairing_client_finished")))
            assertTrue(h2.gate.controller.sdkTokenSent)
            h2.gate.stopOrAbort(PairingEndReason.Timeout)
            assertEquals(listOf<PairingEndReason>(PairingEndReason.SdkTokenLeakAbort), h2.ended)
            assertNull(h2.store.loadPairing())
        } finally {
            h2.server.shutdown()
        }
    }
}
