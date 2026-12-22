// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45, MIT License), adapted from AndroidBleGattServer.kt.
// See THIRD_PARTY_NOTICES.md for license details and docs/muse-direct/design.md §3.6, §5.3, §14 for Panel-specific changes.
package io.github.ysogabe.miharashi.panel.muse

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattServer
import android.bluetooth.BluetoothGattServerCallback
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import java.net.InetSocketAddress
import java.net.Socket
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

sealed class PairingEndReason {
    data object Completed : PairingEndReason()
    data object Timeout : PairingEndReason()
    data object Cancelled : PairingEndReason()
    data object SecondDeviceAbort : PairingEndReason()
    data object SdkTokenLeakAbort : PairingEndReason()
    data class AdvertiseFailed(val errorCode: Int) : PairingEndReason()
    data object BluetoothDisabled : PairingEndReason()
}

/**
 * Pure JVM-testable session gate enforcing:
 * - ignore pre-advertising STATE_CONNECTED (M0 MR-17 finding on checkers)
 * - lock to first device that writes RX and never unlock during the session
 * - abort on any RX write from a second device
 * - abort on locked device disconnect after SDK token was sent and before completion
 * - serialize stop/abort against commit on MuseStore's monitor
 * - immediate stop on completion (no 1.5s delay)
 */
