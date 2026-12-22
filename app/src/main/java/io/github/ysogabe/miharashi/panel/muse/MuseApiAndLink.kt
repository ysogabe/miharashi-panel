// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45, MIT License).
// See THIRD_PARTY_NOTICES.md for license details and docs/muse-direct/design.md §3.6 for Panel-specific changes.
package io.github.ysogabe.miharashi.panel.muse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URI
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

class MuseVmEntry(
    val vmUrl: String,
    val vmAuthToken: String,
    val vmName: String,
    val vmId: String,
    val isDefault: Boolean,
) {
    override fun toString(): String = "MuseVmEntry(redacted)"
}

data class WakeVmAnswer(
    val status: Int?,
    val retryAfterSeconds: Double? = null,
)

class TokenRefreshAnswer(
    val accessToken: String?,
    val refreshToken: String?,
    val status: Int?,
) {
    override fun toString(): String =
        "TokenRefreshAnswer(status=$status, hasAccess=${accessToken != null}, hasRefresh=${refreshToken != null})"
}

class MuseApiClient internal constructor(
    private val httpClient: OkHttpClient,
    private val enforceAllowlist: Boolean,
) {
    private fun apiAllowed(apiRoot: String): Boolean {
        if (!enforceAllowlist) return true
        val normalized = apiRoot.trimEnd('/')
        return normalized.isNotEmpty() && ServerHosts.apiAllowed(normalized)
    }

    private fun executeWithinOrigin(initialRequest: Request): Response {
        var req = initialRequest
        var redirects = 0
        while (true) {
            val resp = httpClient.newCall(req).execute()
            val code = resp.code
            if (code !in intArrayOf(301, 302, 303, 307, 308)) {
                return resp
            }
            val location = resp.header("Location")
            if (location.isNullOrEmpty() || redirects >= MuseApi.MAX_REDIRECTS) {
                return resp
            }
            val resolved = req.url.resolve(location)?.toString() ?: return resp
            if (!MuseApi.sameOrigin(req.url.toString(), resolved)) {
                return resp
            }
            if (req.method != "GET" && code !in intArrayOf(307, 308)) {
                return resp
            }
            resp.close()
            req = req.newBuilder().url(resolved).build()
            redirects += 1
        }
    }

    private fun readBodyBounded(response: Response, maxBytes: Int = MAX_HTTP_BODY_BYTES): String? {
        val body = response.body ?: return ""
        val stream = body.byteStream()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val n = stream.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) {
                return null
            }
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    fun fetchVmsWithStatus(
        accessToken: String,
        apiRoot: String = ServerHosts.DEFAULT_API_BASE,
    ): Pair<List<MuseVmEntry>, Int?> {
        if (!apiAllowed(apiRoot) || !MuseValidation.isValidToken(accessToken)) {
            return emptyList<MuseVmEntry>() to null
        }
        val req = Request.Builder()
            .url(apiRoot.trimEnd('/') + MuseApi.FETCH_PATH)
            .get()
            .header("Authorization", "Bearer $accessToken")
            .header("X-API-Version", "1.0.0")
            .header("User-Agent", MuseApi.userAgent())
            .build()
        val resp = try {
            executeWithinOrigin(req)
        } catch (_: IOException) {
            return emptyList<MuseVmEntry>() to null
        }
        resp.use { r ->
            if (!r.isSuccessful) {
                return emptyList<MuseVmEntry>() to r.code
            }
            val text = try {
                readBodyBounded(r) ?: return emptyList<MuseVmEntry>() to null
            } catch (_: Exception) {
                return emptyList<MuseVmEntry>() to r.code
            }
            val data = try {
                MuseValidation.parseJsonObjectSafe(text)
            } catch (_: Exception) {
                return emptyList<MuseVmEntry>() to null
            }
            if (data.optString("error_title", "").isNotEmpty() || data.optString("backend_error_code", "").isNotEmpty()) {
                return emptyList<MuseVmEntry>() to r.code
            }
            val arr = data.optJSONArray("vm_list") ?: return emptyList<MuseVmEntry>() to r.code
            val list = mutableListOf<MuseVmEntry>()
            for (i in 0 until arr.length()) {
                val entry = arr.optJSONObject(i) ?: continue
                val url = entry.optString("vm_ws_url", "").ifEmpty { entry.optString("vm_url", "") }
                val token = entry.optString("vm_auth_token", "")
                val vmId = entry.optString("vm_id", "")
                if (!MuseValidation.isValidUrlToken(url) || !MuseValidation.isValidToken(token)) continue
                if (vmId.isNotEmpty() && !MuseValidation.isValidVmId(vmId)) continue
                val candidate = MuseVmEntry(
                    vmUrl = url,
                    vmAuthToken = token,
                    vmName = MuseValidation.sanitizeVmName(entry.optString("vm_name", "")),
                    vmId = vmId,
                    isDefault = entry.optBoolean("default", false),
                )
                val resolvedId = MuseApi.vmSessionId(candidate)
                if (resolvedId.isEmpty() || !MuseValidation.isValidVmId(resolvedId)) continue
                list.add(candidate)
            }
            return list to r.code
        }
    }

    fun wakeVm(
        accessToken: String,
        vmId: String,
        apiRoot: String = ServerHosts.DEFAULT_API_BASE,
    ): WakeVmAnswer {
        if (!apiAllowed(apiRoot) || !MuseValidation.isValidToken(accessToken) || !MuseValidation.isValidVmId(vmId)) {
            return WakeVmAnswer(null)
        }
        val body = JSONObject().put("vm_id", vmId).toString().toRequestBody(MuseApi.JSON_MEDIA)
        val req = Request.Builder()
            .url(apiRoot.trimEnd('/') + MuseApi.WAKE_PATH)
            .post(body)
            .header("Authorization", "Bearer $accessToken")
            .header("X-API-Version", "1.0.0")
            .header("User-Agent", MuseApi.userAgent())
            .build()
        val resp = try {
            executeWithinOrigin(req)
        } catch (_: IOException) {
            return WakeVmAnswer(null)
        }
        resp.use { r ->
            val retry = if (r.code == 429 || r.code == 503) {
                MuseApi.parseRetryAfterSeconds(r.header("Retry-After"), r.header("Date"))
            } else {
                null
            }
            return WakeVmAnswer(r.code, retry)
        }
    }

    fun refreshDeviceToken(
        refreshToken: String,
        deviceId: String,
        apiRoot: String = ServerHosts.DEFAULT_API_BASE,
        sdkToken: String? = null,
    ): TokenRefreshAnswer {
        if (!apiAllowed(apiRoot) || !MuseValidation.isValidToken(refreshToken) || !MuseValidation.isValidVmId(deviceId)) {
            return TokenRefreshAnswer(null, null, null)
        }
        val rawRefresh = refreshToken.substringAfterLast(':')
        if (!MuseValidation.isValidToken(rawRefresh)) {
            return TokenRefreshAnswer(null, null, null)
        }
        val json = JSONObject().put("device_id", deviceId).apply {
            if (!sdkToken.isNullOrBlank() && MuseValidation.isValidSdkToken(sdkToken)) {
                put("sdk_token", sdkToken)
            }
        }
        val req = Request.Builder()
            .url(apiRoot.trimEnd('/') + MuseApi.REFRESH_PATH)
            .post(json.toString().toRequestBody(MuseApi.JSON_MEDIA))
            .header("Authorization", "Bearer hatch_refresh:$rawRefresh")
            .header("User-Agent", MuseApi.userAgent())
            .build()

        val resp = try {
            httpClient.newCall(req).execute()
        } catch (_: IOException) {
            return TokenRefreshAnswer(null, null, null)
        }
        resp.use { r ->
            if (!r.isSuccessful) {
                return TokenRefreshAnswer(null, null, r.code)
            }
            val text = try {
                readBodyBounded(r) ?: return TokenRefreshAnswer(null, null, MuseApi.NO_ANSWER)
            } catch (_: Exception) {
                return TokenRefreshAnswer(null, null, MuseApi.NO_ANSWER)
            }
            val payload = try {
                val root = MuseValidation.parseJsonObjectSafe(text)
                root.optJSONObject("payload") ?: root
            } catch (_: Exception) {
                return TokenRefreshAnswer(null, null, MuseApi.NO_ANSWER)
            }
            val newAccess = payload.optString("access_token", "")
            val newRefresh = payload.optString("refresh_token", "")
            return if (MuseValidation.isValidToken(newAccess) && MuseValidation.isValidToken(newRefresh)) {
                TokenRefreshAnswer(newAccess, newRefresh, 200)
            } else {
                TokenRefreshAnswer(null, null, MuseApi.NO_ANSWER)
            }
        }
    }

    companion object {
        const val MAX_HTTP_BODY_BYTES = 1024 * 1024
    }
}

