package com.govorun.echo.notes

import com.govorun.echo.CAPTURE_ERROR_INTERRUPTED
import org.json.JSONObject
import java.io.File

/** Moves a stopped process's note out of the microphone state before recognition is scheduled. */
internal object InterruptedRecording {
    const val REASON = "interrupted"

    fun recover(dir: File, inUse: (String) -> Boolean): String? = synchronized(NoteStore) {
        if (inUse(dir.name)) return@synchronized null
        val meta = JSONObject(File(dir, "meta.json").readText())
        val state = meta.optString("state")
        if (state != NoteStore.STATE_RECORDING) return@synchronized state

        val bytes = NoteStore.pcmFile(dir).length() and -2L
        val hasStream = ContinuousArchive.liveFile(dir).length() > 0L
        val next = if (bytes > 0 || hasStream) NoteStore.STATE_RECOGNIZING else NoteStore.STATE_FAILED
        val previous = meta.optLong("appendFromMs").coerceAtLeast(0L)
        val archived = NoteStore.audioParts(meta).sumOf { it.ms }
        meta.put("durationMs", maxOf(meta.optLong("durationMs"), previous + NoteStore.durationMs(bytes), archived))
        meta.put("state", next)
        meta.put("stopReason", REASON)
        meta.put("error", if (next == NoteStore.STATE_FAILED) CAPTURE_ERROR_INTERRUPTED else "")
        meta.remove("queued")
        NoteStore.writeMeta(dir, meta, durable = true)
        next
    }
}
