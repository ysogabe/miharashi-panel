// Token refresh supervisor for Muse Direct (docs/muse-direct/design.md §5.4, §14).
package io.github.ysogabe.miharashi.panel.muse

import io.github.ysogabe.miharashi.panel.VoiceRoute
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

sealed class RefreshOutcome {
    class Fresh(val pairing: SavedPairing) : RefreshOutcome() {
        override fun toString(): String = "Fresh(redacted)"
    }
    data object NotConnected : RefreshOutcome()
    data object RouteNotMuse : RefreshOutcome()
    data object NetworkError : RefreshOutcome()
    data object Invalidated : RefreshOutcome()
    data object Discarded : RefreshOutcome()
}

class MuseTokenKeeper(
    private val store: MuseStore,
    private val api: MuseApiClient = MuseApi.client,
    private val routeProvider: () -> VoiceRoute,
    private val networkAvailable: () -> Boolean,
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000L },
    private val onStateChanged: () -> Unit = {},
    private val pollIntervalMs: Long = POLL_INTERVAL_MS,
) {
    private val lifecycleLock = Any()
    private var workerThread: Thread? = null
    private val executor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "muse-token-keeper").apply {
            isDaemon = true
            workerThread = this
        }
    }

    @Volatile
    private var active = false
    private var periodicFuture: ScheduledFuture<*>? = null

    @Volatile
    private var pendingPostConfirmPairingId: String? = null

    private val stateListeners = CopyOnWriteArrayList<() -> Unit>()

    fun addStateListener(listener: () -> Unit) {
        stateListeners.addIfAbsent(listener)
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    private fun notifyStateChanged() {
        try {
            onStateChanged()
        } catch (_: Exception) {
        }
        for (l in stateListeners) {
            try {
                l()
            } catch (_: Exception) {
            }
        }
    }

    fun start() {
        synchronized(lifecycleLock) {
            if (active || executor.isShutdown) return
            active = true
            store.cleanupStaleJournal()
            periodicFuture = executor.scheduleAtFixedRate(
                {
                    if (active) {
                        try {
                            checkOnceInternal(force = false, expectedPairingId = null, expectedRefreshSha = null)
                        } catch (_: Exception) {
                        }
                    }
                },
                0L,
                pollIntervalMs,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    fun stop() {
        synchronized(lifecycleLock) {
            active = false
            periodicFuture?.cancel(false)
            periodicFuture = null
        }
    }

    fun shutdown() {
        stop()
        executor.shutdownNow()
    }

    fun requestPostConfirmRefresh(pairingId: String) {
        pendingPostConfirmPairingId = pairingId
        if (executor.isShutdown) return
        executor.execute {
            try {
                checkOnceInternal(force = true, expectedPairingId = pairingId, expectedRefreshSha = null)
            } catch (_: Exception) {
            }
        }
    }

    fun needsRefresh(pairing: SavedPairing, nowSec: Long = nowEpochSec()): Boolean =
        !pairing.postConfirmRefreshed ||
            pairing.accessTokenSavedAt > nowSec ||
            nowSec - pairing.accessTokenSavedAt >= REFRESH_INTERVAL_SEC ||
            pendingPostConfirmPairingId == pairing.pairingId

    fun checkOnce(): RefreshOutcome = runSerial {
        checkOnceInternal(force = false, expectedPairingId = null, expectedRefreshSha = null)
    }

    fun ensureFreshBeforeCall(): RefreshOutcome = runSerial {
        checkOnceInternal(force = false, expectedPairingId = null, expectedRefreshSha = null)
    }

    fun forceRefreshAfter401(
        expectedPairingId: String,
        failedRefreshTokenSha256: String? = null,
    ): RefreshOutcome = runSerial {
        checkOnceInternal(
            force = true,
            expectedPairingId = expectedPairingId,
            expectedRefreshSha = failedRefreshTokenSha256,
        )
    }

    private fun runSerial(block: () -> RefreshOutcome): RefreshOutcome {
        if (Thread.currentThread() === workerThread) {
            return block()
        }
        return executor.submit<RefreshOutcome> { block() }.get()
    }

    private fun checkOnceInternal(
        force: Boolean,
        expectedPairingId: String?,
        expectedRefreshSha: String?,
    ): RefreshOutcome {
        if (routeProvider() != VoiceRoute.MUSE) {
            return RefreshOutcome.RouteNotMuse
        }
        val pairing = store.loadPairing() ?: run {
            pendingPostConfirmPairingId = null
            return RefreshOutcome.NotConnected
        }
        if (expectedPairingId != null && pairing.pairingId != expectedPairingId) {
            return RefreshOutcome.Discarded
        }
        if (pairing.invalidated) {
            if (pendingPostConfirmPairingId == pairing.pairingId) pendingPostConfirmPairingId = null
            return RefreshOutcome.Invalidated
        }
        val currentSha = MuseValidation.sha256Hex(pairing.refreshToken)
        if (expectedRefreshSha != null && currentSha != expectedRefreshSha) {
            // Token already rotated while waiting in the serial queue.
            return RefreshOutcome.Fresh(pairing)
        }
        val now = nowEpochSec()
        if (!force && !needsRefresh(pairing, now)) {
            return RefreshOutcome.Fresh(pairing)
        }
        if (!networkAvailable()) {
            return RefreshOutcome.NetworkError
        }
        if (routeProvider() != VoiceRoute.MUSE) {
            return RefreshOutcome.RouteNotMuse
        }

        val pairingId = pairing.pairingId
        val apiRoot = ServerHosts.apiRoot(pairing.apiUrlV2)
        val sdkToken = store.loadSdkToken()
        store.beginRotation(pairingId, currentSha)

        // M0 verified: /device_token/refresh requires device_id = pairing.nodeId (gadget-XXXXXX), NOT hatch-link:<mac>.
        val ans = api.refreshDeviceToken(
            refreshToken = pairing.refreshToken,
            deviceId = pairing.nodeId,
            apiRoot = apiRoot,
            sdkToken = sdkToken,
        )
        return when {
            ans.status == 200 && ans.accessToken != null && ans.refreshToken != null -> {
                val updated = store.applyRotatedToken(
                    expectedPairingId = pairingId,
                    expectedRefreshSha256 = currentSha,
                    newAccess = ans.accessToken,
                    newRefresh = ans.refreshToken,
                    nowEpochSec = nowEpochSec(),
                )
                if (updated == null) {
                    RefreshOutcome.Discarded
                } else {
                    if (pendingPostConfirmPairingId == pairingId) pendingPostConfirmPairingId = null
                    notifyStateChanged()
                    RefreshOutcome.Fresh(updated)
                }
            }
            ans.status == 401 -> {
                val invalidated = store.markInvalidated(
                    expectedPairingId = pairingId,
                    expectedRefreshSha256 = currentSha,
                    nowEpochSec = nowEpochSec(),
                )
                if (invalidated == null) {
                    RefreshOutcome.Discarded
                } else {
                    if (pendingPostConfirmPairingId == pairingId) pendingPostConfirmPairingId = null
                    notifyStateChanged()
                    RefreshOutcome.Invalidated
                }
            }
            else -> RefreshOutcome.NetworkError
        }
    }

    override fun toString(): String = "MuseTokenKeeper(redacted)"

    companion object {
        const val REFRESH_INTERVAL_SEC = 3L * 60L * 60L
        const val POLL_INTERVAL_MS = 60_000L
    }
}