object MuseApi {
    const val APP_VERSION = "0.1.0"
    const val FETCH_PATH = "/fetch_vms"
    const val REFRESH_PATH = "/device_token/refresh"
    const val WAKE_PATH = "/vm/wake"
    const val MAX_REDIRECTS = 5
    const val NO_ANSWER = 0
    private const val RETRY_AFTER_MAX_S = 86400.0
    private val VM_LABEL_RE = Regex("^[A-Za-z0-9-]+$")
    internal val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    val httpClient: OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()

    private val defaultClient = MuseApiClient(httpClient, enforceAllowlist = true)

    internal val client: MuseApiClient
        get() = defaultClient

    fun userAgent(): String = "musegadget/$APP_VERSION (Amazon Echo Show 5; Android 11 armv7l)"

    fun vmSessionId(vm: MuseVmEntry): String {
        if (vm.vmId.isNotEmpty()) return vm.vmId
        val idx = vm.vmUrl.indexOf("://")
        if (idx < 0) return ""
        val hostPart = vm.vmUrl.substring(idx + 3)
        val dot = hostPart.indexOf('.')
        if (dot <= 0) return ""
        val label = hostPart.substring(0, dot)
        return if (VM_LABEL_RE.matches(label)) label else ""
    }

    fun selectVm(vms: List<MuseVmEntry>, preferredVmId: String? = null): MuseVmEntry? {
        if (!preferredVmId.isNullOrEmpty()) {
            for (vm in vms) {
                if (vmSessionId(vm) == preferredVmId) return vm
            }
        }
        return vms.firstOrNull { it.isDefault } ?: vms.firstOrNull()
    }

