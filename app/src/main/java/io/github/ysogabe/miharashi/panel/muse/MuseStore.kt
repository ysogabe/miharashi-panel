// Encrypted Muse Direct persistence store (docs/muse-direct/design.md §5.2, §5.3, §5.4, §6, §7).
package io.github.ysogabe.miharashi.panel.muse

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.KeyStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

interface MuseCrypto {
    fun encrypt(plaintext: ByteArray): ByteArray
    fun decrypt(blob: ByteArray): ByteArray
    fun deleteKey()
}

class AndroidKeystoreMuseCrypto(
    private val alias: String = DEFAULT_ALIAS,
) : MuseCrypto {
    private fun keyStore(): KeyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }

    private fun getOrCreateKey(): SecretKey {
        val ks = keyStore()
        val existing = ks.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        val kg = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE_PROVIDER)
        val spec = KeyGenParameterSpec.Builder(
            alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(false)
            .build()
        kg.init(spec)
        return kg.generateKey()
    }

    override fun encrypt(plaintext: ByteArray): ByteArray {
        val key = getOrCreateKey()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, key)
        val iv = cipher.iv
        require(iv.size == IV_BYTES) { "Unexpected IV length" }
        val ct = cipher.doFinal(plaintext)
        return ByteArray(1 + IV_BYTES + ct.size).also { out ->
            out[0] = FORMAT_VERSION
            System.arraycopy(iv, 0, out, 1, IV_BYTES)
            System.arraycopy(ct, 0, out, 1 + IV_BYTES, ct.size)
        }
    }

    override fun decrypt(blob: ByteArray): ByteArray {
        require(blob.size > 1 + IV_BYTES + TAG_BYTES && blob[0] == FORMAT_VERSION) {
            "Invalid encrypted blob"
        }
        val ks = keyStore()
        val key = ks.getKey(alias, null) as? SecretKey ?: throw IllegalStateException("Keystore key missing")
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, blob, 1, IV_BYTES))
        return cipher.doFinal(blob, 1 + IV_BYTES, blob.size - 1 - IV_BYTES)
    }

    override fun deleteKey() {
        try {
            val ks = keyStore()
            if (ks.containsAlias(alias)) {
                ks.deleteEntry(alias)
            }
        } catch (_: Exception) {
        }
    }

    companion object {
        const val DEFAULT_ALIAS = "panel-muse-v1"
        const val FORMAT_VERSION: Byte = 0x01
        const val IV_BYTES = 12
        private const val TAG_BYTES = 16
        private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
    }
}

enum class ImportFailure {
    NOT_REGULAR_FILE,
    TOO_LARGE,
    INVALID_FORMAT,
    ENCRYPT_FAILED,
}

sealed class SdkTokenImportResult {
    data object NoPendingFile : SdkTokenImportResult()
    class Imported(val fingerprint: String) : SdkTokenImportResult() {
        override fun toString(): String = "Imported(fp=$fingerprint)"
    }
    class Failed(val reason: ImportFailure) : SdkTokenImportResult() {
        override fun toString(): String = "Failed(reason=$reason)"
    }
}

sealed class MuseStoreState {
    data object Unregistered : MuseStoreState()
    class TokenRegistered(val fingerprint: String) : MuseStoreState() {
        override fun toString(): String = "TokenRegistered(fp=$fingerprint)"
    }
    class Connected(val pairing: SavedPairing, val fingerprint: String?) : MuseStoreState() {
        override fun toString(): String = "Connected(redacted)"
    }
    class Invalidated(
        val pairing: SavedPairing,
        val fingerprint: String?,
        val within24hOfConfirm: Boolean,
    ) : MuseStoreState() {
        override fun toString(): String = "Invalidated(within24h=$within24hOfConfirm)"
    }
}

