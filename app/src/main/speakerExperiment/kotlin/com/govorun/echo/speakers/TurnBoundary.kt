package com.govorun.echo.speakers

import com.govorun.echo.notes.NoteStore

/**
 * Each overlapping embedding describes up to 2.4 s. The midpoint between
 * their centres is a rough change estimate, not the timestamp of a syllable.
 * Only adjust transitions between two known voices inside such windows.
 */
internal object TurnBoundary {
    fun continues(before: NoteStore.Word, word: NoteStore.Word): Boolean =
        word.startMs - before.endMs in 0L..220L && word.text.firstOrNull()?.isLowerCase() == true &&
            before.text.lastOrNull()?.let { it in ".?!…—" } != true

    // Even lowercase acknowledgements can stand alone when someone interrupts.
    fun acknowledgement(before: NoteStore.Word, word: NoteStore.Word): Boolean =
        when (word.text.trimEnd('.', '!', '?', '…', ',').lowercase()) {
            "да", "нет" -> !before.text.equals("или", ignoreCase = true)
            "угу", "ага", "ладно" -> true
            else -> false
        }

    // A word's end time can include several seconds before punctuation.
    // Its midpoint may already be in the next answer.
    fun extendedEnding(
        before: NoteStore.Word, word: NoteStore.Word, left: VoiceRegion, right: VoiceRegion,
    ): Boolean {
        if (word.endMs - word.startMs <= 600 || word.text.lastOrNull()?.let { it in ".?!…" } != true ||
            !continues(before, word) || before.text.endsWith(',') || acknowledgement(before, word) ||
            left.startMs > word.startMs || left.margin < .10f || left.mixed || right.mixed || right.onsetMs != null
        ) return false
        if (left.endMs - word.startMs >= 600) return true

        // Two sliding windows share 600 ms of identical audio. In that strip,
        // trust a clear lead only if the estimated change is still at least
        // half a strip ahead. A competing confident voice keeps its own turn.
        if (left.endMs - right.startMs != 600L || left.margin < .18f || right.margin >= .12f) return false
        val change = estimate(left, right) ?: return false
        return minOf(change, left.endMs) - word.startMs >= 300L
    }

    fun estimate(left: VoiceRegion, right: VoiceRegion): Long? {
        if (left.endMs <= right.startMs || right.startMs <= left.startMs || right.endMs <= left.endMs) return null
        val middle = right.startMs + (left.endMs - right.startMs) / 2
        val total = left.margin + right.margin
        // Interpolate towards the less certain sample. A large disparity can only
        // move the search centre by a quarter of the distance between windows.
        val shift = if (total <= 0f) 0f else (left.margin - right.margin) / total
        return middle + ((right.startMs - left.startMs) * shift.coerceIn(-0.5f, 0.5f) / 2).toLong()
    }

