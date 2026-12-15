package com.govorun.echo.notes

/** Starts a paragraph after a pause or after enough text has accumulated. */
internal fun paragraphsOf(
    phrases: List<NoteStore.Phrase>,
    gapMs: Long = 2_000L,
    maxChars: Int = 450,
): List<List<NoteStore.Phrase>> {
    val result = mutableListOf<MutableList<NoteStore.Phrase>>()
    var chars = 0
    phrases.forEach { phrase ->
        val last = result.lastOrNull()?.lastOrNull()
        if (last == null || phrase.startMs - last.endMs >= gapMs || chars >= maxChars) {
            result += mutableListOf(phrase)
            chars = phrase.text.length
        } else {
            result.last() += phrase
            chars += phrase.text.length
        }
    }
    return result
}
