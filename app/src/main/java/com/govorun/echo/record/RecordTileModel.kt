package com.govorun.echo.record

/** Startup and finalization are not an active microphone recording. */
internal enum class RecordTilePhase { Idle, Starting, Recording, Stopping }
internal fun canStartTileCapture(state: RecordingState, stopping: Boolean, existingOnly: Boolean = false) = !existingOnly && !stopping && state !is RecordingState.Starting && state !is RecordingState.Recording
internal fun recordTilePhase(state: RecordingState, stopping: Boolean, lockedStartPending: Boolean = false): RecordTilePhase = when {
    stopping -> RecordTilePhase.Stopping
    state is RecordingState.Recording -> RecordTilePhase.Recording
    state is RecordingState.Starting || lockedStartPending -> RecordTilePhase.Starting
    else -> RecordTilePhase.Idle
}
