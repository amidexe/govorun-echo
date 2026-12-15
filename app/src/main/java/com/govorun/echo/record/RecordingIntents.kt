package com.govorun.echo.record

import android.content.Context
import android.content.Intent
import com.govorun.echo.CapturePurpose

internal data class CaptureStart(
    val mode: String,
    val appendTo: String?,
    val tag: String?,
    val purpose: CapturePurpose,
    val requestId: String?,
)

/** Internal service messages. A hold and its release carry the same capture request. */
internal object RecordingIntents {
    const val ACTION_START = "com.govorun.echo.START"
    const val ACTION_STOP = "com.govorun.echo.STOP"
    const val ACTION_TRANSCRIBE = "com.govorun.echo.TRANSCRIBE"
    const val ACTION_POSTPONE = "com.govorun.echo.POSTPONE"
    const val ACTION_RESUME = "com.govorun.echo.RESUME"
    const val ACTION_IMPORT = "com.govorun.echo.IMPORT"
    const val ACTION_KEEP = "com.govorun.echo.KEEP"
    const val ACTION_PAUSE_RECORDING = "com.govorun.echo.PAUSE"
    const val ACTION_CONTINUE_RECORDING = "com.govorun.echo.CONTINUE"
    const val ACTION_CANCEL_RECORDING = "com.govorun.echo.CANCEL"
    const val EXTRA_NOTE_ID = "note_id"
    const val EXTRA_MODE = "mode"
    const val EXTRA_APPEND_TO = "append_to"
    const val EXTRA_TAG = "tag"
    const val EXTRA_CAPTURE_REQUEST = "capture_request"
    private const val EXTRA_PAUSED_NOTE = "paused_note"
    private const val EXTRA_PAUSED_AT = "paused_capture_started_at"

    fun start(
        context: Context,
        mode: String,
        appendTo: String? = null,
        tag: String? = null,
        purpose: CapturePurpose = CapturePurpose.NOTE,
        requestId: String? = null,
        afterPause: RecordingState.Recording? = null,
    ): Intent =
        Intent(context, RecordingService::class.java)
            .setAction(ACTION_START)
            .putExtra(EXTRA_MODE, mode)
            .putExtra(CapturePurpose.FIELD, purpose.id)
            .apply {
                appendTo?.let { putExtra(EXTRA_APPEND_TO, it) }
                tag?.let { putExtra(EXTRA_TAG, it) }
                requestId?.let { putExtra(EXTRA_CAPTURE_REQUEST, it) }
                afterPause?.let {
                    putExtra(EXTRA_PAUSED_NOTE, it.noteId)
                    putExtra(EXTRA_PAUSED_AT, it.startedAtMs)
                }
            }

    fun captureStart(intent: Intent) = CaptureStart(intent.getStringExtra(EXTRA_MODE) ?: RecordingService.MODE_NOTE,
        intent.getStringExtra(EXTRA_APPEND_TO), intent.getStringExtra(EXTRA_TAG),
        CapturePurpose.of(intent.getStringExtra(CapturePurpose.FIELD)), intent.getStringExtra(EXTRA_CAPTURE_REQUEST))

    fun replacesPause(intent: Intent, recording: RecordingState.Recording): Boolean =
        intent.getStringExtra(EXTRA_PAUSED_NOTE) == recording.noteId && intent.getLongExtra(EXTRA_PAUSED_AT, -1L) == recording.startedAtMs

    fun stop(context: Context, requestId: String? = null): Intent =
        Intent(context, RecordingService::class.java).setAction(ACTION_STOP).apply {
            requestId?.let { putExtra(EXTRA_CAPTURE_REQUEST, it) }
        }

    fun pause(context: Context, on: Boolean): Intent = Intent(context, RecordingService::class.java).setAction(if (on) ACTION_PAUSE_RECORDING else ACTION_CONTINUE_RECORDING)


    fun resume(context: Context): Intent = Intent(context, RecordingService::class.java).setAction(ACTION_RESUME)

    fun transcribe(
        context: Context,
        noteId: String,
    ): Intent = Intent(context, RecordingService::class.java).setAction(ACTION_TRANSCRIBE).putExtra(EXTRA_NOTE_ID, noteId)

    fun postpone(context: Context, noteId: String): Intent = Intent(context, RecordingService::class.java).setAction(ACTION_POSTPONE).putExtra(EXTRA_NOTE_ID, noteId)
}
