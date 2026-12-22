package com.govorun.echo.speakers

import com.govorun.echo.notes.NoteStore
import kotlin.math.*

/** A small, independent acoustic detector. Word times nominate neighbourhoods.
 * A local split is only a sampling point. The encoder decides who is speaking. */
internal class SpeakerChange(private val cues: List<Cue>, offsetMs: Long = 0L) {
    data class Cue(val at: Long, val overlap: Int)
    private val pitch = FloatArray(120)
    private val level = FloatArray(120)
    private val bright = FloatArray(120)
    private val voiced = FloatArray(120)
    private val input = FloatArray(24)
    private val hidden = FloatArray(12)
    var trim = 0
        private set
    private var next = cues.binarySearchBy(offsetMs) { it.at }.let { if (it < 0) -it - 1 else it }

    companion object {
        private val bins = intArrayOf(-16, -8, -4, -2, 0, 2, 4, 8, 16)

        fun cues(phrases: List<NoteStore.Phrase>): List<Cue> {
            val result = mutableListOf<Cue>()
            var last: NoteStore.Word? = null
            for (p in phrases) for (word in p.words) {
                val before = last
                last = word
                if (before == null || word.startMs < before.startMs) continue
                val gap = word.startMs - before.endMs
                if (gap > 320) continue
                if (gap in -59..159 && before.text.lastOrNull()?.let { it in ".?!…" } != true && word.text != "—") continue
                result.add(Cue(before.endMs + gap / 2, (-gap).coerceIn(0, 320).toInt()))
            }
            return result.sortedBy { it.at }
        }
    }

    // Every 20 ms estimate log power, brightness and periodicity. The pitch
    // correlation uses the previous 30 ms downsampled to 4 kHz. Up to 120 frames.
    private fun acoustic(x: FloatArray, frames: Int) {
        pitch.fill(0f)
        for (f in 0 until frames) {
            var power = 1e-10f
            var delta = 0f
            val offset = f * 320
            var last = x[offset]
            pitch.copyInto(pitch, 0, 80, 120)
            for (i in 0 until 80) {
                var sum = 0f
                for (j in 0 until 4) {
                    val v = x[offset + 4 * i + j]
                    sum += v
                    power += v * v
                    delta += (v - last) * (v - last)
                    last = v
                }
                pitch[40 + i] = sum * 0.25f
            }
            level[f] = ln(power)
            bright[f] = min(1.5f, sqrt(delta / power))
            var best = 0f
            var energy = 1e-9f
            for (j in 50 until 120) energy += pitch[j] * pitch[j]
            for (lag in 10..50 step 2) {
                var dot = 0f
                var norm = energy
                for (j in 50 until 120) {
                    val other = pitch[j - lag]
                    dot += other * pitch[j]
                    norm += other * other
                }
                best = max(best, 2 * dot / norm)
            }
            voiced[f] = best
        }
    }

    private fun linear(weights: FloatArray, index: Int, x: FloatArray): Float {
        val base = index * (x.size + 1)
        var v = weights[base + x.size]
        for (i in x.indices) v += x[i] * weights[base + i]
        return v
    }

    // 320 ms of context on each side, pooled more finely near the seam.
    // Return the stronger non-steady probability. Negative denotes overlap.
    private fun score(i: Int): Float {
        var top = level[i]
        for (f in i - 16 until i + 16) top = max(top, level[f])
        for (j in 0 until 8) {
            val width = bins[j + 1] - bins[j]
            var a = 0f
            var b = 0f
            var c = 0f
            for (k in i + bins[j] until i + bins[j + 1]) {
                a += max(-14f, level[k] - top)
                b += bright[k]
                c += voiced[k]
            }
            input[3 * j] = a / (7 * width)
            input[3 * j + 1] = b / width
            input[3 * j + 2] = c / width
        }
        for (j in hidden.indices) hidden[j] = max(0f, linear(SpeakerChangeWeights.hidden, j, input))
        val out = SpeakerChangeWeights.output
        val steady = linear(out, 0, hidden)
        val change = linear(out, 1, hidden)
        val mixed = linear(out, 2, hidden)
        val cut = 1f / (1 + exp(steady - change) + exp(mixed - change))
        val both = 1f / (1 + exp(steady - mixed) + exp(change - mixed))
        return if (cut >= both) cut else -both
    }

    // Revisit a sliding window seam without decoding the file again. The
    // network sees the tail before the seam as well as the next speaker.
    // Reuse the same feature buffers and leave the cue cursor untouched.
    fun revisit(samples: FloatArray, n: Int, start: Long, seam: Long, region: VoiceRegion) {
        val frames = n / 320
        if (frames < 34) return
        acoustic(samples, frames)
        var best = .80f
        var onset: Long? = null
        var mixed = 0
        for (f in 16..frames - 16) {
            val time = start + f * 20L
            val distance = abs(time - seam)
            if (distance > 660) continue
            val p = score(f)
            if (p < -.80f && distance <= 300) mixed++
            val confidence = p - distance * .00015f
            if (confidence > best) {
                best = confidence
                onset = time
            }
        }
        region.mixed = mixed >= 3
        if (!region.mixed) region.onsetMs = onset
    }

    fun find(x: FloatArray, n: Int, start: Long, overlap: Int): Int {
        trim = 0
        val frames = n / 320
        // Preserve at least 420 ms on either side outside the reused tail.
        val left = overlap / 320 + 21
        val right = frames - 21
        if (right < left) return 0
        while (next < cues.size && cues[next].at < start + left * 20 - 160) next++
        var done = false
        for (j in next until cues.size) {
            val cue = cues[j]
            val center = ((cue.at - start + 10) / 20).toInt()
            if (center > right + 15) break
            if (!done) { acoustic(x, frames); done = true }
            // The transcript can lag a spoken onset. Prefer a nearby rise in
            // energy and discount broad, ambiguous overlap predictions.
            var best = 0f
            var at = 0
            var crop = 0
            for (f in max(left, center - 15)..min(right, center + 8)) {
                val p = score(f)
                val distance = abs(center - f)
                val rise = ((level[f + 1] + level[f + 2]) * .5f - min(level[f - 1], level[f - 2])).coerceIn(0f, 6f)
                val certainty = if (p > 0) p else -p * 0.72f
                val value = certainty * .75f + rise * .085f - distance * 0.035f
                if (value > best) {
                    best = value
                    at = f
                    crop = if (p < 0) 4 else 0
                }
            }
            if (cue.overlap >= 80 && center in left..right) {
                at = center
                crop = min(7, cue.overlap / 40)
            } else if (best < 0.42f) continue
            if (cue.overlap < 80 && center in left..right && abs(center - at) <= 5) at = center
            // Exclude the centre of a likely interruption from BOTH embeddings.
            trim = crop * 320
            next = j + 1
            return at * 320
        }
        return 0
    }
}