    fun sameOrigin(urlA: String, urlB: String): Boolean {
        return try {
            val a = URI(urlA)
            val b = URI(urlB)
            if (a.userInfo != null || b.userInfo != null) return false
            val schemeA = a.scheme?.lowercase() ?: return false
            val schemeB = b.scheme?.lowercase() ?: return false
            val hostA = a.host?.lowercase() ?: return false
            val hostB = b.host?.lowercase() ?: return false
            val portA = if (a.port != -1) a.port else defaultPort(schemeA)
            val portB = if (b.port != -1) b.port else defaultPort(schemeB)
            schemeA == schemeB && hostA == hostB && portA == portB && portA != -1
        } catch (_: Exception) {
            false
        }
    }

    private fun defaultPort(scheme: String): Int = when (scheme) {
        "http", "ws" -> 80
        "https", "wss" -> 443
        else -> -1
    }

    fun fetchVmsWithStatus(
        accessToken: String,
        apiRoot: String = ServerHosts.DEFAULT_API_BASE,
    ): Pair<List<MuseVmEntry>, Int?> = defaultClient.fetchVmsWithStatus(accessToken, apiRoot)

    fun parseRetryAfterSeconds(
        value: String?,
        dateHeader: String? = null,
        nowEpochSec: Double = System.currentTimeMillis() / 1000.0,
    ): Double? {
        val trimmed = value?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (trimmed.all { it in '0'..'9' }) {
            val digits = trimmed.trimStart('0').ifEmpty { "0" }
            return if (digits.length > 6) RETRY_AFTER_MAX_S else minOf(digits.toDouble(), RETRY_AFTER_MAX_S)
        }
        val targetSec = parseHttpDateSeconds(trimmed) ?: return null
        val baseSec = dateHeader?.let { parseHttpDateSeconds(it) }
            ?: nowEpochSec.takeIf { it >= 1704067200.0 }
            ?: return null
        return minOf(maxOf(targetSec - baseSec, 0.0), RETRY_AFTER_MAX_S)
    }

    private fun parseHttpDateSeconds(text: String): Double? = try {
        ZonedDateTime.parse(text, DateTimeFormatter.RFC_1123_DATE_TIME).toEpochSecond().toDouble()
    } catch (_: Exception) {
        null
    }

