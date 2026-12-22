package io.github.ysogabe.miharashi.panel.muse

import okhttp3.OkHttpClient
import org.json.JSONObject
import java.util.concurrent.TimeUnit

internal object MuseTestHooks {
    fun apiClient(httpClient: OkHttpClient = defaultTestHttpClient(), enforceAllowlist: Boolean = false): MuseApiClient =
        MuseApiClient(httpClient, enforceAllowlist = enforceAllowlist)

    fun linkSession(
        wsUrl: String,
        vmId: String = "vm-test-1",
        vmAuthToken: String = "tok-vm-test",
        device: DeviceDescription = DeviceDescription("gadget-000001", "Test Panel", "0.2.0"),
        registerDevice: Boolean = false,
        appId: String? = null,
        ownerGuard: () -> Boolean = { true },
        onRegistered: (String?) -> Unit = {},
        httpClient: OkHttpClient = defaultTestHttpClient(),
    ): LinkSession = LinkSession.createForTest(
        noiseHost = ServerHosts.DEFAULT_NOISE_HOST,
        vmId = vmId,
        vmAuthToken = vmAuthToken,
        device = device,
        registerDevice = registerDevice,
        appId = appId,
        ownerGuard = ownerGuard,
        onRegistered = onRegistered,
        httpClient = httpClient,
        wsUrlOverride = wsUrl,
    )

    fun defaultTestHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    fun encodeControlFrame(obj: JSONObject): ByteArray = ControlFraming.encodeMessage(obj)
}
