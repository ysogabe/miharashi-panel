package io.github.ysogabe.miharashi.panel.muse

import io.github.ysogabe.miharashi.panel.AudioSource
import io.github.ysogabe.miharashi.panel.GateVerdict
import io.github.ysogabe.miharashi.panel.MuseEndReason
import io.github.ysogabe.miharashi.panel.Presence
import io.github.ysogabe.miharashi.panel.ReplyPlayer
import io.github.ysogabe.miharashi.panel.SessionScheduler
import io.github.ysogabe.miharashi.panel.SessionWorker
import io.github.ysogabe.miharashi.panel.Sim
import io.github.ysogabe.miharashi.panel.StartReason
import io.github.ysogabe.miharashi.panel.TurnOutcome
import io.github.ysogabe.miharashi.panel.TurnRequest
import io.github.ysogabe.miharashi.panel.TurnTag
import io.github.ysogabe.miharashi.panel.VoiceErrorCode
import io.github.ysogabe.miharashi.panel.VoiceLimits
import io.github.ysogabe.miharashi.panel.VoiceSessionListener
import io.github.ysogabe.miharashi.panel.VoiceSnapshot
import io.github.ysogabe.miharashi.panel.VoiceState
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * AC30: Full end-to-end round trip over MockWebServer WebSocket + NoiseXX.Responder
 * -> MuseApiClient (/fetch_vms) -> LinkSession -> RealtimeVoiceCall -> RealMuseCallBackend -> MuseCall.
 */
class MuseEndToEndNoiseCallTest {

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

