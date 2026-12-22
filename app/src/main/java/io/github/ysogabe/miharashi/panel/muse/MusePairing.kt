// Pairing controller abstraction for SettingsActivity (docs/muse-direct/design.md §5.3).
package io.github.ysogabe.miharashi.panel.muse

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import io.github.ysogabe.miharashi.panel.VoiceRoute

sealed class PairingUiState {
    data object Idle : PairingUiState()
    data class Advertising(
        val bleName: String,
        val remainingSec: Int,
        val connectedCount: Int,
    ) : PairingUiState()
}

sealed class PairingStartResult {
    data object Started : PairingStartResult()
    data object RouteNotMuse : PairingStartResult()
    data object MissingSdkToken : PairingStartResult()
    data object BluetoothPermissionRequired : PairingStartResult()
    data object BluetoothDisabled : PairingStartResult()
    data object Unavailable : PairingStartResult()
}

interface MusePairingController {
    val isActive: Boolean
    val currentState: PairingUiState
    fun start(): PairingStartResult
    fun stop(reason: PairingEndReason = PairingEndReason.Cancelled)
}

class AndroidMusePairingController(
    private val context: Context,
    private val store: MuseStore,
    private val btNameGuard: BtNameGuard,
    private val routeProvider: () -> VoiceRoute,
    private val onUiStateChanged: (PairingUiState) -> Unit,
    private val onEnded: (PairingEndReason) -> Unit,
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000L },
) : MusePairingController {
    @Volatile
    private var server: BleGattPairingServer? = null

    @Volatile
    override var currentState: PairingUiState = PairingUiState.Idle
        private set

    override val isActive: Boolean
        get() = server != null

    override fun start(): PairingStartResult {
        if (routeProvider() != VoiceRoute.MUSE) return PairingStartResult.RouteNotMuse
        val sdkToken = store.loadSdkToken() ?: return PairingStartResult.MissingSdkToken
        if (!hasBluetoothPermissions()) return PairingStartResult.BluetoothPermissionRequired
        val bt = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
            ?: return PairingStartResult.Unavailable
        if (!bt.isEnabled) return PairingStartResult.BluetoothDisabled
        if (bt.bluetoothLeAdvertiser == null) return PairingStartResult.Unavailable

        stop(PairingEndReason.Cancelled)
        val identity = store.loadOrCreateIdentity()
        val srv = BleGattPairingServer(
            context = context,
            store = store,
            btNameGuard = btNameGuard,
            nowEpochSec = nowEpochSec,
            onUiStateChanged = { st ->
                currentState = st
                if (st is PairingUiState.Idle) server = null
                onUiStateChanged(st)
            },
            onEnded = { reason ->
                server = null
                currentState = PairingUiState.Idle
                onEnded(reason)
            },
        )
        server = srv
        return if (srv.start(identity, sdkToken)) {
            PairingStartResult.Started
        } else {
            server = null
            currentState = PairingUiState.Idle
            PairingStartResult.Unavailable
        }
    }

    override fun stop(reason: PairingEndReason) {
        val srv = server ?: return
        server = null
        currentState = PairingUiState.Idle
        srv.stop(reason)
    }

    private fun hasBluetoothPermissions(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return true
        val adv = context.checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
        val conn = context.checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
        return adv && conn
    }
}
