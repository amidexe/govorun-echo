package com.govorun.echo.speakers

import com.govorun.echo.notes.NoteStore
import com.govorun.echo.notes.PARAGRAPH_GAP_MS
import kotlin.math.abs

internal data class Turn(val speaker: Int, val words: List<NoteStore.Word>) {
    val timeMs get() = words.first().startMs
    val text get() = words.joinToString(" ") { it.text }
}

internal data class Dialogue(val turns: List<Turn>, val names: Map<Int, String> = emptyMap()) {
    fun hasConversation() = turns.asSequence().map { it.speaker }.filter { it >= 0 }.distinct().take(2).count() == 2

    // A correction can leave two adjacent cuts pointing to the same person.
    // Present one continuous phrase, retaining the original cuts for storage.
    fun forReading(): Dialogue {
        var result: MutableList<Turn>? = null
        var start = 0
        while (start < turns.size) {
            val first = turns[start]
            var end = start + 1
            while (first.speaker >= 0 && end < turns.size && turns[end].speaker == first.speaker) {
                val a = turns[end - 1].words.last()
                val b = turns[end].words.first()
                if (b.text == "—" || a.text == "—" || b.startMs < a.endMs ||
                    a.text.trimEnd('»', '”', '"', ')').lastOrNull()?.let { it in ".!?…" } == true) break
                // A pause still creates a paragraph. A lowercase continuation
                // can cross a single paragraph gap without repeating the name.
                val gap = b.startMs - a.endMs
                if (gap >= 2 * PARAGRAPH_GAP_MS ||
                    gap >= PARAGRAPH_GAP_MS && b.text.firstOrNull()?.isLowerCase() != true) break
                end++
            }
            if (end == start + 1) result?.add(first)
            else {
                if (result == null) result = turns.take(start).toMutableList()
                result.add(first.copy(words = turns.subList(start, end).flatMap { it.words }))
            }
            start = end
        }
        return if (result == null) this else copy(turns = result)
    }

    // A manually corrected boundary must survive a later, explicitly requested voice analysis.
    fun withCutsFrom(previous: Dialogue?): Dialogue {
        if (previous == null || previous.turns.size < 2) return this
        var position = 0
        val cuts = previous.turns.dropLast(1).mapTo(hashSetOf()) { position += it.words.size; position }
        position = 0
        val result = mutableListOf<Turn>()
        for (turn in turns) {
            var start = 0
            for (i in 1 until turn.words.size) if (position + i in cuts) {
                result.add(turn.copy(words = turn.words.subList(start, i)))
                start = i
            }
            result.add(turn.copy(words = turn.words.drop(start)))
            position += turn.words.size
        }
        return copy(turns = result)
    }

    fun headings(number: ((Int) -> String)? = null): Map<Int, String> = buildMap {
        var index = 0
        for (turn in turns) {
            val label = names[turn.speaker] ?: if (turn.speaker >= 0) number?.invoke(turn.speaker) else null
            val prefix = when {
                label == null -> "—\u00a0"
                turn.words.first().text == "—" -> "$label "
                else -> "$label: "
            }
            put(index, prefix)
            index += turn.words.size
        }
    }

    fun joinPrevious(index: Int): Dialogue {
        require(index in 1 until turns.size)
        val edited = turns.toMutableList()
        val second = edited.removeAt(index)
        val first = edited[index - 1]
        edited[index - 1] = first.copy(words = first.words + second.words)
        val used = edited.mapTo(hashSetOf()) { it.speaker }
        return copy(turns = edited, names = names.filterKeys { it in used })
    }

    fun nextSpeaker(): Int {
        val used = turns.mapTo(hashSetOf()) { it.speaker }
        return (0..9999).first { it !in used }
    }

    fun addPerson(turn: Int, name: String): Dialogue {
        val id = nextSpeaker()
        return assign(turn, 0, id).rename(id, name)
    }

    fun withoutPerson(id: Int): Dialogue {
        require(id >= 0 && turns.any { it.speaker == id })
        return copy(
            turns = turns.map { if (it.speaker == id) it.copy(speaker = VoiceGroups.UNKNOWN) else it },
            names = names - id,
        )
    }

    fun rename(id: Int, name: String): Dialogue {
        require(id >= 0 && name.isNotBlank() && turns.any { it.speaker == id })
        return copy(names = names + (id to name.trim()))
    }

    // Keep an explicit cut even when the adjacent voices happen to be equal.
    fun assign(index: Int, firstWord: Int, speaker: Int): Dialogue {
        val turn = turns[index]
        require(firstWord in turn.words.indices)
        val edited = turns.toMutableList()
        edited[index] = Turn(speaker, turn.words.drop(firstWord))
        if (firstWord > 0) edited.add(index, turn.copy(words = turn.words.take(firstWord)))
        val present = edited.mapTo(hashSetOf()) { it.speaker }
        return copy(turns = edited, names = names.filterKeys { it in present })
    }

    fun render(label: (Int) -> String, time: (Long) -> String, timestamps: Boolean = true) =
        turns.joinToString("\n\n") { (if (timestamps) "[${time(it.timeMs)}] " else "") + "${names[it.speaker] ?: label(it.speaker)}: ${it.text}" }

