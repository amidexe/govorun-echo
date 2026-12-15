package com.govorun.echo.record

/** Commands come from the service. Only the capture worker can confirm the microphone has reopened. */
internal class CapturePause {
    private enum class State { RUNNING, PAUSED, RESUMING }

    private val changed = Object()
    @Volatile private var state = State.RUNNING

    val paused: Boolean get() = state != State.RUNNING
    val waitingForResume: Boolean get() = state == State.PAUSED

    fun requestPause(): Boolean = synchronized(changed) {
        if (state != State.RUNNING) return false
        state = State.PAUSED
        true
    }

    fun requestResume() = synchronized(changed) {
        if (state == State.PAUSED) {
            state = State.RESUMING
            changed.notifyAll()
        }
    }

    fun awaitResume(timeoutMs: Long, stopping: () -> Boolean): Boolean = synchronized(changed) {
        if (state == State.PAUSED && !stopping()) changed.wait(timeoutMs.coerceAtLeast(1))
        state == State.RESUMING && !stopping()
    }

    fun resumeFinished(opened: Boolean) = synchronized(changed) {
        state = if (opened) State.RUNNING else State.PAUSED
    }

    fun wake() = synchronized(changed) { changed.notifyAll() }
}