    fun refine(
        turns: List<Turn>,
        transitions: List<Long?>,
        evidence: List<Float> = emptyList(),
        onsets: Map<Int, Long> = emptyMap(),
    ): Dialogue {
        if (turns.size < 2) return Dialogue(turns)
        val result = turns.toMutableList()
        for (i in 1 until turns.size) {
            val at = transitions[i] ?: continue
            val left = result[i - 1]
            val right = turns[i]
            val cut = left.words.size
            fun word(n: Int) = if (n < cut) left.words[n] else right.words[n - cut]
            val last = minOf(cut + 3, cut + right.words.size - 1)
            var choice = cut
            var best = 0L
            for (j in maxOf(1, cut - 3)..last) {
                val a = word(j - 1)
                val b = word(j)
                if (b.startMs < a.startMs || a.text == "—") continue
                val distance = maxOf(0L, at - b.startMs, a.endMs - at)
                if (distance > 1100L) continue
                val gap = b.startMs - a.endMs
                // Rank evidence in milliseconds. An ASR gap can also mean a dropped
                // word. A sentence end competes equally, a question or direct
                // speech marker is stronger. Silence across the cut stays put.
                val signal = when {
                    gap >= 1200L && distance == 0L -> 2400L
                    b.text == "—" -> 2200L
                    a.text.endsWith('?') -> 1950L
                    gap >= 350L || a.text.lastOrNull()?.let { it in ".!…" } == true -> 1550L
                    gap >= 225L -> 700L
                    a.text.endsWith(',') -> 450L
                    else -> 0L
                }
                // Only move whole words to a strong acoustic onset. Keep a
                // complete question or interruption ahead of a competing rise.
                val onset = onsets[i]
                val acoustic = if (onset != null && gap in -50L..180L && distance <= 850L) {
                    val error = kotlin.math.abs(onset - (a.endMs + gap / 2))
                    // Even at the edge of this search a clear pause or
                    // sentence end scores at least 1550 - 1100 = 450.
                    if (error <= 150L) 400L - 2 * error else 0L
                } else 0L
                val score = maxOf(signal - distance, acoustic)
                if (score > best || score == best && j == cut) {
                    best = score
                    choice = j
                }
            }
            if (choice == cut) continue
            val joined = left.words + right.words
            result[i - 1] = left.copy(words = joined.subList(0, choice))
            result[i] = right.copy(words = joined.subList(choice, joined.size))
        }
        return Dialogue(finishEdges(result, evidence))
    }

    // Only the automatic analysis calls this. Keep explicit cuts, uncertain
    // speakers and pauses intact. A word edit or a rename never runs this pass.
    private fun finishEdges(turns: MutableList<Turn>, evidence: List<Float>): List<Turn> {
        if (evidence.isEmpty()) return turns
        val omitted = BooleanArray(turns.size)
        for (i in 1 until turns.size) {
            val left = turns[i - 1]
            val right = turns[i]
            if (left.speaker < 0 || right.speaker < 0 || left.speaker == right.speaker) continue
            val a = left.words.last()
            val b = right.words.first()
            if (b.startMs - a.endMs !in 0L..120L || b.text.firstOrNull()?.isLowerCase() != true ||
                a.text.lastOrNull()?.let { it in ".!?…—" } == true) continue

            val before = left.words.getOrNull(left.words.lastIndex - 1)
            val after = right.words.getOrNull(1)
            when {
                // A short weak onset just before a sustained, much clearer
                // sample. Protect an A-B-A interruption and complete replies.
                left.words.size in 2..3 && a.endMs - left.timeMs in 1L..700L &&
                    evidence[i - 1] in 0.05f..0.10f && evidence[i] >= 0.16f &&
                    left.words.all { it.text.isNotEmpty() && it.text.all(Char::isLetter) } &&
                    right.words.size >= 3 && turns.getOrNull(i - 2)?.speaker != right.speaker -> {
                    turns[i] = right.copy(words = left.words + right.words)
                    omitted[i - 1] = true
                }
                // A final lowercase word landed just beyond the boundary.
                after != null && b.endMs - b.startMs in 1L..500L &&
                    b.text.lastOrNull()?.let { it in ".!?" } == true &&
                    !acknowledgement(a, b) &&
                    after.text.firstOrNull()?.isUpperCase() == true && after.startMs - b.endMs in 0L..250L -> {
                    turns[i - 1] = left.copy(words = left.words + b)
                    turns[i] = right.copy(words = right.words.drop(1))
                }
                // The first word of the answer still follows the question.
                before != null && before.text.endsWith('?') && a.startMs - before.endMs in 0L..200L &&
                    a.endMs - a.startMs in 1L..480L && a.text.endsWith(',') &&
                    a.text.firstOrNull()?.isUpperCase() == true -> {
                    turns[i - 1] = left.copy(words = left.words.dropLast(1))
                    turns[i] = right.copy(words = listOf(a) + right.words)
                }
            }
        }
        return if (omitted.any { it }) turns.filterIndexed { i, _ -> !omitted[i] } else turns
    }
}
