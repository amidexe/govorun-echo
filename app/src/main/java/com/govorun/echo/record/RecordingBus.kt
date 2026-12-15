package com.govorun.echo.record

import com.govorun.echo.CapturePurpose
import com.govorun.echo.audio.LivePeaks
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/** Single in-process view of the recording, shared by the service, hotkey and UI. */
sealed interface RecordingState {
    data object Idle : RecordingState

    data object Starting : RecordingState

    data class Recording(
        val noteId: String,
        val mode: String,
        val startedAtMs: Long,
        val purpose: CapturePurpose = CapturePurpose.NOTE,
        val requestId: String? = null,
    ) : RecordingState {
        /** Peaks of audio accepted for this recording, independent of the screen displaying it. */
        internal val waveform = MutableStateFlow<LivePeaks.Snapshot?>(null)
    }

    data class Saved(
        val noteId: String,
        val durationMs: Long,
        val stopReason: String,
        val purpose: CapturePurpose = CapturePurpose.NOTE,
    ) : RecordingState

    /** Cancelled with «Отмена»: a new recording went to the trash unrecognized, a continued note stayed as it was. */
    data object Discarded : RecordingState

    /** [needsVisibleStart] means Android refused a background microphone start. */
    data class Failed(
        val reason: String,
        val needsVisibleStart: Boolean = false,
    ) : RecordingState
}

object RecordingBus {
    val state = MutableStateFlow<RecordingState>(RecordingState.Idle)

    internal fun ownsCapture(noteId: String): Boolean = when (val active = state.value) {
        RecordingState.Starting -> true
        is RecordingState.Recording -> active.noteId == noteId
        else -> false
    }

    internal fun pausedNote(): RecordingState.Recording? = (state.value as? RecordingState.Recording)?.takeIf {
        it.purpose == CapturePurpose.NOTE && pausedAt.value != null && !stopping.value
    }

    fun failed(reason: String) { state.value = RecordingState.Failed(reason); stopping.value = false }

    /** Why the text does not appear while recording ("govorun_9", "not_ready"...), or null while it flows; shown on the note. */
    val liveProblem = MutableStateFlow<String?>(null)

    /** True from the tap on stop until the recording is saved: the stop buttons show a spinner at once instead of waiting for the work behind them. */
    val stopping = MutableStateFlow(false)

    /** Whether Govorun's detector hears speech right now; the screen stays awake while it does. */
    val speaking = MutableStateFlow(false)

    /** When the person paused the recording (wall clock); null while it runs. Nothing is written meanwhile. */
    val pausedAt = MutableStateFlow<Long?>(null)

    /** How long this recording has stood paused so far, so its clock shows only what was recorded. */
    val pausedMs = MutableStateFlow(0L)

    /** Position of the last audio sample accepted into the current note, including any appended base. */
    @Volatile internal var writtenPositionMs = 0L

    /** What the running recording holds at [now]: the time since [startedAtMs] without its pauses. */
    fun recordedMs(
        startedAtMs: Long,
        now: Long = System.currentTimeMillis(),
    ): Long = ((pausedAt.value ?: now) - startedAtMs - pausedMs.value).coerceAtLeast(0L)

    private val liveTicks = MutableStateFlow(0L)

    /** Called when new live text has been written, so the list can show it at once. */
    fun liveTextArrived() {
        liveTicks.value++
    }

    /** Waits for the next live text, or [timeoutMs] at most. */
    suspend fun awaitLiveText(timeoutMs: Long) {
        val seen = liveTicks.value
        withTimeoutOrNull(timeoutMs) { liveTicks.first { it != seen } }
    }
}
