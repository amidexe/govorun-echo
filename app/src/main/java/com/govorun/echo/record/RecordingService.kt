package com.govorun.echo.record

import android.Manifest
import android.app.Notification
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioRecord
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import com.govorun.echo.AppSettings
import com.govorun.echo.Journal
import com.govorun.echo.R
import com.govorun.echo.recognition.NoteQueue
import com.govorun.echo.recognition.Transcriber
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors
import com.govorun.echo.notes.ContinuousArchive
import com.govorun.echo.notes.NoteImport
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.notes.NoteTrash
import com.govorun.echo.CAPTURE_STOP_CAP
import com.govorun.echo.CapturePurpose

/** Records PCM chunks, recognizes them through Govorun, and stops when the queue is empty. */
class RecordingService : Service() {
    @Volatile private var stopReason: String? = null
    @Volatile private var capMs = NOTE_CAP_MS
    @Volatile private var startedAtWall = System.currentTimeMillis()
    @Volatile private var currentMode = MODE_NOTE
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val callbackExecutor = Executors.newSingleThreadExecutor()
    private lateinit var transcriber: Transcriber
    private val finishing = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private lateinit var queue: NoteQueue
    @Volatile private var recognition: CaptureRecognition? = null
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var appendBaseMs: Long? = null
    @Volatile private var worker: Thread? = null
    @Volatile private var nextCapture: CaptureStart? = null
    private var capturePause = CapturePause()
    private var captureRequest: String? = null
    private var destroyed = false
    @Volatile private var inputSession: RecordingMicrophone? = null
    private var captureWakeLock: PowerManager.WakeLock? = null
    private var queueWakeLock: PowerManager.WakeLock? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val (engine, jobs) = recordingQueue(this, scope, {
            worker != null && RecordingBus.pausedAt.value == null
        }, ::onQueueChanged)
        transcriber = engine
        queue = jobs
    }

    override fun onStartCommand(
        intent: Intent?,
        flags: Int,
        startId: Int,
    ): Int {
        // A notification action belongs to the recording that created it.
        if (intent?.identifier != null && (worker == null || intent.identifier != startedAtWall.toString())) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            RecordingIntents.ACTION_START -> requestStart(intent)
            RecordingIntents.ACTION_STOP -> {
                val request = intent.getStringExtra(RecordingIntents.EXTRA_CAPTURE_REQUEST)
                if (request != null && (request != captureRequest || worker == null)) {
                    stopIfIdle()
                    return START_NOT_STICKY
                }
                if (worker != null) RecordingBus.stopping.value = true
                else { RecordingBus.state.value = RecordingState.Idle; RecordingBus.stopping.value = false; stopIfIdle() }
                Log.i(TAG, "event=stop_requested")
                stopReason = stopReason ?: STOP_USER
                capturePause.wake()
            }
            RecordingIntents.ACTION_CANCEL_RECORDING -> if (worker != null && !RecordingBus.stopping.value) {
                stopReason = STOP_CANCEL
                RecordingBus.stopping.value = true
                capturePause.wake()
            }
            RecordingIntents.ACTION_TRANSCRIBE -> intent.getStringExtra(RecordingIntents.EXTRA_NOTE_ID)?.let(::requeue)
            RecordingIntents.ACTION_POSTPONE -> intent.getStringExtra(RecordingIntents.EXTRA_NOTE_ID)?.let { transcriber.postpone(it) }
            RecordingIntents.ACTION_RESUME -> resumePending()
            RecordingIntents.ACTION_IMPORT -> intent.data?.let { importFile(it, intent.getBooleanExtra(FileImport.EXTRA_SPEECH_FILTER, false)) }
            RecordingIntents.ACTION_KEEP -> { recognition?.speech?.resume(); cues.clearWarning() }
            RecordingIntents.ACTION_PAUSE_RECORDING ->
                if (canPause() && capturePause.requestPause()) cues.pause(true)
            RecordingIntents.ACTION_CONTINUE_RECORDING -> if (canPause()) capturePause.requestResume()
        }
        return START_NOT_STICKY
    }
    private fun canPause() = RecordingBus.state.value is RecordingState.Recording && !RecordingBus.stopping.value

    private fun requestStart(intent: Intent) {
        val request = RecordingIntents.captureStart(intent)
        if (worker == null) { start(request); return }
        synchronized(NoteStore) {
            val paused = RecordingBus.pausedNote()
            if (paused == null || !capturePause.waitingForResume || request.purpose != CapturePurpose.NOTE ||
                !RecordingIntents.replacesPause(intent, paused) || request.appendTo == paused.noteId) {
                if (request.appendTo != null) android.widget.Toast.makeText(this, R.string.capture_recording_busy, android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            if (request.appendTo != null && !NoteStore.isAppendable(NoteStore.noteDir(this, request.appendTo))) {
                android.widget.Toast.makeText(this, R.string.append_unavailable, android.widget.Toast.LENGTH_SHORT).show()
                return
            }
            nextCapture = request
            RecordingBus.stopping.value = true
            stopReason = stopReason ?: STOP_USER
            capturePause.wake()
        }
    }

    private fun start(request: CaptureStart) {
        val (mode, appendTo, tag, purpose, requestId) = request
        RecordingBus.stopping.value = false
        RecordingBus.state.value = RecordingState.Starting
        startedAtWall = System.currentTimeMillis()
        if (!RecordingNotification.enterForeground(this, notification(recording = true))) {
            RecordingBus.state.value = RecordingState.Failed("foreground_denied", needsVisibleStart = true)
            stopSelf()
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return fail("no_microphone_permission")
        }
        if (filesDir.usableSpace < StopPolicy.MIN_FREE_BYTES) return fail("storage_low")
        stopReason = null
        capturePause = CapturePause()
        captureRequest = requestId
        currentMode = mode
        capMs = when {
            purpose == CapturePurpose.COMMAND -> com.govorun.echo.commands.CommandPolicy.current().maximumRecordingSeconds * 1_000L
            mode == MODE_NOTE -> NOTE_CAP_MS
            else -> LONG_CAP_MS
        }
        val input = RecordingMicrophone(this, AppSettings.microphone(this))
        inputSession = input
        worker = Thread({ beginCapture(input, mode, appendTo, tag, purpose, requestId) }, "echo-capture").also { it.start() }
    }

    private fun beginCapture(input: RecordingMicrophone, mode: String, appendTo: String?, tag: String?, purpose: CapturePurpose, requestId: String?) {
        var record: AudioRecord? = null
        var completed = false
        val startingLock = partialWakeLock("echo:input", 10_000L)
        try {
            record = input.open(BUFFER_BYTES) { stopReason != null }
            if (record == null || record.activeRecordingConfiguration?.isClientSilenced == true) {
                mainHandler.post {
                    worker = null
                    captureRequest = null
                    if (stopReason != null) {
                        RecordingBus.state.value = RecordingState.Discarded
                        RecordingBus.stopping.value = false
                        stopReason = null
                        stopIfIdle()
                    } else fail("microphone_unavailable")
                }
                return
            }
            val prepared = prepareCapture(this, mode, appendTo, tag, purpose)
            appendBaseMs = prepared.appendBaseMs
            capturePrepared(record, prepared, input, purpose, requestId)
            completed = true
        } catch (error: Exception) {
            Log.e(TAG, "event=microphone_start_failed", error)
            recognition?.detach()?.cancel()
            recognition = null
            mainHandler.post {
                worker = null
                captureRequest = null
                nextCapture = null
                if (error is AppendUnavailable) android.widget.Toast.makeText(this, R.string.append_unavailable, android.widget.Toast.LENGTH_SHORT).show()
                fail(if (error is AppendUnavailable) "append_unavailable" else "microphone_unavailable")
            }
        } finally {
            startingLock?.takeIf { it.isHeld }?.release()
            runCatching { record?.stop() }
            runCatching { record?.release() }
            input.close()
            if (inputSession === input) inputSession = null
            if (completed) mainHandler.post(::captureCompleted)
        }
    }

    private fun capturePrepared(record: AudioRecord, prepared: PreparedCapture, input: RecordingMicrophone, purpose: CapturePurpose, requestId: String?) {
        val (noteId, dir, startedAtMs) = prepared
        RecordingBus.liveProblem.value = null
        val recognition = CaptureRecognition(this, dir, purpose)
        this.recognition = recognition
        recognition.start()
        Journal.add(this, Journal.RECORDING, getString(R.string.journal_rec_started, if (currentMode == MODE_NOTE) getString(R.string.journal_mode_note) else getString(R.string.journal_mode_long)))
        captureWakeLock = partialWakeLock("echo:capture", LONG_CAP_MS + WAKE_LOCK_SLACK_MS)
        cues.started()
        capture(record, dir, noteId, startedAtMs, input, purpose, recognition, requestId)
    }

    private fun capture(
        record: AudioRecord,
        dir: File,
        noteId: String,
        startedAtMs: Long,
        input: RecordingMicrophone,
        purpose: CapturePurpose,
        recognition: CaptureRecognition,
        requestId: String?,
    ) {
        val active = RecordingState.Recording(noteId, currentMode, startedAtMs, purpose, requestId)
        val baseMs = appendBaseMs ?: 0L
        RecordingBus.writtenPositionMs = baseMs
        RecordingBus.state.value = active
        if (purpose != CapturePurpose.COMMAND) RecordingNotification.refreshWhenActive(this, active) { notification(recording = true) }
        val archive = ContinuousArchive(dir)
        val result =
            NoteCapture(
                initialRecord = record,
                dir = dir,
                mode = { currentMode },
                capMs = { capMs },
                stopRequested = { stopReason ?: recognition.speech.commandStop(purpose, recognition.session, recognition.dictating) },
                environment = { recordingEnvironment(this) },
                idleMs = { recognition.speech.idleMs(recognition.session) },
                feed = recognition::feed,
                onRecordedBytes = { bytes, peaks ->
                    RecordingBus.writtenPositionMs = baseMs + NoteStore.durationMs(bytes)
                    active.waveform.value = peaks
                },
                onRoute = { type -> Journal.add(this, Journal.RECORDING, getString(R.string.journal_route, Microphone.routeName(this, type))) },
                reopen = { cancelled -> input.open(BUFFER_BYTES, cancelled) },
                acceptsInput = input::accepts,
                onMicRecovered = { Journal.add(this, Journal.RECORDING, getString(R.string.journal_mic_recovered)) },
                archive = archive,
                onSilenced = { now -> mainHandler.post { if (!capturePause.paused) recognition.microphoneSilenced(now) } },
                paused = { recognition.dictating },
                manualPause = capturePause,
                onManualPause = { paused ->
                    if (paused) input.releaseRoute() else {
                        recognition.speech.resume()
                        recognition.microphoneSilenced(false)
                    }
                    recognition.manualPause(paused)
                    if (!paused) mainHandler.post {
                        if (RecordingBus.state.value == active && canPause() && !capturePause.paused) {
                            cues.pause(false)
                        }
                    }
                },
                onResumeFailed = { input.releaseRoute(); cues.resumeFailed(active) },
            ).run(callbackExecutor)
        input.close()
        finish(dir, noteId, startedAtMs, result, archive, purpose)
    }

    private fun finish(
        dir: File,
        noteId: String,
        startedAtMs: Long,
        result: NoteCapture.Result,
        archive: ContinuousArchive?,
        purpose: CapturePurpose,
    ) {
        val durationMs = NoteStore.durationMs(result.bytes)
        captureWakeLock?.takeIf { it.isHeld }?.release()
        captureWakeLock = null
        val capture = recognition
        val session = capture?.detach()
        recognition = null
        val base = appendBaseMs
        appendBaseMs = null
        val cancelled = result.stopReason == STOP_CANCEL
        val hasAttachments = synchronized(NoteStore) {
            RecordingBus.stopping.value = true
            com.govorun.echo.notes.CaptureAttachment.exists(dir)
        }
        RecordingTexts.stopped(this, durationMs, result.stopReason, result.silencedMs, result.pausedMs).forEach { Journal.add(this, Journal.RECORDING, it) }
        if (hasAttachments && base == null && durationMs < MIN_NOTE_MS) {
            session?.cancel()
            archive?.discard()
            NoteStore.updateMeta(dir) {
                put("state", NoteStore.STATE_DONE)
                put("mode", com.govorun.echo.notes.NoteText.MODE)
                put("unseen", true)
                put("durationMs", 0L)
            }
            if (cancelled) {
                NoteTrash.move(NoteStore.root(this), NoteTrash.root(this), listOf(noteId))
                publishCaptureEnd(RecordingState.Discarded)
                cues.stopped()
            } else {
                publishCaptureEnd(RecordingState.Saved(noteId, 0, result.stopReason, purpose))
                cues.saved()
            }
        } else if (durationMs < MIN_NOTE_MS || cancelled || result.stopReason == STOP_COMMAND_NO_SPEECH) {
            session?.cancel()
            if (cancelled && base == null && durationMs >= MIN_NOTE_MS) {
                // «Отмена» on a new recording: its sound is closed as it is, and it waits in the trash unrecognized.
                archive?.finish()
                if (archive != null) ContinuousArchive.seal(dir)
                NoteTrash.moveCancelled(NoteStore.root(this), NoteTrash.root(this), noteId, result.bytes, result.silencedMs)
            } else {
                archive?.discard()
                // Nothing recorded, or a continuation cancelled: a continued note goes back as it was, an empty new one goes.
                if (base != null) NoteStore.putBack(dir) else NoteStore.remove(dir)
            }
            cues.stopped()
            publishCaptureEnd(if (cancelled) RecordingState.Discarded else RecordingState.Failed("too_short"))
        } else {
            NoteStore.updateMeta(dir) {
                put("durationMs", (base ?: 0L) + durationMs)
                put("bytes", optLong("bytes") * (if (base != null) 1 else 0) + result.bytes)
                put("stopReason", result.stopReason)
                put("recordedAtMs", System.currentTimeMillis())
                put("silencedMs", optLong("silencedMs") * (if (base != null) 1 else 0) + result.silencedMs)
                put("state", NoteStore.STATE_RECOGNIZING)
            }
            // Until submit, returning to the app must not enqueue the same note as a recovered file.
            finishing.add(noteId)
            try {
                publishCaptureEnd(RecordingState.Saved(noteId, (base ?: 0L) + durationMs, result.stopReason, purpose))
                Log.i(TAG, "event=state_saved")
                session?.finish()
                cues.saved()
                archive?.finish()
                if (archive != null) ContinuousArchive.seal(dir)
                queue.submit(noteId) { capture?.awaitTake(session, result.bytes, LIVE_END_TIMEOUT_MS) }
            } finally {
                finishing.remove(noteId)
            }
        }
        Log.i(TAG, "event=finished note=$noteId bytes=${result.bytes} reason=${result.stopReason}")
    }
    private fun publishCaptureEnd(state: RecordingState) {
        RecordingBus.state.value = state
        RecordingBus.stopping.value = nextCapture != null
    }

    private fun captureCompleted() {
        if (destroyed) return
        worker = null
        captureRequest = null
        stopReason = null
        val next = nextCapture
        nextCapture = null
        if (next != null) { start(next); return }
        if (!queue.isIdle) RecordingNotification.enterForeground(this, notification(getString(R.string.recognizing_title), recording = false))
        stopIfIdle()
    }

    /** A shared file: its sound is prepared here, then the note waits for Govorun like any other. */
    private fun importFile(uri: android.net.Uri, speechFilter: Boolean) {
        RecordingNotification.enterForeground(this, notification(getString(R.string.recognizing_title), recording = worker != null))
        // Decoding a long file takes minutes; until its note is in the queue the service has work and must not stop.
        importing.incrementAndGet()
        scope.launch {
            try {
                NoteImport.prepare(this@RecordingService, uri, speechFilter)?.let { queue.requeue(it, urgent = NoteImport.isQuick(NoteStore.noteDir(this@RecordingService, it))) }
            } finally {
                importing.decrementAndGet()
                stopIfIdle()
            }
        }
    }

    /** Shared files whose sound is still being decoded. */
    private val importing = java.util.concurrent.atomic.AtomicInteger(0)

    private fun requeue(noteId: String) {
        if (noteId in finishing) return
        RecordingNotification.enterForeground(this, notification(getString(R.string.recognizing_title), recording = worker != null))
        // Busy-waiting: try at once. Otherwise to the queue; a recording or a short file (under 5 min) never waits behind an hour.
        if (queue.isWorking(noteId)) transcriber.retryNow() else queue.requeue(noteId, urgent = NoteImport.isQuick(NoteStore.noteDir(this, noteId)))
    }

    /** After a crash or a reboot: finish whatever was left behind. */
    private fun resumePending() {
        val ids = NoteStore.pendingNoteIds(this, RecordingBus::ownsCapture)
            .filterNot { it in NoteImport.preparing || it in finishing || queue.isWorking(it) }
        if (ids.isNotEmpty()) Journal.add(this, Journal.RECOGNITION, getString(R.string.journal_resume, ids.size))
        RecordingNotification.enterForeground(this, notification(getString(R.string.recognizing_title), recording = worker != null))
        ids.forEach { id ->
            if (RecordingBus.ownsCapture(id)) return@forEach
            if (NoteStore.isAppendable(NoteStore.noteDir(this, id))) {
                // The queue may be compressing this very note right now; only a cut-off one is finished here.
                if (!queue.isWorking(id) && finishing.add(id)) {
                    scope.launch {
                        transcriber.finishArchive(id)
                        finishing.remove(id)
                        stopIfIdle()
                    }
                }
            } else {
                queue.requeue(id, urgent = NoteImport.isQuick(NoteStore.noteDir(this, id)))
            }
        }
        stopIfIdle()
    }

    private fun onQueueChanged() {
        if (queue.isIdle) {
            queueWakeLock?.takeIf { it.isHeld }?.release()
            queueWakeLock = null
            stopIfIdle()
        } else if (queueWakeLock == null) {
            queueWakeLock = partialWakeLock("echo:recognition", QUEUE_WAKE_LOCK_MS)
        }
    }

    private fun stopIfIdle() {
        if (android.os.Looper.myLooper() != mainHandler.looper) {
            mainHandler.post(::stopIfIdle)
            return
        }
        if (worker != null || !queue.isIdle || importing.get() > 0) return
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        destroyed = true
        stopReason = stopReason ?: STOP_USER
        capturePause.wake()
        inputSession?.close()
        recognition?.detach()?.cancel()
        scope.cancel()
        callbackExecutor.shutdown()
        captureWakeLock?.takeIf { it.isHeld }?.release()
        queueWakeLock?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun fail(reason: String) {
        Journal.add(this, Journal.RECORDING, getString(R.string.journal_record_failed, reason))
        RecordingBus.failed(reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }
    private fun notification(title: String = getString(R.string.recording_title), recording: Boolean): Notification =
        RecordingNotification.build(this, title, recording, startedAtWall, recording && cues.warning)

    private val cues by lazy {
        RecordingCues(this, { recognition?.let { it.speech.idleMs(it.session) } ?: 0L }) {
            RecordingNotification.refresh(this, notification(recording = true))
        }
    }

    companion object {
        const val MODE_NOTE = "note"
        const val MODE_LONG = "long"
        const val STOP_USER = "user"
        const val STOP_CAP = CAPTURE_STOP_CAP
        const val STOP_SILENCE = "silence"
        const val STOP_COMMAND_PAUSE = "command_pause"
        const val STOP_COMMAND_NO_SPEECH = "command_no_speech"
        const val STOP_BATTERY = "battery"
        const val STOP_STORAGE = "storage"
        const val STOP_READ_ERROR = "read_error"
        const val STOP_IO_ERROR = "io_error"
        const val STOP_CANCEL = "cancel"
        const val NOTE_CAP_MS = 3 * 60_000L
        const val LONG_CAP_MS = 12 * 60 * 60_000L
        private const val MIN_NOTE_MS = 400L
        private const val LIVE_END_TIMEOUT_MS = 90_000L
        private const val WAKE_LOCK_SLACK_MS = 60_000L
        private const val QUEUE_WAKE_LOCK_MS = 30 * 60_000L
        const val BUFFER_BYTES = 4_096
        private const val TAG = "Echo"

        fun startIntent(
            context: Context,
            mode: String,
            appendTo: String? = null,
            tag: String? = null,
            purpose: CapturePurpose = CapturePurpose.NOTE,
            requestId: String? = null,
            afterPause: RecordingState.Recording? = null,
        ): Intent = RecordingIntents.start(context, mode, appendTo, tag, purpose, requestId, afterPause)

        fun stopIntent(context: Context, requestId: String? = null): Intent = RecordingIntents.stop(context, requestId)
        fun pauseIntent(context: Context, on: Boolean): Intent = RecordingIntents.pause(context, on)
        fun resumeIntent(context: Context): Intent = RecordingIntents.resume(context)
        fun transcribeIntent(context: Context, noteId: String): Intent = RecordingIntents.transcribe(context, noteId)
        fun postponeIntent(context: Context, noteId: String): Intent = RecordingIntents.postpone(context, noteId)
    }
}
