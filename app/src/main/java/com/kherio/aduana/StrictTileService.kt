package com.kherio.aduana

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread

/** Quick Settings tile that switches the strict (whitelist) mode on and off. */
class StrictTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        refresh()
    }

    override fun onClick() {
        super.onClick()
        val on = !Prefs.strictMode(this)
        Prefs.setStrictMode(this, on)
        refresh()
        val app = applicationContext
        thread {
            Engine.init(app)
            runBlocking { Firewall.applyNow(app) }
        }
    }

    private fun refresh() {
        val t = qsTile ?: return
        val on = Prefs.strictMode(this)
        t.state = if (on) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        t.label = "Modo estricto"
        t.updateTile()
    }
}
