package com.novainc.agt.core

import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.novainc.agt.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * AGT tile in the MIUI Control Center, beside tiles like
 * Tailscale. Lit when the host runs, gray when stopped. One
 * tap starts AGT without opening the app. One tap never stops
 * it. Holding the tile opens the confirm screen through the
 * preferences action, and only an explicit confirm tap there
 * stops the host, so a stray tap cannot kill NovaBase and
 * MiddleSchools.
 *
 * The tile stays light on bind. It reads durable desire and
 * the live service flow only, never the runtime, Firebase, or
 * deployment records.
 */
class AgtTileService : TileService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var collectJob: Job? = null

    override fun onTileAdded() {
        super.onTileAdded()
        render()
    }

    override fun onStartListening() {
        super.onStartListening()
        render()
        collectJob?.cancel()
        collectJob = scope.launch {
            AgtService.running.collect { render() }
        }
    }

    override fun onStopListening() {
        collectJob?.cancel()
        collectJob = null
        super.onStopListening()
    }

    override fun onDestroy() {
        collectJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onClick() {
        super.onClick()
        val render = currentRender()
        when (AgtTilePolicy.tapAction(render)) {
            AgtTilePolicy.TapAction.START -> {
                AgtService.startByOwner(applicationContext)
                render()
            }
            AgtTilePolicy.TapAction.HOLD_HINT -> {
                if (!isLocked) showHoldHint()
            }
            AgtTilePolicy.TapAction.NO_OP -> render()
        }
    }

    private fun currentRender(): AgtTilePolicy.Render {
        val store = HostStateStore(applicationContext)
        return AgtTilePolicy.render(
            actualRunning = AgtService.running.value,
            desiredRunning = store.desiredRunning(),
            transition = store.transition(),
            transitionAgeMs = store.transitionAgeMs()
        )
    }

    private fun render() {
        val tile = qsTile ?: return
        val render = currentRender()
        tile.state =
            if (AgtTilePolicy.isLit(render)) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = getString(R.string.tile_label)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = AgtTilePolicy.subtitle(render)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            tile.stateDescription = AgtTilePolicy.subtitle(render)
        }
        tile.contentDescription = AgtTilePolicy.contentDescription(render)
        tile.updateTile()
    }

    private fun showHoldHint() {
        try {
            val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.tile_hint_title)
                .setMessage(R.string.tile_hint_body)
                .setPositiveButton(R.string.tile_keep_running, null)
                .create()
            showDialog(dialog)
        } catch (e: Exception) {
            // A hint that cannot show must never become a stop.
        }
    }

    companion object {
        /** Ask SystemUI to bind and redraw the tile after a
         * host transition, even while the panel is closed. */
        fun refresh(context: Context) {
            try {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, AgtTileService::class.java)
                )
            } catch (e: Exception) {
            }
        }
    }
}
