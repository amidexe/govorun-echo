package com.govorun.echo.record

import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.widget.Toast
import com.govorun.echo.CapturePurpose
import com.govorun.echo.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Opens the native control for a recording that is already running. */
class RecordingButtonTileService : TileService() {
    private var listening: CoroutineScope? = null

    override fun onStartListening() {
        listening?.cancel()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        listening = scope
        render(RecordingBus.state.value, RecordingBus.stopping.value, TilePresentation.pill.value)
        scope.launch {
            combine(RecordingBus.state, RecordingBus.stopping, TilePresentation.pill, ::Triple)
                .collect { (state, stopping, pill) -> render(state, stopping, pill) }
        }
    }

    override fun onStopListening() {
        listening?.cancel()
        listening = null
    }

    override fun onDestroy() {
        onStopListening()
        super.onDestroy()
    }

    override fun onClick() {
        val recording = available(RecordingBus.state.value, RecordingBus.stopping.value, TilePresentation.pill.value) ?: return
        if (TilePresentation.showPill?.invoke(this, recording) != true) {
            Toast.makeText(this, R.string.recording_button_tile_unavailable, Toast.LENGTH_SHORT).show()
        }
    }

    private fun available(state: RecordingState, stopping: Boolean, pill: TilePresentation.Pill?): RecordingState.Recording? =
        (state as? RecordingState.Recording)?.takeIf {
            TilePresentation.compactAvailable && !isLocked && !stopping && it.purpose == CapturePurpose.NOTE &&
                pill?.recording !== it
        }

    private fun render(state: RecordingState, stopping: Boolean, pill: TilePresentation.Pill?) {
        val tile = qsTile ?: return
        val canShow = available(state, stopping, pill) != null
        tile.label = getString(if (canShow) R.string.recording_button_tile_show else R.string.recording_button_tile_label)
        tile.state = if (canShow) Tile.STATE_INACTIVE else Tile.STATE_UNAVAILABLE
        tile.updateTile()
    }
}
