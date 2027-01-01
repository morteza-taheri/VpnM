package vn.unlimit.vpngate.history

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.automode.AutoModeEngine
import vn.unlimit.vpngate.state.GlobalVpnTracker
import vn.unlimit.vpngate.utils.DataUtil

/**
 * Clears connection history and Auto Mode's learned ranking state.
 *
 * The server catalogue, favourites, pinned server, excluded apps, emergency
 * sources, and user preferences are intentionally preserved.
 */
object ServerHistoryReset {

    suspend fun resetAll(context: Context): Boolean = withContext(Dispatchers.IO) {
        val app = (context.applicationContext as? App) ?: App.instance
            ?: return@withContext false
        val dao = app.serverHistoryDao
        val dataUtil = app.dataUtil ?: DataUtil(app)
        val isTunnelActive = GlobalVpnTracker.isActiveOrBusy

        val ok = runCatching {
            WifiSsidAccess.withPersistenceLock {
                dao.clearAllHistory()
                dataUtil.clearAutoLastSuccess()
            }
        }.isSuccess

        if (ok) {
            AutoModeEngine.resetConnectionHistory(isTunnelActive = isTunnelActive)
        }
        ok
    }
}
