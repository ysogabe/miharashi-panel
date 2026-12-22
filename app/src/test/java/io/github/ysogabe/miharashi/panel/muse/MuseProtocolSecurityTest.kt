package io.github.ysogabe.miharashi.panel.muse

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MuseProtocolSecurityTest {

    companion object {
        private const val CANARY_ACCESS = "CANARY_ACCESS_TOK_9988"
        private const val CANARY_REFRESH = "CANARY_REFRESH_TOK_7766"
        private val CANARY_SDK = "mgst_" + "Z".repeat(42) + "A"
        private const val CANARY_REPLY = "CANARY_REPLY_TEXT_5544"
        private const val CANARY_SSID = "CANARY_SSID_3322"
        private const val CANARY_WIFI_PASS = "CANARY_WIFI_PASS_1100"
        private const val CANARY_USER = "CANARY_USER_NAME_6655"
        private const val CANARY_VM_TOKEN = "CANARY_VM_TOKEN_4433"
        private val ALL_CANARIES = listOf(
            CANARY_ACCESS, CANARY_REFRESH, CANARY_SDK, CANARY_REPLY,
            CANARY_SSID, CANARY_WIFI_PASS, CANARY_USER, CANARY_VM_TOKEN,
        )
    }

    private fun assertNoCanaries(text: String, context: String) {
        for (c in ALL_CANARIES) {
            assertFalse("$context leaked canary $c in: $text", text.contains(c))
        }
    }

    @Test
    fun ac39_toStringAndExceptionsNeverLeakSecrets() {
        val id = GadgetIdentity("02:11:22:33:44:55", "gadget-334455")
        val pairing = SavedPairing(
            accessToken = CANARY_ACCESS,
            refreshToken = CANARY_REFRESH,
            tokenType = "device",
            apiUrl = "https://api.muse.ai",
            apiUrlV2 = "https://api.muse.ai",
            noiseHost = "hatch.metaaivm.com",
            accessTokenSavedAt = 100L,
            nodeId = "gadget-334455",
            preferredVmId = "vm-1",
            pairingId = "pair-1",
            vmName = CANARY_USER,
        )
        val vm = MuseVmEntry("wss://example/ws", CANARY_VM_TOKEN, CANARY_USER, "vm-1", true)
        val ref = TokenRefreshAnswer(CANARY_ACCESS, CANARY_REFRESH, 200)
        val dev = DeviceDescription("gadget-334455", CANARY_USER, "0.2.0", guide = CANARY_REPLY)
        val creds = BleProvisionCredentials(CANARY_ACCESS, CANARY_REFRESH, "https://api.muse.ai", "https://api.muse.ai", "hatch.metaaivm.com", "vm-1")
        val header = NoiseHeader("authorization", "Bearer $CANARY_ACCESS")
        val req = ServiceFrameValue.Request("POST", "/test", listOf(header), CANARY_REPLY.toByteArray(), true)
        val resp = ServiceFrameValue.Response(200, listOf(header), CANARY_REPLY.toByteArray(), true)
        val body = ServiceFrameValue.BodyChunk(CANARY_REPLY.toByteArray(), false)
        val reset = ServiceFrameValue.Reset(NoiseResetCode.INTERNAL_ERROR, CANARY_REPLY)
        val kp = NoiseXX.KeyPair25519(CANARY_ACCESS.toByteArray(), CANARY_REFRESH.toByteArray())
        val encFrames = NoiseTransport.EncryptedFrames(1L, listOf(CANARY_ACCESS.toByteArray()))
        val derived = PairingV5.DerivedSessionKeys(
            CANARY_ACCESS.toByteArray(), CANARY_REFRESH.toByteArray(), CANARY_VM_TOKEN.toByteArray(), ByteArray(16),
        )
        val events = listOf(
            VoiceCallEvent.ResponseCreated(CANARY_VM_TOKEN),
            VoiceCallEvent.ResponseDone(CANARY_VM_TOKEN),
            VoiceCallEvent.TranscriptDelta(CANARY_VM_TOKEN, CANARY_REPLY),
            VoiceCallEvent.TranscriptDone(CANARY_VM_TOKEN, CANARY_REPLY),
            VoiceCallEvent.UserTranscript(CANARY_REPLY),
            VoiceCallEvent.PlaybackDrained(CANARY_VM_TOKEN),
            VoiceCallEvent.ResponseAudioAccepted(CANARY_VM_TOKEN),
        )

        val strings = listOf(
            id.toString(), pairing.toString(), vm.toString(), ref.toString(), dev.toString(),
            creds.toString(), header.toString(), req.toString(), resp.toString(), body.toString(),
            reset.toString(), kp.toString(), encFrames.toString(), derived.toString(),
        ) + events.map { it.toString() }

        for (s in strings) {
            assertNoCanaries(s, "toString")
        }

        try {
            MuseValidation.parseJsonObjectSafe("{broken:$CANARY_ACCESS:$CANARY_SSID:$CANARY_WIFI_PASS")
            fail("Expected MuseJsonException")
        } catch (e: MuseJsonException) {
            assertNoCanaries(e.message ?: "", "MuseJsonException")
        }

        try {
            MuseValidation.validateSdkToken(CANARY_SDK + "!")
            fail("Expected IllegalArgumentException")
        } catch (e: IllegalArgumentException) {
            assertNoCanaries(e.message ?: "", "validateSdkToken")
        }
    }

    @Test
    fun allowlistRejectsDisallowedHostsWithZeroRequests() {
        val server = MockWebServer()
        server.start()
        try {
            val badHttp = "http://api.muse.ai"
            val badHost = server.url("").toString().trimEnd('/')
            assertEquals(emptyList<MuseVmEntry>() to null, MuseApi.fetchVmsWithStatus("tok", badHttp))
            assertEquals(emptyList<MuseVmEntry>() to null, MuseApi.fetchVmsWithStatus("tok", badHost))
            assertEquals(WakeVmAnswer(null), MuseApi.wakeVm("tok", "vm-1", badHost))
            assertEquals(null, MuseApi.refreshDeviceToken("ref", "gadget-000001", badHost).status)
            assertEquals(0, server.requestCount)

            try {
                LinkSession("evil.example", "vm-1", "tok", DeviceDescription("gadget-000001", "P", "0.2.0"))
                fail("Expected IllegalArgumentException for disallowed noiseHost")
            } catch (_: IllegalArgumentException) {
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun httpBodyLimitAndResponseValidation() {
        val server = MockWebServer()
        server.start()
        try {
            val client = MuseTestHooks.apiClient(enforceAllowlist = false)
            val base = server.url("").toString().trimEnd('/')

            // > 1 MiB body must be rejected cleanly
            val oversized = "{\"vm_list\":[],\"pad\":\"" + "a".repeat(MuseApiClient.MAX_HTTP_BODY_BYTES + 100) + "\"}"
            server.enqueue(MockResponse().setResponseCode(200).setBody(oversized))
            assertEquals(emptyList<MuseVmEntry>() to null, client.fetchVmsWithStatus("valid-tok", base))

            // CR/LF in vm_auth_token or vm_id must drop entry
            val badJson = JSONObject().put("vm_list", org.json.JSONArray()
                .put(JSONObject().put("vm_ws_url", "wss://a.example").put("vm_auth_token", "bad\ntok").put("vm_id", "vm1"))
                .put(JSONObject().put("vm_ws_url", "wss://a.example").put("vm_auth_token", "goodtok").put("vm_id", "vm\r2"))
                .put(JSONObject().put("vm_ws_url", "wss://a.example").put("vm_auth_token", "goodtok").put("vm_id", "vm3").put("vm_name", "ok\u0007name")))
            server.enqueue(MockResponse().setResponseCode(200).setBody(badJson.toString()))
            val (vms, code) = client.fetchVmsWithStatus("valid-tok", base)
            assertEquals(200, code)
            assertEquals(1, vms.size)
            assertEquals("vm3", vms[0].vmId)
            assertEquals("okname", vms[0].vmName)

            // Refresh returning control chars must fail with NO_ANSWER
            val badRefresh = JSONObject().put("access_token", "good").put("refresh_token", "bad\rtoken")
            server.enqueue(MockResponse().setResponseCode(200).setBody(badRefresh.toString()))
            val ans = client.refreshDeviceToken("ref-tok", "gadget-000001", base)
            assertEquals(MuseApi.NO_ANSWER, ans.status)
            assertNull(ans.accessToken)
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun bleSetupControllerFixedSsidCloseAbortAndPostCompletionIgnore() {
        val identity = GadgetIdentity("02:00:00:00:00:01")
        val mobileKp = PairingV5.generateP256KeyPair()
        val deviceKp = PairingV5.generateP256KeyPair()
        val mobilePub = PairingV5.encodeUncompressedP256PublicKey(mobileKp.public)
        val mobileNonce = ByteArray(16) { (it + 1).toByte() }
        val deviceNonce = ByteArray(16) { (it + 33).toByte() }

        val sentTexts = CopyOnWriteArrayList<String>()
        val assembler = BleFraming.ChunkAssembler()
        val statusLogs = CopyOnWriteArrayList<String>()
        val commitAttempted = AtomicBoolean(false)
        val commitResult = AtomicBoolean(true)
        val completedLatch = CountDownLatch(1)

        val transport = object : BleSetupTransport {
            override fun mtu(): Int = 160
            override fun sendPackets(packets: List<ByteArray>) {
                for (p in packets) {
                    val full = assembler.feed(p)
                    if (full != null) sentTexts.add(String(full, Charsets.UTF_8))
                }
            }
            override fun disconnect(delayMs: Long) {}
        }
        val net = object : BleSetupNetwork {
            override fun isOnlineNow(): Boolean = true
            override fun cachedOnline(): Boolean = true
            override fun currentSsid(): String? = CANARY_SSID
        }
        val session = PairingSession(
            nodeId = identity.setupNodeId,
            deviceId = identity.deviceId,
            mac = identity.mac,
            firmwareVersion = "0.2.0",
            sdkToken = CANARY_SDK,
            keyGenerator = { deviceKp },
            randomBytes = { deviceNonce },
        )
        lateinit var ctrl: BleSetupController
        ctrl = BleSetupController(
            pairing = session,
            identity = identity,
            version = "0.2.0",
            transport = transport,
            network = net,
            onStatusLog = { statusLogs.add(it) },
            provision = { _, commit ->
                // Simulate close() racing before commit
                ctrl.close()
                commitAttempted.set(true)
                val ok = commit { true }
                commitResult.set(ok)
                if (!ok) throw ProvisionFailedException("aborted")
            },
            onComplete = { completedLatch.countDown() },
        )

        val hello = JSONObject()
            .put("action", "pairing_client_hello")
            .put("version", 5)
            .put("pairing_auth", "none")
            .put("pairing_policy", "confirm_app")
            .put("mobile_pub", PairingV5.b64UrlEncode(mobilePub))
            .put("mobile_nonce", PairingV5.b64UrlEncode(mobileNonce))
        ctrl.handleMessage(hello.toString().toByteArray(Charsets.UTF_8))

        val ready = JSONObject(sentTexts.last())
        val sid = ready.getString("session_id")
        val transcriptHash = PairingV5.b64UrlDecode(ready.getString("transcript_hash"))
        val ecdh = PairingV5.computeP256Ecdh(mobileKp.private, PairingV5.b64UrlDecode(ready.getString("device_pub")))
        val keys = PairingV5.deriveSessionKeys(ecdh, mobileNonce, deviceNonce, transcriptHash)
        var txCounter = 0L
        var rxCounter = 0L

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

        fun decryptFromDevice(raw: String): JSONObject {
            val env = JSONObject(raw)
            val c = rxCounter++
            val pt = PairingV5.aesGcmDecrypt(
                keys.mobileRxKey,
                PairingV5.recordNonce(PairingV5.DIRECTION_FROM_DEVICE, c),
                PairingV5.b64UrlDecode(env.getString("ciphertext")),
                PairingV5.b64UrlDecode(env.getString("tag")),
                PairingV5.recordAad(sid, PairingV5.DIRECTION_FROM_DEVICE, c),
            )
            return JSONObject(String(pt, Charsets.UTF_8))
        }

        assertFalse(ctrl.sdkTokenSent)
        ctrl.handleMessage(encryptToDevice(JSONObject().put("action", "pairing_client_finished")))
        assertTrue(ctrl.sdkTokenSent)
        val confirmedMsg = decryptFromDevice(sentTexts.last())
        assertEquals("pairing_confirmed", confirmedMsg.getString("status"))
        assertEquals(CANARY_SDK, confirmedMsg.getString("sdk_token"))

        // wifi_scan must return fixed placeholder, never real SSID
        ctrl.handleMessage(encryptToDevice(JSONObject().put("action", "wifi_scan")))
        val scanMsg = decryptFromDevice(sentTexts.last())
        val nets = scanMsg.getJSONArray("networks")
        assertEquals(1, nets.length())
        assertEquals("Use current connection", nets.getJSONObject(0).getString("ssid"))
        assertFalse(nets.getJSONObject(0).getBoolean("secure"))
        assertNoCanaries(scanMsg.toString(), "wifi_scan")

        // provision_v2 racing with close() must fail commit
        val prov = JSONObject()
            .put("action", "provision_v2")
            .put("ssid", CANARY_SSID)
            .put("password", CANARY_WIFI_PASS)
            .put("access_token", CANARY_ACCESS)
            .put("refresh_token", CANARY_REFRESH)
            .put("token_type", "device")
            .put("username", CANARY_USER)
            .put("api_url", "https://api.muse.ai")
            .put("api_url_v2", "https://api.muse.ai")
            .put("noise_host", "hatch.metaaivm.com")
        ctrl.handleMessage(encryptToDevice(prov))
        val deadline = System.currentTimeMillis() + 3000L
        while (!commitAttempted.get() && System.currentTimeMillis() < deadline) Thread.sleep(10L)
        assertTrue(commitAttempted.get())
        assertFalse("commitProvisioning must return false after close()", commitResult.get())
        assertEquals(1L, completedLatch.count)
        for (log in statusLogs) assertNoCanaries(log, "onStatusLog")
    }

    @Test
    fun replyGateHalfDuplexIgnoresRemoteSpeechStartDuringPlayback() {
        val gate = ReplyGate(allowVoiceBargeIn = false)
        gate.onEvent(JSONObject().put("type", "response.created").put("response", JSONObject().put("id", "r1")))
        val audio1 = JSONObject().put("type", "continuous_audio_video.delta").put("response_id", "r1")
        assertEquals(ReplyGate.VERDICT_PLAY, gate.audioVerdict(audio1))
        assertTrue(gate.playing)

        // Remote speech_started must NOT fence or flush in half-duplex mode
        gate.onEvent(JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "u1"))
        val (flushPlay, flushWait) = gate.takeFlush()
        assertFalse(flushPlay)
        assertFalse(flushWait)
        assertEquals(ReplyGate.VERDICT_PLAY, gate.audioVerdict(audio1))
        assertEquals(ReplyGate.VERDICT_PLAY, gate.wordsVerdict())

        // Explicit tap interrupt() MUST fence, flush, and reject stale audio/words
        gate.interrupt(null)
        val (fp2, fw2) = gate.takeFlush()
        assertTrue(fp2)
        assertTrue(fw2)
        assertEquals(ReplyGate.VERDICT_DROP, gate.audioVerdict(audio1))
        assertEquals(ReplyGate.VERDICT_DROP, gate.wordsVerdict())
    }

    @Test
    fun linkSessionRejectsDeviceGuideAndAllCommands() = runBlocking {
        val server = MockWebServer()
        val invokeReplies = CopyOnWriteArrayList<JSONObject>()
        val gotTwoReplies = CountDownLatch(2)
        val wsListener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val responder = NoiseXX.Responder()
                responder.initialize()
                var step = 0
                var sSend: NoiseXX.CipherState? = null
                var sRecv: NoiseXX.CipherState? = null
                val decoder = NoiseFraming.Decoder()
                val ctrlDec = ControlFraming.Decoder()
                holder[0] = onBytes@{ bytes: ByteArray ->
                    when (step) {
                        0 -> {
                            step = 1
                            webSocket.send(responder.readMessage1AndWriteMessage2(bytes).toByteString())
                        }
                        1 -> {
                            step = 2
                            responder.readMessage3(bytes)
                            val pair = responder.split()
                            sSend = pair.first
                            sRecv = pair.second
                        }
                        else -> {
                            val pt = sRecv!!.decryptWithAd(ByteArray(0), bytes)
                            val reasm = decoder.decode(pt) ?: return@onBytes
                            val payloadBytes = run {
                                // ServiceRequest(1=service, 2=payload)
                                var off = 0
                                var payload = ByteArray(0)
                                while (off < reasm.size) {
                                    val (fn, wt, next) = NoiseProto.readKey(reasm, off)
                                    off = if (fn == 2) {
                                        val (b, n) = NoiseProto.readDelimited(reasm, next)
                                        payload = b
                                        n
                                    } else NoiseProto.skipField(reasm, next, wt)
                                }
                                payload
                            }
                            // Server-side ServiceFrame decode: accept Request(2) and BodyChunk(4)
                            var streamId = 0L
                            var bodyChunk: ServiceFrameValue.BodyChunk? = null
                            var sfOff = 0
                            while (sfOff < payloadBytes.size) {
                                val (fn, wt, next) = NoiseProto.readKey(payloadBytes, sfOff)
                                sfOff = when (fn) {
                                    1 -> {
                                        val (v, n) = NoiseProto.readVarint(payloadBytes, next)
                                        streamId = v
                                        n
                                    }
                                    4 -> {
                                        val (b, n) = NoiseProto.readDelimited(payloadBytes, next)
                                        bodyChunk = NoiseEnvelope.decodeBodyChunk(b)
                                        n
                                    }
                                    else -> NoiseProto.skipField(payloadBytes, next, wt)
                                }
                            }
                            val chunk = bodyChunk ?: return@onBytes
                            for (msg in ctrlDec.feed(chunk.data)) {
                                if (msg.optString("method") == "link.register") {
                                    val regOk = ControlFraming.encodeMessage(
                                        JSONObject().put("id", msg.getString("id")).put("ok", true)
                                    )
                                    val inv1 = ControlFraming.encodeMessage(
                                        JSONObject().put("method", "link.invoke").put("id", "inv-1").put("command", "device.guide")
                                    )
                                    val inv2 = ControlFraming.encodeMessage(
                                        JSONObject().put("method", "link.invoke").put("id", "inv-2").put("command", "device.health")
                                    )
                                    val body = regOk + inv1 + inv2
                                    val frame = NoiseProto.int64Field(1, streamId) +
                                        NoiseProto.delimitedField(4, NoiseProto.bytesField(1, body))
                                    val sr = NoiseProto.bytesField(1, frame)
                                    val nf = NoiseFraming.encodeNoiseFrames(sr)[0]
                                    webSocket.send(sSend!!.encryptWithAd(ByteArray(0), nf).toByteString())
                                } else if (msg.optString("method") == "link.result") {
                                    invokeReplies.add(msg)
                                    gotTwoReplies.countDown()
                                }
                            }
                        }
                    }
                }
            }

            private val holder = arrayOfNulls<(ByteArray) -> Unit>(1)

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                holder[0]?.invoke(bytes.toByteArray())
            }
        }
        server.enqueue(MockResponse().withWebSocketUpgrade(wsListener))
        server.start()
        try {
            val wsUrl = server.url("/v1/noise?vm_id=vm-1").toString().replaceFirst("http://", "ws://")
            val session = MuseTestHooks.linkSession(
                wsUrl = wsUrl,
                registerDevice = true,
            )
            val stopDef = CompletableDeferred<Unit>()
            val job = java.util.concurrent.Executors.newSingleThreadExecutor()
            val fut = job.submit<LinkOutcome> { runBlocking { session.run(stopDef) } }
            try {
                withTimeout(5000L) { session.waitTransportReady(5000L) }
                assertTrue("Expected 2 link.result replies", gotTwoReplies.await(5, TimeUnit.SECONDS))
                assertEquals(2, invokeReplies.size)
                for (r in invokeReplies) {
                    assertFalse("Every link.invoke must return ok=false: $r", r.optBoolean("ok", true))
                    assertEquals("unsupported command", r.optString("error"))
                }
            } finally {
                stopDef.complete(Unit)
                fut.get(3, TimeUnit.SECONDS)
                job.shutdownNow()
            }
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun realtimeVoiceCallStreamErrorUsesFixedVocabulary() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(500).setBody("secret=$CANARY_ACCESS"))
        server.start()
        try {
            val wsUrl = server.url("/v1/noise?vm_id=vm-1").toString().replaceFirst("http://", "ws://")
            val session = MuseTestHooks.linkSession(wsUrl = wsUrl, registerDevice = false)
            val stopDef = CompletableDeferred<Unit>()
            val outcome = session.run(stopDef)
            assertEquals(LinkOutcome.CLOSED, outcome)

            // Verify malformed JSON line in NDJSON parser throws fixed message without canary
            try {
                MuseValidation.parseJsonObjectSafe(CANARY_REPLY)
                fail("Expected MuseJsonException")
            } catch (e: MuseJsonException) {
                assertNoCanaries(e.message ?: "", "NDJSON parse")
            }

            // Verify DeviceDescription.registerMessage registers zero commands (no device.guide)
            val reg = DeviceDescription("gadget-000001", "Panel", "0.2.0").registerMessage("req-1")
            val cmds = reg.getJSONObject("params").getJSONObject("commands_v2")
            assertEquals(0, cmds.length())
        } finally {
            server.shutdown()
        }
    }

    @Test
    fun replyGateMarkDrainedUnblocksTurn2AndFetchVmsDropsInvalidResolvedId() {
        val gate = ReplyGate(allowVoiceBargeIn = false)
        // Turn 1
        gate.onEvent(JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "u1"))
        gate.onEvent(JSONObject().put("type", "hatch.voice.turn_started").put("item_id", "u1").put("submission_message_id", "s1"))
        gate.onEvent(JSONObject().put("type", "response.created").put("response", JSONObject().put("id", "r1")))
        val d1 = JSONObject().put("type", "continuous_audio_video.delta").put("response_id", "r1")
        assertEquals(ReplyGate.VERDICT_PLAY, gate.audioVerdict(d1))
        gate.onEvent(JSONObject().put("type", "response.done").put("response", JSONObject().put("id", "r1")))
        gate.markDrained("r1")
        assertFalse(gate.playing)
        assertFalse(gate.fenced)

        // Turn 2 must NOT be blocked
        gate.onEvent(JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "u2"))
        gate.onEvent(JSONObject().put("type", "hatch.voice.turn_started").put("item_id", "u2").put("submission_message_id", "s2"))
        assertFalse(gate.blocked)
        gate.onEvent(JSONObject().put("type", "response.created").put("response", JSONObject().put("id", "r2")))
        val d2 = JSONObject().put("type", "continuous_audio_video.delta").put("response_id", "r2")
        assertEquals(ReplyGate.VERDICT_PLAY, gate.audioVerdict(d2))

        // interrupt(null) + markDrained(null) keeps fence active
        gate.interrupt(null)
        gate.markDrained(null)
        assertTrue(gate.fenced)
        assertEquals(ReplyGate.VERDICT_DROP, gate.audioVerdict(d2))

        // fetchVmsWithStatus drops entries with empty vm_id and unparseable URL
        val server = MockWebServer()
        server.start()
        try {
            val client = MuseTestHooks.apiClient(enforceAllowlist = false)
            val base = server.url("").toString().trimEnd('/')
            val body = JSONObject().put("vm_list", org.json.JSONArray()
                .put(JSONObject().put("vm_ws_url", "wss://no-dot/ws").put("vm_auth_token", "tok1"))
                .put(JSONObject().put("vm_ws_url", "wss://bad_underscore.metaaivm.com/ws").put("vm_auth_token", "tok2"))
                .put(JSONObject().put("vm_ws_url", "wss://good-vm.metaaivm.com/ws").put("vm_auth_token", "tok3")))
            server.enqueue(MockResponse().setResponseCode(200).setBody(body.toString()))
            val (vms, status) = client.fetchVmsWithStatus("valid-tok", base)
            assertEquals(200, status)
            assertEquals(1, vms.size)
            assertEquals("good-vm", MuseApi.vmSessionId(vms.single()))
        } finally {
            server.shutdown()
        }
    }
}
