package com.govorun.echo.recognition

import com.govorun.echo.notes.NoteStore

/** Only an acknowledged EOF can cover a range of the saved PCM. Paused wall time is absent from it. */
internal class ConfirmedStream(val start: Long, val end: Long, val result: Outcome.Text)

/** Kept only until this capture is saved. After a process death the usual recovery reads the original audio. */
internal class LiveTake private constructor(val bytes: Long, private val streams: List<ConfirmedStream>) {
    val missingBytes = bytes - streams.sumOf { it.end - it.start }

    fun ready(): Outcome.Text? = if (missingBytes == 0L) join(streams) else null

    // Busy or disconnected during a later gap: earlier confirmed answers must not be requested again.
    private val recovered = mutableMapOf<Long, ConfirmedStream>()

    /** A reconnect can leave holes. Never infer their boundaries from word times, which exclude silence. */
    suspend fun assemble(read: suspend (Long, Long) -> Outcome): Outcome {
        val parts = ArrayList<ConfirmedStream>()
        var cursor = 0L
        for (i in 0..streams.size) {
            val stream = streams.getOrNull(i)
            val end = stream?.start ?: bytes
            if (cursor < end) {
                parts += recovered.getOrPut(cursor) {
                    val gap = read(cursor, end)
                    if (gap !is Outcome.Text) return gap
                    ConfirmedStream(cursor, end, gap)
                }
            }
            if (stream == null) break
            parts += stream
            cursor = stream.end
        }
        return join(parts)
    }

    private fun join(parts: List<ConfirmedStream>): Outcome.Text {
        if (parts.size == 1) return parts.first().result
        val text = StringBuilder()
        val phrases = ArrayList<NoteStore.Phrase>()
        for (part in parts) {
            val result = part.result
            if (result.text.isNotBlank()) {
                if (text.isNotEmpty()) text.append(' ')
                text.append(result.text.trim())
            }
            val offset = NoteStore.durationMs(part.start)
            if (offset == 0L) phrases.addAll(result.phrases)
            else result.phrases.mapTo(phrases) { it.shifted(offset) }
        }
        return Outcome.Text(text.toString(), phrases)
    }

    companion object {
        fun from(bytes: Long, streams: List<ConfirmedStream>): LiveTake? {
            if (streams.isEmpty() || bytes % 2 != 0L) return null
            var end = 0L
            for (s in streams) {
                if (s.start < end || s.end <= s.start || s.end > bytes || s.start % 2 != 0L || s.end % 2 != 0L) return null
                end = s.end
            }
            return LiveTake(bytes, streams)
        }
    }
}
