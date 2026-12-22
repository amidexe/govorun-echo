package com.govorun.echo.speakers

import java.io.OutputStream
import kotlin.math.sqrt

internal class VoiceRegion(val startMs: Long, val endMs: Long, val vector: FloatArray) {
    // Gap between the two best cluster scores. Never stored in the note.
    var margin = 0f
    var mixed = false
    // A proposed change between this window and its predecessor. Consumed
    // only if the final recording-wide pass confirms two distinct speakers.
    var onsetMs: Long? = null
}

/**
 * Consumes Echo's 16 kHz mono PCM in 10 ms frames. Keep one bounded window
 * of samples in memory. Long uninterrupted speech gets overlapping windows.
 */
internal class VoiceRegions(
    private val baseMs: Long,
    private val checkActive: () -> Unit,
    private val emit: (Long, Long, FloatArray) -> Unit,
) : OutputStream() {
    var change: SpeakerChange? = null
    var onDecoded: ((Long) -> Unit)? = null
    private val samples = FloatArray(160 * 240)
    private var cuts = LongArray(0)
    private var next = 0

    fun useCuts(times: LongArray) {
        check(frames == 0L)
        cuts = times
        while (next < cuts.size && cuts[next] <= baseMs) next++
    }

    private var low = -1
    private var count = 0
    private var frames = 0L
    private var quiet = 0
    private var peak = 0f
    private var overlap = 0

    override fun write(b: Int) {
        if (low < 0) low = b and 255 else {
            add(((b shl 8) or low).toShort())
            low = -1
        }
    }

    override fun write(buffer: ByteArray, off: Int, len: Int) {
        checkActive()
        var i = off
        val stop = off + len
        if (low >= 0 && i < stop) write(buffer[i++].toInt())
        while (i + 1 < stop) {
            add(((buffer[i].toInt() and 255) or (buffer[i + 1].toInt() shl 8)).toShort())
            i += 2
        }
        if (i < stop) write(buffer[i].toInt())
    }

    private fun add(sample: Short) {
        samples[count++] = sample / 32768f
        if (count % 160 != 0) return
        frames++
        if (frames % 100 == 0L) onDecoded?.invoke(baseMs + frames * 10)
        var power = 0f
        for (i in count - 160 until count) power += samples[i] * samples[i]
        val rms = sqrt(power / 160)
        peak = maxOf(rms, peak * 0.999f)
        if (rms < maxOf(0.0015f, peak * 0.015f)) {
            if (count == 160) { count = 0; return }
            quiet++
        } else quiet = 0
        val at = baseMs + frames * 10
        val boundary = next < cuts.size && at >= cuts[next]
        if (boundary) next++
        if ((boundary && count >= 160 * 36) || quiet >= (if (cuts.isEmpty()) 12 else 30)) {
            finishRegion()
        } else if (count == samples.size) {
            if (split(count)) return
            // Keep the last 600 ms to avoid cutting a short reply in half.
            send(count)
            overlap = 160 * 60
            samples.copyInto(samples, 0, count - overlap, count)
            count = overlap
        }
    }

    private fun send(n: Int) {
        if (n < 160 * 28 || n <= overlap) return
        checkActive()
        val at = baseMs + frames * 10 - count / 16
        emit(at, at + n / 16, samples.copyOf(n))
    }

    // Advance only by the consumed prefix. Never change the audio clock or
    // remove words. Dialogue.align sees the timestamps of the retained speech.
    private fun split(n: Int): Boolean {
        val detector = change ?: return false
        val at = baseMs + frames * 10 - count / 16
        val boundary = detector.find(samples, n, at, overlap)
        if (boundary == 0) return false
        val trim = minOf(detector.trim, boundary - maxOf(overlap + 160, 160 * 32), n - boundary - 160 * 32)
        send(boundary - trim)
        val skip = boundary + trim
        samples.copyInto(samples, 0, skip, count)
        count -= skip
        overlap = 0
        return true
    }

    private fun finishRegion() {
        while (split(count - quiet * 160)) checkActive()
        send(count - quiet * 160)
        count = 0
        quiet = 0
        overlap = 0
    }

    fun finish() {
        check(low < 0)
        count -= count % 160
        finishRegion()
    }
}

/** One raw window of history, scoped to a single decoder. Only the suggested
 * boundary and the overlap flag survive until the final assignment. */
internal class VoiceSeams(private val detector: SpeakerChange) {
    private var previous: VoiceRegion? = null
    private var tail: FloatArray? = null
    private val context by lazy { FloatArray(16 * 1800) }

    fun observe(region: VoiceRegion, samples: FloatArray) {
        val left = previous
        val before = tail
        if (left != null && before != null && left.endMs - region.startMs == 600L &&
            region.endMs - left.endMs >= 120L && VoiceGroups.dot(left.vector, region.vector) < .50f) {
            val head = 1200 * 16
            val extra = minOf(600 * 16, samples.size - 600 * 16)
            before.copyInto(context, 0, before.size - head, before.size)
            samples.copyInto(context, head, 600 * 16, 600 * 16 + extra)
            detector.revisit(context, head + extra, left.endMs - 1200, left.endMs - 300, region)
            if (region.mixed) left.mixed = true
        }
        previous = region
        tail = samples.takeIf { it.size == 2400 * 16 }
    }
}
