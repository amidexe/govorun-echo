package com.govorun.echo.record

import android.content.Context
import com.govorun.echo.Journal
import com.govorun.echo.errorLabel
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.recognition.NoteQueue
import com.govorun.echo.recognition.RecognitionClient
import com.govorun.echo.recognition.RecognitionStatus
import com.govorun.echo.recognition.Transcriber
import com.govorun.echo.recognition.WorkGate
import kotlinx.coroutines.CoroutineScope

internal fun recordingQueue(context: Context, scope: CoroutineScope, capturing: () -> Boolean,
    onChange: () -> Unit): Pair<Transcriber, NoteQueue> {
    val gate = WorkGate(context)
    val transcriber = Transcriber(
        NoteStore.root(context), RecognitionClient(context), keepAudio = { true },
        onFailure = { Journal.add(context, Journal.RECOGNITION, context.getString(errorLabel(it))) },
        onEvent = { event -> RecordingTexts.recognitionEvent(context, event)?.let { Journal.add(context, Journal.RECOGNITION, it) } },
        onFinished = { SavedNotice.show(context, it) },
        pace = { saverRest -> RecognitionStatus.holdWhile(capturing); gate.paceChunk(saverRest) },
    )
    return transcriber to NoteQueue(
        scope = scope,
        transcriber = transcriber,
        waitForGate = { gate.awaitAllowed(); RecognitionStatus.holdWhile(capturing) },
        onChange = onChange,
        onNoteDone = { noteId -> afterNoteDone(context, noteId) },
    )
}
