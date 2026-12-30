package com.aiandroid.agent.tile

import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.aiandroid.agent.AgentApp
import com.aiandroid.agent.core.KillSwitch
import com.aiandroid.agent.service.AgentForegroundService
import com.aiandroid.agent.ui.MainActivity

/**
 * Quick Settings Tile:
 * - Se un task è attivo: un tap attiva immediatamente il Kill Switch.
 * - Se idle: avvia il ForegroundService e apre la console di input rapido.
 */
class AgentTileService : TileService() {

    override fun onStartListening() {
        super.onStartListening()
        refreshTile()
    }

    override fun onClick() {
        super.onClick()
        if (KillSwitch.isTaskActive()) {
            KillSwitch.trigger("QS_TILE_STOP")
            refreshTile()
            return
        }
        AgentForegroundService.start(this)
        val openIntent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val pi = PendingIntent.getActivity(
                this, 2, openIntent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            startActivityAndCollapse(pi)
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(openIntent)
        }
        refreshTile()
    }

    private fun refreshTile() {
        val tile = qsTile ?: return
        val running = KillSwitch.isTaskActive()
        val state = AgentApp.instance.orchestrator.currentState()
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = if (running) "STOP Agent" else "Offline Agent"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = state
        }
        tile.updateTile()
    }

    companion object {
        fun requestSync(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, AgentTileService::class.java))
            }
        }
    }
}
