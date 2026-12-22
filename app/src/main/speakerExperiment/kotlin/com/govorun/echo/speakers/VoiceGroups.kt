package com.govorun.echo.speakers

import kotlin.math.sqrt

/** IDs are local to one recording. No voice profiles are written to disk. */
internal object VoiceGroups {
    const val UNKNOWN = -1
    private const val MAX_SEEDS = 640
    private const val MAX_GROUPS = 12

    fun normalize(v: FloatArray): FloatArray {
        val length = sqrt(dot(v, v))
        require(length.isFinite() && length > 0f)
        for (i in v.indices) v[i] /= length
        return v
    }

    fun dot(a: FloatArray, b: FloatArray): Float {
        var result = 0f
        for (i in a.indices) result += a[i] * b[i]
        return result
    }

    private class Fit(val centres: Array<FloatArray>, val score: Float, val separated: Boolean)

    // Spherical k-means. Score each sample against the rest of its group,
    // excluding itself so singleton voices and outliers cannot vote for themselves.
    private fun fit(x: List<FloatArray>, seeds: List<Int>): Fit? {
        val k = seeds.size
        val centres = Array(k) { x[seeds[it]] }
        val assignment = IntArray(x.size) { UNKNOWN }
        val counts = IntArray(k)
        val sums = Array(k) { FloatArray(x.first().size) }
        for (iteration in 0 until 10) {
            var changed = false
            counts.fill(0)
            for (s in sums) s.fill(0f)
            x.forEachIndexed { i, v ->
                val j = centres.indices.maxBy { dot(centres[it], v) }
                if (assignment[i] != j) changed = true
                assignment[i] = j
                counts[j]++
                for (d in v.indices) sums[j][d] += v[d]
            }
            if (counts.any { it == 0 }) return null
            if (!changed) break
            for (j in centres.indices) centres[j] = normalize(sums[j].copyOf())
        }
        if (counts.any { it < 2 }) return null
        val margins = Array(k) { mutableListOf<Float>() }
        var score = 0f
        val rest = FloatArray(x.first().size)
        x.forEachIndexed { i, v ->
            val j = assignment[i]
            for (d in v.indices) rest[d] = sums[j][d] - v[d]
            val own = dot(normalize(rest), v)
            var other = -2f
            for (p in centres.indices) if (p != j) other = maxOf(other, dot(centres[p], v))
            margins[j].add(own - other)
            score += own
        }
        var separated = true
        for (row in margins) {
            row.sort()
            if ((row[(row.size - 1) / 2] + row[row.size / 2]) / 2 < 0.11f) separated = false
        }
        return Fit(centres, score / x.size, separated)
    }

    private fun learn(x: List<FloatArray>, checkActive: () -> Unit): Fit? {
        val duplicate = BooleanArray(x.size)
        // Prefer a new centre that has a neighbour of its own. A single
        // sneeze or clipped syllable is poor evidence of another speaker.
        val support = FloatArray(x.size) { i ->
            if (i % 16 == 0) checkActive()
            var best = -2f
            for (j in x.indices) if (i != j) {
                val similarity = dot(x[i], x[j])
                if (similarity >= 0.90f && j < i && !duplicate[j]) duplicate[i] = true
                best = maxOf(best, similarity)
            }
            best
        }
        // Replayed audio can make each distinct sound a well-supported group.
        // Train once per sample in that case, but still label every occurrence.
        // The retained samples are pairwise distinct, so this recurs at most once.
        val distinct = duplicate.count { !it }
        if (x.size >= 12 && distinct in 6..(x.size * 3 / 4)) {
            // Deduplication must not erase a conversation when it leaves only
            // one example for each participant and no viable fit.
            learn(x.filterIndexed { i, _ -> !duplicate[i] }, checkActive)?.let { return it }
        }
        val best = arrayOfNulls<Fit>(minOf(MAX_GROUPS, x.size / 2) + 1)
        val longRecording = x.size > 192
        val supportByCount = IntArray(best.size)
        val attempts = minOf(x.size, if (longRecording) 7 else 10)
        repeat(attempts) { round ->
            val seeds = mutableListOf(round * x.lastIndex / (attempts - 1))
            val near = FloatArray(x.size) { -2f }
            for (k in 2 until best.size) {
                checkActive()
                val last = x[seeds.last()]
                for (i in x.indices) near[i] = maxOf(near[i], dot(x[i], last))
                val next = x.indices.maxBy { support[it] - near[it] }
                if (next in seeds) break
                seeds.add(next)
                val fit = fit(x, seeds) ?: continue
                // On long recordings the loudest voice can dominate the mean.
                // A failed split of that voice must not displace a separate,
                // rarely heard speaker supported by independent initialisations.
                if (longRecording && !fit.separated) continue
                supportByCount[k]++
                if (fit.score > (best[k]?.score ?: -2f)) best[k] = fit
            }
        }
        var choice: Fit? = null
        // On long recordings a small but distinct group barely changes the
        // global average. Keep the same per-group separation requirement.
        val gain = (2f / x.size).coerceIn(0.0025f, 0.01f)
        for ((k, candidate) in best.withIndex()) {
            if (longRecording && supportByCount[k] < 2) continue
            if (candidate?.separated == true && candidate.score > (choice?.score ?: -2f) + gain) choice = candidate
        }
        return choice
    }

