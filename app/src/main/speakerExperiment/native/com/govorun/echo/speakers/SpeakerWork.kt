package com.govorun.echo.ui

import android.content.Context
import android.content.Intent
import android.os.SystemClock
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.govorun.echo.R
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.speakers.*
import com.product.ui.ThinProgress
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File

/** The reader only subscribes. No Activity, editor or audio is retained after completion. */
internal object SpeakerWork {
    class Preview(val text: DraftText, val lastBreak: Int)
    class Request(val note: NoteStore.Entry, val model: File, val before: Dialogue?) {
        val token = SystemClock.elapsedRealtimeNanos()
        val progress = MutableStateFlow(VoiceStatus())
        val preview = MutableStateFlow<Preview?>(null)
        val id get() = note.id
        var worker: Job? = null
        var cancelled = false
        fun matches(entry: NoteStore.Entry) =
            id == entry.id && note.audio == entry.audio && note.phrases == entry.phrases
    }

    class Finished(val id: String, val error: Int)
    val running = MutableStateFlow<Request?>(null)
    val finished = MutableStateFlow<Finished?>(null)

    // Start, cancel and finish are serialized by the main thread.
    fun start(context: Context, note: NoteStore.Entry, model: File, before: Dialogue?): Boolean {
        if (running.value != null) return false
        val request = Request(note, model, before)
        running.value = request
        try {
            val intent = Intent(context, SpeakerService::class.java).putExtra("request", request.token)
            checkNotNull(context.startForegroundService(intent))
        } catch (_: RuntimeException) {
            finish(request, R.string.speaker_failed)
        }
        return true
    }

    fun stop(request: Request) {
        if (running.value !== request) return
        request.cancelled = true
        request.worker?.cancel()
    }

    fun finish(request: Request, error: Int) {
        if (running.value !== request) return
        finished.value = Finished(request.id, error)
        running.value = null
    }
}

internal fun VoiceStatus.label() = when (stage) {
    VoiceStage.SCAN -> R.string.speaker_analyzing
    VoiceStage.PAUSED -> R.string.speaker_paused
    VoiceStage.RETRY -> R.string.speaker_short
    VoiceStage.ALIGN -> R.string.speaker_finishing
}

@Composable
internal fun SpeakerProgress(request: SpeakerWork.Request, hasPreview: Boolean) {
    val status by request.progress.collectAsState()
    Column {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                val label = stringResource(status.label())
                Text(if (status.stage == VoiceStage.SCAN) stringResource(R.string.speaker_percent, label, status.percent) else label,
                    style = MaterialTheme.typography.labelLarge)
                if (hasPreview && status.stage == VoiceStage.SCAN) {
                    Text(stringResource(R.string.speaker_preview), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            TextButton(onClick = { SpeakerWork.stop(request) }) { Text(stringResource(R.string.action_cancel)) }
        }
        ThinProgress(if (status.stage == VoiceStage.RETRY) null else status.percent / 100f,
            resting = status.stage == VoiceStage.PAUSED)
    }
}