class BlePairingSessionGate(
    private val store: MuseStore,
    private val identity: GadgetIdentity,
    private val sdkToken: String,
    private val api: MuseApiClient,
    private val network: BleSetupNetwork,
    private val version: String = MuseApi.APP_VERSION,
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000L },
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onSendPackets: (address: String, packets: List<ByteArray>) -> Unit,
    private val onCancelConnection: (address: String) -> Unit,
    private val onStopHardware: () -> Unit,
    private val onCompletedHardware: () -> Unit = onStopHardware,
    private val onConnectedCountChanged: (Int) -> Unit = {},
    private val onEnded: (PairingEndReason) -> Unit,
    private val synchronousDispatch: Boolean = false,
) {
    private val stateLock = Any()
    private val connectedAddresses = LinkedHashSet<String>()
    private val notifyingByAddress = HashMap<String, Boolean>()
    private val mtuByAddress = HashMap<String, Int>()
    private val lastTxValueByAddress = HashMap<String, ByteArray>()
    private val syncAssembler = BleFraming.ChunkAssembler()

    @Volatile
    private var advActive = false

    @Volatile
    private var lockedAddress: String? = null

    @Volatile
    private var stopped = false

    @Volatile
    private var completed = false

    private val pairingSession = PairingSession(
        nodeId = identity.setupNodeId,
        deviceId = identity.deviceId,
        mac = identity.mac,
        firmwareVersion = version,
        sdkToken = sdkToken,
        clockMs = clockMs,
    )

    private val transport = object : BleSetupTransport {
        override fun mtu(): Int {
            val addr = lockedAddress ?: return BleFraming.DEFAULT_ATT_MTU
            return synchronized(stateLock) { mtuByAddress[addr] ?: (BleFraming.MAX_PACKET_BYTES + 3) }
        }

        override fun sendPackets(packets: List<ByteArray>) {
            val addr = lockedAddress ?: return
            if (packets.isNotEmpty()) {
                synchronized(stateLock) {
                    lastTxValueByAddress[addr] = packets.last()
                }
            }
            if (stopped) return
            onSendPackets(addr, packets)
        }

        override fun disconnect(delayMs: Long) {
            val addr = lockedAddress ?: return
            onCancelConnection(addr)
        }
    }

    internal val controller: BleSetupController = BleSetupController(
        pairing = pairingSession,
        identity = identity,
        version = version,
        transport = transport,
        network = network,
        onStatusLog = {},
        provision = { creds, commit -> verifyAndSaveProvision(creds, commit) },
        onComplete = { handleComplete() },
    )

    val isStoppedOrCompleted: Boolean
        get() = stopped || completed

    fun isNotifying(address: String): Boolean = synchronized(stateLock) {
        notifyingByAddress[address] == true
    }

    fun isLockedPeer(address: String): Boolean = synchronized(stateLock) {
        lockedAddress != null && lockedAddress == address
    }

    fun connectedCount(): Int = synchronized(stateLock) { connectedAddresses.size }

    fun onAdvertisingStarted() {
        advActive = true
    }

    fun onAdvertisingFailed(errorCode: Int) {
        stopOrAbort(PairingEndReason.AdvertiseFailed(errorCode))
    }

    fun onDeviceConnected(address: String) {
        val countToNotify: Int
        val shouldCancel: Boolean
        synchronized(stateLock) {
            if (stopped || completed) return
            // M0 実測(MR-17): 広告開始前に既存の Bluetooth 機器から STATE_CONNECTED が先に入るため数えない。
            if (!advActive) return
            connectedAddresses.add(address)
            countToNotify = connectedAddresses.size
            shouldCancel = lockedAddress != null && lockedAddress != address
        }
        onConnectedCountChanged(countToNotify)
        if (shouldCancel) {
            onCancelConnection(address)
        }
    }

    fun onMtuChanged(address: String, mtu: Int) {
        synchronized(stateLock) {
            if (stopped || completed) return
            mtuByAddress[address] = mtu
        }
    }

    fun onDescriptorWrite(address: String, isCccd: Boolean, notifying: Boolean) {
        if (!isCccd) return
        synchronized(stateLock) {
            if (stopped || completed) return
            val locked = lockedAddress
            if (locked != null && address != locked) return
            notifyingByAddress[address] = notifying
        }
    }

    fun onCharacteristicRead(address: String): ByteArray = synchronized(stateLock) {
        if (stopped) return ByteArray(0)
        val locked = lockedAddress ?: return ByteArray(0)
        if (address != locked) return ByteArray(0)
        lastTxValueByAddress[address] ?: ByteArray(0)
    }

    fun onCharacteristicWrite(address: String, isRx: Boolean, value: ByteArray) {
        if (!isRx) return
        val countToNotify: Int?
        val shouldAbortSecond: Boolean
        synchronized(stateLock) {
            if (stopped || completed) return
            val currentLocked = lockedAddress
            if (currentLocked == null) {
                lockedAddress = address
                val added = connectedAddresses.add(address)
                countToNotify = if (added) connectedAddresses.size else null
                shouldAbortSecond = false
            } else if (currentLocked != address) {
                countToNotify = null
                shouldAbortSecond = true
            } else {
                countToNotify = null
                shouldAbortSecond = false
            }
        }
        if (countToNotify != null) {
            onConnectedCountChanged(countToNotify)
        }
        if (shouldAbortSecond) {
            stopOrAbort(PairingEndReason.SecondDeviceAbort)
            return
        }
        if (synchronousDispatch) {
            val complete = synchronized(syncAssembler) { syncAssembler.feed(value) }
            if (complete != null && !stopped && !completed) {
                controller.handleMessage(complete, decrypted = false)
            }
        } else {
            controller.onWrite(value)
        }
    }

    fun onDeviceDisconnected(address: String) {
        val isLockedPeer: Boolean
        synchronized(stateLock) {
            notifyingByAddress[address] = false
            isLockedPeer = lockedAddress != null && address == lockedAddress
        }
        if (!isLockedPeer) return
        if (stopped || completed) return
        if (controller.sdkTokenSent && !controller.completed) {
            stopOrAbort(PairingEndReason.SdkTokenLeakAbort)
        } else {
            controller.onDisconnect()
        }
    }

    private fun verifyAndSaveProvision(
        creds: BleProvisionCredentials,
        commit: ((() -> Boolean) -> Boolean),
    ) {
        val apiUrl = creds.apiUrl.takeIf { it.startsWith("https://") && ServerHosts.apiAllowed(it) } ?: ""
        val apiUrlV2 = creds.apiUrlV2.takeIf { it.startsWith("https://") && ServerHosts.apiAllowed(it) } ?: ""
        val apiRoot = ServerHosts.apiRoot(apiUrlV2)
        val (vms, _) = api.fetchVmsWithStatus(creds.accessToken, apiRoot)
        if (vms.isEmpty()) {
            throw ProvisionFailedException("auth_failed")
        }
        val selected = MuseApi.selectVm(vms, creds.preferredVmId)
        val vmName = selected?.vmName ?: ""
        val record = SavedPairing(
            accessToken = creds.accessToken,
            refreshToken = creds.refreshToken,
            tokenType = "device",
            apiUrl = apiUrl,
            apiUrlV2 = apiUrlV2,
            noiseHost = creds.noiseHost,
            accessTokenSavedAt = nowEpochSec(),
            nodeId = identity.setupNodeId,
            preferredVmId = creds.preferredVmId,
            vmName = vmName,
        )
        val ok = store.withLock {
            if (stopped || completed) {
                false
            } else {
                commit {
                    store.saveCompletedPairing(record, nowEpochSec = nowEpochSec(), markPostConfirmRefreshPending = true)
                    true
                }
            }
        }
        if (!ok) {
            throw ProvisionFailedException("error_storage")
        }
    }

    private fun handleComplete() {
        val fire = store.withLock {
            if (stopped || completed) {
                false
            } else {
                completed = true
                true
            }
        }
        if (!fire) return
        onCompletedHardware()
        onEnded(PairingEndReason.Completed)
    }

    fun stopOrAbort(reason: PairingEndReason) {
        var effectiveReason = reason
        val fire = store.withLock {
            if (stopped || completed) {
                false
            } else {
                if (controller.sdkTokenSent && !controller.completed && reason != PairingEndReason.Completed) {
                    effectiveReason = PairingEndReason.SdkTokenLeakAbort
                }
                stopped = true
                controller.close()
                true
            }
        }
        if (!fire) return
        onStopHardware()
        onEnded(effectiveReason)
    }
}

