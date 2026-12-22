package io.github.ysogabe.miharashi.panel.muse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class MuseStoreTest {

    private class TestAesGcmCrypto(
        var keyBytes: ByteArray = ByteArray(32).also { SecureRandom().nextBytes(it) },
        var failEncrypt: Boolean = false,
    ) : MuseCrypto {
        var deletedCalls = 0
        private val rng = SecureRandom()

        override fun encrypt(plaintext: ByteArray): ByteArray {
            if (failEncrypt) throw IllegalStateException("encrypt boom")
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            val ct = cipher.doFinal(plaintext)
            return byteArrayOf(0x01) + iv + ct
        }

        override fun decrypt(blob: ByteArray): ByteArray {
            require(blob.size > 1 + 12 + 16 && blob[0] == 0x01.toByte())
            val iv = blob.copyOfRange(1, 13)
            val ct = blob.copyOfRange(13, blob.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, iv))
            return cipher.doFinal(ct)
        }

        override fun deleteKey() {
            deletedCalls += 1
        }
    }

    private val validSdk = "mgst_" + "A".repeat(42) + "0"

    private fun samplePairing(nodeId: String = "gadget-123456") = SavedPairing(
        accessToken = "ACCESS_SECRET_TOKEN_XYZ",
        refreshToken = "REFRESH_SECRET_TOKEN_XYZ",
        tokenType = "device",
        apiUrl = "https://api.muse.ai",
        apiUrlV2 = "https://api.muse.ai",
        noiseHost = "hatch.metaaivm.com",
        accessTokenSavedAt = 1_000L,
        nodeId = nodeId,
        preferredVmId = "vm-1",
        vmName = "my-vm",
    )

    @Test
    fun ac27_encryptedAtRestWrongKeyCorruptAndClearAll() {
        val dir = Files.createTempDirectory("muse-store-test").toFile()
        try {
            val crypto = TestAesGcmCrypto()
            val store = MuseStore(dir, crypto)
            assertEquals(MuseStoreState.Unregistered, store.state(1_000L))

            store.saveSdkToken(validSdk)
            val saved = store.saveCompletedPairing(samplePairing(), nowEpochSec = 1_000L)
            val sdkRaw = File(dir, "sdk_token.bin").readBytes().toString(Charsets.ISO_8859_1)
            val pairRaw = File(dir, "pairing.bin").readBytes().toString(Charsets.ISO_8859_1)
            assertFalse(sdkRaw.contains("mgst_"))
            assertFalse(pairRaw.contains("ACCESS_SECRET_TOKEN_XYZ"))
            assertFalse(pairRaw.contains("REFRESH_SECRET_TOKEN_XYZ"))

            // Wrong key cannot decrypt -> treated as unregistered without throwing
            val wrongStore = MuseStore(dir, TestAesGcmCrypto())
            assertNull(wrongStore.loadSdkToken())
            assertNull(wrongStore.loadPairing())
            assertEquals(MuseStoreState.Unregistered, wrongStore.state(1_000L))

            // Corrupt file -> unregistered without throwing
            val origBytes = File(dir, "pairing.bin").readBytes()
            File(dir, "pairing.bin").writeBytes(byteArrayOf(0x01, 0x02, 0x03))
            assertNull(store.loadPairing())
            File(dir, "pairing.bin").writeBytes(origBytes)
            assertNotNull(store.loadPairing())
            assertEquals(saved.pairingId, store.loadPairing()!!.pairingId)

            // clearAll deletes all files and key
            store.clearAll()
            assertEquals(1, crypto.deletedCalls)
            assertTrue(dir.listFiles().orEmpty().isEmpty())
            assertEquals(MuseStoreState.Unregistered, store.state(1_000L))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun ac22_importPendingSdkTokenAlwaysDeletesPlaintext() {
        val dir = Files.createTempDirectory("muse-import-test").toFile()
        try {
            val crypto = TestAesGcmCrypto()
            val store = MuseStore(dir, crypto)
            val inFile = File(dir, "sdk_token.in")

            // Absent
            assertEquals(SdkTokenImportResult.NoPendingFile, store.importPendingSdkToken())

            // Valid
            inFile.writeText(validSdk + "\n", Charsets.UTF_8)
            val okRes = store.importPendingSdkToken()
            assertTrue(okRes is SdkTokenImportResult.Imported)
            assertFalse(inFile.exists())
            assertEquals(validSdk, store.loadSdkToken())
            assertEquals(MuseValidation.sdkTokenFingerprint(validSdk), (okRes as SdkTokenImportResult.Imported).fingerprint)

            // Invalid format -> deleted
            inFile.writeText("mgst_bad_format", Charsets.UTF_8)
            val badFmt = store.importPendingSdkToken() as SdkTokenImportResult.Failed
            assertEquals(ImportFailure.INVALID_FORMAT, badFmt.reason)
            assertFalse(inFile.exists())

            // Too large -> deleted
            inFile.writeText("x".repeat(300), Charsets.UTF_8)
            val tooBig = store.importPendingSdkToken() as SdkTokenImportResult.Failed
            assertEquals(ImportFailure.TOO_LARGE, tooBig.reason)
            assertFalse(inFile.exists())

            // Directory (non-regular) -> deleted
            inFile.mkdir()
            val notReg = store.importPendingSdkToken() as SdkTokenImportResult.Failed
            assertEquals(ImportFailure.NOT_REGULAR_FILE, notReg.reason)
            assertFalse(inFile.exists())

            // Symlink (non-regular) -> symlink deleted
            val target = File(dir, "outside.txt").apply { writeText(validSdk) }
            Files.createSymbolicLink(inFile.toPath(), target.toPath())
            val symRes = store.importPendingSdkToken() as SdkTokenImportResult.Failed
            assertEquals(ImportFailure.NOT_REGULAR_FILE, symRes.reason)
            assertFalse(Files.exists(inFile.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS))
            assertTrue(target.exists())

            // Encrypt failure -> deleted
            crypto.failEncrypt = true
            inFile.writeText(validSdk, Charsets.UTF_8)
            val encFail = store.importPendingSdkToken() as SdkTokenImportResult.Failed
            assertEquals(ImportFailure.ENCRYPT_FAILED, encFail.reason)
            assertFalse(inFile.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun confirmRejectInvalidate24hAndJournalRules() {
        val dir = Files.createTempDirectory("muse-state-test").toFile()
        try {
            val crypto = TestAesGcmCrypto()
            val store = MuseStore(dir, crypto)
            store.saveSdkToken(validSdk)

            val saved = store.saveCompletedPairing(samplePairing(), nowEpochSec = 10_000L)
            assertTrue(store.state(10_000L) is MuseStoreState.Connected)
            assertTrue(store.pairingMatchesOwner(saved.ownerKey()))
            assertTrue(saved.confirmed)
            assertFalse(saved.postConfirmRefreshed)

            // Legacy unconfirmed non-invalidated pairing.bin upgrades seamlessly to Connected
            val legacyJson = saved.copy(confirmed = false, confirmedAt = 0L).toJson().toString()
            File(dir, "pairing.bin").writeBytes(crypto.encrypt(legacyJson.toByteArray(Charsets.UTF_8)))
            assertTrue(store.state(10_000L) is MuseStoreState.Connected)
            // Restore saved record for journal & invalidation checks
            File(dir, "pairing.bin").writeBytes(crypto.encrypt(saved.toJson().toString().toByteArray(Charsets.UTF_8)))

            // Stale journal cleanup
            val oldHash = MuseValidation.sha256Hex(saved.refreshToken)
            assertFalse(store.beginRotation(saved.pairingId, oldHash))
            assertTrue(store.beginRotation(saved.pairingId, oldHash))
            assertTrue(File(dir, "rotation.json").exists())
            assertNotNull(store.applyRotatedToken(saved.pairingId, oldHash, "NEW_ACC", "NEW_REF", 11_000L))
            assertFalse(File(dir, "rotation.json").exists())

            File(dir, "rotation.json").writeText("""{"refresh_sha256":"stale"}""")
            store.cleanupStaleJournal()
            assertFalse(File(dir, "rotation.json").exists())

            // Invalidated within 24h vs after 24h vs clock rollback — evaluated at invalidatedAt, NOT display time
            val newHash = MuseValidation.sha256Hex("NEW_REF")
            assertNotNull(store.markInvalidated(saved.pairingId, newHash, nowEpochSec = 12_000L))
            assertFalse(store.pairingMatchesOwner(saved.ownerKey()))
            val invWithinLaterView = store.state(10_000L + 200_000L) as MuseStoreState.Invalidated
            assertTrue("invalidated 2000s after confirm must stay within24h even when viewed later", invWithinLaterView.within24hOfConfirm)

            val saved3 = store.saveCompletedPairing(samplePairing(), nowEpochSec = 10_000L)
            val h3 = MuseValidation.sha256Hex(saved3.refreshToken)
            assertNotNull(store.markInvalidated(saved3.pairingId, h3, nowEpochSec = 10_000L + 86_401L))
            val invAfter = store.state(10_000L + 86_401L) as MuseStoreState.Invalidated
            assertFalse(invAfter.within24hOfConfirm)

            val saved4 = store.saveCompletedPairing(samplePairing(), nowEpochSec = 10_000L)
            val h4 = MuseValidation.sha256Hex(saved4.refreshToken)
            assertNotNull(store.markInvalidated(saved4.pairingId, h4, nowEpochSec = 9_000L))
            val invRollback = store.state(10_000L + 200_000L) as MuseStoreState.Invalidated
            assertTrue(invRollback.within24hOfConfirm)

            // Disallowed host stored inside encrypted file is rejected on load
            val badJson = saved.toJson().put("api_url_v2", "https://evil.example").toString()
            File(dir, "pairing.bin").writeBytes(crypto.encrypt(badJson.toByteArray(Charsets.UTF_8)))
            assertNull(store.loadPairing())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun sdkTokenInTmpDeletedAndSharedDirectoryLockAcrossInstances() {
        val dir = Files.createTempDirectory("muse-tmp-lock-test").toFile()
        try {
            val storeA = MuseStore(dir, TestAesGcmCrypto())
            val storeB = MuseStore(dir, TestAesGcmCrypto())
            val leftover1 = File(dir, "sdk_token.in.tmp").apply { writeText(validSdk) }
            val leftover2 = File(dir, "sdk_token.in.tmp.123").apply { writeText(validSdk) }
            assertEquals(SdkTokenImportResult.NoPendingFile, storeA.importPendingSdkToken())
            assertFalse(leftover1.exists())
            assertFalse(leftover2.exists())

            // Two instances pointing to the same directory serialize on one monitor
            val entered = java.util.concurrent.CountDownLatch(1)
            val release = java.util.concurrent.CountDownLatch(1)
            val bEntered = java.util.concurrent.CountDownLatch(1)
            val pool = java.util.concurrent.Executors.newFixedThreadPool(2)
            try {
                val f1 = pool.submit {
                    storeA.withLock {
                        entered.countDown()
                        release.await(5, java.util.concurrent.TimeUnit.SECONDS)
                    }
                }
                assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
                val f2 = pool.submit {
                    storeB.withLock { bEntered.countDown() }
                }
                assertFalse("second MuseStore instance must wait on shared directory lock", bEntered.await(150, java.util.concurrent.TimeUnit.MILLISECONDS))
                release.countDown()
                f1.get(2, java.util.concurrent.TimeUnit.SECONDS)
                f2.get(2, java.util.concurrent.TimeUnit.SECONDS)
                assertTrue(bEntered.await(1, java.util.concurrent.TimeUnit.SECONDS))
            } finally {
                pool.shutdownNow()
            }
        } finally {
            dir.deleteRecursively()
        }
    }
}
