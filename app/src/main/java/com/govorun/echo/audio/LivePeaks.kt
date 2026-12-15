package com.govorun.echo.audio

import kotlin.math.abs
import kotlin.math.sqrt

/** Measures the loudness of the 16 kHz sound as it is recorded: one byte per [STEP_MS], the same bars the player draws. */
internal class LivePeaks(
    private val sampleRate: Int = Pcm.SAMPLE_RATE,
) {
    private val filter = RumbleFilter(sampleRate)
    private var completed = ByteArray(128)
    private var count = 0
    private val framesPerStep = sampleRate * STEP_MS / 1000
    private var frames = 0
    private var peak = 0

    private fun add(amplitude: Int) {
        peak = maxOf(peak, amplitude)
        if (++frames >= framesPerStep) completeStep()
    }

    /** Adds raw 16-bit PCM and returns the scaled peak of this buffer. */
    fun feed(
        buffer: ByteArray,
        length: Int,
    ): Int {
        var bufferPeak = 0
        var i = 0
        while (i + 1 < length) {
            val sample = (buffer[i].toInt() and 0xFF) or (buffer[i + 1].toInt() shl 8)
            val amplitude = abs(filter.process(sample.toShort().toFloat())).toInt()
            bufferPeak = maxOf(bufferPeak, amplitude)
            add(amplitude)
            i += 2
        }
        return scale(bufferPeak)
    }

    /** Completed peaks are append-only. The snapshot shares that prefix and copies the unfinished peak's value. */
    fun snapshot(): Snapshot = Snapshot(completed, count, scale(peak).takeIf { frames > 0 })

    /** All the bars so far, the last unfinished step included. */
    fun bytes(): ByteArray {
        if (frames > 0) completeStep()
        return completed.copyOf(count)
    }

    private fun completeStep() {
        if (count == completed.size) completed = completed.copyOf(completed.size * 2)
        completed[count++] = scale(peak).toByte()
        frames = 0
        peak = 0
    }

    class Snapshot internal constructor(private val completed: ByteArray, private val count: Int, private val tail: Int?) {
        val size: Int get() = count + if (tail == null) 0 else 1

        operator fun get(index: Int): Int {
            if (index !in 0 until size) throw IndexOutOfBoundsException("Peak index $index, size $size")
            return if (index == count) checkNotNull(tail) else completed[index].toInt() and 0xFF
        }
    }

    companion object {
        /** One bar per this many milliseconds of sound. */
        const val STEP_MS = 100

        /** Square root lifts quiet speech so it is visible next to loud peaks. */
        fun scale(peak: Int): Int = (sqrt(peak / 32768f) * 255f).toInt().coerceIn(0, 255)
    }
}