class MuseStore(
    private val dir: File,
    private val crypto: MuseCrypto = AndroidKeystoreMuseCrypto(),
) {
    private val lock: Any = sharedLockFor(dir)

    private val identityFile = File(dir, "identity.json")
    private val pairingFile = File(dir, "pairing.bin")
    private val sdkTokenFile = File(dir, "sdk_token.bin")
    private val rotationFile = File(dir, "rotation.json")
    private val sdkTokenInFile = File(dir, "sdk_token.in")

    fun loadOrCreateIdentity(): GadgetIdentity = synchronized(lock) {
        val existingMac = readJsonPlain(identityFile)?.optString("mac", "")?.takeIf {
            GadgetIdentity.isValidMac(it)
        }
        val mac = if (existingMac != null) {
            existingMac
        } else {
            val generated = GadgetIdentity.generateMac()
            writeAtomicBytes(identityFile, JSONObject().put("mac", generated).toString(2).toByteArray(Charsets.UTF_8))
            generated
        }
        val pairing = loadPairingLocked()
        GadgetIdentity(mac = mac, pairedNodeId = pairing?.nodeId)
    }

    fun loadSdkToken(): String? = synchronized(lock) {
        loadSdkTokenLocked()
    }

    fun sdkTokenFingerprint(): String? = synchronized(lock) {
        loadSdkTokenLocked()?.let { MuseValidation.sdkTokenFingerprint(it) }
    }

    fun saveSdkToken(token: String) = synchronized(lock) {
        val cleaned = token.trim()
        MuseValidation.validateSdkToken(cleaned)
        val encrypted = crypto.encrypt(cleaned.toByteArray(Charsets.UTF_8))
        writeAtomicBytes(sdkTokenFile, encrypted)
    }

    fun importPendingSdkToken(): SdkTokenImportResult = synchronized(lock) {
        cleanupPendingTmpFiles()
        val inPath = sdkTokenInFile.toPath()
        if (!Files.exists(inPath, LinkOption.NOFOLLOW_LINKS)) {
            return SdkTokenImportResult.NoPendingFile
        }
        try {
            if (!Files.isRegularFile(inPath, LinkOption.NOFOLLOW_LINKS)) {
                return SdkTokenImportResult.Failed(ImportFailure.NOT_REGULAR_FILE)
            }
            val size = try {
                Files.size(inPath)
            } catch (_: Exception) {
                return SdkTokenImportResult.Failed(ImportFailure.NOT_REGULAR_FILE)
            }
            if (size > MAX_SDK_TOKEN_IN_BYTES) {
                return SdkTokenImportResult.Failed(ImportFailure.TOO_LARGE)
            }
            val raw = try {
                Files.readAllBytes(inPath).toString(Charsets.UTF_8)
            } catch (_: Exception) {
                return SdkTokenImportResult.Failed(ImportFailure.INVALID_FORMAT)
            }
            val cleaned = raw.replace("\r", "").replace("\n", "").trim()
            if (!MuseValidation.isValidSdkToken(cleaned)) {
                return SdkTokenImportResult.Failed(ImportFailure.INVALID_FORMAT)
            }
            try {
                val encrypted = crypto.encrypt(cleaned.toByteArray(Charsets.UTF_8))
                writeAtomicBytes(sdkTokenFile, encrypted)
            } catch (_: Exception) {
                return SdkTokenImportResult.Failed(ImportFailure.ENCRYPT_FAILED)
            }
            return SdkTokenImportResult.Imported(MuseValidation.sdkTokenFingerprint(cleaned))
        } finally {
            deletePathSafely(inPath)
            cleanupPendingTmpFiles()
        }
    }

    fun loadPairing(): SavedPairing? = synchronized(lock) {
        loadPairingLocked()
    }

    fun state(nowEpochSec: Long = System.currentTimeMillis() / 1000L): MuseStoreState = synchronized(lock) {
        val fp = loadSdkTokenLocked()?.let { MuseValidation.sdkTokenFingerprint(it) }
        val pairing = loadPairingLocked()
        when {
            pairing == null -> if (fp != null) MuseStoreState.TokenRegistered(fp) else MuseStoreState.Unregistered
            pairing.invalidated -> {
                val refTime = if (pairing.invalidatedAt > 0L) pairing.invalidatedAt else nowEpochSec
                val within24h = pairing.confirmedAt > 0L &&
                    (refTime < pairing.confirmedAt || refTime - pairing.confirmedAt <= CONFIRM_ALERT_WINDOW_SEC)
                MuseStoreState.Invalidated(pairing, fp, within24h)
            }
            else -> MuseStoreState.Connected(pairing, fp)
        }
    }

    fun saveCompletedPairing(
        record: SavedPairing,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
        markPostConfirmRefreshPending: Boolean = true,
    ): SavedPairing = synchronized(lock) {
        val withMeta = record.copy(
            pairingId = record.pairingId.ifEmpty { UUID.randomUUID().toString() },
            vmName = MuseValidation.sanitizeVmName(record.vmName),
            confirmed = true,
            confirmedAt = nowEpochSec,
            invalidated = false,
            invalidatedAt = 0L,
            postConfirmRefreshed = !markPostConfirmRefreshPending,
        )
        rotationFile.delete()
        writePairingLocked(withMeta)
        withMeta
    }

    fun clearAll() = synchronized(lock) {
        if (dir.exists()) {
            dir.listFiles()?.forEach { child ->
                deletePathSafely(child.toPath())
            }
        }
        crypto.deleteKey()
    }

    fun pairingMatchesOwner(ownerKey: String): Boolean = synchronized(lock) {
        val current = loadPairingLocked() ?: return false
        !current.invalidated && current.ownerKey() == ownerKey
    }

    fun cleanupStaleJournal(): Unit = synchronized(lock) {
        if (!rotationFile.exists()) return
        val current = loadPairingLocked()
        val recorded = readJsonPlain(rotationFile)?.optString("refresh_sha256", "")
        if (current == null || recorded.isNullOrEmpty() || recorded != MuseValidation.sha256Hex(current.refreshToken)) {
            rotationFile.delete()
        }
    }

    fun beginRotation(expectedPairingId: String, expectedRefreshSha256: String): Boolean = synchronized(lock) {
        val current = loadPairingLocked() ?: return false
        if (current.pairingId != expectedPairingId) return false
        if (MuseValidation.sha256Hex(current.refreshToken) != expectedRefreshSha256) return false
        val prev = readJsonPlain(rotationFile)?.optString("refresh_sha256", "")
        writeAtomicBytes(
            rotationFile,
            JSONObject().put("refresh_sha256", expectedRefreshSha256).toString(2).toByteArray(Charsets.UTF_8),
        )
        prev == expectedRefreshSha256
    }

    fun applyRotatedToken(
        expectedPairingId: String,
        expectedRefreshSha256: String,
        newAccess: String,
        newRefresh: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): SavedPairing? = synchronized(lock) {
        val current = loadPairingLocked() ?: return null
        if (current.pairingId != expectedPairingId || current.invalidated) return null
        if (MuseValidation.sha256Hex(current.refreshToken) != expectedRefreshSha256) return null
        if (!MuseValidation.isValidToken(newAccess) || !MuseValidation.isValidToken(newRefresh)) return null
        val updated = current.copy(
            accessToken = newAccess,
            refreshToken = newRefresh,
            accessTokenSavedAt = nowEpochSec,
            postConfirmRefreshed = true,
        )
        writePairingLocked(updated)
        rotationFile.delete()
        updated
    }

    fun markInvalidated(
        expectedPairingId: String,
        expectedRefreshSha256: String,
        nowEpochSec: Long = System.currentTimeMillis() / 1000L,
    ): SavedPairing? = synchronized(lock) {
        val current = loadPairingLocked() ?: return null
        if (current.pairingId != expectedPairingId) return null
        if (MuseValidation.sha256Hex(current.refreshToken) != expectedRefreshSha256) return null
        val updated = current.copy(invalidated = true, invalidatedAt = nowEpochSec)
        writePairingLocked(updated)
        rotationFile.delete()
        updated
    }

    fun <T> withLock(block: () -> T): T = synchronized(lock, block)

    private fun loadSdkTokenLocked(): String? {
        if (!sdkTokenFile.isFile) return null
        return try {
            val plain = crypto.decrypt(sdkTokenFile.readBytes()).toString(Charsets.UTF_8).trim()
            if (MuseValidation.isValidSdkToken(plain)) plain else null
        } catch (_: Exception) {
            null
        }
    }

    private fun loadPairingLocked(): SavedPairing? {
        if (!pairingFile.isFile) return null
        return try {
            val plain = crypto.decrypt(pairingFile.readBytes()).toString(Charsets.UTF_8)
            val obj = MuseValidation.parseJsonObjectSafe(plain)
            SavedPairing.fromJson(obj)
        } catch (_: Exception) {
            null
        }
    }

    private fun writePairingLocked(record: SavedPairing) {
        val encrypted = crypto.encrypt(record.toJson().toString().toByteArray(Charsets.UTF_8))
        writeAtomicBytes(pairingFile, encrypted)
    }

    private fun readJsonPlain(file: File): JSONObject? {
        if (!file.isFile) return null
        return try {
            MuseValidation.parseJsonObjectSafe(file.readText(Charsets.UTF_8))
        } catch (_: Exception) {
            null
        }
    }

    private fun writeAtomicBytes(target: File, bytes: ByteArray) {
        dir.mkdirs()
        val tmp = File(dir, ".${target.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tmp).use { fos ->
                fos.write(bytes)
                fos.flush()
                fos.fd.sync()
            }
            val tmpPath = tmp.toPath()
            val targetPath = target.toPath()
            try {
                Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(tmpPath, targetPath, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }

    private fun cleanupPendingTmpFiles() {
        val files = dir.listFiles() ?: return
        for (f in files) {
            if (f.name.startsWith("sdk_token.in.tmp")) {
                deletePathSafely(f.toPath())
            }
        }
    }

    private fun deletePathSafely(path: Path) {
        try {
            if (Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                path.toFile().deleteRecursively()
            } else {
                Files.deleteIfExists(path)
            }
        } catch (_: Exception) {
        }
    }

    override fun toString(): String = "MuseStore(redacted)"

    companion object {
        const val MAX_SDK_TOKEN_IN_BYTES = 256L
        const val CONFIRM_ALERT_WINDOW_SEC = 24L * 60L * 60L
        private val dirLocks = ConcurrentHashMap<String, Any>()

        private fun sharedLockFor(dir: File): Any {
            val key = try {
                dir.canonicalPath
            } catch (_: Exception) {
                dir.absolutePath
            }
            return dirLocks.computeIfAbsent(key) { Any() }
        }
    }
}