    private fun pcmChunk(samples: Int, amp: Short = 400): ByteArray {
        val bb = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) bb.putShort(if (i % 2 == 0) amp else (-amp).toShort())
        return bb.array()
    }

    @Test
    fun ac30_endToEndNoiseRoundTripConnectReplyDrainAndEndCall() {
        val dir = Files.createTempDirectory("muse-e2e").toFile()
        val apiServer = MockWebServer()
        val wsServer = MockWebServer()
        val gotMicAudio = CountDownLatch(1)
        val gotEndCall = CountDownLatch(1)
        val readyForTurn2 = CountDownLatch(1)
        val receivedTypes = CopyOnWriteArrayList<String>()

        val wsListener = object : WebSocketListener() {
            private val holder = arrayOfNulls<(ByteArray) -> Unit>(1)

            override fun onOpen(webSocket: WebSocket, response: Response) {
                val responder = NoiseXX.Responder()
                responder.initialize()
                var step = 0
                var sSend: NoiseXX.CipherState? = null
                var sRecv: NoiseXX.CipherState? = null
                val decoder = NoiseFraming.Decoder()
                val ndjsonBuf = ByteArrayOutputStream()
                var voiceStreamId = 0L
                var turn = 0
                var turn2Pending = false

                fun sendDaemonFrame(streamId: Long, frameBody: ByteArray) {
                    val sr = NoiseProto.bytesField(1, frameBody)
                    val nf = NoiseFraming.encodeNoiseFrames(sr)[0]
                    webSocket.send(sSend!!.encryptWithAd(ByteArray(0), nf).toByteString())
                }

                fun sendStreamResponse(streamId: Long, status: Int, body: ByteArray, endBody: Boolean) {
                    val resp = NoiseProto.int64Field(1, status.toLong()) +
                        NoiseProto.bytesField(3, body) +
                        if (endBody) NoiseProto.int64Field(4, 1L) else ByteArray(0)
                    val sf = NoiseProto.int64Field(1, streamId) + NoiseProto.delimitedField(3, resp)
                    sendDaemonFrame(streamId, sf)
                }

                fun sendStreamChunk(streamId: Long, data: ByteArray, endBody: Boolean = false) {
                    val chunk = NoiseProto.bytesField(1, data) +
                        if (endBody) NoiseProto.int64Field(2, 1L) else ByteArray(0)
                    val sf = NoiseProto.int64Field(1, streamId) + NoiseProto.delimitedField(4, chunk)
                    sendDaemonFrame(streamId, sf)
                }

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
                            // ServiceRequest(1=service, 2=payload)
                            var sfPayload = ByteArray(0)
                            var off = 0
                            while (off < reasm.size) {
                                val (fn, wt, next) = NoiseProto.readKey(reasm, off)
                                off = if (fn == 2) {
                                    val (b, n) = NoiseProto.readDelimited(reasm, next)
                                    sfPayload = b
                                    n
                                } else NoiseProto.skipField(reasm, next, wt)
                            }
                            var streamId = 0L
                            var reqPath = ""
                            var chunkData = ByteArray(0)
                            var sfOff = 0
                            while (sfOff < sfPayload.size) {
                                val (fn, wt, next) = NoiseProto.readKey(sfPayload, sfOff)
                                sfOff = when (fn) {
                                    1 -> {
                                        val (v, n) = NoiseProto.readVarint(sfPayload, next)
                                        streamId = v
                                        n
                                    }
                                    2 -> {
                                        val (reqBytes, n) = NoiseProto.readDelimited(sfPayload, next)
                                        var ro = 0
                                        while (ro < reqBytes.size) {
                                            val (rfn, rwt, rn) = NoiseProto.readKey(reqBytes, ro)
                                            ro = when (rfn) {
                                                2 -> {
                                                    val (p, nn) = NoiseProto.readDelimited(reqBytes, rn)
                                                    reqPath = String(p, Charsets.UTF_8)
                                                    nn
                                                }
                                                else -> NoiseProto.skipField(reqBytes, rn, rwt)
                                            }
                                        }
                                        n
                                    }
                                    4 -> {
                                        val (cb, n) = NoiseProto.readDelimited(sfPayload, next)
                                        chunkData = NoiseEnvelope.decodeBodyChunk(cb).data
                                        n
                                    }
                                    else -> NoiseProto.skipField(sfPayload, next, wt)
                                }
                            }
                            if (reqPath.startsWith("/voice/realtime")) {
                                voiceStreamId = streamId
                                sendStreamResponse(streamId, 200, ByteArray(0), endBody = false)
                            } else if (reqPath == "/voice/end-call") {
                                gotEndCall.countDown()
                                val okJson = JSONObject().put("ok", true).put("result", JSONObject().put("ok", true))
                                sendStreamResponse(streamId, 200, okJson.toString().toByteArray(Charsets.UTF_8), endBody = true)
                            }
                            if (streamId == voiceStreamId && chunkData.isNotEmpty()) {
                                ndjsonBuf.write(chunkData)
                                var bufBytes = ndjsonBuf.toByteArray()
                                var nlIdx = bufBytes.indexOf('\n'.code.toByte())
                                while (nlIdx >= 0) {
                                    val line = String(bufBytes, 0, nlIdx, Charsets.UTF_8).trim()
                                    val rest = bufBytes.copyOfRange(nlIdx + 1, bufBytes.size)
                                    ndjsonBuf.reset()
                                    ndjsonBuf.write(rest)
                                    bufBytes = rest
                                    if (line.isNotEmpty()) {
                                        val ev = JSONObject(line)
                                        val type = ev.optString("type")
                                        receivedTypes += type
                                        if (type == "hatch.voice.call.start") {
                                            val readyEv = JSONObject()
                                                .put("type", "hatch.voice.session")
                                                .put("call_id", ev.getString("call_id"))
                                                .put("session_id", "sess-e2e-1")
                                            sendStreamChunk(voiceStreamId, (readyEv.toString() + "\n").toByteArray(Charsets.UTF_8))
                                        } else if (type == "input_audio_buffer.append") {
                                            if (turn == 0) {
                                                turn = 1
                                                gotMicAudio.countDown()
                                                val audioB64 = Base64.getEncoder().encodeToString(pcmChunk(960, amp = 800))
                                                val lines = listOf(
                                                    JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "u1"),
                                                    JSONObject().put("type", "hatch.voice.turn_started").put("item_id", "u1").put("submission_message_id", "sub1"),
                                                    JSONObject().put("type", "response.created").put("response", JSONObject().put("id", "resp-e2e-1")),
                                                    JSONObject().put("type", "response.output_audio_transcript.delta").put("response_id", "resp-e2e-1").put("delta", "こんに"),
                                                    JSONObject().put(
                                                        "type",
                                                        "continuous_audio_video.delta",
                                                    ).put("response_id", "resp-e2e-1").put(
                                                        "audio_delta",
                                                        JSONObject()
                                                            .put("audio_frames", audioB64)
                                                            .put("num_channels", 1)
                                                            .put("format", JSONObject().put("type", "audio/pcm").put("rate", 24000)),
                                                    ),
                                                    JSONObject().put("type", "response.output_audio_transcript.done").put("response_id", "resp-e2e-1").put("transcript", "こんにちは"),
                                                    JSONObject().put("type", "response.done").put("response", JSONObject().put("id", "resp-e2e-1")),
                                                )
                                                val payload = lines.joinToString("") { it.toString() + "\n" }
                                                sendStreamChunk(voiceStreamId, payload.toByteArray(Charsets.UTF_8))
                                                turn2Pending = true
                                            } else if (turn == 1 && turn2Pending && readyForTurn2.count == 0L) {
                                                turn = 2
                                                val audioB64 = Base64.getEncoder().encodeToString(pcmChunk(960, amp = 900))
                                                val lines = listOf(
                                                    JSONObject().put("type", "input_audio_buffer.speech_started").put("item_id", "u2"),
                                                    JSONObject().put("type", "hatch.voice.turn_started").put("item_id", "u2").put("submission_message_id", "sub2"),
                                                    JSONObject().put("type", "response.created").put("response", JSONObject().put("id", "resp-e2e-2")),
                                                    JSONObject().put(
                                                        "type",
                                                        "continuous_audio_video.delta",
                                                    ).put("response_id", "resp-e2e-2").put(
                                                        "audio_delta",
                                                        JSONObject()
                                                            .put("audio_frames", audioB64)
                                                            .put("num_channels", 1)
                                                            .put("format", JSONObject().put("type", "audio/pcm").put("rate", 24000)),
                                                    ),
                                                    JSONObject().put("type", "response.output_text.done").put("response_id", "resp-e2e-2").put("text", "二回目です"),
                                                    JSONObject().put("type", "response.done").put("response", JSONObject().put("id", "resp-e2e-2")),
                                                )
                                                val payload = lines.joinToString("") { it.toString() + "\n" }
                                                sendStreamChunk(voiceStreamId, payload.toByteArray(Charsets.UTF_8))
                                            }
                                        }
                                    }
                                    nlIdx = bufBytes.indexOf('\n'.code.toByte())
                                }
                            }
                        }
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                holder[0]?.invoke(bytes.toByteArray())
            }
        }

        apiServer.enqueue(
            MockResponse().setResponseCode(200).setBody(
                JSONObject().put(
                    "vm_list",
                    JSONArray().put(
                        JSONObject()
                            .put("vm_ws_url", "wss://vm1.metaaivm.com")
                            .put("vm_auth_token", "vm-tok-e2e")
                            .put("vm_id", "vm-e2e-1")
                            .put("default", true),
                    ),
                ).toString(),
            ),
        )
        wsServer.enqueue(MockResponse().withWebSocketUpgrade(wsListener))
        apiServer.start()
        wsServer.start()

        val ioExec = Executors.newCachedThreadPool()
        val schedExec = Executors.newSingleThreadScheduledExecutor()
        try {
            val store = MuseStore(dir, SimpleCrypto())
            val nowSec = System.currentTimeMillis() / 1000L
            store.saveCompletedPairing(
                SavedPairing(
                    accessToken = "acc-e2e",
                    refreshToken = "ref-e2e",
                    tokenType = "device",
                    apiUrl = "https://api.muse.ai",
                    apiUrlV2 = "https://api.muse.ai",
                    noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
                    accessTokenSavedAt = nowSec,
                    nodeId = "gadget-e2e001",
                    pairingId = "pair-e2e",
                ),
                nowEpochSec = nowSec,
                markPostConfirmRefreshPending = false,
            )

            val apiClient = MuseTestHooks.apiClient(
                MuseTestHooks.defaultTestHttpClient().newBuilder()
                    .addInterceptor { chain ->
                        val orig = chain.request()
                        val rewritten = orig.url.newBuilder()
                            .scheme("http")
                            .host(apiServer.hostName)
                            .port(apiServer.port)
                            .build()
                        chain.proceed(orig.newBuilder().url(rewritten).build())
                    }
                    .build(),
                enforceAllowlist = false,
            )
            val keeper = MuseTokenKeeper(
                store = store,
                api = apiClient,
                routeProvider = { io.github.ysogabe.miharashi.panel.VoiceRoute.MUSE },
                networkAvailable = { true },
                nowEpochSec = { nowSec },
            )
            val wsUrl = wsServer.url("/v1/noise?vm_id=vm-e2e-1").toString().replaceFirst("http://", "ws://")
            val backend = RealMuseCallBackend(
                store = store,
                tokenKeeper = keeper,
                api = apiClient,
                clock = { System.nanoTime() / 1_000_000L },
                linkSessionFactory = { _, vm, device, ownerGuard ->
                    MuseTestHooks.linkSession(
                        wsUrl = wsUrl,
                        vmId = MuseApi.vmSessionId(vm),
                        vmAuthToken = vm.vmAuthToken,
                        device = device,
                        registerDevice = false,
                        appId = "hatch-web",
                        ownerGuard = ownerGuard,
                    )
                },
            )

            val scheduler = object : SessionScheduler {
                override fun post(task: () -> Unit) {
                    if (!schedExec.isShutdown) schedExec.execute { task() }
                }
                override fun postDelayed(task: () -> Unit, delayMs: Long): io.github.ysogabe.miharashi.panel.Cancelable {
                    if (schedExec.isShutdown) return io.github.ysogabe.miharashi.panel.Cancelable {}
                    val f = schedExec.schedule({ task() }, maxOf(0L, delayMs), TimeUnit.MILLISECONDS)
                    return io.github.ysogabe.miharashi.panel.Cancelable { f.cancel(false) }
                }
            }
            val worker = io.github.ysogabe.miharashi.panel.ExecutorSessionWorker(ioExec, scheduler)

            var pcmCb: ((ByteArray) -> Unit)? = null
            val fakeAudio = object : AudioSource {
                @Volatile override var recording = false
                override fun start(onPcm: (ByteArray) -> Unit, onError: (VoiceErrorCode) -> Unit) = start(onPcm, onError) { true }
                override fun start(onPcm: (ByteArray) -> Unit, onError: (VoiceErrorCode) -> Unit, isCurrent: () -> Boolean) {
                    if (!isCurrent()) return
                    pcmCb = onPcm
                    recording = true
                }
                override fun stop() { recording = false }
            }
            val sinkWritten = CountDownLatch(1)
            val sinkWritten2 = CountDownLatch(1)
            val fakeSink = object : VoicePcmSink {
                override val queueCapacityBytes = 240_000
                @Volatile override var queuedBytes = 0
                override fun writePcm(pcm: ByteArray, responseId: String?): Int {
                    if (responseId == "resp-e2e-2") sinkWritten2.countDown() else sinkWritten.countDown()
                    return 0
                }
                override fun flushPcm(): Int = 0
            }

            val returnedToListeningAfterReply = CountDownLatch(1)
            val returnedToListeningAfterReply2 = CountDownLatch(1)
            val gotAck = CountDownLatch(1)
            val ended = CountDownLatch(1)
            val endReasons = CopyOnWriteArrayList<String>()
            val sawReplyText = CopyOnWriteArrayList<String>()
            var ackTok = 0
            var sawReplying = false
            var sawReplying2 = false

            val listener = object : VoiceSessionListener {
                override fun onSnapshot(snapshot: VoiceSnapshot) {
                    if (snapshot.brainAck != 0 && ackTok == 0) {
                        ackTok = snapshot.brainAck
                        gotAck.countDown()
                    }
                    if (snapshot.state == VoiceState.REPLYING) {
                        if (returnedToListeningAfterReply.count == 0L) sawReplying2 = true else sawReplying = true
                        if (snapshot.reply.isNotEmpty()) sawReplyText += snapshot.reply
                    }
                    if (sawReplying && snapshot.state == VoiceState.LISTENING) {
                        returnedToListeningAfterReply.countDown()
                    }
                    if (sawReplying2 && snapshot.state == VoiceState.LISTENING) {
                        returnedToListeningAfterReply2.countDown()
                    }
                }
                override fun onMicOpened(autoStarted: Boolean, follow: Boolean, tag: TurnTag) {}
                override fun onEnded(autoStarted: Boolean, reason: String, outcome: TurnOutcome, tag: TurnTag) {
                    endReasons += reason
                    ended.countDown()
                }
            }

            val call = MuseCall(
                backend = backend,
                audioSourceFactory = { fakeAudio },
                sink = fakeSink,
                chimePlayer = object : ReplyPlayer {
                    override fun play(wav: ByteArray, onDone: (Boolean) -> Unit) { onDone(true) }
                    override fun stop() {}
                },
                clock = { System.nanoTime() / 1_000_000L },
                scheduler = scheduler,
                worker = worker,
                listener = listener,
                checkPresenceOnMain = { cb -> cb(GateVerdict(Presence.PRESENT, "bright")) },
                deviceIdProvider = { "hatch-link:02:00:00:00:00:01" },
                chimeWav = { ByteArray(44) },
            )

            call.start(TurnRequest(StartReason.SWIPE, null, autoStarted = false, tag = TurnTag(1, 1)))
            assertTrue("brainAck expected", gotAck.await(5, TimeUnit.SECONDS))
            call.brainNoticeDrawn(ackTok)

            // Wait until mic opens, then feed > 200ms (11 frames) of PCM16
            val openDeadline = System.currentTimeMillis() + 5_000L
            while (!fakeAudio.recording && System.currentTimeMillis() < openDeadline) Thread.sleep(20L)
            assertTrue("mic should open after brainNoticeDrawn", fakeAudio.recording)
            repeat(10) {
                pcmCb?.invoke(pcmChunk(960, amp = 500))
                Thread.sleep(10L)
            }

            assertTrue("server should receive encrypted mic audio", gotMicAudio.await(5, TimeUnit.SECONDS))
            assertTrue("sink should receive decrypted reply PCM (turn 1)", sinkWritten.await(5, TimeUnit.SECONDS))
            assertTrue("MuseCall should return to LISTENING after turn 1 drains", returnedToListeningAfterReply.await(5, TimeUnit.SECONDS))
            assertTrue(sawReplyText.any { it.contains("こんにちは") })

            // Wait > 250ms SETTLE_MS so half-duplex gate reopens for turn 2, then send turn 2 speech
            Thread.sleep(350L)
            readyForTurn2.countDown()
            repeat(5) {
                pcmCb?.invoke(pcmChunk(960, amp = 600))
                Thread.sleep(20L)
            }
            assertTrue("sink should receive decrypted reply PCM (turn 2)", sinkWritten2.await(5, TimeUnit.SECONDS))
            assertTrue("MuseCall should return to LISTENING after turn 2 drains", returnedToListeningAfterReply2.await(5, TimeUnit.SECONDS))
            assertTrue(sawReplyText.any { it.contains("二回目です") })

            call.cancel()
            assertTrue("call should end on cancel", ended.await(5, TimeUnit.SECONDS))
            assertTrue("/voice/end-call should be sent", gotEndCall.await(5, TimeUnit.SECONDS))
            assertEquals(listOf(MuseEndReason.CANCELLED), endReasons)
            assertEquals(1, apiServer.requestCount)
            assertEquals("/fetch_vms", apiServer.takeRequest(1, TimeUnit.SECONDS)?.path)
        } finally {
            schedExec.shutdownNow()
            ioExec.shutdownNow()
            wsServer.shutdown()
            apiServer.shutdown()
            dir.deleteRecursively()
        }
    }
}
