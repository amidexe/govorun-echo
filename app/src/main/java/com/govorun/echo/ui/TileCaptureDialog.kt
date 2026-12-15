package com.govorun.echo.ui

import android.content.Intent
import android.service.quicksettings.TileService
import android.view.Gravity
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentDialog
import androidx.compose.runtime.*
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.lifecycleScope
import com.govorun.echo.AppEntry
import com.govorun.echo.AppSettings
import com.govorun.echo.CaptureWindows
import com.govorun.echo.R
import com.govorun.echo.record.RecordingBus
import com.govorun.echo.record.RecordingService
import com.govorun.echo.record.RecordingState
import com.govorun.echo.record.TilePresentation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/** A real Quick Settings dialog. No activity, launch animation or invisible microphone bootstrap. */
internal class TileCaptureDialog private constructor(
    private val service: TileService,
    private val attachedRecording: RecordingState.Recording?,
) {
    private val dialog = ComponentDialog(service, R.style.Theme_Echo_TileDialog)
    private val owner = Any()
    private var closing by mutableStateOf(false)
    private val window = checkNotNull(dialog.window)
    private val useBubble = attachedRecording != null || TilePresentation.compactAvailable
    private val pill = CapturePillWindow(service, window, onHide = ::hidePill, onOpenNote = ::openNote)
    private val session = if (attachedRecording != null) null else CaptureSession(service, dialog.lifecycleScope, false, RecordingService.MODE_LONG,
        onSettled = { failed ->
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            if (useBubble && failed) {
                notice(R.string.tile_start_failed)
                close()
            }
        },
        onFinished = { if (useBubble) close() else closing = true }, onActivityRequired = {
            if (!useBubble && window.decorView.hasWindowFocus()) {
                val card = AppEntry.recording(service)
                    .putExtra(AppEntry.TILE_RECORDING_EXTRA, true)
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { service.startActivity(card) }
                    .onSuccess { close() }
                    .onFailure { android.util.Log.w("RecordTile", "event=tile_visible_card_refused type=${it.javaClass.simpleName}") }
            }
        })

    private fun show() {
        if (attachedRecording == null) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.prepareCaptureInsets()
        if (useBubble) {
            pill.prepare()
        } else {
            window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
            window.setGravity(Gravity.BOTTOM)
        }
        dialog.setContentView(ComposeView(dialog.context).apply {
            setContent {
                EchoTheme(AppSettings.themeMode(service), AppSettings.dynamicColors(service)) {
                    val state by RecordingBus.state.collectAsState()
                    val stopping by RecordingBus.stopping.collectAsState()
                    val pausedAt by RecordingBus.pausedAt.collectAsState()
                    if (useBubble) {
                        val recording = attachedRecording ?: session?.recording
                        val inEcho by TilePresentation.appVisible.collectAsState()
                        // The tile must still be able to take focus to start the microphone.
                        val showWindow = !inEcho || recording == null
                        LaunchedEffect(showWindow) { pill.setVisible(showWindow) }
                        LaunchedEffect(recording) {
                            if (recording != null && current === this@TileCaptureDialog && RecordingBus.state.value === recording) {
                                TilePresentation.trackPill(recording)
                            }
                        }
                        pill.Content(recording, stopping, pausedAt != null, showControl = !inEcho)
                    } else if (session != null) {
                        TileRecordingCard(if (session.attempted) state else RecordingState.Starting, stopping,
                            session.failed, session::stop, ::close, session.result,
                            closeRequested = closing, systemTransition = true, onOpenNote = ::openNote,
                            paused = pausedAt != null, onContinue = session::resume)
                    }
                }
            }
        })
        if (session != null) window.decorView.viewTreeObserver.addOnWindowFocusChangeListener { focused ->
            CaptureWindows.focus(owner, focused)
            if (focused) session.begin()
        }
        if (useBubble) dialog.setCanceledOnTouchOutside(false)
        dialog.setOnDismissListener {
            CaptureWindows.focus(owner, false)
            session?.close()
            clearCurrent()
        }
        service.showDialog(dialog)
        if (useBubble) pill.layoutBubble()
        else window.setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        if (attachedRecording != null) dialog.lifecycleScope.launch {
            RecordingBus.state.first { it !== attachedRecording }
            close()
        }
    }

    private fun notice(message: Int) = Toast.makeText(service, message, Toast.LENGTH_SHORT).show()

    private fun hidePill(recording: RecordingState.Recording) {
        if (current === this && TilePresentation.hidePill(recording)) close()
    }

    private fun close() {
        clearCurrent()
        CaptureWindows.focus(owner, false)
        session?.close()
        dialog.dismiss()
    }

    private fun clearCurrent() {
        if (current !== this) return
        current = null
        TilePresentation.releasePill()
    }

    private fun openNote(noteId: String) {
        val open = Runnable {
            runCatching { service.startActivity(AppEntry.note(service, noteId).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                .onSuccess { if (!useBubble) close() }
                .onFailure {
                    android.util.Log.w("RecordTile", "event=tile_open_note_failed type=${it.javaClass.simpleName}")
                    notice(R.string.capture_open_note_failed)
                }
        }
        if (service.isLocked) service.unlockAndRun(open) else open.run()
    }

    companion object {
        private var current: TileCaptureDialog? = null

        fun show(service: TileService): Boolean = open(service, null)

        fun showPill(service: TileService, recording: RecordingState.Recording): Boolean {
            if (RecordingBus.state.value !== recording || RecordingBus.stopping.value) return true
            if (TilePresentation.pill.value?.recording === recording) return true
            // The native window may be visible before its first Compose effect reports the owner.
            val showing = current
            if (showing?.useBubble == true && (showing.attachedRecording ?: showing.session?.recording) === recording) return true
            return open(service, recording)
        }

        private fun open(service: TileService, attachedRecording: RecordingState.Recording?): Boolean {
            current?.close()
            val next = TileCaptureDialog(service, attachedRecording)
            current = next
            return try {
                next.show()
                true
            } catch (error: RuntimeException) {
                next.close()
                android.util.Log.w("RecordTile", "event=tile_dialog_failed type=${error.javaClass.simpleName}")
                false
            }
        }
    }
}
