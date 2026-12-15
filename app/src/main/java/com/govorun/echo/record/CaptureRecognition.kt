package com.govorun.echo.record

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.govorun.echo.CapturePurpose
import com.govorun.echo.Journal
import com.govorun.echo.R
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.recognition.ConfirmedStream
import com.govorun.echo.recognition.LiveSession
import com.govorun.echo.recognition.LiveTake
import java.io.File

/** Owns the live preview for one recording. The PCM file remains the source for an interrupted stream. */
internal class CaptureRecognition(private val context: Context, private val dir: File, purpose: CapturePurpose) {
    val speech = CaptureSpeech().also { it.reset() }

    @Volatile var session: LiveSession? = null
        private set
    @Volatile var dictating = false
        private set

    private val handler = Handler(Looper.getMainLooper())
    private var generation = 0
    private val formatPreview = purpose == CapturePurpose.NOTE
    private var carry = ""
    private var micSilenced = false
    private var userPaused = false
    private val confirmed = mutableListOf<ConfirmedStream>()
    private var capturedBytes = 0L
    private var draining = false
    private var closed = false
    private val bufferedAfterPause = ArrayDeque<ByteArray>()
    private var retryDelay = FIRST_RETRY_MS
    private val retry = Runnable { retryStream() }
    private val drainTimeout = Runnable { completeDrain(cancel = true) }

    @Synchronized
    fun start() {
        if (!closed && session == null) connect(resumed = false)
    }

    fun feed(buffer: ByteArray, length: Int) {
        val target = synchronized(this) {
            capturedBytes += length
            if (draining) {
                // Keep a contiguous suffix. Anything dropped stays in the PCM and becomes a gap.
                if (bufferedAfterPause.size == MAX_RESUMED_BUFFERS) bufferedAfterPause.removeFirst()
                bufferedAfterPause.addLast(buffer.copyOf(length))
                null
            } else session
        }
        target?.feed(buffer, length)
    }

    @Synchronized
    fun manualPause(paused: Boolean) {
        if (closed || userPaused == paused) return
        userPaused = paused
        if (paused) beginDrain()
        else if (!draining && !micSilenced) startResumedStream()
    }

    private fun beginDrain() {
        if (draining) return
        handler.removeCallbacks(retry)
        val old = session ?: return
        if (old.failed) {
            retireStream()
            return
        }
        // EOF asks Govorun to return the end of the phrase even if there was no silence after it.
        draining = true
        Log.i("LiveSession", "event=live_pause_draining")
        old.finish()
        handler.postDelayed(drainTimeout, DRAIN_TIMEOUT_MS)
    }

    @Synchronized
    private fun completeDrain(cancel: Boolean = false) {
        if (closed || !draining) return
        draining = false
        handler.removeCallbacks(drainTimeout)
        val old = retireStream()
        val result = old?.confirmed()
        if (result != null) confirmed += result else if (cancel) old?.cancel()
        Log.i("LiveSession", "event=live_pause_drained timedOut=$cancel buffered=${bufferedAfterPause.size}")
        if (!micSilenced && (!userPaused || bufferedAfterPause.isNotEmpty())) {
            startResumedStream()
            if (userPaused) beginDrain()
        }
    }

    private fun startResumedStream() {
        connect(resumed = true)
        val resumed = session
        while (bufferedAfterPause.isNotEmpty()) {
            val buffer = bufferedAfterPause.removeFirst()
            resumed?.feed(buffer, buffer.size)
        }
    }

    @Synchronized
    fun microphoneSilenced(silenced: Boolean) {
        if (closed || micSilenced == silenced) return
        micSilenced = silenced
        handler.removeCallbacks(retry)
        if (silenced) {
            handler.removeCallbacks(drainTimeout)
            draining = false
            bufferedAfterPause.clear()
            val old = retireStream()
            old?.cancel()
            Journal.add(context, Journal.RECOGNITION, context.getString(R.string.journal_live_yielded))
        } else if (!userPaused) {
            connect(resumed = true)
        }
    }

    /** Detach before saving so a pending retry or a late callback cannot touch the note. */
    @Synchronized
    fun detach(): LiveSession? {
        closed = true
        handler.removeCallbacks(retry)
        handler.removeCallbacks(drainTimeout)
        bufferedAfterPause.clear()
        generation++
        return session.also { session = null }
    }

    /** Called once on the queue worker after detach, including when Stop was pressed during a pause. */
    fun awaitTake(last: LiveSession?, bytes: Long, timeoutMs: Long): LiveTake? {
        last?.awaitResult(timeoutMs)?.let { confirmed += it }
        return LiveTake.from(bytes, confirmed)
    }

    @Synchronized
    private fun retryStream() {
        if (closed || micSilenced || userPaused || draining || session?.failed != true) return
        retireStream()
        connect(resumed = true)
    }

    private fun retireStream(): LiveSession? {
        generation++
        val old = session
        carry = joined(old?.textSoFar().orEmpty())
        session = null
        dictating = false
        speech.interrupted()
        return old
    }

    private fun connect(resumed: Boolean) {
        val current = ++generation
        val stream = LiveSession(
            context,
            onText = { text ->
                forStream(current) {
                    NoteStore.writeLiveText(dir, joined(text))
                    RecordingBus.liveTextArrived()
                }
            },
            onSpeech = { active -> forStream(current) { speech.changed(active) } },
            onDictation = { active -> forStream(current) { dictating = active } },
            onReady = {
                forStream(current) {
                    speech.ready()
                    retryDelay = FIRST_RETRY_MS
                    if (resumed) Journal.add(context, Journal.RECOGNITION, context.getString(R.string.journal_live_back))
                    RecordingBus.liveProblem.value = null
                }
            },
            onFailed = { reason -> handler.post { forStream(current) { failed(reason) } } },
            onFinished = { handler.post { forStream(current) { completeDrain() } } },
            startByte = capturedBytes - bufferedAfterPause.sumOf { it.size.toLong() },
            formatPreview = formatPreview,
        )
        session = stream
        stream.start()
    }

    @Synchronized
    private fun forStream(current: Int, action: () -> Unit) {
        if (!closed && current == generation) action()
    }

    private fun failed(reason: String) {
        dictating = false
        speech.interrupted()
        RecordingBus.liveProblem.value = reason
        if (draining) {
            completeDrain()
            return
        }
        if (reason in PERMANENT_FAILURES || micSilenced || userPaused) return
        handler.postDelayed(retry, retryDelay)
        retryDelay = (retryDelay * 2).coerceAtMost(MAX_RETRY_MS)
    }

    private fun joined(text: String): String =
        listOf(carry, text).filter { it.isNotBlank() }.joinToString(if (formatPreview) "\n\n" else " ")

    private companion object {
        const val FIRST_RETRY_MS = 1_000L
        const val MAX_RETRY_MS = 8_000L
        const val DRAIN_TIMEOUT_MS = 4_000L
        const val MAX_RESUMED_BUFFERS = 128
        val PERMANENT_FAILURES = setOf(
            "cancelled", "not_installed", "unauthorized", "protocol", "no_continuous",
            "govorun_1", "govorun_3", "govorun_4", "govorun_6", "govorun_8",
        )
    }
}