    companion object {
        // A second pass on short question/answer recordings only. Punctuation supplies
        // places to sample each voice, never speaker identities.
        fun sampleCuts(phrases: List<NoteStore.Phrase>): LongArray {
            val words = phrases.flatMap { it.words }
            if (words.count { it.text.endsWith('?') } < 2) return longArrayOf()
            // Standalone punctuation in the timing stream already occupies part of the transition.
            val lead = if (words.any { it.text == "—" }) 130L else 180L
            val cuts = mutableListOf<Long>()
            for (i in 1 until words.size) {
                val last = words[i - 1]
                val start = words[i].startMs
                val gap = start - last.endMs
                if (gap >= 160 || last.text.endsWith(',') && gap > 50 || last.text.lastOrNull()?.let { it in ".!?" } == true) {
                    val earliest = (cuts.lastOrNull() ?: 0L) + 360
                    val at = minOf(last.endMs + gap / 2, start - lead)
                    if (at >= earliest) cuts += at
                    else if (at >= earliest - 40 && start >= earliest) cuts += earliest
                }
            }
            return if (cuts.size >= 3) cuts.toLongArray() else longArrayOf()
        }

        fun align(phrases: List<NoteStore.Phrase>, regions: List<VoiceRegion>, labels: IntArray): Dialogue {
            require(regions.size == labels.size)
            val turns = mutableListOf<Turn>()
            var current = mutableListOf<NoteStore.Word>()
            var previous = VoiceGroups.UNKNOWN
            var start = 0
            val transitions = mutableListOf<Long?>()
            val onsets = mutableMapOf<Int, Long>()
            val evidence = mutableListOf<Float>()
            val bridges = mutableMapOf<Int, Int>()
            var lastRegion = -1
            var lastTime = -1L
            for (phrase in phrases) {
                val words = phrase.words.ifEmpty {
                    if (phrase.text.isBlank()) emptyList()
                    else listOf(NoteStore.Word(phrase.startMs, phrase.endMs, phrase.text))
                }
                for (word in words) {
                    val t = word.startMs + (word.endMs - word.startMs) / 2
                    if (t < lastTime) start = 0
                    lastTime = t
                    while (start < regions.size && regions[start].endMs < t - 250) start++
                    var best = VoiceGroups.UNKNOWN
                    var matched = -1
                    var distance = Long.MAX_VALUE
                    var centre = Long.MAX_VALUE
                    for (i in start until regions.size) {
                        val r = regions[i]
                        if (r.startMs > t + 250) break
                        val d = maxOf(0L, r.startMs - t, t - r.endMs)
                        val c = abs((r.startMs + r.endMs) / 2 - t)
                        if (d < distance || d == distance && c < centre) {
                            distance = d
                            centre = c
                            best = labels[i]
                            matched = i
                        }
                    }
                    val last = current.lastOrNull()
                    if (best != previous && previous >= 0 && last != null && matched > lastRegion &&
                        TurnBoundary.extendedEnding(last, word, regions[lastRegion], regions[lastRegion + 1])) {
                        matched = lastRegion
                        best = previous
                    }
                    if (last == null || best != previous || word.startMs - last.endMs >= PARAGRAPH_GAP_MS) {
                        val overlap = if (previous >= 0 && best >= 0 && previous != best &&
                            matched == lastRegion + 1 && last != null && word.startMs >= last.startMs) {
                            val left = regions[lastRegion]
                            val right = regions[matched]
                            if (!left.mixed && !right.mixed && minOf(left.margin, right.margin) >= .10f) {
                                right.onsetMs?.let { onsets[turns.size] = it }
                            }
                            TurnBoundary.estimate(left, right)
                        } else null
                        if (best < 0 && previous >= 0 && last != null && matched == lastRegion + 1 &&
                            TurnBoundary.continues(last, word) && VoiceGroups.supportsGap(regions, labels, matched)) {
                            bridges[turns.size] = matched
                        }
                        transitions.add(overlap)
                        evidence.add(0f)
                        current = mutableListOf()
                        previous = best
                        turns.add(Turn(best, current))
                    }
                    if (best < 0 && matched != lastRegion && current.isNotEmpty()) bridges.remove(turns.lastIndex)
                    if (matched >= 0 && regions[matched].margin > evidence.last()) {
                        evidence[evidence.lastIndex] = regions[matched].margin
                    }
                    current.add(word)
                    lastRegion = matched
                }
            }
            // Both neighbours must confirm the same voice, independently of
            // other gaps. A sample containing two sentences cannot bridge them.
            for ((i, region) in bridges) {
                val turn = turns[i]
                val next = turns.getOrNull(i + 1) ?: continue
                val id = labels[region - 1]
                if (next.speaker == id && next.timeMs - turn.words.last().endMs in 0L..220L &&
                    turn.words.size <= 5 && (1 until turn.words.size).all {
                        TurnBoundary.continues(turn.words[it - 1], turn.words[it])
                    }) turns[i] = turn.copy(speaker = id)
            }
            return TurnBoundary.refine(turns, transitions, evidence, onsets).forReading()
        }
    }
}
