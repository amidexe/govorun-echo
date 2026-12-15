package com.govorun.echo.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.adamglin.PhosphorIcons
import com.adamglin.phosphoricons.Regular
import com.adamglin.phosphoricons.regular.Check
import com.adamglin.phosphoricons.regular.Pause
import com.adamglin.phosphoricons.regular.Microphone
import com.adamglin.phosphoricons.regular.X
import com.govorun.echo.R

internal val captureBubbleSize = 56.dp
internal val captureDropBottom = 64.dp
internal val captureDropTargetWidth = 112.dp

internal enum class CaptureDropAction(@StringRes val label: Int) {
    Hide(R.string.capture_hide_bubble),
    Finish(R.string.capture_finish_bubble),
}

@Composable
internal fun CaptureBubble(
    paused: Boolean,
    ready: Boolean,
    onDragStart: (Offset) -> Unit,
    onMove: (Offset) -> Unit,
    onDragEnd: (dropped: Boolean) -> Unit,
    onTogglePause: () -> Unit,
    onOpenNote: () -> Unit,
    onHide: () -> Unit,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val move by rememberUpdatedState(onMove)
    val started by rememberUpdatedState(onDragStart)
    val ended by rememberUpdatedState(onDragEnd)
    val hideLabel = stringResource(CaptureDropAction.Hide.label)
    val finishLabel = stringResource(CaptureDropAction.Finish.label)
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    Box(modifier) {
        Surface(
            shape = CircleShape,
            color = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.size(captureBubbleSize).clip(CircleShape).onGloballyPositioned { coordinates = it }.then(if (ready) Modifier.pointerInput(Unit) {
                fun moveTo(local: Offset) {
                    val screen = coordinates?.takeIf { it.isAttached }?.localToScreen(local) ?: return
                    if (screen.isSpecified) move(screen)
                }
                detectDragGestures(
                    orientationLock = null,
                    onDragStart = { down, _, _ -> started(down.position) },
                    onDragCancel = { ended(false) },
                    onDragEnd = { change -> moveTo(change.position); ended(true) },
                ) { change, _ -> moveTo(change.position) }
            }.combinedClickable(
                onClick = onTogglePause,
                onLongClickLabel = stringResource(R.string.capture_open_note),
                onLongClick = onOpenNote,
                role = Role.Button,
            ).semantics {
                customActions = listOf(
                    CustomAccessibilityAction(hideLabel) { onHide(); true },
                    CustomAccessibilityAction(finishLabel) { onFinish(); true },
                )
            } else Modifier),
        ) {
            Box(contentAlignment = Alignment.Center) {
                if (!ready) {
                    val label = stringResource(R.string.capture_starting)
                    CircularProgressIndicator(Modifier.size(20.dp).semantics { contentDescription = label }, strokeWidth = 2.dp)
                } else Box(Modifier.size(32.dp), contentAlignment = Alignment.Center) {
                    Icon(
                        if (paused) PhosphorIcons.Regular.Microphone else PhosphorIcons.Regular.Pause,
                        stringResource(if (paused) R.string.action_continue_recording else R.string.recording_pause),
                    )
                    if (!paused) {
                        Box(Modifier.align(Alignment.TopEnd).offset(x = 3.dp, y = (-1).dp)) {
                            RecordingIndicator()
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun CaptureDropTarget(action: CaptureDropAction, active: Boolean, modifier: Modifier = Modifier) {
    val icon = if (action == CaptureDropAction.Hide) PhosphorIcons.Regular.X else PhosphorIcons.Regular.Check
    Surface(
        modifier = modifier.size(captureDropTargetWidth, captureBubbleSize),
        shape = CircleShape,
        color = if (active) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = if (active) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurface,
        shadowElevation = 4.dp,
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(icon, null, Modifier.size(18.dp))
            Text(stringResource(action.label), style = MaterialTheme.typography.labelLarge)
        }
    }
}