    fun wakeVm(
        accessToken: String,
        vmId: String,
        apiRoot: String = ServerHosts.DEFAULT_API_BASE,
    ): WakeVmAnswer = defaultClient.wakeVm(accessToken, vmId, apiRoot)

    fun mayHaveRotated(status: Int?): Boolean {
        if (status == null || status in 300..499 || status == 503) return false
        return status == NO_ANSWER || status >= 500
    }

    fun refreshDeviceToken(
        refreshToken: String,
        deviceId: String,
        apiRoot: String = ServerHosts.DEFAULT_API_BASE,
        sdkToken: String? = null,
    ): TokenRefreshAnswer = defaultClient.refreshDeviceToken(refreshToken, deviceId, apiRoot, sdkToken)
}

enum class LinkOutcome {
    CLOSED,
    AUTH_REJECTED,
    FORBIDDEN,
    UNREACHABLE,
    UNPAIRED,
    STOPPED,
}

class DeviceDescription(
    val nodeId: String,
    val displayName: String,
    val version: String,
    val modelId: String = "echo-show-5-checkers",
    val modelName: String = "Amazon Echo Show 5",
    val guide: String = "",
    val commands: Map<String, JSONObject> = emptyMap(),
) {
    fun registerMessage(requestId: String): JSONObject {
        // §3.4 / §3.6: Never register device.guide or any device commands in Panel v1.
        val cmds = JSONObject()
        val params = JSONObject()
            .put("node_id", nodeId)
            .put("display_name", displayName)
            .put("platform", "linux")
            .put("version", version)
            .put("device_family", "gadget")
            .put("model_id", modelId)
            .put("metadata", JSONObject().put("model_name", modelName))
            .put("is_wakeup_supported", false)
            .put("commands_v2", cmds)
        return JSONObject()
            .put("type", "req")
            .put("id", requestId)
            .put("method", "link.register")
            .put("params", params)
    }

    override fun toString(): String = "DeviceDescription(redacted)"
}

object ControlFraming {
    const val MAX_INBOUND_MESSAGE = 4 * 1024 * 1024

    fun encodeMessage(obj: JSONObject): ByteArray {
        val raw = obj.toString().toByteArray(Charsets.UTF_8)
        val out = ByteBuffer.allocate(4 + raw.size).order(ByteOrder.LITTLE_ENDIAN)
        out.putInt(raw.size)
        out.put(raw)
        return out.array()
    }

    class Decoder {
        private val buf = ByteArrayOutputStream()

