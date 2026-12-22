// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45, MIT License).
// See THIRD_PARTY_NOTICES.md for license details and docs/muse-direct/design.md §3.6 for Panel-specific changes.
package io.github.ysogabe.miharashi.panel.muse

import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Objects

class GadgetIdentity(
    val mac: String,
    val pairedNodeId: String? = null,
) {
    val suffix: String
        get() = mac.replace(":", "").takeLast(6)

    val setupNodeId: String
        get() = "gadget-$suffix"

    val nodeId: String
        get() = pairedNodeId ?: setupNodeId

    val deviceId: String
        get() = "hatch-link:$mac"

    val bleName: String
        get() = "MuseGadget${suffix.uppercase()}"

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is GadgetIdentity) return false
        return mac == other.mac && pairedNodeId == other.pairedNodeId
    }

    override fun hashCode(): Int = Objects.hash(mac, pairedNodeId)

    override fun toString(): String = "GadgetIdentity(redacted)"

    companion object {
        private val MAC_RE = Regex("^[0-9a-f]{2}(:[0-9a-f]{2}){5}$")
        val NODE_ID_RE = Regex("^[a-z]+-[0-9a-f]{6}$")

        fun isValidMac(mac: String): Boolean = MAC_RE.matches(mac)

        fun generateMac(random: SecureRandom = SecureRandom()): String {
            val octets = ByteArray(6)
            random.nextBytes(octets)
            octets[0] = ((octets[0].toInt() and 0xFC) or 0x02).toByte() // unicast, locally administered
            return octets.joinToString(":") { "%02x".format(it.toInt() and 0xFF) }
        }
    }
}

