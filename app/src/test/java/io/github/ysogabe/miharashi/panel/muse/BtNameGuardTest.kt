package io.github.ysogabe.miharashi.panel.muse

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BtNameGuardTest {

    private class FakeStorage : BtNameStorage {
        var value: String? = null
        var saveFail = false
        override fun getBackup(): String? = value
        override fun saveBackupSync(name: String): Boolean {
            if (saveFail) return false
            value = name
            return true
        }
        override fun clearBackupSync(): Boolean {
            value = null
            return true
        }
    }

    private class FakePort(
        var enabled: Boolean = true,
        var currentName: String? = "Echo Show 5",
        var writeResult: Boolean = true,
        var mismatchOnReadBack: Boolean = false,
    ) : BtNamePort {
        override fun isEnabled(): Boolean = enabled
        override fun readName(): String? = if (mismatchOnReadBack) "MuseGadgetXXXXXX" else currentName
        override fun writeName(name: String): Boolean {
            if (!enabled || !writeResult) return false
            currentName = name
            return true
        }
    }

    @Test
    fun ac24_allSixEndingPathsRestoreBackupAndClearKey() {
        repeat(6) {
            val storage = FakeStorage()
            val port = FakePort(currentName = "Original Name")
            val guard = BtNameGuard(storage, port)
            assertTrue(guard.prepareAndRename("MuseGadget112233"))
            assertEquals("Original Name", storage.value)
            assertEquals("MuseGadget112233", port.currentName)

            assertTrue(guard.restoreIfNeeded(isPairingActive = false))
            assertEquals("Original Name", port.currentName)
            assertNull(storage.value)
        }
    }

    @Test
    fun ac24_failuresKeepBackupAndNextRetryClearsIt() {
        val storage = FakeStorage()
        val port = FakePort(currentName = "Echo Show 5")
        val guard = BtNameGuard(storage, port)
        assertTrue(guard.prepareAndRename("MuseGadgetAABBCC"))

        // BT disabled keeps backup
        port.enabled = false
        assertFalse(guard.restoreIfNeeded(isPairingActive = false))
        assertEquals("Echo Show 5", storage.value)

        // Active pairing skips restore
        port.enabled = true
        assertFalse(guard.restoreIfNeeded(isPairingActive = true))
        assertEquals("Echo Show 5", storage.value)

        // Read-back mismatch keeps backup
        port.mismatchOnReadBack = true
        assertFalse(guard.restoreIfNeeded(isPairingActive = false))
        assertEquals("Echo Show 5", storage.value)

        // Existing backup is NOT overwritten by a second prepareAndRename
        port.mismatchOnReadBack = false
        assertTrue(guard.prepareAndRename("MuseGadgetDDEEFF"))
        assertEquals("Echo Show 5", storage.value)

        // Next launch retry succeeds and clears backup
        assertTrue(guard.restoreIfNeeded(isPairingActive = false))
        assertEquals("Echo Show 5", port.currentName)
        assertNull(storage.value)
    }

    @Test
    fun ac24_saveBackupFailurePreventsRename() {
        val storage = FakeStorage().apply { saveFail = true }
        val port = FakePort(currentName = "Echo Show 5")
        val guard = BtNameGuard(storage, port)
        assertFalse(guard.prepareAndRename("MuseGadget112233"))
        assertEquals("Echo Show 5", port.currentName)
    }

    @Test
    fun ac24_staleTempGadgetNameReplacedWithFallbackAndAsyncReadBackPolls() {
        // Stale MuseGadgetDF7092 on adapter and in backup is replaced with Echo Show 5
        val storage = FakeStorage().apply { value = "MuseGadgetDF7092" }
        val port = FakePort(currentName = "MuseGadgetDF7092")
        val guard = BtNameGuard(storage, port, sleepMs = {})
        assertTrue(guard.prepareAndRename("MuseGadget2267A5"))
        assertEquals(BtNameGuard.DEFAULT_FALLBACK_NAME, storage.value)
        assertEquals("MuseGadget2267A5", port.currentName)

        // restoreIfNeeded with stale temp backup restores Echo Show 5
        storage.value = "MuseGadgetDF7092"
        assertTrue(guard.restoreIfNeeded(isPairingActive = false))
        assertEquals(BtNameGuard.DEFAULT_FALLBACK_NAME, port.currentName)
        assertNull(storage.value)

        // Async setName() that becomes visible only on the 3rd readName() poll still clears backup
        val storage2 = FakeStorage().apply { value = "Echo Show 5" }
        var readCount = 0
        var written: String? = null
        val asyncPort = object : BtNamePort {
            override fun isEnabled(): Boolean = true
            override fun readName(): String? {
                readCount += 1
                return if (readCount >= 3) written else "MuseGadget2267A5"
            }
            override fun writeName(name: String): Boolean {
                written = name
                return true
            }
        }
        val guard2 = BtNameGuard(storage2, asyncPort, sleepMs = {})
        assertTrue(guard2.restoreIfNeeded(isPairingActive = false))
        assertEquals("Echo Show 5", written)
        assertEquals(3, readCount)
        assertNull(storage2.value)
    }
}