        fun feed(chunk: ByteArray): List<JSONObject> {
            buf.write(chunk)
            val all = buf.toByteArray()
            var offset = 0
            val result = mutableListOf<JSONObject>()
            while (all.size - offset >= 4) {
                val len = ByteBuffer.wrap(all, offset, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (len < 0 || len > MAX_INBOUND_MESSAGE) {
                    buf.reset()
                    throw IllegalArgumentException("Control message too large: $len")
                }
                if (all.size - offset < 4 + len) break
                offset += 4
                if (len > 0) {
                    val slice = String(all, offset, len, Charsets.UTF_8)
                    offset += len
                    try {
                        result.add(MuseValidation.parseJsonObjectSafe(slice))
                    } catch (_: Exception) {
                    }
                }
            }
            buf.reset()
            if (offset < all.size) {
                buf.write(all, offset, all.size - offset)
            }
            return result
        }
    }
}

class DuplexNoiseStream(
    private val session: LinkSession,
    val streamId: Long,
    private val service: NoiseServiceType = NoiseServiceType.DAEMON,
) {
    private val chunks = Channel<ByteArray>(capacity = 256)
    private val closed = AtomicBoolean(false)
    private val inputClosed = AtomicBoolean(false)
    private val responseReady = CompletableDeferred<Int>()
    @Volatile
    var responseStatus: Int = 0
        private set

    internal fun onFrame(value: ServiceFrameValue) {
        when (value) {
            is ServiceFrameValue.Response -> {
                responseStatus = value.status
                if (value.status !in 200..299) {
                    val err = IOException("Stream HTTP ${value.status}")
                    responseReady.completeExceptionally(err)
                    chunks.close(err)
                    return
                }
                responseReady.complete(value.status)
                if (value.body.isNotEmpty()) {
                    chunks.trySend(value.body)
                }
                if (value.endBody) {
                    chunks.close()
                }
            }
            is ServiceFrameValue.BodyChunk -> {
                if (!responseReady.isCompleted) responseReady.complete(200)
                if (value.data.isNotEmpty()) {
                    chunks.trySend(value.data)
                }
                if (value.endBody) {
                    chunks.close()
                }
            }
            is ServiceFrameValue.Reset -> {
                val err = IOException("Stream reset")
                if (!responseReady.isCompleted) responseReady.completeExceptionally(err)
                chunks.close(err)
            }
            else -> Unit
        }
    }

    suspend fun waitResponse(timeoutMs: Long = 20_000L): Int =
        withTimeout(timeoutMs) { responseReady.await() }

    suspend fun readChunk(): ByteArray? {
        val res = chunks.receiveCatching()
        if (res.isSuccess) return res.getOrNull()
        val cause = res.exceptionOrNull()
        if (cause != null) throw cause
        return null
    }

    suspend fun sendBody(
        data: ByteArray,
        endBody: Boolean = false,
        beforeEncryptCheck: (() -> Unit)? = null,
    ) {
        if (closed.get() || inputClosed.get()) throw IOException("Stream closed")
        session.sendStreamChunk(streamId, data, service, endBody, beforeEncryptCheck)
    }

    suspend fun halfClose() {
        if (inputClosed.compareAndSet(false, true) && !closed.get()) {
            session.sendStreamChunk(streamId, ByteArray(0), service, endBody = true, beforeEncryptCheck = null)
        }
    }

    suspend fun close() {
        if (closed.compareAndSet(false, true)) {
            chunks.close()
            try {
                session.sendStreamReset(streamId, service, "client closed stream")
            } catch (_: Exception) {
            }
            session.removeStream(streamId)
        }
    }
}

class LinkSession private constructor(
    private val noiseHost: String,
    private val vmId: String,
    private val vmAuthToken: String,
    private val device: DeviceDescription,
    private val registerDevice: Boolean,
    private val appId: String?,
    private val ownerGuard: () -> Boolean,
    private val onRegistered: (museName: String?) -> Unit,
    private val httpClient: OkHttpClient,
    private val wsUrlOverride: String?,
) {
    constructor(
        noiseHost: String,
        vmId: String,
        vmAuthToken: String,
        device: DeviceDescription,
        registerDevice: Boolean = false,
        appId: String? = null,
        ownerGuard: () -> Boolean = { true },
        onRegistered: (museName: String?) -> Unit = {},
    ) : this(
        noiseHost = noiseHost,
        vmId = vmId,
        vmAuthToken = vmAuthToken,
        device = device,
        registerDevice = registerDevice,
        appId = appId,
        ownerGuard = ownerGuard,
        onRegistered = onRegistered,
        httpClient = MuseApi.httpClient,
        wsUrlOverride = null,
    ) {
        if (noiseHost.isEmpty() || !ServerHosts.noiseAllowed(noiseHost) ||
            !MuseValidation.isValidToken(vmAuthToken) || !MuseValidation.isValidVmId(vmId)
        ) {
            throw IllegalArgumentException("Invalid link parameters")
        }
    }

    companion object {
        internal fun createForTest(
            noiseHost: String,
            vmId: String,
            vmAuthToken: String,
            device: DeviceDescription,
            registerDevice: Boolean = false,
            appId: String? = null,
            ownerGuard: () -> Boolean = { true },
            onRegistered: (museName: String?) -> Unit = {},
            httpClient: OkHttpClient,
            wsUrlOverride: String,
        ): LinkSession = LinkSession(
            noiseHost = noiseHost,
            vmId = vmId,
            vmAuthToken = vmAuthToken,
            device = device,
            registerDevice = registerDevice,
            appId = appId,
            ownerGuard = ownerGuard,
            onRegistered = onRegistered,
            httpClient = httpClient,
            wsUrlOverride = wsUrlOverride,
        )
    }

    private val sendMutex = Mutex()
    private val wsEvents = Channel<Any>(capacity = 256)
    private var ws: WebSocket? = null
    private lateinit var transport: NoiseTransport
    private val transportReady = CompletableDeferred<Unit>()
    private val streams = java.util.concurrent.ConcurrentHashMap<Long, DuplexNoiseStream>()
    private val bufferedRequests = java.util.concurrent.ConcurrentHashMap<Long, BufferedCall>()
    private var controlStreamId = 0L
    private var registerReqId = ""
    private val controlDecoder = ControlFraming.Decoder()
    private val sessionExceptionHandler = CoroutineExceptionHandler { _, _ -> }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + sessionExceptionHandler)

