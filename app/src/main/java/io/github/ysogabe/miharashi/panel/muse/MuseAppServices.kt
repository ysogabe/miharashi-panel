// Process-wide Muse Direct services shared across PanelActivity and SettingsActivity
// so MuseStore locking and MuseTokenKeeper serial refresh survive Activity transitions.
package io.github.ysogabe.miharashi.panel.muse

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import io.github.ysogabe.miharashi.panel.Settings
import java.io.File

internal object MuseAppServices {
    private val lock = Any()
    private var storeInstance: MuseStore? = null
    private var btNameGuardInstance: BtNameGuard? = null
    private var tokenKeeperInstance: MuseTokenKeeper? = null
    private val activeOwners = HashSet<Any>()

    fun store(context: Context): MuseStore = synchronized(lock) {
        val app = context.applicationContext
        storeInstance ?: MuseStore(File(app.filesDir, "muse")).also { storeInstance = it }
    }

    fun btNameGuard(context: Context): BtNameGuard = synchronized(lock) {
        val app = context.applicationContext
        btNameGuardInstance ?: BtNameGuard(SharedPrefsBtNameStorage(app), AndroidBtNamePort(app))
            .also { btNameGuardInstance = it }
    }

    fun tokenKeeper(context: Context): MuseTokenKeeper = synchronized(lock) {
        val app = context.applicationContext
        tokenKeeperInstance ?: run {
            val st = store(app)
            val cm = app.getSystemService(ConnectivityManager::class.java)
            val settings = Settings(app)
            MuseTokenKeeper(
                store = st,
                routeProvider = { settings.voiceRoute },
                networkAvailable = {
                    val net = cm?.activeNetwork
                    val caps = if (net != null) cm.getNetworkCapabilities(net) else null
                    caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true
                },
            ).also { tokenKeeperInstance = it }
        }
    }

    fun acquireKeeper(owner: Any, context: Context, isMuseRoute: Boolean) {
        val keeper = tokenKeeper(context)
        synchronized(lock) {
            activeOwners.add(owner)
            if (isMuseRoute) keeper.start() else keeper.stop()
        }
    }

    fun releaseKeeper(owner: Any) {
        val keeper = synchronized(lock) { tokenKeeperInstance } ?: return
        synchronized(lock) {
            activeOwners.remove(owner)
            if (activeOwners.isEmpty()) keeper.stop()
        }
    }
}
