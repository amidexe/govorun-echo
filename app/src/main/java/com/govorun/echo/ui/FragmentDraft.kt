package com.govorun.echo.ui

import androidx.compose.runtime.Immutable
import androidx.compose.ui.text.TextRange
import com.govorun.echo.notes.NoteCut
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.notes.PARAGRAPH_GAP_MS
import com.govorun.echo.speakers.Dialogue
import com.govorun.echo.speakers.TurnText
import com.govorun.echo.notes.forEachParagraphWord
import com.govorun.echo.notes.wordRanges
import kotlin.math.roundToLong
import com.govorun.echo.notes.CutModel

/**
 * «Фрагмент» works on a draft: which stretches of the note's own sound stay. Nothing on disk changes until «Сохранить»; the scale,
 * the text and ▶ show the note as it will be, and every cut or keep is a step «Отменить шаг» takes back. Times on the screen are
 * the draft's; [source] turns them back into the note's own.
 */
@Immutable
internal class FragmentDraft private constructor(
    private val notePhrases: List<NoteStore.Phrase>,
    val kept: List<NoteCut.Span>,
    private val steps: List<List<NoteCut.Span>>,
) {
    private val line = CutModel.Timeline(kept)
    val totalMs: Long = line.total.roundToLong()

    /** Whether there is anything to save or to take back. */
    val changed: Boolean get() = steps.isNotEmpty()

    /** The note's phrases as they will be: what was cut is gone and the rest moved up. */
    val phrases: List<NoteStore.Phrase> =
        CutModel
            .cutPhrases(notePhrases.map { CutModel.RawPhrase(it.startMs, it.endMs, it.text, it.words, true) }, line)
            .map { NoteStore.Phrase(it.startMs, it.endMs, it.text, it.words) }

    /** The stretches of the note's own sound that [fromMs]-[toMs] of the draft is made of. */
    fun source(
        fromMs: Long,
        toMs: Long,
    ): List<NoteCut.Span> {
        val result = mutableListOf<NoteCut.Span>()
        var at = 0.0
        kept.forEach { span ->
            val from = maxOf(fromMs.toDouble(), at)
            val to = minOf(toMs.toDouble(), at + span.length)
            if (to > from) result += NoteCut.Span(span.fromMs + (from - at), span.fromMs + (to - at))
            at += span.length
        }
        return result
    }

    /** [fromMs]-[toMs] of the draft taken out. */
    fun cut(
        fromMs: Long,
        toMs: Long,
    ): FragmentDraft {
        val rest = source(0L, fromMs) + source(toMs, totalMs)
        // Nothing cut, or nothing left: no step.
        val left = rest.sumOf { it.length }
        return if (left >= line.total - 0.5 || left < 1.0) this else FragmentDraft(notePhrases, rest, steps + listOf(kept))
    }

    /** Only [fromMs]-[toMs] of the draft left. */
    fun keepOnly(
        fromMs: Long,
        toMs: Long,
    ): FragmentDraft {
        val rest = source(fromMs, toMs)
        return if (rest.isEmpty() || rest.sumOf { it.length } >= line.total - 0.5) this else FragmentDraft(notePhrases, rest, steps + listOf(kept))
    }

    /** The draft one step back. */
    fun undo(): FragmentDraft = if (steps.isEmpty()) this else FragmentDraft(notePhrases, steps.last(), steps.dropLast(1))

    /** The waveform bars of the draft, from the note's own (one per 100 ms). */
    fun bars(note: ByteArray?): ByteArray? = note?.let { CutModel.cutPeaks(it, kept) }

    companion object {
        fun of(note: NoteStore.Entry): FragmentDraft {
            val total = note.audio.sumOf { it.ms }.takeIf { it > 0 } ?: note.durationMs
            return FragmentDraft(note.phrases, listOf(NoteCut.Span(0.0, total.toDouble())), emptyList())
        }
    }
}

/**
 * The draft's text as the selectable text shows it: the words of each paragraph with single spaces, paragraphs apart by an empty
 * line, as the note screen groups them. Knows where every word is, so a selection of the text and a stretch of time can follow each
 * other.
 */