    @Volatile
    var museName: String? = null
        private set

    @Volatile
    private var transportActive: Boolean = false

    val isReadyAndOpen: Boolean
        get() = transportActive && transportReady.isCompleted && !transportReady.isCancelled && isOwned()

    private class BufferedCall {
        var status = 0
        val body = ByteArrayOutputStream()
        val done = CompletableDeferred<Pair<Int, ByteArray>>()
    }

    private class UnpairedSignal : Exception()

    private fun buildNoiseUrl(): String {
        if (wsUrlOverride != null) return wsUrlOverride
        val encodedVm = URLEncoder.encode(vmId, "UTF-8").replace("+", "%20")
        val base = "wss://$noiseHost/v1/noise?vm_id=$encodedVm"
        return if (appId != null) {
            "$base&app_id=${URLEncoder.encode(appId, "UTF-8")}"
        } else {
            base
        }
    }

    fun isOwned(): Boolean = ownerGuard()

    suspend fun waitTransportReady(timeoutMs: Long = 25_000L) {
        withTimeout(timeoutMs) {
            transportReady.await()
        }
    }

    suspend fun run(stopSignal: CompletableDeferred<Unit>): LinkOutcome {
        if (!isOwned()) return LinkOutcome.CLOSED
        val upgradeStatus = CompletableDeferred<Int>()
        val req = Request.Builder()
            .url(buildNoiseUrl())
            .header("Authorization", "Bearer $vmAuthToken")
            .header("User-Agent", MuseApi.userAgent())
            .build()

        val socket = httpClient.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                upgradeStatus.complete(101)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                wsEvents.trySend(bytes.toByteArray())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                wsEvents.close(IOException("Unexpected text WebSocket frame"))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, null)
                wsEvents.close()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                wsEvents.close()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val code = response?.code
                if (!upgradeStatus.isCompleted) {
                    if (code != null) upgradeStatus.complete(code) else upgradeStatus.completeExceptionally(IOException("WebSocket failed"))
                }
                wsEvents.close(IOException("WebSocket failed"))
            }
        })
        ws = socket

        try {
            val httpCode = try {
                withTimeout(20_000L) { upgradeStatus.await() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return LinkOutcome.CLOSED
            }
            if (httpCode == 401) return LinkOutcome.AUTH_REJECTED
            if (httpCode == 403) return LinkOutcome.FORBIDDEN
            if (httpCode in intArrayOf(502, 503, 504)) return LinkOutcome.UNREACHABLE
            if (httpCode != 101) return LinkOutcome.CLOSED

            val initiator = NoiseXX.Initiator()
            initiator.initialize()
            val msg1 = initiator.writeMessage1()
            if (!socket.send(msg1.toByteString())) return LinkOutcome.CLOSED

            val msg2Obj = withTimeout(20_000L) { wsEvents.receive() }
            val msg2 = msg2Obj as? ByteArray ?: return LinkOutcome.CLOSED
            initiator.readMessage2(msg2)
            if (!isOwned()) return LinkOutcome.CLOSED

            val msg3 = initiator.writeMessage3()
            if (!socket.send(msg3.toByteString())) return LinkOutcome.CLOSED
            val (sendC, recvC) = initiator.split()
            transport = NoiseTransport(sendC, recvC)

            if (registerDevice) {
                openControlStream()
            }
            transportActive = true
            transportReady.complete(Unit)

            val outcomeDeferred = CompletableDeferred<LinkOutcome>()
            val readerJob = scope.launch {
                try {
                    readLoop()
                    val out = if (stopSignal.isCompleted) LinkOutcome.STOPPED else LinkOutcome.CLOSED
                    outcomeDeferred.complete(out)
                } catch (_: CancellationException) {
                    val out = if (stopSignal.isCompleted) LinkOutcome.STOPPED else LinkOutcome.CLOSED
                    outcomeDeferred.complete(out)
                } catch (_: UnpairedSignal) {
                    outcomeDeferred.complete(LinkOutcome.UNPAIRED)
                } catch (_: Throwable) {
                    val out = if (stopSignal.isCompleted) LinkOutcome.STOPPED else LinkOutcome.CLOSED
                    outcomeDeferred.complete(out)
                }
            }
            val stopJob = scope.launch {
                stopSignal.await()
                readerJob.cancel()
                outcomeDeferred.complete(LinkOutcome.STOPPED)
            }
            val outcome = outcomeDeferred.await()
            stopJob.cancel()
            readerJob.cancel()
            return outcome
        } finally {
            transportActive = false
            if (!transportReady.isCompleted) {
                transportReady.completeExceptionally(IOException("Link closed before ready"))
            }
            socket.cancel()
            wsEvents.close()
            for ((_, s) in streams) {
                s.onFrame(ServiceFrameValue.Reset(NoiseResetCode.CANCELLED, "link closed"))
            }
            streams.clear()
            for ((_, c) in bufferedRequests) {
                c.done.completeExceptionally(IOException("Link closed"))
            }
            bufferedRequests.clear()
            scope.cancel()
        }
    }

    private suspend fun openControlStream() {
        val enc = sendEncryptedFrames {
            transport.startStreamRequest("POST", "/api/gadget/control", NoiseServiceType.GADGET)
        }
        controlStreamId = enc.streamId
        registerReqId = UUID.randomUUID().toString()
        val regMsg = device.registerMessage(registerReqId)
        val payload = ControlFraming.encodeMessage(regMsg)
        sendEncryptedList {
            transport.encryptBodyChunk(controlStreamId, payload, NoiseServiceType.GADGET, endBody = false)
        }
    }

    private suspend fun readLoop() {
        while (true) {
            val res = wsEvents.receiveCatching()
            if (res.isClosed) break
            val frameBytes = res.getOrNull() as? ByteArray ?: continue
            val frame = transport.decryptFrame(frameBytes) ?: continue
            val sid = frame.streamId
            val valObj = frame.value ?: continue

            if (registerDevice && sid == controlStreamId) {
                when (valObj) {
                    is ServiceFrameValue.Response -> {
                        if (valObj.status !in 200..299) throw IOException("Control stream HTTP ${valObj.status}")
                        if (valObj.body.isNotEmpty()) handleControlBytes(valObj.body)
                    }
                    is ServiceFrameValue.BodyChunk -> {
                        if (valObj.data.isNotEmpty()) handleControlBytes(valObj.data)
                        if (valObj.endBody) throw IOException("Control stream closed by VM")
                    }
                    is ServiceFrameValue.Reset -> throw IOException("Control stream reset")
                    else -> Unit
                }
                continue
            }

            val stream = streams[sid]
            if (stream != null) {
                stream.onFrame(valObj)
                continue
            }

            val bufReq = bufferedRequests[sid]
            if (bufReq != null) {
                when (valObj) {
                    is ServiceFrameValue.Response -> {
                        bufReq.status = valObj.status
                        if (valObj.body.isNotEmpty()) bufReq.body.write(valObj.body)
                        if (valObj.endBody) {
                            bufferedRequests.remove(sid)
                            bufReq.done.complete(bufReq.status to bufReq.body.toByteArray())
                        }
                    }
                    is ServiceFrameValue.BodyChunk -> {
                        if (valObj.data.isNotEmpty()) {
                            if (bufReq.body.size() + valObj.data.size > 1024 * 1024) {
                                bufferedRequests.remove(sid)
                                bufReq.done.completeExceptionally(IOException("Response exceeded 1 MiB"))
                            } else {
                                bufReq.body.write(valObj.data)
                            }
                        }
                        if (valObj.endBody) {
                            bufferedRequests.remove(sid)
                            bufReq.done.complete(bufReq.status to bufReq.body.toByteArray())
                        }
                    }
                    is ServiceFrameValue.Reset -> {
                        bufferedRequests.remove(sid)
                        bufReq.done.completeExceptionally(IOException("Request reset"))
                    }
                    else -> Unit
                }
            }
        }
    }

    private fun handleControlBytes(bytes: ByteArray) {
        val messages = controlDecoder.feed(bytes)
        for (msg in messages) {
            val method = msg.optString("method", "")
            val event = msg.optString("event", "")
            if (msg.optString("id", "") == registerReqId && method.isEmpty()) {
                val hasErr = msg.has("error") && !msg.isNull("error")
                val okField = if (msg.has("ok")) msg.optBoolean("ok", false) else true
                if (!hasErr && okField) {
                    onRegistered(museName)
                }
            } else if (event == "link.unpaired" || event == "node.unpaired" || method == "link.unpaired") {
                throw UnpairedSignal()
            } else if (method == "link.invoke") {
                val invokeId = msg.optString("id", "")
                scope.launch {
                    handleInvoke(invokeId)
                }
            }
        }
    }

    private suspend fun handleInvoke(invokeId: String) {
        // §3.4 / §3.6: Reject every command invocation, including device.guide.
        if (!isOwned() || invokeId.isEmpty()) return
        val reply = JSONObject()
            .put("method", "link.result")
            .put("id", invokeId)
            .put("ok", false)
            .put("error", "unsupported command")
        try {
            val encoded = ControlFraming.encodeMessage(reply)
            sendEncryptedList {
                transport.encryptBodyChunk(controlStreamId, encoded, NoiseServiceType.GADGET, endBody = false)
            }
        } catch (_: Exception) {
        }
    }

    suspend fun request(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        headers: List<NoiseHeader> = emptyList(),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
        timeoutMs: Long = 30_000L,
    ): Pair<Int, ByteArray> {
        val call = BufferedCall()
        var sid = 0L
        try {
            val enc = sendEncryptedFrames {
                val e = transport.encryptHttpRequest(method, path, body, service, headers)
                sid = e.streamId
                bufferedRequests[sid] = call
                e
            }
            sid = enc.streamId
            return withTimeout(timeoutMs) { call.done.await() }
        } finally {
            if (sid != 0L) bufferedRequests.remove(sid)
        }
    }

    suspend fun openStreamRequest(
        method: String,
        path: String,
        headers: List<NoiseHeader> = emptyList(),
        service: NoiseServiceType = NoiseServiceType.DAEMON,
    ): DuplexNoiseStream {
        var stream: DuplexNoiseStream? = null
        sendEncryptedFrames {
            val enc = transport.startStreamRequest(method, path, service, headers)
            val s = DuplexNoiseStream(this, enc.streamId, service)
            streams[enc.streamId] = s
            stream = s
            enc
        }
        return stream!!
    }

    internal suspend fun sendStreamChunk(
        streamId: Long,
        data: ByteArray,
        service: NoiseServiceType,
        endBody: Boolean,
        beforeEncryptCheck: (() -> Unit)?,
    ) {
        sendEncryptedList(beforeEncryptCheck) {
            transport.encryptBodyChunk(streamId, data, service, endBody)
        }
    }

    internal suspend fun sendStreamReset(streamId: Long, service: NoiseServiceType, reason: String) {
        sendEncryptedList {
            transport.encryptReset(streamId, service, reason)
        }
    }

    internal fun removeStream(streamId: Long) {
        streams.remove(streamId)
    }

    private suspend fun sendEncryptedFrames(
        build: () -> NoiseTransport.EncryptedFrames,
    ): NoiseTransport.EncryptedFrames = sendMutex.withLock {
        if (!isOwned()) throw IOException("Pairing no longer owned")
        val socket = ws ?: throw IOException("WebSocket not connected")
        val enc = build()
        for (f in enc.frames) {
            if (!socket.send(f.toByteString())) throw IOException("WebSocket send failed")
        }
        enc
    }

    private suspend fun sendEncryptedList(
        beforeEncryptCheck: (() -> Unit)? = null,
        build: () -> List<ByteArray>,
    ) = sendMutex.withLock {
        if (!isOwned()) throw IOException("Pairing no longer owned")
        beforeEncryptCheck?.invoke()
        val socket = ws ?: throw IOException("WebSocket not connected")
        val frames = build()
        for (f in frames) {
            if (!socket.send(f.toByteString())) throw IOException("WebSocket send failed")
        }
    }

    override fun toString(): String = "LinkSession(redacted)"
}