    fun identify(regions: List<VoiceRegion>, checkActive: () -> Unit = {}): IntArray {
        val labels = IntArray(regions.size) { UNKNOWN }
        // Short replies can leave a brief conversation without enough clean examples.
        val anchors = regions.filter { it.endMs - it.startMs >= 700 }
        val candidates = if (anchors.size >= 10) anchors else regions.filter { it.endMs - it.startMs >= 520 }
        if (candidates.size < 4) return labels
        val n = minOf(MAX_SEEDS, candidates.size)
        val seeds = List(n) { candidates[(it.toLong() * candidates.size / n).toInt()].vector }
        val centres = learn(seeds, checkActive)?.centres ?: return labels
        val numbering = mutableMapOf<Int, Int>()
        regions.forEachIndexed { index, region ->
            if (index % 64 == 0) checkActive()
            var best = -2f
            var second = -2f
            var id = UNKNOWN
            for (i in centres.indices) {
                val sim = dot(centres[i], region.vector)
                if (sim > best) {
                    second = best
                    best = sim
                    id = i
                } else second = maxOf(second, sim)
            }
            region.margin = best - second
            if (best >= 0.30f && best - second >= 0.05f) labels[index] = numbering.getOrPut(id) { numbering.size }
        }
        return labels
    }

    // A close match on both sides can confirm continuity where the global
    // clusters were tied. Never resolve a change or an overlap by majority.
    fun supportsGap(regions: List<VoiceRegion>, labels: IntArray, i: Int): Boolean {
        if (i <= 0 || i >= regions.lastIndex || labels[i] >= 0 ||
            labels[i - 1] < 0 || labels[i - 1] != labels[i + 1]) return false
        val left = regions[i - 1]
        val gap = regions[i]
        val right = regions[i + 1]
        if (left.mixed || gap.mixed || right.mixed || gap.onsetMs != null || right.onsetMs != null ||
            minOf(left.margin, right.margin) < .08f ||
            gap.startMs - left.endMs > 220L || right.startMs - gap.endMs > 220L) return false
        val a = dot(left.vector, gap.vector)
        val b = dot(right.vector, gap.vector)
        return minOf(a, b) >= .34f && (a + b) / 2 >= .44f
    }

    // Labels and references have different acceptance criteria. Build the
    // latter once, from the entire recording. Recovered labels never feed back.
    fun resolve(regions: List<VoiceRegion>, checkActive: () -> Unit = {}): IntArray {
        val labels = identify(regions, checkActive)
        val count = (labels.maxOrNull() ?: UNKNOWN) + 1
        if (count < 2 || UNKNOWN !in labels) return labels
        val examples = Array(count) { ArrayList<VoiceRegion>(6) }
        for (i in regions.indices) {
            if (i % 64 == 0) checkActive()
            val r = regions[i]
            val id = labels[i]
            if (id < 0 || r.mixed || r.margin < .18f || r.endMs - r.startMs < 700) continue
            val group = examples[id]
            // Two overlapping windows are not independent witnesses.
            if (group.any { it.endMs > r.startMs }) continue
            if (group.size < 6) group.add(r) else {
                val weakest = group.indices.minBy { group[it].margin }
                if (r.margin > group[weakest].margin) group[weakest] = r
            }
        }
        // A missing reference for a competing speaker is not evidence against them.
        if (examples.any { it.size < 2 }) return labels
        for (i in regions.indices) {
            if (i % 32 == 0) checkActive()
            val r = regions[i]
            if (labels[i] >= 0 || r.mixed || r.endMs - r.startMs < 300) continue
            var winner = UNKNOWN
            var best = -2f
            var runnerUp = -2f
            for (id in examples.indices) {
                var top = -2f
                var second = -2f
                for (other in examples[id]) {
                    if (other.startMs < r.endMs && r.startMs < other.endMs) continue
                    val similarity = dot(r.vector, other.vector)
                    if (similarity > top) {
                        second = top
                        top = similarity
                    } else second = maxOf(second, similarity)
                }
                if (second < -1f) { winner = UNKNOWN; break }
                val score = (top + second) / 2
                if (score > best) {
                    runnerUp = maxOf(runnerUp, best)
                    best = score
                    winner = if (second >= .34f) id else UNKNOWN
                } else runnerUp = maxOf(runnerUp, score)
            }
            if (winner >= 0 && best >= .40f && best - runnerUp >= .12f) labels[i] = winner
        }
        return labels
    }
}
