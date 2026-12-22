package com.govorun.echo.speakers

import com.govorun.echo.notes.NoteStore
import com.govorun.echo.notes.PARAGRAPH_CHARS
import com.govorun.echo.notes.PARAGRAPH_GAP_MS

/** Rendering only. Keep the recognizer's tokens, their lengths and their clocks intact. */
internal object TurnText {
    fun quote(text: String) = text.length == 1 && text[0] in "«„“\""

    fun opening(text: String): String {
        val i = text.indexOfFirst { it !in "«„“\"'‘([{" }
        if (i < 0 || !text[i].isLowerCase()) return text
        // Preserve addresses, code, units after a number, and mixed case such as iPhone.
        if (text.any { it in "@/_=" }) return text
        for (j in i + 1 until text.length) {
            val c = text[j]
            if (c.isUpperCase() || c.isDigit() || c.isLetter() && text[j - 1] == '.') return text
        }
        return text.replaceRange(i, i + 1, text[i].uppercaseChar().toString())
    }

    fun paragraph(before: NoteStore.Word, next: NoteStore.Word, chars: Int): Boolean =
        next.startMs - before.endMs >= PARAGRAPH_GAP_MS ||
            chars >= PARAGRAPH_CHARS && before.text.trimEnd('»', '”', '"', ')').lastOrNull()?.let { it in ".!?…" } == true

    fun name(id: Int) = "Собеседник " + (id + 1)
}