@Immutable
internal class DraftText private constructor(
    val text: String,
    val words: List<NoteStore.Word>,
    private val starts: IntArray,
    /** Where each paragraph begins in the text and the time it begins at. */
    val paragraphs: List<Pair<Int, Long>>,
    val labels: List<SpeakerLabel> = emptyList(),
    // Paragraphs still anchor attachments and whitespace. In a saved
    // dialogue the time column follows the start of each turn instead.
    val timeMarks: List<Pair<Int, Long>> = paragraphs,
) {
    // Labels belong to the presentation. Their characters are never timed words.
    // Keep the full label in the selectable text. Only generated labels have
    // a badge, even when a chosen name itself happens to be a number.
    data class SpeakerLabel(val word: Int, val start: Int, val end: Int, val badge: String? = null)

    fun labelAt(offset: Int): SpeakerLabel? {
        val i = labels.binarySearchBy(offset) { it.start }
        return labels.getOrNull(if (i >= 0) i else -i - 2)?.takeIf { offset < it.end }
    }

    // A speaker correction acts on exactly one complete turn. The selection
    // must start at its first word and cannot run into the next speaker.
    fun inOneTurn(words: IntRange): Boolean {
        val index = labels.binarySearchBy(words.first) { it.word }
        return index >= 0 && words.last < (labels.getOrNull(index + 1)?.word ?: this.words.size)
    }

    private fun endOf(i: Int) = starts[i] + words[i].text.length

    /** The words a selection touches (first to last index); null for a selection that touches none or is empty. */
    fun wordsIn(range: TextRange): IntRange? {
        if (range.collapsed || words.isEmpty()) return null
        val first = (words.indices).firstOrNull { endOf(it) > range.min } ?: return null
        val last = (words.indices).lastOrNull { starts[it] < range.max } ?: return null
        return if (last < first) null else first..last
    }

    /** Where word [i] stands in the text. */
    fun rangeOf(i: Int): TextRange = TextRange(starts[i], endOf(i))

    /** The word an offset falls in, its end included; null between words. */
    fun wordAround(offset: Int): Int? = words.indices.firstOrNull { starts[it] <= offset && offset <= endOf(it) }

    /** The word a cursor stands in or right before. */
    fun wordAt(offset: Int): Int? = if (words.isEmpty()) null else (words.indices).firstOrNull { endOf(it) >= offset } ?: words.lastIndex

    /** The text a stretch of time holds: whole words whose middle is inside; a cursor where nothing is. */
    fun rangeFor(selection: FragmentSelection): TextRange {
        val inside = words.indices.filter { selection.holds(words[it]) }
        if (inside.isEmpty()) {
            val next = words.indices.firstOrNull { words[it].startMs >= selection.startMs }
            return TextRange(next?.let { starts[it] } ?: text.length)
        }
        return TextRange(starts[inside.first()], endOf(inside.last()))
    }

    companion object {
        /** A text without word times (no sound, or no phrases from Govorun): its own words where they stand, to select and fix. */
        fun ofText(text: String): DraftText {
            val found = wordRanges(text)
            return DraftText(text, found.map { NoteStore.Word(0L, 0L, text.substring(it)) }, found.map { it.first }.toIntArray(), emptyList())
        }

        // Reading, selection, sharing and search use one copy of each full label.
        fun conversation(phrases: List<NoteStore.Phrase>, dialogue: Dialogue, number: (Int) -> String): DraftText {
            val replies = mutableMapOf<Int, String>()
            var start = 0
            for (turn in dialogue.turns) {
                val id = turn.speaker
                val name = dialogue.names[id]
                replies[start] = if (id < 0) "—\u00a0" else (name ?: number(id)) + ": "
                start += turn.words.size
            }
            return compose(phrases, replies, dialogue)
        }

        fun of(phrases: List<NoteStore.Phrase>, replies: Map<Int, String> = emptyMap()): DraftText =
            compose(phrases, replies, null)

        private fun compose(
            phrases: List<NoteStore.Phrase>, replies: Map<Int, String>, dialogue: Dialogue?,
        ): DraftText {
            val conversation = dialogue != null
            val size = phrases.sumOf { it.words.size }
            val out = StringBuilder(phrases.sumOf { it.text.length } + phrases.size)
            val words = ArrayList<NoteStore.Word>(size)
            val starts = IntArray(size)
            val paragraphs = mutableListOf<Pair<Int, Long>>()
            val labels = mutableListOf<SpeakerLabel>()
            val labelled = replies.values.any { it != "—\u00a0" }
            var opening = false
            var afterMarker = false
            var pendingParagraph = false
            forEachParagraphWord(phrases) { word, opens ->
                val heading = replies[words.size]
                val before = words.lastOrNull()?.text
                val punctuated = before?.lastOrNull()?.let { it in ".!?…" } == true
                val marked = replies.isEmpty() && word.text == "—" && punctuated
                val startsReply = (heading != null || marked) && (conversation || before != "—")
                // A printed leading dash already occupies one timed position. Use that
                // position for the space following a label, never drop the timed token.
                val marker = conversation && heading != null && word.text == "—"
                // Keep the ordinary note's pauses and length breaks. If a recognizer
                // block ended mid-sentence, wait for the next safe word boundary.
                val paragraph = when {
                    conversation -> {
                        if (opens) pendingParagraph = true
                        pendingParagraph && (startsReply || punctuated || words.isEmpty() ||
                            word.startMs - words.last().endMs >= PARAGRAPH_GAP_MS)
                    }
                    !labelled -> opens
                    else -> words.isEmpty() || TurnText.paragraph(words.last(), word, out.length - paragraphs.last().first)
                }
                if ((paragraph && before != "—") || startsReply) {
                    if (out.isNotEmpty()) out.append(if (startsReply && !(conversation && paragraph)) "\n" else "\n\n")
                    if (!conversation || paragraph) {
                        paragraphs += out.length to word.startMs
                        pendingParagraph = false
                    }
                    if (dialogue != null && heading != null) {
                        val prefix = if (marker) heading.dropLast(1) else heading
                        val speaker = dialogue.turns[labels.size].speaker
                        val badge = when {
                            speaker < 0 -> "?"
                            speaker in dialogue.names -> null
                            else -> (speaker + 1).toString()
                        }
                        labels += SpeakerLabel(words.size, out.length, out.length + prefix.length, badge)
                        out.append(prefix)
                        opening = true
                    } else if (heading != null && heading != "—\u00a0") {
                        labels += SpeakerLabel(words.size, out.length, out.length + heading.length)
                        out.append(heading)
                    } else if (heading != null && word.text != "—") out.append(heading)
                } else if (!afterMarker) out.append(' ')
                starts[words.size] = out.length
                words += word
                out.append(when {
                    marker -> " "
                    opening -> TurnText.opening(word.text)
                    else -> word.text
                })
                afterMarker = marker
                if (opening && !marker && !TurnText.quote(word.text)) opening = false
            }
            val timeMarks = if (conversation && labels.isNotEmpty())
                labels.map { it.start to words[it.word].startMs } else paragraphs
            return DraftText(out.toString(), words, starts, paragraphs, labels, timeMarks)
        }
    }
}
