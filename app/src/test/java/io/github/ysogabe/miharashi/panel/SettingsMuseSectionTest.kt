package io.github.ysogabe.miharashi.panel

import android.content.Context
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.RadioButton
import android.widget.TextView
import io.github.ysogabe.miharashi.panel.muse.MuseCrypto
import io.github.ysogabe.miharashi.panel.muse.MusePairingController
import io.github.ysogabe.miharashi.panel.muse.MuseStore
import io.github.ysogabe.miharashi.panel.muse.MuseStoreState
import io.github.ysogabe.miharashi.panel.muse.MuseText
import io.github.ysogabe.miharashi.panel.muse.MuseTokenKeeper
import io.github.ysogabe.miharashi.panel.muse.MuseValidation
import io.github.ysogabe.miharashi.panel.muse.PairingEndReason
import io.github.ysogabe.miharashi.panel.muse.PairingStartResult
import io.github.ysogabe.miharashi.panel.muse.PairingUiState
import io.github.ysogabe.miharashi.panel.muse.SavedPairing
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config
import java.io.File
import java.nio.file.Files
import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class SettingsMuseSectionTest {

    private class FakeCrypto : MuseCrypto {
        private val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        private val rng = SecureRandom()
        var deleteCount = 0
        override fun encrypt(plaintext: ByteArray): ByteArray {
            val iv = ByteArray(12).also { rng.nextBytes(it) }
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            return byteArrayOf(0x01) + iv + c.doFinal(plaintext)
        }
        override fun decrypt(blob: ByteArray): ByteArray {
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, blob.copyOfRange(1, 13)))
            return c.doFinal(blob, 13, blob.size - 13)
        }
        override fun deleteKey() { deleteCount += 1 }
    }

    private class FakePairing(
        val onUi: (PairingUiState) -> Unit,
        val onEnd: (PairingEndReason) -> Unit,
    ) : MusePairingController {
        override var isActive = false
        override var currentState: PairingUiState = PairingUiState.Idle
        var stopCalls = 0
        override fun start(): PairingStartResult {
            isActive = true
            currentState = PairingUiState.Advertising("MuseGadgetAABBCC", 179, 1)
            onUi(currentState)
            return PairingStartResult.Started
        }
        override fun stop(reason: PairingEndReason) {
            if (!isActive) return
            stopCalls += 1
            isActive = false
            currentState = PairingUiState.Idle
            onEnd(reason)
        }
        fun pushUi(st: PairingUiState) {
            currentState = st
            onUi(st)
        }
    }

    private val ctx: Context get() = RuntimeEnvironment.getApplication()
    private val validSdk = "mgst_" + "A".repeat(42) + "0"
    private lateinit var dir: File
    private lateinit var store: MuseStore
    private lateinit var crypto: FakeCrypto
    private val nowSec = AtomicLong(10_000L)
    private var fakePairing: FakePairing? = null
    private val refreshCalls = AtomicInteger(0)

    @Before
    fun setUp() {
        dir = Files.createTempDirectory("settings-muse-test").toFile()
        crypto = FakeCrypto()
        store = MuseStore(dir, crypto)
        refreshCalls.set(0)
        ctx.getSharedPreferences("panel", Context.MODE_PRIVATE).edit().clear().commit()
        SettingsActivity.testMuseStoreFactory = { store }
        SettingsActivity.testNowEpochSec = { nowSec.get() }
        SettingsActivity.testMusePairingFactory = { _, _, onUi, onEnd ->
            FakePairing(onUi, onEnd).also { fakePairing = it }
        }
        SettingsActivity.testMuseTokenKeeperFactory = { s, r, _ ->
            MuseTokenKeeper(
                store = s,
                routeProvider = r,
                networkAvailable = { false },
                nowEpochSec = { nowSec.get() },
            )
        }
    }

    @After
    fun tearDown() {
        SettingsActivity.testMuseStoreFactory = null
        SettingsActivity.testMuseTokenKeeperFactory = null
        SettingsActivity.testMusePairingFactory = null
        SettingsActivity.testNowEpochSec = null
        dir.deleteRecursively()
    }

    private fun <T> field(a: SettingsActivity, name: String): T {
        @Suppress("UNCHECKED_CAST")
        return SettingsActivity::class.java.getDeclaredField(name).apply { isAccessible = true }.get(a) as T
    }

    private fun open(): ActivityController<SettingsActivity> =
        Robolectric.buildActivity(SettingsActivity::class.java).setup()

    private fun samplePairing(vmName: String = "LivingRoom") = SavedPairing(
        accessToken = "acc-1",
        refreshToken = "ref-1",
        tokenType = "device",
        apiUrl = "https://api.muse.ai",
        apiUrlV2 = "https://api.muse.ai",
        noiseHost = "hatch.metaaivm.com",
        accessTokenSavedAt = 10_000L,
        nodeId = "gadget-112233",
        vmName = vmName,
    )

    @Test
    fun ac21_allFiveStatesDisplayedCorrectly() {
        // 1. Unregistered
        var c = open()
        try {
            val st = field<TextView>(c.get(), "museStateText").text.toString()
            assertTrue(st.contains(MuseText.STATE_UNREGISTERED))
            assertFalse(field<Button>(c.get(), "musePairButton").isEnabled)
        } finally { c.pause().stop().destroy() }

        // 2. TokenRegistered + 3. Advertising (with guide + 2-device warning)
        store.saveSdkToken(validSdk)
        c = open()
        try {
            val st = field<TextView>(c.get(), "museStateText").text.toString()
            assertTrue(st.contains(MuseText.STATE_TOKEN_REGISTERED))
            assertTrue(st.contains(MuseValidation.sdkTokenFingerprint(validSdk)))
            val pairBtn = field<Button>(c.get(), "musePairButton")
            assertTrue(pairBtn.isEnabled)
            pairBtn.performClick()
            shadowOf(Looper.getMainLooper()).idle()
            val adv = field<TextView>(c.get(), "museStateText").text.toString()
            assertTrue(adv.contains("MuseGadgetAABBCC"))
            assertTrue(adv.contains("2:59"))
            assertTrue(adv.contains(MuseText.ADVERTISING_GUIDE))
            fakePairing!!.pushUi(PairingUiState.Advertising("MuseGadgetAABBCC", 120, 2))
            shadowOf(Looper.getMainLooper()).idle()
            assertTrue(field<TextView>(c.get(), "museStateText").text.toString().contains(MuseText.OTHER_DEVICE_CONNECTED))

            // onPause stops active pairing
            c.pause()
            assertEquals(1, fakePairing!!.stopCalls)
        } finally { c.stop().destroy() }

        // 4. Connected (non-UUID vm_name + device list note + completion notice on Completed callback)
        val connected = store.saveCompletedPairing(samplePairing(vmName = "MyHomeVM"), nowEpochSec = 10_000L)
        c = open()
        try {
            val st = field<TextView>(c.get(), "museStateText").text.toString()
            assertTrue(st.contains(MuseText.STATE_CONNECTED))
            assertTrue(st.contains("MyHomeVM"))
            assertTrue(st.contains(MuseText.DEVICE_LIST_NOTE))

            val onEndedMethod = SettingsActivity::class.java.getDeclaredMethod("onPairingEnded", PairingEndReason::class.java)
                .apply { isAccessible = true }
            onEndedMethod.invoke(c.get(), PairingEndReason.Completed)
            assertEquals(MuseText.PAIRING_COMPLETED_NOTICE, field<TextView>(c.get(), "museMessageText").text.toString())
        } finally { c.pause().stop().destroy() }

        // 5. Invalidated (within 24h at invalidation stays 24h warning; invalidated after 24h shows plain guide)
        store.markInvalidated(connected.pairingId, MuseValidation.sha256Hex("ref-1"), 11_000L)
        c = open()
        try {
            assertTrue(field<TextView>(c.get(), "museStateText").text.toString().contains(MuseText.GUIDE_INVALIDATED_24H))
        } finally { c.pause().stop().destroy() }

        val late = store.saveCompletedPairing(samplePairing(vmName = "LateVM"), nowEpochSec = 10_000L)
        store.markInvalidated(late.pairingId, MuseValidation.sha256Hex("ref-1"), 10_000L + 86_401L)
        nowSec.set(10_000L + 86_401L)
        c = open()
        try {
            val txt = field<TextView>(c.get(), "museStateText").text.toString()
            assertTrue(txt.contains(MuseText.GUIDE_INVALIDATED))
            assertFalse(txt.contains(MuseText.GUIDE_INVALIDATED_24H))
        } finally { c.pause().stop().destroy() }
    }

    @Test
    fun ac26_uuidVmNameHiddenAndTwoStepUnpair() {
        store.saveSdkToken(validSdk)
        val uuid = "123e4567-e89b-12d3-a456-426614174000"
        store.saveCompletedPairing(samplePairing(vmName = uuid), nowEpochSec = 10_000L)
        val c = open()
        try {
            val txt = field<TextView>(c.get(), "museStateText").text.toString()
            assertFalse("UUID vm_name must not be shown", txt.contains(uuid))
            assertTrue(txt.contains(MuseText.STATE_CONNECTED))
            assertTrue(txt.contains(MuseText.DEVICE_LIST_NOTE))

            // 2-step unpair
            field<Button>(c.get(), "museUnpairButton").performClick()
            assertEquals(View.VISIBLE, field<Button>(c.get(), "museUnpairConfirmButton").visibility)
            field<Button>(c.get(), "museUnpairConfirmButton").performClick()
            assertEquals(MuseStoreState.Unregistered, store.state(10_000L))
            assertEquals(1, crypto.deleteCount)
            assertNull(store.loadPairing())
        } finally { c.pause().stop().destroy() }
    }

    @Test
    fun ac29f_routeControlsEnableButtonsExclusively() {
        store.saveSdkToken(validSdk)
        val c = open()
        try {
            val pairBtn = field<Button>(c.get(), "musePairButton")
            val bridgeBtn = field<Button>(c.get(), "bridgeTestButton")

            // Default: MUSE
            assertTrue(pairBtn.isEnabled)
            assertFalse(bridgeBtn.isEnabled)

            // Switch to BRIDGE
            field<RadioButton>(c.get(), "routeBridge").isChecked = true
            assertFalse(pairBtn.isEnabled)
            assertTrue(bridgeBtn.isEnabled)

            // Switch to OFF
            field<RadioButton>(c.get(), "routeOff").isChecked = true
            assertFalse(pairBtn.isEnabled)
            assertFalse(bridgeBtn.isEnabled)
        } finally { c.pause().stop().destroy() }
    }
}
