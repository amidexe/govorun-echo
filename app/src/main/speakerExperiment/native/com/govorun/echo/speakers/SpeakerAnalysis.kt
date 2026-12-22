package com.govorun.echo.speakers

import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import com.govorun.echo.audio.AudioDecoder
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.record.RecordingBus
import com.govorun.echo.record.RecordingState
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first

internal enum class VoiceStage { SCAN, PAUSED, RETRY, ALIGN }
internal data class VoiceStatus(val percent: Int = 0, val stage: VoiceStage = VoiceStage.SCAN)

internal object SpeakerAnalysis {
    private fun recording(state: RecordingState) =
        state is RecordingState.Recording || state == RecordingState.Starting

    /** Single writer, owned by SpeakerService. No samples or voice vectors go to disk. */
    suspend fun analyze(
        dir: File, note: NoteStore.Entry, model: File,
        report: (VoiceStatus) -> Unit, preview: (Map<Int, String>, Int) -> Unit,
    ): Dialogue {
        val job = currentCoroutineContext()
        val chunks = File(dir, "chunks")
        check(dir.name == note.id && OsConstants.S_ISDIR(Os.lstat(dir.path).st_mode))
        check(OsConstants.S_ISDIR(Os.lstat(chunks.path).st_mode))
        val total = note.audio.sumOf { it.ms }.coerceAtLeast(1)
        val scan = ScanProgress(total)
        val regions = mutableListOf<VoiceRegion>()
        val cutsForRetry = if (total <= 60_000) Dialogue.sampleCuts(note.phrases) else longArrayOf()
        val short = if (cutsForRetry.isNotEmpty()) ShortReplies(note.phrases) else null
        val cues = SpeakerChange.cues(note.phrases)
        val partial = if (total > 15_000) VoicePreview(note.phrases.flatMap { it.words }) else null
        var nextPreview = 0L
        suspend fun awaitIdle() {
            if (recording(RecordingBus.state.value)) {
                report(VoiceStatus(scan.percent, VoiceStage.PAUSED))
                RecordingBus.state.first { !recording(it) }
            }
            job.ensureActive()
        }
        awaitIdle()
        return VoiceEncoder(model).use { net ->
            suspend fun collect(cuts: LongArray): Dialogue {
                regions.clear()
                val retry = cuts.isNotEmpty()
                val stage = if (retry) VoiceStage.RETRY else VoiceStage.SCAN
                var offset = 0L
                for (part in note.audio) {
                    val file = File(chunks, part.file)
                    require(file.name == part.file && part.file.isNotEmpty())
                    check(OsConstants.S_ISREG(Os.lstat(file.path).st_mode))
                    val first = regions.size
                    // A recording takes priority. Release the decoder before waiting.
                    // On resume replay only the current file, reusing verified windows.
                    do {
                        awaitIdle()
                        report(VoiceStatus(scan.percent, stage))
                        var index = first
                        var paused = false
                        fun check() {
                            job.ensureActive()
                            if (recording(RecordingBus.state.value)) {
                                paused = true
                                throw CancellationException("Recording started")
                            }
                        }
                        val detector = if (retry) null else SpeakerChange(cues, offset)
                        val seams = detector?.let(::VoiceSeams)
                        val output = VoiceRegions(offset, ::check) { a, b, samples ->
                            if (index < regions.size) {
                                val old = regions[index]
                                check(old.startMs == a && old.endMs == b)
                                if (index == regions.lastIndex) seams?.observe(old, samples)
                            } else {
                                val vector = VoiceGroups.normalize(net.compute(samples))
                                job.ensureActive()
                                val region = VoiceRegion(a, b, vector)
                                seams?.observe(region, samples)
                                if (detector != null && detector.trim > 0) region.mixed = true
                                if (!retry) short?.observe(index, regions.lastOrNull()?.takeIf { index > first }, region, samples)
                                regions.add(region)
                                if (!retry && partial != null) {
                                    partial.update(regions, job::ensureActive)
                                    val now = SystemClock.elapsedRealtime()
                                    if (now >= nextPreview && b < total - 3000) {
                                        partial.snapshot()?.let {
                                            preview(it, partial.lastBreak)
                                            nextPreview = now + if (total < 600_000) 2500 else 12_000
                                        }
                                    }
                                }
                            }
                            index++
                        }
                        // A fresh cursor makes a replay after a recording pause deterministic.
                        // The fallback already supplies its own hard cuts.
                        output.change = detector
                        output.useCuts(cuts)
                        if (!retry) output.onDecoded = { ms ->
                            val last = scan.percent
                            if (!paused && scan.advance(ms) > last) report(VoiceStatus(scan.percent))
                        }
                        val ok = AudioDecoder.decodeFile(file, output, null)
                        job.ensureActive()
                        if (!paused) {
                            check(ok)
                            try {
                                output.finish()
                            } catch (e: CancellationException) {
                                if (!paused) throw e
                            }
                            if (!paused) check(index == regions.size)
                        }
                    } while (paused)
                    offset += part.ms
                }
                awaitIdle()
                if (retry || cutsForRetry.isEmpty()) report(VoiceStatus(99, VoiceStage.ALIGN))
                val labels = VoiceGroups.resolve(regions, job::ensureActive)
                job.ensureActive()
                return Dialogue.align(note.phrases, regions, labels).also { check(it.turns.isNotEmpty()) }
            }
            val result = collect(longArrayOf())
            if (short == null || result.hasConversation()) return@use result
            val original = regions.toList()
            val retry = collect(cutsForRetry)
            if (retry.hasConversation()) return@use retry
            awaitIdle()
            val joined = short.combine(original) {
                job.ensureActive()
                net.compute(it)
            } ?: return@use retry
            val labels = VoiceGroups.resolve(joined, job::ensureActive)
            Dialogue.align(note.phrases, joined, labels).takeIf { it.hasConversation() } ?: retry
        }
    }
}
