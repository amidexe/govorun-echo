package com.govorun.echo.speakers

import com.govorun.echo.notes.CutModel
import com.govorun.echo.notes.BriefVoices
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.notes.NoteText
import org.json.JSONObject
import java.io.File

/** Only the transcript and anonymous turn boundaries belong in note.brief.
 * Never use display names, a live preview, or the analysis cache as input. */
internal data class BriefSource(val text: String, val roles: String? = null) {
    companion object {
        fun read(dir: File, note: NoteStore.Entry): BriefSource {
            val plain = BriefSource(note.text.trim())
            if (!note.hasSpeakerMarks || note.mode == NoteText.MODE || note.audio.isEmpty()) return plain
            return runCatching {
                val meta = JSONObject(File(dir, "meta.json").readText())
                val marks = meta.optJSONObject(SpeakerMarks.KEY) ?: return plain
                if (NoteStore.audioParts(meta) != note.audio) return plain
                val words = NoteStore.readPhrases(dir).flatMap { it.words }
                val dialog = SpeakerMarks.decode(marks, words, note.audio) ?: return plain
                if (!dialog.hasConversation() || !CutModel.textFollowsWords(plain.text, words.map { it.text })) return plain
                // A reference spoken verbatim must never be rebound to a saved name.
                if (BriefVoices.reference.containsMatchIn(plain.text)) return plain
                val text = buildString {
                    for (turn in dialog.forReading().turns) {
                        if (isNotEmpty()) append('\n')
                        if (turn.speaker < 0) append("— ") else append(TurnText.name(turn.speaker)).append(": ")
                        var first = true
                        for ((index, word) in turn.words.withIndex()) {
                            if (index == 0 && word.text == "—" && turn.words.size > 1) continue
                            if (!first) append(' ')
                            append(word.text)
                            first = false
                        }
                    }
                }
                BriefSource(text, BriefVoices.stamp(marks) ?: return plain)
            }.getOrDefault(plain)
        }
    }
}
