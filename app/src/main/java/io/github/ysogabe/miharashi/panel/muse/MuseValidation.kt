// New Panel helper for Muse Direct input validation and safe JSON parsing (docs/muse-direct/design.md §3.6, §7).
package io.github.ysogabe.miharashi.panel.muse

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest

class MuseJsonException(message: String) : IOException(message)

object MuseValidation {
    // mgst_ plus 43 canonical base64url characters, as issued by gadgets.muse.ai.
    val SDK_TOKEN_RE = Regex("^mgst_[A-Za-z0-9_-]{42}[AEIMQUYcgkosw048]$")

    const val MAX_TOKEN_LEN = 4096
    const val MAX_VM_ID_LEN = 128
    const val MAX_URL_LEN = 2048
    const val MAX_USERNAME_LEN = 256
    const val MAX_VM_NAME_LEN = 40

    fun parseJsonObjectSafe(raw: String): JSONObject = try {
        JSONObject(raw)
    } catch (_: JSONException) {
        throw MuseJsonException("Invalid JSON payload")
    } catch (_: RuntimeException) {
        throw MuseJsonException("Invalid JSON payload")
    }

    fun isPrintableAsciiNoWhitespace(s: String, minLen: Int, maxLen: Int): Boolean {
        if (s.length !in minLen..maxLen) return false
        return s.all { it in '!'..'~' }
    }

    fun isValidToken(s: String): Boolean = isPrintableAsciiNoWhitespace(s, 1, MAX_TOKEN_LEN)

    fun isValidVmId(s: String): Boolean = isPrintableAsciiNoWhitespace(s, 1, MAX_VM_ID_LEN)

    fun isValidUrlToken(s: String): Boolean = isPrintableAsciiNoWhitespace(s, 1, MAX_URL_LEN)

    fun isValidUsername(s: String): Boolean {
        if (s.length > MAX_USERNAME_LEN) return false
        return s.all { ch -> ch.code >= 0x20 && ch.code != 0x7F }
    }

    fun sanitizeVmName(s: String, maxChars: Int = MAX_VM_NAME_LEN): String {
        if (s.isEmpty() || maxChars <= 0) return ""
        val sb = StringBuilder(minOf(s.length, maxChars))
        for (ch in s) {
            if (sb.length >= maxChars) break
            if (ch.code >= 0x20 && ch.code != 0x7F) {
                sb.append(ch)
            }
        }
        return sb.toString().trim()
    }

    fun sanitizeSubtitle(s: String, maxChars: Int): String {
        if (s.isEmpty() || maxChars <= 0) return ""
        val sb = StringBuilder(minOf(s.length, maxChars))
        for (ch in s) {
            if (sb.length >= maxChars) break
            when {
                ch == '\r' || ch == '\n' || ch == '\t' -> sb.append(' ')
                ch.code >= 0x20 && ch.code != 0x7F -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    fun isValidSdkToken(token: String): Boolean = SDK_TOKEN_RE.matches(token.trim())

    fun validateSdkToken(token: String) {
        if (!isValidSdkToken(token)) {
            throw IllegalArgumentException("Invalid SDK token format")
        }
    }

    fun sdkTokenFingerprint(token: String): String {
        val cleaned = token.trim()
        if (cleaned.isEmpty()) return ""
        return sha256Hex(cleaned).take(8)
    }

    fun sha256Hex(text: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it.toInt() and 0xFF) }
}
