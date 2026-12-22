// Bluetooth adapter name backup and restoration guard (docs/muse-direct/design.md §5.3, R24, AC24).
package io.github.ysogabe.miharashi.panel.muse

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context

interface BtNameStorage {
    fun getBackup(): String?
    fun saveBackupSync(name: String): Boolean
    fun clearBackupSync(): Boolean
}

interface BtNamePort {
    fun isEnabled(): Boolean
    fun readName(): String?
    fun writeName(name: String): Boolean
}

class SharedPrefsBtNameStorage(context: Context) : BtNameStorage {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    override fun getBackup(): String? =
        try {
            prefs.getString(KEY_BACKUP, null)?.takeIf { it.isNotEmpty() }
        } catch (_: ClassCastException) {
            null
        }

    override fun saveBackupSync(name: String): Boolean =
        prefs.edit().putString(KEY_BACKUP, name).commit()

    override fun clearBackupSync(): Boolean =
        prefs.edit().remove(KEY_BACKUP).commit()

    companion object {
        const val PREFS_NAME = "panel"
        const val KEY_BACKUP = "muse_bt_name_backup"
    }
}

@SuppressLint("MissingPermission")
class AndroidBtNamePort(private val context: Context) : BtNamePort {
    private fun adapter() = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter

    override fun isEnabled(): Boolean = try {
        adapter()?.isEnabled == true
    } catch (_: SecurityException) {
        false
    }

    override fun readName(): String? = try {
        adapter()?.name
    } catch (_: SecurityException) {
        null
    }

    override fun writeName(name: String): Boolean {
        return try {
            val bt = adapter() ?: return false
            if (!bt.isEnabled) return false
            bt.setName(name)
        } catch (_: SecurityException) {
            false
        } catch (_: Exception) {
            false
        }
    }
}

class BtNameGuard(
    private val storage: BtNameStorage,
    private val port: BtNamePort,
    private val defaultFallbackName: String = DEFAULT_FALLBACK_NAME,
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
) {
    /**
     * 名前を変える前に現在の名前を同期保存し、成功したときだけ書き換える。
     * すでに退避値があれば(前回の復元未完了)上書きしない。ただし退避値や現在値が
     * 一時広告名(MuseGadgetXXXXXX)なら既定名に置き換える。
     */
    @Synchronized
    fun prepareAndRename(targetName: String): Boolean {
        if (!port.isEnabled()) return false
        val existing = storage.getBackup()
        if (existing == null || isTempGadgetName(existing)) {
            val current = port.readName()?.takeIf { it.isNotBlank() }
            val safeBackup = if (current == null || isTempGadgetName(current)) defaultFallbackName else current
            if (!storage.saveBackupSync(safeBackup)) return false
        }
        return port.writeName(targetName)
    }

    /**
     * 受付中でなければ退避値を戻す。BluetoothAdapter.setName() は非同期反映のため、
     * 短い間隔で読み直して一致したときだけ退避キーを消す。
     * 戻せなかった場合は退避キーを残し、次回起動・前面復帰で再試行できるようにする。
     */
    @Synchronized
    fun restoreIfNeeded(isPairingActive: Boolean = false): Boolean {
        if (isPairingActive) return false
        val rawBackup = storage.getBackup() ?: return true
        val backup = if (isTempGadgetName(rawBackup)) defaultFallbackName else rawBackup
        if (!port.isEnabled()) return false
        port.writeName(backup)
        for (attempt in 0 until RESTORE_VERIFY_ATTEMPTS) {
            if (port.readName() == backup) {
                return storage.clearBackupSync()
            }
            if (attempt < RESTORE_VERIFY_ATTEMPTS - 1) {
                try {
                    sleepMs(RESTORE_VERIFY_STEP_MS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return false
                }
            }
        }
        return false
    }

    private fun isTempGadgetName(name: String?): Boolean =
        name != null && TEMP_GADGET_NAME_RE.matches(name)

    companion object {
        const val DEFAULT_FALLBACK_NAME = "Echo Show 5"
        const val RESTORE_VERIFY_ATTEMPTS = 8
        const val RESTORE_VERIFY_STEP_MS = 20L
        private val TEMP_GADGET_NAME_RE = Regex("^MuseGadget[0-9A-Fa-f]{6}$")
    }
}