class SavedPairing(
    val accessToken: String,
    val refreshToken: String,
    val tokenType: String,
    val apiUrl: String,
    val apiUrlV2: String,
    val noiseHost: String,
    val accessTokenSavedAt: Long,
    val nodeId: String,
    val preferredVmId: String = "",
    val pairingId: String = "",
    val vmName: String = "",
    val confirmed: Boolean = false,
    val confirmedAt: Long = 0L,
    val invalidated: Boolean = false,
    val invalidatedAt: Long = 0L,
    val postConfirmRefreshed: Boolean = true,
) {
    fun copy(
        accessToken: String = this.accessToken,
        refreshToken: String = this.refreshToken,
        tokenType: String = this.tokenType,
        apiUrl: String = this.apiUrl,
        apiUrlV2: String = this.apiUrlV2,
        noiseHost: String = this.noiseHost,
        accessTokenSavedAt: Long = this.accessTokenSavedAt,
        nodeId: String = this.nodeId,
        preferredVmId: String = this.preferredVmId,
        pairingId: String = this.pairingId,
        vmName: String = this.vmName,
        confirmed: Boolean = this.confirmed,
        confirmedAt: Long = this.confirmedAt,
        invalidated: Boolean = this.invalidated,
        invalidatedAt: Long = this.invalidatedAt,
        postConfirmRefreshed: Boolean = this.postConfirmRefreshed,
    ): SavedPairing = SavedPairing(
        accessToken = accessToken,
        refreshToken = refreshToken,
        tokenType = tokenType,
        apiUrl = apiUrl,
        apiUrlV2 = apiUrlV2,
        noiseHost = noiseHost,
        accessTokenSavedAt = accessTokenSavedAt,
        nodeId = nodeId,
        preferredVmId = preferredVmId,
        pairingId = pairingId,
        vmName = vmName,
        confirmed = confirmed,
        confirmedAt = confirmedAt,
        invalidated = invalidated,
        invalidatedAt = invalidatedAt,
        postConfirmRefreshed = postConfirmRefreshed,
    )

    fun toJson(): JSONObject = JSONObject().apply {
        put("access_token", accessToken)
        put("refresh_token", refreshToken)
        put("token_type", tokenType)
        put("api_url", apiUrl)
        put("api_url_v2", apiUrlV2)
        put("noise_host", noiseHost)
        put("access_token_saved_at", accessTokenSavedAt)
        put("node_id", nodeId)
        if (preferredVmId.isNotEmpty()) put("preferred_vm_id", preferredVmId)
        if (pairingId.isNotEmpty()) put("pairing_id", pairingId)
        if (vmName.isNotEmpty()) put("vm_name", MuseValidation.sanitizeVmName(vmName))
        put("confirmed", confirmed)
        put("confirmed_at", confirmedAt)
        put("invalidated", invalidated)
        put("invalidated_at", invalidatedAt)
        put("post_confirm_refreshed", postConfirmRefreshed)
    }

    fun ownerKey(): String {
        if (pairingId.isNotEmpty()) return pairingId
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(refreshToken.toByteArray(Charsets.UTF_8))
        return "legacy:" + digest.take(16).joinToString("") { "%02x".format(it.toInt() and 0xFF) }
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is SavedPairing) return false
        return accessToken == other.accessToken &&
            refreshToken == other.refreshToken &&
            tokenType == other.tokenType &&
            apiUrl == other.apiUrl &&
            apiUrlV2 == other.apiUrlV2 &&
            noiseHost == other.noiseHost &&
            accessTokenSavedAt == other.accessTokenSavedAt &&
            nodeId == other.nodeId &&
            preferredVmId == other.preferredVmId &&
            pairingId == other.pairingId &&
            vmName == other.vmName &&
            confirmed == other.confirmed &&
            confirmedAt == other.confirmedAt &&
            invalidated == other.invalidated &&
            invalidatedAt == other.invalidatedAt &&
            postConfirmRefreshed == other.postConfirmRefreshed
    }

    override fun hashCode(): Int = Objects.hash(
        accessToken, refreshToken, tokenType, apiUrl, apiUrlV2, noiseHost,
        accessTokenSavedAt, nodeId, preferredVmId, pairingId, vmName,
        confirmed, confirmedAt, invalidated, invalidatedAt, postConfirmRefreshed,
    )

    override fun toString(): String = "SavedPairing(redacted)"

    companion object {
        fun fromJson(obj: JSONObject): SavedPairing? {
            val access = obj.optString("access_token", "").trim()
            val refresh = obj.optString("refresh_token", "").trim()
            val nodeId = obj.optString("node_id", "").trim()
            val apiUrl = obj.optString("api_url", "")
            val apiUrlV2 = obj.optString("api_url_v2", "")
            val noiseHost = obj.optString("noise_host", "")
            val preferredVmId = obj.optString("preferred_vm_id", "")
            val tokenType = obj.optString("token_type", "device")
            if (!MuseValidation.isValidToken(access) ||
                !MuseValidation.isValidToken(refresh) ||
                !GadgetIdentity.NODE_ID_RE.matches(nodeId) ||
                tokenType != "device" ||
                !ServerHosts.apiAllowed(apiUrl) ||
                !ServerHosts.apiAllowed(apiUrlV2) ||
                !ServerHosts.noiseAllowed(noiseHost)
            ) {
                return null
            }
            val safePrefVm = if (preferredVmId.isEmpty() || MuseValidation.isValidVmId(preferredVmId)) preferredVmId else ""
            val pairingId = obj.optString("pairing_id", "").let {
                if (it.length <= 128 && it.all { ch -> ch in '!'..'~' }) it else ""
            }
            return SavedPairing(
                accessToken = access,
                refreshToken = refresh,
                tokenType = tokenType,
                apiUrl = apiUrl,
                apiUrlV2 = apiUrlV2,
                noiseHost = noiseHost,
                accessTokenSavedAt = obj.optLong("access_token_saved_at", 0L),
                nodeId = nodeId,
                preferredVmId = safePrefVm,
                pairingId = pairingId,
                vmName = MuseValidation.sanitizeVmName(obj.optString("vm_name", "")),
                confirmed = obj.optBoolean("confirmed", false),
                confirmedAt = obj.optLong("confirmed_at", 0L),
                invalidated = obj.optBoolean("invalidated", false),
                invalidatedAt = obj.optLong("invalidated_at", 0L),
                postConfirmRefreshed = obj.optBoolean("post_confirm_refreshed", true),
            )
        }
    }
}
