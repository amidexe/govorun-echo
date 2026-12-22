package com.govorun.echo.speakers

import com.govorun.echo.notes.NoteStore

/**
 * A sub-half-second sample may be the beginning of a longer answer with
 * a short internal silence. Keep at most four candidate pairs for short
 * dialogues. Only re-encode those pairs if both regular passes failed.
 */
internal class ShortReplies(phrases: List<NoteStore.Phrase>) {
    private val stops = phrases.flatMap { it.words }.filter { word ->
        word.text.lastOrNull()?.let { it in ".?!…" } == true || word.text == "—"
    }
    private class Pairing(val index: Int, val samples: FloatArray)
    private val pairs = mutableListOf<Pairing>()
    private var prefix: FloatArray? = null

    fun observe(index: Int, left: VoiceRegion?, right: VoiceRegion, samples: FloatArray) {
        if (pairs.size >= 4) return
        val first = prefix
        prefix = samples.takeIf { right.endMs - right.startMs < 500 && !right.mixed }
        if (first == null || left == null || right.mixed || left.mixed ||
            right.startMs - left.endMs !in 0L..250L || right.endMs - left.startMs > 2400 ||
            stops.any { it.endMs in left.endMs - 120..right.startMs + 120 }) return
        val joined = FloatArray(((right.endMs - left.startMs) * 16).toInt())
        first.copyInto(joined)
        samples.copyInto(joined, joined.size - samples.size)
        pairs.add(Pairing(index - 1, joined))
        prefix = null
    }

    fun combine(original: List<VoiceRegion>, encode: (FloatArray) -> FloatArray): List<VoiceRegion>? {
        if (pairs.isEmpty() || original.size - pairs.size < 4) return null
        val result = original.toMutableList()
        for (pair in pairs.asReversed()) {
            val left = result[pair.index]
            val right = result.removeAt(pair.index + 1)
            val vector = VoiceGroups.normalize(encode(pair.samples))
            result[pair.index] = VoiceRegion(left.startMs, right.endMs, vector)
        }
        return result
    }
}
