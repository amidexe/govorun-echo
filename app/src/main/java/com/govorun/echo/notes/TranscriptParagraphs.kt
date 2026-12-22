package com.govorun.echo.notes

/** An imported block may span several pauses. Keep its words and timing intact in storage. */
private inline fun forEachPart(
    phrases: List<NoteStore.Phrase>,
    gapMs: Long,
    maxChars: Int,
    visit: (NoteStore.Phrase, Int, Int, Boolean) -> Unit,
) {
    var previous: NoteStore.Phrase? = null
    var chars = 0
    for (phrase in phrases) {
        var opens = previous == null || phrase.startMs - previous.endMs >= gapMs || chars >= maxChars
        if (opens) chars = 0
        val words = phrase.words
        var from = 0
        for (i in 1 until words.size) {
            if (words[i].startMs - words[i - 1].endMs < gapMs) continue
            visit(phrase, from, i, opens)
            from = i
            opens = true
        }
        visit(phrase, from, words.size, opens)
        if (from == 0) {
            chars += phrase.text.length
        } else {
            chars = words.size - from - 1
            for (i in from until words.size) chars += words[i].text.length
        }
        previous = phrase
    }
}

internal const val PARAGRAPH_GAP_MS = 2_000L
internal const val PARAGRAPH_CHARS = 450

/** Reading and search share word positions without building intermediate paragraph strings. */
internal inline fun forEachParagraphWord(
    phrases: List<NoteStore.Phrase>,
    visit: (NoteStore.Word, Boolean) -> Unit,
) {
    forEachPart(phrases.filter { it.words.isNotEmpty() }, PARAGRAPH_GAP_MS, PARAGRAPH_CHARS) { phrase, from, end, opens ->
        for (i in from until end) visit(phrase.words[i], opens && i == from)
    }
}

/** Live previews can also contain phrases whose word times have not arrived yet. */
internal fun paragraphsOf(
    phrases: List<NoteStore.Phrase>,
    gapMs: Long = PARAGRAPH_GAP_MS,
    maxChars: Int = PARAGRAPH_CHARS,
): List<List<NoteStore.Phrase>> {
    val result = mutableListOf<MutableList<NoteStore.Phrase>>()
    forEachPart(phrases, gapMs, maxChars) { phrase, from, end, opens ->
        if (opens) result.add(mutableListOf())
        result.last() += if (from == 0 && end == phrase.words.size) phrase else {
            val words = phrase.words.subList(from, end)
            NoteStore.Phrase(words.first().startMs, words.last().endMs, words.joinToString(" ") { it.text }, words)
        }
    }
    return result
}
