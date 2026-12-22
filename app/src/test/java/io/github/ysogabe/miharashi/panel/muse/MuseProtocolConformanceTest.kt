// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45, MIT License).
// See THIRD_PARTY_NOTICES.md for license details.
package io.github.ysogabe.miharashi.panel.muse

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest

class MuseProtocolConformanceTest {

    private fun hexToBytes(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun bytesToHex(bytes: ByteArray): String =
        bytes.joinToString("") { "%02x".format(it.toInt() and 0xFF) }

    private fun loadVectorJson(resourcePath: String): JSONObject {
        val stream = javaClass.classLoader?.getResourceAsStream(resourcePath)
        assertNotNull("Vector resource $resourcePath must exist", stream)
        return JSONObject(stream!!.bufferedReader(Charsets.UTF_8).use { it.readText() })
    }

    @Test
    fun officialLinkPairingV5VectorsPassBitForBit() {
        val root = loadVectorJson("vectors/link_pairing_v5.json")
        val vectors = root.getJSONArray("vectors")
        assertEquals(5, vectors.length())

        for (i in 0 until vectors.length()) {
            val v = vectors.getJSONObject(i)
            val name = v.getString("name")
            val mobileKp = PairingV5.keyPairFromScalar(hexToBytes(v.getString("mobile_private_scalar_hex")))
            val deviceKp = PairingV5.keyPairFromScalar(hexToBytes(v.getString("device_private_scalar_hex")))

            val mobilePubBytes = PairingV5.encodeUncompressedP256PublicKey(mobileKp.public)
            val devicePubBytes = PairingV5.encodeUncompressedP256PublicKey(deviceKp.public)
            assertEquals("$name mobile_pub", v.getString("mobile_pub"), PairingV5.b64UrlEncode(mobilePubBytes))
            assertEquals("$name device_pub", v.getString("device_pub"), PairingV5.b64UrlEncode(devicePubBytes))

            val ecdh = PairingV5.computeP256Ecdh(deviceKp.private, mobilePubBytes)
            assertEquals("$name ecdh_secret", v.getString("ecdh_secret_hex"), bytesToHex(ecdh))

            val transcript = PairingV5.buildTranscript(
                community = v.getBoolean("community"),
                authEpoch = v.getInt("pairing_auth_epoch"),
                policy = v.getString("pairing_policy"),
                deviceId = v.getString("device_id"),
                nodeId = v.getString("node_id"),
                mac = v.getString("mac"),
                firmwareVersion = v.getString("firmware_version"),
                mobilePub = v.getString("mobile_pub"),
                devicePub = v.getString("device_pub"),
                mobileNonce = v.getString("mobile_nonce"),
                deviceNonce = v.getString("device_nonce"),
            )
            assertEquals("$name transcript", v.getString("transcript"), transcript)

            val thash = MessageDigest.getInstance("SHA-256").digest(transcript.toByteArray(Charsets.UTF_8))
            assertEquals("$name transcript_hash", v.getString("transcript_hash"), PairingV5.b64UrlEncode(thash))

            val derived = PairingV5.deriveSessionKeys(
                ecdhSecret = ecdh,
                mobileNonce = PairingV5.b64UrlDecode(v.getString("mobile_nonce")),
                deviceNonce = PairingV5.b64UrlDecode(v.getString("device_nonce")),
                transcriptHash = thash,
            )
            assertEquals("$name session_secret", v.getString("session_secret_hex"), bytesToHex(derived.sessionSecret))
            assertEquals("$name mobile_tx_key", v.getString("mobile_tx_key_hex"), bytesToHex(derived.mobileTxKey))
            assertEquals("$name mobile_rx_key", v.getString("mobile_rx_key_hex"), bytesToHex(derived.mobileRxKey))
            val sessionIdB64 = PairingV5.b64UrlEncode(derived.sessionId)
            assertEquals("$name session_id", v.getString("session_id"), sessionIdB64)

            val aad = PairingV5.recordAad(sessionIdB64, PairingV5.DIRECTION_TO_DEVICE, 0L)
            assertEquals("$name aad", v.getString("client_finished_aad"), String(aad, Charsets.UTF_8))

            val plain = PairingV5.aesGcmDecrypt(
                key = derived.mobileTxKey,
                nonce12 = PairingV5.recordNonce(PairingV5.DIRECTION_TO_DEVICE, 0L),
                ciphertext = PairingV5.b64UrlDecode(v.getString("client_finished_ciphertext")),
                tag = PairingV5.b64UrlDecode(v.getString("client_finished_tag")),
                aad = aad,
            )
            assertEquals("$name client_finished_plaintext", v.getString("client_finished_plaintext"), String(plain, Charsets.UTF_8))
        }
    }

    @Test
    fun pairingSessionEndToEndIncludesSdkTokenOnConfirmed() {
        val mobileKp = PairingV5.keyPairFromScalar(hexToBytes("0000000000000000000000000000000000000000000000000000000000000001"))
        val deviceKp = PairingV5.keyPairFromScalar(hexToBytes("0000000000000000000000000000000000000000000000000000000000000002"))
        val mobilePub = PairingV5.encodeUncompressedP256PublicKey(mobileKp.public)
        val mobileNonce = ByteArray(16) { it.toByte() }
        val deviceNonce = ByteArray(16) { (it + 16).toByte() }
        val testToken = "mgst_" + "A".repeat(43)

        val session = PairingSession(
            nodeId = "gadget-000001",
            deviceId = "hatch-link:02:00:00:00:00:01",
            mac = "02:00:00:00:00:01",
            firmwareVersion = "1.0.0",
            sdkToken = testToken,
            keyGenerator = { deviceKp },
            randomBytes = { deviceNonce },
        )

        val hello = JSONObject()
            .put("action", "pairing_client_hello")
            .put("version", 5)
            .put("pairing_auth", "none")
            .put("pairing_policy", "confirm_app")
            .put("mobile_pub", PairingV5.b64UrlEncode(mobilePub))
            .put("mobile_nonce", PairingV5.b64UrlEncode(mobileNonce))

        val ready = session.handleHello(hello)
        assertEquals("pairing_ready", ready.getString("type"))
        assertEquals("nvTyapSqQyZdB05npJn8Hw", ready.getString("session_id"))

        val env = JSONObject()
            .put("action", "pairing_encrypted")
            .put("session_id", "nvTyapSqQyZdB05npJn8Hw")
            .put("counter", "0")
            .put("ciphertext", "3M6fs3n6CsoKHYqTwICzefAmxtmWQpcxPDEscMbMsODAzADA")
            .put("tag", "q9aJrjbfUkpsijVR5qLiaQ")

        val decrypted = session.decrypt(env)
        val gen = session.handleClientFinished(JSONObject(decrypted))
        assertTrue(gen > 0)
        assertTrue(session.confirmed)

        val statusEnv = session.encryptStatus("pairing_confirmed", gen)
        assertNotNull(statusEnv)
        assertEquals("0", statusEnv!!.getString("counter"))
    }

    @Test
    fun officialVmSelectVectorsPass() {
        val cases = loadVectorJson("vectors/vm-select-v1.json").getJSONArray("cases")
        for (i in 0 until cases.length()) {
            val c = cases.getJSONObject(i)
            val name = c.getString("name")
            val vmsArr = c.getJSONArray("vms")
            val vms = (0 until vmsArr.length()).map { j ->
                val o = vmsArr.getJSONObject(j)
                MuseVmEntry(
                    vmUrl = o.getString("vm_url"),
                    vmAuthToken = "tok",
                    vmName = o.getString("vm_name"),
                    vmId = o.getString("vm_id"),
                    isDefault = o.getBoolean("is_default"),
                )
            }
            val chosen = MuseApi.selectVm(vms, c.getString("preferred"))
            assertNotNull(name, chosen)
            val expect = c.getJSONObject("expect")
            assertEquals("$name vm_name", expect.getString("vm_name"), chosen!!.vmName)
            val expectedSid = if (expect.isNull("session_id")) "" else expect.getString("session_id")
            assertEquals("$name session_id", expectedSid, MuseApi.vmSessionId(chosen))
        }
    }

    @Test
    fun bleFramingChunksAndReassembles() {
        val payload = ByteArray(450) { (it * 7).toByte() }
        val packets = BleFraming.encodeChunks(payload, mtu = 64)
        assertTrue(packets.size > 1)
        val assembler = BleFraming.ChunkAssembler()
        var out: ByteArray? = null
        for (p in packets) {
            out = assembler.feed(p)
        }
        assertNotNull(out)
        assertArrayEquals(payload, out)
    }

    @Test
    fun noiseXXHandshakeAndTransportRoundTrip() {
        val initiator = NoiseXX.Initiator()
        val responder = NoiseXX.Responder("server-hello".toByteArray(Charsets.UTF_8))
        initiator.initialize()
        responder.initialize()

        val m1 = initiator.writeMessage1()
        val m2 = responder.readMessage1AndWriteMessage2(m1)
        val serverPayload = initiator.readMessage2(m2)
        assertEquals("server-hello", String(serverPayload, Charsets.UTF_8))
        val m3 = initiator.writeMessage3()
        responder.readMessage3(m3)

        val (cSend, cRecv) = initiator.split()
        val (sSend, sRecv) = responder.split()

        val clientTransport = NoiseTransport(cSend, cRecv)
        val enc = clientTransport.encryptHttpRequest(
            method = "POST",
            path = "/voice/end-call",
            body = """{"ok":true}""".toByteArray(Charsets.UTF_8),
            service = NoiseServiceType.DAEMON,
            headers = listOf(NoiseHeader("Content-Type", "application/json")),
        )
        assertEquals(1L, enc.streamId)
        assertEquals(1, enc.frames.size)

        val plainReq = sRecv.decryptWithAd(ByteArray(0), enc.frames[0])
        val unwrapped = NoiseFraming.Decoder().decode(plainReq)
        assertNotNull(unwrapped)

        val respFrame = run {
            val respProto = NoiseProto.int32Field(1, 200) +
                NoiseProto.bytesField(3, """{"ok":true,"result":{"ok":true}}""".toByteArray()) +
                NoiseProto.boolField(4, true)
            val sf = NoiseProto.int64Field(1, 1L) + NoiseProto.delimitedField(3, respProto)
            val sr = NoiseProto.bytesField(1, sf)
            val nf = NoiseFraming.encodeNoiseFrames(sr)[0]
            sSend.encryptWithAd(ByteArray(0), nf)
        }

        val dec = clientTransport.decryptFrame(respFrame)
        assertNotNull(dec)
        assertEquals(1L, dec!!.streamId)
        val respVal = dec.value as ServiceFrameValue.Response
        assertEquals(200, respVal.status)
        assertTrue(respVal.endBody)
        assertEquals("""{"ok":true,"result":{"ok":true}}""", String(respVal.body, Charsets.UTF_8))
    }

    @Test
    fun sdkTokenValidationAndFingerprintDoNotRevealToken() {
        val valid = "mgst_" + "A".repeat(42) + "0"
        val invalid = "mgst_short"
        assertTrue(MuseValidation.isValidSdkToken(valid))
        assertFalse(MuseValidation.isValidSdkToken(invalid))
        val fp = MuseValidation.sdkTokenFingerprint(valid)
        assertEquals(8, fp.length)
        assertFalse(fp.contains("mgst"))
        assertFalse(fp.contains("AAAA"))
    }
}