class FixedSsidNetwork(private val context: Context) : BleSetupNetwork {
    @Volatile
    private var onlineCached = false
    private val running = AtomicBoolean(false)
    private var probeThread: Thread? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return
        probeThread = Thread({
            onlineCached = checkTcpReachable()
            while (running.get()) {
                try {
                    Thread.sleep(10_000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (!running.get()) break
                onlineCached = checkTcpReachable()
            }
        }, "muse-setup-net-probe").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        running.set(false)
        probeThread?.interrupt()
    }

    override fun isOnlineNow(): Boolean {
        val ok = checkTcpReachable()
        onlineCached = ok
        return ok
    }

    override fun cachedOnline(): Boolean {
        if (onlineCached) return true
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val net = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(net) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    // O-21 / §5.3: Always return null so BleSetupController emits fixed "Use current connection".
    override fun currentSsid(): String? = null

    private fun checkTcpReachable(): Boolean = try {
        Socket().use { sock ->
            sock.connect(InetSocketAddress("api.muse.ai", 443), 4000)
            true
        }
    } catch (_: Exception) {
        false
    }
}

@SuppressLint("MissingPermission")
class BleGattPairingServer(
    private val context: Context,
    private val store: MuseStore,
    private val btNameGuard: BtNameGuard,
    private val api: MuseApiClient = MuseApi.client,
    private val nowEpochSec: () -> Long = { System.currentTimeMillis() / 1000L },
    private val onUiStateChanged: (PairingUiState) -> Unit,
    private val onEnded: (PairingEndReason) -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val adapter: BluetoothAdapter? = btManager?.adapter
    private val setupNet = FixedSsidNetwork(context)
    private val advStopped = AtomicBoolean(false)
    private val gattClosed = AtomicBoolean(false)
    private val hardwareStopped = AtomicBoolean(false)
    private val closeGattRunnable = Runnable { closeGattServerNow() }

    private var advertiser: BluetoothLeAdvertiser? = null
    private var gattServer: BluetoothGattServer? = null
    private var txCharacteristic: BluetoothGattCharacteristic? = null
    private var gate: BlePairingSessionGate? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var bleName: String = ""
    private var remainingSec: Int = PAIRING_TIMEOUT_SECONDS
    private var connectedCount: Int = 0
    private val devicesByAddress = java.util.concurrent.ConcurrentHashMap<String, BluetoothDevice>()

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (hardwareStopped.get()) return
            remainingSec -= 1
            if (remainingSec <= 0) {
                gate?.stopOrAbort(PairingEndReason.Timeout)
                return
            }
            pushUiState()
            mainHandler.postDelayed(this, 1000L)
        }
    }

    private fun pushUiState() {
        if (hardwareStopped.get()) return
        onUiStateChanged(PairingUiState.Advertising(bleName, remainingSec, connectedCount))
    }

