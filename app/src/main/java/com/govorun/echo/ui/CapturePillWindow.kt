package com.govorun.echo.ui

import android.content.Context
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.Window
import android.view.WindowManager
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.absoluteOffset
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.govorun.echo.CapturePurpose
import com.govorun.echo.R
import com.govorun.echo.record.RecordingBus
import com.govorun.echo.record.RecordingService
import com.govorun.echo.record.RecordingState
import kotlin.math.roundToInt

/** Movable recording controls in the native Quick Settings window. */
internal class CapturePillWindow(
    private val context: Context,
    private val window: Window,
    private val onHide: (RecordingState.Recording) -> Unit,
    private val onOpenNote: (String) -> Unit,
) {
    private var position by mutableStateOf(Offset.Unspecified)
    private var dragging by mutableStateOf(false)
    private var activeDropAction by mutableStateOf<CaptureDropAction?>(null)
    private val dropBounds = mutableMapOf<CaptureDropAction, Rect>()
    private var dragBounds: android.graphics.Rect? = null
    private var grabOffset = Offset.Zero

    fun prepare() {
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL)
        layoutBubble()
    }

    fun setVisible(visible: Boolean) {
        if (!visible) endDrag(dropped = false)
        window.attributes = window.attributes.apply {
            flags = if (visible) flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                else flags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
            alpha = if (visible) 1f else 0f
        }
    }

    @Composable
    fun Content(recording: RecordingState.Recording?, stopping: Boolean, paused: Boolean, showControl: Boolean) {
        val ready = recording?.purpose == CapturePurpose.NOTE && !stopping
        LaunchedEffect(ready) {
            if (ready) {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            }
        }
        if (!showControl) return
        Box(Modifier.fillMaxSize()) {
            if (dragging) {
                Row(
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = captureDropBottom),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    for (action in CaptureDropAction.entries) {
                        CaptureDropTarget(action, activeDropAction == action, Modifier.onGloballyPositioned { coordinates ->
                            val topLeft = coordinates.localToScreen(Offset.Zero)
                            if (topLeft.isSpecified) {
                                dropBounds[action] = Rect(topLeft, Size(coordinates.size.width.toFloat(), coordinates.size.height.toFloat()))
                            }
                        })
                    }
                }
            }
            val hide: () -> Unit = { if (ready && recording != null) onHide(recording) }
            val finish: () -> Unit = { if (ready && recording != null) finishRecording(recording) }
            CaptureBubble(
                paused = paused,
                ready = ready,
                onDragStart = ::beginDrag,
                onMove = ::moveBubble,
                onDragEnd = { dropped ->
                    when (endDrag(dropped)) {
                        CaptureDropAction.Hide -> hide()
                        CaptureDropAction.Finish -> finish()
                        null -> Unit
                    }
                },
                onTogglePause = { if (RecordingBus.state.value === recording) togglePause() },
                onOpenNote = {
                    if (ready && recording != null) window.decorView.post {
                        if (window.decorView.isAttachedToWindow && !RecordingBus.stopping.value && RecordingBus.state.value == recording) {
                            onOpenNote(recording.noteId)
                        }
                    }
                },
                onHide = hide,
                onFinish = finish,
                modifier = Modifier.absoluteOffset { if (dragging) bubblePosition() else IntOffset.Zero },
            )
        }
    }

    private fun beginDrag(grab: Offset) {
        if (RecordingBus.stopping.value) return
        // Keep one screen coordinate space while the finger moves the button.
        dragBounds = screenBounds()
        grabOffset = grab
        dragging = true
        window.attributes = window.attributes.apply {
            x = 0
            y = 0
            width = WindowManager.LayoutParams.MATCH_PARENT
            height = WindowManager.LayoutParams.MATCH_PARENT
        }
    }

    private fun moveBubble(screenPointer: Offset) {
        if (!dragging) return
        val bounds = dragBounds ?: return
        val pointer = screenPointer - Offset(bounds.left.toFloat(), bounds.top.toFloat())
        position = clampBubble(pointer - grabOffset, bounds)
        val action = dropBounds.entries.firstOrNull { screenPointer in it.value }?.key
        if (action != null && action != activeDropAction) window.decorView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        activeDropAction = action
    }

    private fun endDrag(dropped: Boolean): CaptureDropAction? {
        if (!dragging) return null
        val action = activeDropAction.takeIf { dropped }
        dragging = false
        activeDropAction = null
        dropBounds.clear()
        dragBounds = null
        layoutBubble()
        return action
    }

    private fun finishRecording(recording: RecordingState.Recording) {
        if (RecordingBus.state.value !== recording || RecordingBus.stopping.value) return
        RecordingBus.stopping.value = true
        runCatching { checkNotNull(context.startService(RecordingService.stopIntent(context, recording.requestId))) }
            .onFailure {
                RecordingBus.stopping.value = false
                Toast.makeText(context, R.string.recording_entry_stop_failed, Toast.LENGTH_LONG).show()
            }
    }

    private fun togglePause() {
        if (RecordingBus.state.value !is RecordingState.Recording || RecordingBus.stopping.value) return
        val pause = RecordingBus.pausedAt.value == null
        runCatching {
            checkNotNull(context.startService(RecordingService.pauseIntent(context, pause)))
        }.onFailure {
            android.util.Log.w("RecordTile", "event=tile_pause_failed", it)
            Toast.makeText(context, R.string.capture_pause_failed, Toast.LENGTH_SHORT).show()
        }
    }

    private fun screenBounds() = context.getSystemService(WindowManager::class.java).maximumWindowMetrics.bounds

    private fun bubblePosition() = IntOffset(position.x.roundToInt(), position.y.roundToInt())

    private fun bubbleSizePx() = (captureBubbleSize.value * context.resources.displayMetrics.density).roundToInt()

    private fun clampBubble(point: Offset, bounds: android.graphics.Rect): Offset {
        val button = bubbleSizePx()
        val maxX = (bounds.width() - button).coerceAtLeast(0)
        val maxY = (bounds.height() - button).coerceAtLeast(0)
        return Offset(point.x.coerceIn(0f, maxX.toFloat()), point.y.coerceIn(0f, maxY.toFloat()))
    }

    fun layoutBubble() {
        if (dragging) return
        val bounds = screenBounds()
        val density = context.resources.displayMetrics.density
        if (!position.isSpecified) position = Offset(bounds.width() - (captureBubbleSize.value + 12) * density, bounds.height() * .45f)
        position = clampBubble(position, bounds)
        val anchor = bubblePosition()
        val size = bubbleSizePx()
        window.attributes = window.attributes.apply {
            gravity = Gravity.TOP or Gravity.LEFT
            x = anchor.x
            y = anchor.y
            width = size
            height = size
        }
    }
}
