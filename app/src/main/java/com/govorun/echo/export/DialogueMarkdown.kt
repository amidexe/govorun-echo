package com.govorun.echo.export

import com.govorun.echo.notes.BriefVoices
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.notes.NoteText
import com.govorun.echo.speakers.Dialogue
import com.govorun.echo.speakers.SpeakerMarks
import com.govorun.echo.speakers.TurnText
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Only committed annotations on this exact transcript. Never publish a live preview
 * or replace a manually changed body with the recognizer's old text. */
internal object DialogueMarkdown {
    fun read(dir: File, meta: JSONObject): Dialogue? {
        if (meta.optString("mode") == NoteText.MODE) return null
        val marks = meta.optJSONObject(SpeakerMarks.KEY) ?: return null
        val words = NoteStore.readPhrases(dir).flatMap { it.words }
        return SpeakerMarks.decode(marks, words, NoteStore.audioParts(meta))
    }

    private fun StringBuilder.heading(dialogue: Dialogue, speaker: Int) {
        if (speaker < 0) {
            append("— ")
            return
        }
        append("**")
        append(BriefVoices.markdownName(dialogue.names[speaker] ?: TurnText.name(speaker)))
        append(":** ")
    }

    // Split on the original note's append/join boundaries before inserting any
    // headings. A continuation after a date stamp needs its own speaker label.
    fun render(dialogue: Dialogue, pieces: List<String>, outline: JSONArray? = null): List<String>? {
        val turns = dialogue.forReading().turns
        var row = 0
        var token = 0
        val result = ArrayList<String>(pieces.size)
        for (text in pieces) {
            val out = StringBuilder(text.length)
            var cursor = 0
            var previous: NoteStore.Word? = null
            var opening = false
            var paragraph = 0
            while (cursor < text.length) {
                val turn = turns.getOrNull(row) ?: return null
                val word = turn.words.getOrNull(token) ?: return null
                val start = cursor
                if (word.text.isEmpty() || !text.startsWith(word.text, cursor)) return null
                cursor += word.text.length
                if (cursor < text.length && !text[cursor].isWhitespace()) return null
                while (cursor < text.length && text[cursor].isWhitespace()) cursor++
                val first = token == 0 || previous == null
                if (first) {
                    if (out.isNotEmpty()) out.append("\n\n")
                    paragraph = out.length
                    out.heading(dialogue, turn.speaker)
                    // UTF-16 offsets refer to the unchanged source shared with the browser.
                    // An empty label is unknown. A missing label continues the same speaker.
                    if (outline != null) {
                        val label: Any = if (turn.speaker < 0) "" else dialogue.names[turn.speaker] ?: (turn.speaker + 1)
                        outline.put(JSONArray().put(start).put(label))
                    }
                    opening = true
                } else if (!opening || TurnText.quote(previous.text)) {
                    if (TurnText.paragraph(previous, word, out.length - paragraph)) {
                        outline?.put(JSONArray().put(start))
                        out.append("\n\n")
                        paragraph = out.length
                    } else out.append(' ')
                }
                if (!first || word.text != "—") {
                    val shown = if (opening) TurnText.opening(word.text) else word.text
                    if (outline != null && shown != word.text) {
                        val changed = word.text.indices.first { shown[it] != word.text[it] }
                        outline.getJSONArray(outline.length() - 1).put(start + changed)
                    }
                    out.append(shown)
                    if (!TurnText.quote(word.text)) opening = false
                }
                previous = word
                if (++token == turn.words.size) {
                    row++
                    token = 0
                }
            }
            result.add(out.toString())
        }
        return result.takeIf { row == turns.size && token == 0 }
    }
}
