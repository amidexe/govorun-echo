package com.govorun.echo.speakers

import com.govorun.echo.notes.NoteStore

/**
 * Separate reading order from speaker identity. Preserve every recognition token (including
 * a printed em dash), even when a boundary has to move a word to reach that dash.
 */
internal object ReplyLayout {
    private fun boundary(text: String) = text.lastOrNull()?.let { it in ".?!…" } == true

    private fun printed(words: List<NoteStore.Word>, i: Int) =
        words[i].text == "—" && (i == 0 || boundary(words[i - 1].text))

    fun fromText(words: List<NoteStore.Word>): Dialogue? {
        val cuts = sortedSetOf(0)
        for (i in 1 until words.size) if (printed(words, i)) cuts.add(i)
        if (cuts.size == 1) return null
        cuts.add(words.size)
        return Dialogue(cuts.zipWithNext { a, b -> Turn(VoiceGroups.UNKNOWN, words.subList(a, b)) })
    }

    fun withVoices(voices: Dialogue): Dialogue {
        if (!voices.hasConversation()) return voices
        val words = voices.turns.flatMap { it.words }
        val cuts = sortedMapOf<Int, Int>()
        var start = 0
        var skippedTail = false
        for ((index, turn) in voices.turns.withIndex()) {
            val end = start + turn.words.size
            val at = when {
                start == 0 -> 0
                printed(words, start - 1) -> start - 1
                printed(words, start) -> start
                start + 1 < words.size && printed(words, start + 1) -> start + 1
                else -> start
            }
            // A small gap in the acoustic labels inside an unfinished sentence
            // should not turn its last word into an extra speaker.
            val last = turn.words.last()
            val tail = turn.speaker < 0 && at > 0 && !printed(words, at) && !boundary(words[at - 1].text) &&
                turn.timeMs - words[at - 1].endMs in 0L..349L && last.endMs - turn.timeMs in 1L..950L &&
                !(turn.words.size == 1 && TurnBoundary.acknowledgement(words[at - 1], last)) &&
                (index == voices.turns.lastIndex || last.endMs <= voices.turns[index + 1].timeMs)
            // A discarded uncertain interval must not split one continuous
            // voice into two turns with the very same label.
            val continues = skippedTail && turn.speaker >= 0 && at > 0 && !printed(words, at) &&
                turn.timeMs - words[at - 1].endMs in 0L..349L && cuts.getValue(cuts.lastKey()) == turn.speaker
            if (!tail && !continues) cuts[at] = turn.speaker
            skippedTail = tail
            start = end
        }
        val hints = fromText(words)
        if (hints != null) {
            var next = 0
            for (turn in hints.turns) {
                if (next !in cuts) {
                    cuts[next] = VoiceGroups.UNKNOWN
                }
                next += turn.words.size
            }
        }
        // An unlabelled lead-in such as "Да," is not evidence of a separate voice.
        // Keep both cuts if either speaker is known to be different or there is a pause.
        for ((a, b) in cuts.keys.zipWithNext()) {
            if (cuts[a] != VoiceGroups.UNKNOWN || b != a + 1 || cuts.getValue(b) < 0) continue
            val lead = words[a]
            val reply = words[b]
            if ((a == 0 || lead.startMs >= words[a - 1].endMs) &&
                lead.text.endsWith(',') && lead.endMs - lead.startMs in 1L..800L &&
                reply.startMs - lead.endMs in 0..120 && reply.text.firstOrNull()?.isLowerCase() == true) {
                cuts[a] = cuts.getValue(b)
                cuts.remove(b)
            }
        }
        cuts[words.size] = VoiceGroups.UNKNOWN
        return Dialogue(cuts.keys.zipWithNext { a, b -> Turn(cuts.getValue(a), words.subList(a, b)) })
    }
}
