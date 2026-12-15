package com.govorun.echo.record

import android.Manifest
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import android.util.Log
import com.govorun.echo.R
import com.govorun.echo.AppEntry
import com.govorun.echo.CapturePurpose
import com.govorun.echo.formatDuration
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** Starts and saves recordings from the main Quick Settings tile. */
class RecordTileService : TileService() {
    private var scope: CoroutineScope? = null

    override fun onStartListening() {
        scope?.cancel()
        renderCurrent()
        val listening = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = listening
        listening.launch {
            combine(RecordingBus.state, RecordingBus.stopping, RecordingBus.pausedAt, TilePresentation.lockedStart) { state, stopping, paused, request ->
                Triple(state, recordTilePhase(state, stopping, request != null), paused != null)
            }.collectLatest { (state, phase, paused) ->
                render(state, phase, paused)
                while (phase == RecordTilePhase.Recording) {
                    delay(1_000)
                    render(state, phase, paused)
                }
            }
        }
    }

    override fun onStopListening() {
        scope?.cancel()
        scope = null
    }

    override fun onClick() {
        val state = RecordingBus.state.value
        val phase = currentPhase(state)
        Log.i(TAG, "event=tile_click phase=$phase")
        when (phase) {
            RecordTilePhase.Recording -> if ((state as RecordingState.Recording).purpose == CapturePurpose.NOTE) stopRecording()
                else android.widget.Toast.makeText(this, R.string.capture_recording_busy, android.widget.Toast.LENGTH_SHORT).show()
            RecordTilePhase.Starting, RecordTilePhase.Stopping -> Unit
            RecordTilePhase.Idle -> if (isLocked) openRecordingCard(fromLockedShade = true) else present()
        }
    }

    private fun stopRecording() {
        RecordingBus.stopping.value = true
        runCatching { checkNotNull(startService(RecordingService.stopIntent(this))) }.onFailure {
            RecordingBus.stopping.value = false
            Log.w(TAG, "event=tile_stop_rejected", it)
        }
    }

    private fun present() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            runCatching { openActivity(AppEntry.intent(this)) }.onFailure { showStartError() }
            return
        }
        if (!TilePresentation.compactAvailable && presentInApp()) return
        if (TilePresentation.show?.invoke(this) == true) {
            Log.i(TAG, "event=tile_dialog_open")
            return
        }
        if (TilePresentation.compactAvailable && presentInApp()) return
        openRecordingCard()
    }

    private fun presentInApp(): Boolean {
        val opened = runCatching { TilePresentation.inApp?.invoke(::openActivity) }
            .onFailure { Log.w(TAG, "event=tile_app_rejected type=${it.javaClass.simpleName}") }.getOrNull() == true
        if (opened) Log.i(TAG, "event=tile_app_open")
        return opened
    }

    private fun openRecordingCard(fromLockedShade: Boolean = false) {
        val request = if (fromLockedShade) TilePresentation.requestLockedStart() ?: return else null
        if (request != null) renderCurrent()
        Log.i(TAG, "event=tile_card_open")
        val card = AppEntry.recording(this)
            .putExtra(AppEntry.TILE_RECORDING_EXTRA, true)
            .putExtra(AppEntry.LOCKED_SHADE_RECORDING_EXTRA, fromLockedShade)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (request != null) card.putExtra(AppEntry.LOCKED_SHADE_REQUEST_EXTRA, request)
        runCatching { openActivity(card) }
            .onFailure {
                if (request != null) TilePresentation.releaseLockedStart(request)
                Log.w(TAG, "event=tile_card_rejected", it)
                showStartError()
            }
    }

    private fun showStartError() = android.widget.Toast.makeText(this, R.string.tile_start_failed, android.widget.Toast.LENGTH_LONG).show()

    override fun onDestroy() { scope?.cancel(); super.onDestroy() }

    private fun openActivity(open: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val options = if (open.flags and Intent.FLAG_ACTIVITY_NO_ANIMATION != 0) android.app.ActivityOptions.makeCustomAnimation(this, 0, 0).toBundle() else null
            // A distinct token also replaces the animated launch options retained from an older installation.
            startActivityAndCollapse(PendingIntent.getActivity(this, if (options != null) 1 else 0, open, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT, options))
        } else {
            // Lint flags every Intent call here whatever the version check; before Android 14 it is the only one there is.
            @Suppress("DEPRECATION", "StartActivityAndCollapseDeprecated")
            startActivityAndCollapse(open)
        }
    }

    private var lastPhase: RecordTilePhase? = null

    private fun currentPhase(state: RecordingState) =
        recordTilePhase(state, RecordingBus.stopping.value, TilePresentation.lockedStart.value != null)

    private fun renderCurrent() {
        val state = RecordingBus.state.value
        render(state, currentPhase(state), RecordingBus.pausedAt.value != null)
    }

    private fun render(state: RecordingState, phase: RecordTilePhase, paused: Boolean) {
        val tile = qsTile ?: return
        if (phase != lastPhase) { lastPhase = phase; Log.i(TAG, "event=tile_state phase=$phase") }
        val recording = state as? RecordingState.Recording
        val noteStop = phase == RecordTilePhase.Recording && recording?.purpose == CapturePurpose.NOTE
        val startingOnKeyguard = phase == RecordTilePhase.Starting && isLocked
        tile.label = getString(when {
            noteStop -> R.string.recording_stop
            startingOnKeyguard -> R.string.tile_starting
            else -> R.string.tile_label
        })
        tile.icon = Icon.createWithResource(this, if (noteStop) R.drawable.ic_action_stop else R.drawable.ic_action_record)
        tile.state = when {
            phase == RecordTilePhase.Stopping -> Tile.STATE_UNAVAILABLE
            phase == RecordTilePhase.Recording -> Tile.STATE_ACTIVE
            else -> Tile.STATE_INACTIVE
        }
        tile.subtitle = when (phase) {
            RecordTilePhase.Starting -> if (startingOnKeyguard) null else getString(R.string.tile_starting)
            RecordTilePhase.Stopping -> getString(R.string.tile_saving)
            RecordTilePhase.Recording ->
                getString(if (paused) R.string.recording_bar_paused else R.string.recording_bar_on, formatDuration(RecordingBus.recordedMs((state as RecordingState.Recording).startedAtMs)))
            RecordTilePhase.Idle -> getString(R.string.tile_idle)
        }
        tile.updateTile()
    }

    private companion object {
        const val TAG = "RecordTile"
    }
}
