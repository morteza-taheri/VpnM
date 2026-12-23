package kittoku.osc.service

import android.content.ComponentName
import android.content.Intent
import android.content.SharedPreferences
import android.net.VpnService
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.annotation.RequiresApi
import androidx.preference.PreferenceManager
import kittoku.osc.preference.OscPrefKey
import kittoku.osc.preference.accessor.getBooleanPrefValue
import kittoku.osc.preference.checkPreferences
import vn.unlimit.routing.UserInitiatedDisconnectRegistry


@RequiresApi(Build.VERSION_CODES.N)
internal class SstpTileService : TileService() {
    private val prefs by lazy {
        PreferenceManager.getDefaultSharedPreferences(this)
    }

    private val listener by lazy {
        SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == OscPrefKey.ROOT_STATE.name) {
                updateTileState()
            }
        }
    }

    private val rootState: Boolean
        get() = getBooleanPrefValue(OscPrefKey.ROOT_STATE, prefs)

    private val isVpnPrepared: Boolean
        get() = VpnService.prepare(this) == null

    private fun invalidateTileState() {
        qsTile.state = Tile.STATE_UNAVAILABLE
        qsTile.updateTile()
    }

    private fun updateTileState() {
        qsTile?.state = if (rootState) {
            Tile.STATE_ACTIVE
        } else {
            Tile.STATE_INACTIVE
        }

        qsTile?.updateTile()
    }

    private fun flipTileState() {
        qsTile.state = if (qsTile.state == Tile.STATE_ACTIVE) {
            Tile.STATE_INACTIVE
        } else {
            Tile.STATE_ACTIVE
        }

        qsTile.updateTile()
    }

    private fun initializeState() {
        if (isVpnPrepared) {
            updateTileState()
        } else {
            invalidateTileState()
        }
    }

    override fun onTileAdded() {
        requestListeningState(this, ComponentName(this, SstpTileService::class.java))
    }

    override fun onStartListening() {
        initializeState()

        prefs.registerOnSharedPreferenceChangeListener(listener)
    }

    override fun onStopListening() {
        prefs.unregisterOnSharedPreferenceChangeListener(listener)
    }

    private fun startVpnService(action: String): Boolean {
        val intent = Intent(this, SstpVpnService::class.java).setAction(action)
        when (action) {
            ACTION_VPN_CONNECT -> {
                intent.putExtra(
                    SstpVpnService.EXTRA_SESSION_OWNER_TOKEN,
                    java.util.UUID.randomUUID().toString(),
                )
            }
            ACTION_VPN_DISCONNECT -> {
                val expectedOwner = SstpVpnService.getPersistedSessionOwnerToken(this)
                    ?: return false
                intent.putExtra(SstpVpnService.EXTRA_EXPECTED_SESSION_OWNER_TOKEN, expectedOwner)
                intent.putExtra(UserInitiatedDisconnectRegistry.EXTRA_USER_INITIATED_DISCONNECT, true)
            }
            else -> return false
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && action == ACTION_VPN_CONNECT) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
        return true
    }

    override fun onClick() {
        if (!isVpnPrepared || checkPreferences(prefs) != null) return

        flipTileState()

        val dispatched = when (qsTile.state) {
            Tile.STATE_ACTIVE -> startVpnService(ACTION_VPN_CONNECT)
            Tile.STATE_INACTIVE -> startVpnService(ACTION_VPN_DISCONNECT)
            else -> false
        }
        if (!dispatched) updateTileState()
    }
}
