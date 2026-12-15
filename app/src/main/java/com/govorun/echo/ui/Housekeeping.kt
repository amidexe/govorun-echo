package com.govorun.echo.ui

import android.content.Context
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.record.RecordingBus
import com.govorun.echo.record.RecordingService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** On return to the app, resume unfinished work. */
internal fun Context.housekeepOnResume(scope: CoroutineScope) {
    // Notes waiting for Govorun: its words brought up to date, its answers collected, what it no longer has handed in again.
    if (com.govorun.echo.smart.Smart.available) Thread { com.govorun.echo.smart.FairQueue.opened(this) }.start()
    scope.launch {
        val pending = withContext(Dispatchers.IO) { NoteStore.pendingNoteIds(this@housekeepOnResume, RecordingBus::ownsCapture, recoverInterrupted = true) }
        if (pending.isNotEmpty()) runCatching { startForegroundService(RecordingService.resumeIntent(this@housekeepOnResume)) }
    }
}
