package com.govorun.echo.speakers

import com.govorun.echo.notes.NoteStore

/** A percentage of the audio scanned. A retry of a short clip is a separate stage. */
internal class ScanProgress(private val totalMs: Long) {
    var percent = 0
        private set

    fun advance(positionMs: Long): Int {
        val fraction = positionMs.toDouble() / totalMs.coerceAtLeast(1L)
        percent = maxOf(percent, (fraction * 100).toInt().coerceIn(0, 99))
        return percent
    }
}

/**
 * Provisional breaks only. Local speaker numbers are meaningless outside each
 * window. The final pass still fits all voices together on the entire recording.
 */
internal class VoicePreview(private val words: List<NoteStore.Word>) {
    private val headings = linkedMapOf<Int, String>()
    private var next = 12
    private var fromWord = 0
    private var acceptedUntil = -1L
    private var published = 0
    var lastBreak = 0
        private set

    fun update(regions: List<VoiceRegion>, checkActive: () -> Unit) {
        val n = regions.size
        if (n < next) return
        next = if (n == 12) 32 else n + 40
        // Bounded work per block. Keep context on both sides and leave the
        // newest windows alone until the next block can confirm their end.
        val sample = regions.subList(maxOf(0, n - 56), n).map {
            VoiceRegion(it.startMs, it.endMs, it.vector)
        }
        val start = sample.first().startMs
        val end = sample.last().endMs
        while (fromWord < words.size && words[fromWord].startMs < start && start > 0) fromWord++
        var until = fromWord
        while (until < words.size && words[until].endMs <= end) until++
        if (until <= fromWord + 1) return
        val labels = VoiceGroups.identify(sample, checkActive)
        if (labels.none { it > 0 }) return
        val phrase = NoteStore.Phrase(start, end, "", words.subList(fromWord, until))
        val partial = Dialogue.align(listOf(phrase), sample, labels)
        if (!partial.hasConversation()) return
        val safeEnd = sample[sample.lastIndex - 2].startMs
        var index = fromWord
        for (turn in ReplyLayout.withVoices(partial).turns) {
            if (index > fromWord && turn.timeMs > acceptedUntil && turn.timeMs < safeEnd) {
                if (headings.isEmpty()) {
                    ReplyLayout.fromText(words)?.let { headings.putAll(it.headings()) }
                    headings[0] = "—\u00a0"
                }
                lastBreak = index
                headings[index] = "—\u00a0"
            }
            index += turn.words.size
        }
        acceptedUntil = safeEnd - 1
    }

    /** Snapshot indices only. The reader always renders all original words, including the unscanned tail. */
    fun snapshot(): Map<Int, String>? {
        if (headings.size == published) return null
        published = headings.size
        return headings.toMap()
    }
}