    fun start(identity: GadgetIdentity, sdkToken: String): Boolean {
        val bt = adapter ?: return false
        if (!bt.isEnabled) return false
        val adv = bt.bluetoothLeAdvertiser ?: return false
        if (!btNameGuard.prepareAndRename(identity.bleName)) return false

        advertiser = adv
        bleName = identity.bleName
        remainingSec = PAIRING_TIMEOUT_SECONDS
        connectedCount = 0
        setupNet.start()

        val sessionGate = BlePairingSessionGate(
            store = store,
            identity = identity,
            sdkToken = sdkToken,
            api = api,
            network = setupNet,
            nowEpochSec = nowEpochSec,
            onSendPackets = { addr, packets -> sendPackets(addr, packets) },
            onCancelConnection = { addr -> cancelConnection(addr) },
            onStopHardware = { stopHardware() },
            onCompletedHardware = { stopHardwareAfterCompletion() },
            onConnectedCountChanged = { cnt ->
                connectedCount = cnt
                mainHandler.post { pushUiState() }
            },
            onEnded = { reason ->
                mainHandler.post {
                    onUiStateChanged(PairingUiState.Idle)
                    onEnded(reason)
                }
            },
        )
        gate = sessionGate

        val gattCallback = object : BluetoothGattServerCallback() {
            override fun onConnectionStateChange(device: BluetoothDevice, status: Int, newState: Int) {
                val addr = device.address
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    devicesByAddress[addr] = device
                    sessionGate.onDeviceConnected(addr)
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    val wasLocked = sessionGate.isLockedPeer(addr)
                    devicesByAddress.remove(addr)
                    sessionGate.onDeviceDisconnected(addr)
                    if (sessionGate.isStoppedOrCompleted && (wasLocked || devicesByAddress.isEmpty())) {
                        mainHandler.removeCallbacks(closeGattRunnable)
                        closeGattServerNow()
                    }
                }
            }

            override fun onMtuChanged(device: BluetoothDevice, mtu: Int) {
                sessionGate.onMtuChanged(device.address, mtu)
            }

            override fun onCharacteristicReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                characteristic: BluetoothGattCharacteristic,
            ) {
                val v = sessionGate.onCharacteristicRead(device.address)
                val slice = if (offset < v.size) v.copyOfRange(offset, v.size) else ByteArray(0)
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, slice)
            }

            override fun onCharacteristicWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                characteristic: BluetoothGattCharacteristic,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                devicesByAddress[device.address] = device
                val isRx = characteristic.uuid == UUID.fromString(BleSetupController.RX_UUID)
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
                if (isRx && value != null) {
                    sessionGate.onCharacteristicWrite(device.address, isRx = true, value = value)
                }
            }

            override fun onDescriptorReadRequest(
                device: BluetoothDevice,
                requestId: Int,
                offset: Int,
                descriptor: BluetoothGattDescriptor,
            ) {
                val bytes = if (sessionGate.isNotifying(device.address)) {
                    BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                } else {
                    BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
                }
                gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, bytes)
            }

            override fun onDescriptorWriteRequest(
                device: BluetoothDevice,
                requestId: Int,
                descriptor: BluetoothGattDescriptor,
                preparedWrite: Boolean,
                responseNeeded: Boolean,
                offset: Int,
                value: ByteArray?,
            ) {
                devicesByAddress[device.address] = device
                val isCccd = descriptor.uuid == UUID.fromString(BleSetupController.CCCD_UUID)
                val notifying = value != null && value.isNotEmpty() && value[0].toInt() != 0
                sessionGate.onDescriptorWrite(device.address, isCccd = isCccd, notifying = notifying)
                if (responseNeeded) {
                    gattServer?.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, 0, null)
                }
            }
        }

        val srv = btManager?.openGattServer(context, gattCallback) ?: run {
            stopHardware()
            return false
        }
        gattServer = srv

        val service = BluetoothGattService(
            UUID.fromString(BleSetupController.SERVICE_UUID),
            BluetoothGattService.SERVICE_TYPE_PRIMARY,
        )
        val rxChar = BluetoothGattCharacteristic(
            UUID.fromString(BleSetupController.RX_UUID),
            BluetoothGattCharacteristic.PROPERTY_WRITE or BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
            BluetoothGattCharacteristic.PERMISSION_WRITE,
        )
        val txChar = BluetoothGattCharacteristic(
            UUID.fromString(BleSetupController.TX_UUID),
            BluetoothGattCharacteristic.PROPERTY_READ or BluetoothGattCharacteristic.PROPERTY_NOTIFY,
            BluetoothGattCharacteristic.PERMISSION_READ,
        )
        txChar.addDescriptor(
            BluetoothGattDescriptor(
                UUID.fromString(BleSetupController.CCCD_UUID),
                BluetoothGattDescriptor.PERMISSION_READ or BluetoothGattDescriptor.PERMISSION_WRITE,
            )
        )
        service.addCharacteristic(rxChar)
        service.addCharacteristic(txChar)
        txCharacteristic = txChar
        srv.addService(service)

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setConnectable(true)
            .setTimeout(0)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .build()

        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(true)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(BleSetupController.PAIRED_FLAG_COMPANY_ID, byteArrayOf(0x00))
            .build()

        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid.fromString(BleSetupController.SERVICE_UUID))
            .build()

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                sessionGate.onAdvertisingStarted()
                mainHandler.post { pushUiState() }
            }

            override fun onStartFailure(errorCode: Int) {
                sessionGate.onAdvertisingFailed(errorCode)
            }
        }
        advertiseCallback = cb
        adv.startAdvertising(settings, advData, scanResp, cb)
        mainHandler.post { pushUiState() }
        mainHandler.postDelayed(tickRunnable, 1000L)
        return true
    }

    fun stop(reason: PairingEndReason = PairingEndReason.Cancelled) {
        val g = gate
        if (g != null) {
            g.stopOrAbort(reason)
        } else {
            stopHardware()
        }
    }

    private fun sendPackets(address: String, packets: List<ByteArray>) {
        val srv = gattServer ?: return
        val dev = devicesByAddress[address] ?: return
        val ch = txCharacteristic ?: return
        for ((idx, pkt) in packets.withIndex()) {
            if (hardwareStopped.get()) return
            if (idx > 0) {
                try {
                    Thread.sleep(BleFraming.CHUNK_STAGGER_MS)
                } catch (_: InterruptedException) {
                    return
                }
            }
            if (gate?.isNotifying(address) == true) {
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        srv.notifyCharacteristicChanged(dev, ch, false, pkt)
                    } else {
                        @Suppress("DEPRECATION")
                        ch.value = pkt
                        @Suppress("DEPRECATION")
                        srv.notifyCharacteristicChanged(dev, ch, false)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun cancelConnection(address: String) {
        val dev = devicesByAddress[address] ?: return
        try {
            gattServer?.cancelConnection(dev)
        } catch (_: Exception) {
        }
    }

    private fun stopAdvertisingOnly() {
        if (!advStopped.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(tickRunnable)
        setupNet.stop()
        val cb = advertiseCallback
        if (cb != null) {
            try {
                advertiser?.stopAdvertising(cb)
            } catch (_: Exception) {
            }
        }
    }

    private fun restoreBluetoothName() {
        btNameGuard.restoreIfNeeded(isPairingActive = false)
    }

    private fun closeGattServerNow() {
        if (!gattClosed.compareAndSet(false, true)) return
        mainHandler.removeCallbacks(closeGattRunnable)
        try {
            gattServer?.clearServices()
            gattServer?.close()
        } catch (_: Exception) {
        }
        gattServer = null
        devicesByAddress.clear()
        restoreBluetoothName()
    }

    // §3.6: On completion, stop advertising and reject further writes immediately, then allow a short grace
    // window for the queued auth_ok notification to flush before closing GATT and restoring the BT name.
    private fun stopHardwareAfterCompletion() {
        hardwareStopped.set(true)
        stopAdvertisingOnly()
        mainHandler.postDelayed(closeGattRunnable, COMPLETE_CLOSE_DELAY_MS)
    }

    // M0 verified: cancelConnection() does not reliably fire STATE_DISCONNECTED within 1500ms.
    // On abort/cancel/timeout, stop advertising, close GATT server, and restore BT name immediately.
    private fun stopHardware() {
        hardwareStopped.set(true)
        stopAdvertisingOnly()
        closeGattServerNow()
        restoreBluetoothName()
    }

    companion object {
        const val PAIRING_TIMEOUT_SECONDS = 180
        const val COMPLETE_CLOSE_DELAY_MS = 1_500L
    }
}
