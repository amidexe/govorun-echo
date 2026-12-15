package com.govorun.echo.recognition

import android.content.Context
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/** Recognition may pause while the phone is hot or nearly empty; recording never does. */
internal object WorkGatePolicy {
    const val SEVERE_THERMAL = 3
    const val WARM_THERMAL = 2

    /** Fallback when Android does not report the device's first throttling threshold. */
    const val COOL = 0.8f

    /** At this a second of sound takes a second (the pace of speech). */
    const val WARM = 0.9f

    /** At this recognition rests until headroom is back under [COOLED]. */
    const val HOT = 0.95f
    const val COOLED = 0.85f

    /**
     * 1.0 predicts severe throttling. On some devices even an idle, cool phone reports over 0.9.
     * Map the device's LIGHT threshold to the start of our ramp. Keep the same hard stop and
     * apply the same scale while cooling, or an idle phone could wait for an unreachable reading.
     */
    fun thermalLoad(prediction: Float, light: Float): Float {
        if (!(light > COOL && light < HOT) || prediction >= HOT) return prediction
        if (prediction <= light) return minOf(prediction, COOL)
        return COOL + (prediction - light) * (HOT - COOL) / (HOT - light)
    }

    /**
     * How long to wait before the next second of sound: 0 when cool, growing smoothly to a second at [WARM] and to three at
     * [HOT], null to rest. Without a headroom reading (NaN) the coarse thermal status decides.
     */
    fun chunkDelayMs(
        headroom: Float,
        status: Int,
    ): Long? =
        when {
            status >= SEVERE_THERMAL || headroom >= HOT -> null
            headroom >= WARM -> 1_000L + Math.round((headroom - WARM) / (HOT - WARM) * 2_000f)
            status >= WARM_THERMAL -> 1_000L
            headroom >= COOL -> Math.round((headroom - COOL) / (WARM - COOL) * 1_000f).toLong()
            else -> 0L
        }

    /** The battery at 40 °C: the pace of speech; at 45 °C (fast charging in a warm room): rest until it is under 40 again. */
    const val BATTERY_WARM_TENTHS = 400
    const val BATTERY_HOT_TENTHS = 450
    const val MIN_BATTERY_PERCENT = 15

    /** A foreground catch-up gets one rest between provider passes. Background files rest before every second. */
    fun saverRest(shortCapture: Boolean, chunksSent: Long): Boolean =
        !shortCapture || (chunksSent > 0 && chunksSent * com.govorun.echo.notes.NoteStore.BYTES_PER_SECOND % SHORT_FILE_BYTES == 0L)

    fun delayMs(headroom: Float, status: Int, batteryTenths: Int, saverRest: Boolean): Long? {
        val base = chunkDelayMs(headroom, status) ?: return null
        return when {
            batteryTenths >= BATTERY_HOT_TENTHS -> null
            batteryTenths >= BATTERY_WARM_TENTHS || saverRest -> maxOf(base, 1_000L)
            else -> base
        }
    }

    fun allowed(
        thermalStatus: Int,
        batteryPercent: Int,
        charging: Boolean,
    ): Boolean = thermalStatus < SEVERE_THERMAL && (charging || batteryPercent !in 0 until MIN_BATTERY_PERCENT)
}

/** Why recognition is waiting, so the screen can say so instead of just sitting there. */
object RecognitionStatus {
    const val HOT = "hot"
    const val LOW_BATTERY = "low_battery"

    /** Not paused: going at the pace of speech so a warm phone does not get hot. */
    const val WARM = "warm"
    const val SAVER = "saver"

    /** A file waits while a recording goes on: the recording is what the person is doing now. */
    const val RECORDING = "recording"

    /** Waits while [busy] is true, saying so; the reason goes back to none after. */
    suspend fun holdWhile(busy: () -> Boolean) {
        if (!busy()) return
        pausedReason.value = RECORDING
        try {
            while (busy()) kotlinx.coroutines.delay(1_000)
        } finally {
            if (pausedReason.value == RECORDING) pausedReason.value = null
        }
    }
    val pausedReason = MutableStateFlow<String?>(null)
}

internal class WorkGate(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val power = context.getSystemService(PowerManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)

    suspend fun awaitAllowed() {
        try {
            while (true) {
                val thermal = power?.currentThermalStatus ?: 0
                val percent = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
                val charging = battery?.isCharging == true
                if (WorkGatePolicy.allowed(thermal, percent, charging)) return
                val reason = if (thermal >= WorkGatePolicy.SEVERE_THERMAL) RecognitionStatus.HOT else RecognitionStatus.LOW_BATTERY
                if (RecognitionStatus.pausedReason.value == null) {
                    com.govorun.echo.Journal.add(
                        appContext,
                        com.govorun.echo.Journal.RECOGNITION,
                        appContext.getString(if (reason == RecognitionStatus.HOT) com.govorun.echo.R.string.journal_gate_hot else com.govorun.echo.R.string.journal_gate_low),
                    )
                }
                RecognitionStatus.pausedReason.value = reason
                delay(RECHECK_MS)
            }
        } finally {
            RecognitionStatus.pausedReason.value = null
        }
    }

    /**
     * Before each second of a long file goes to Govorun, paced the way games keep a phone cool: by Android's thermal headroom
     * (0 cold, 1 where the system starts throttling), slowing down well before it, not after the phone is hot. Recognition is
     * background work and need not be fast: an hour in a quarter of an hour on a cool phone beats three minutes on a hot one.
     */
    suspend fun paceChunk(saverRest: Boolean) {
        val percent = battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
        val status = power?.currentThermalStatus ?: 0
        if (!WorkGatePolicy.allowed(status, percent, battery?.isCharging == true)) return awaitAllowed()
        val headroom = headroom()
        val temperature = batteryTenths()
        val saving = saverRest && power?.isPowerSaveMode == true
        val wait = WorkGatePolicy.delayMs(headroom, status, temperature, saving)
        val now = System.currentTimeMillis()
        if (now - loggedAt > 15_000L) {
            loggedAt = now
            android.util.Log.i("WorkGate", "event=pace headroom=$lastHeadroom light=$lightThreshold status=$status battery=${temperature / 10.0} saver=$saving waitMs=$wait")
        }
        if (wait == null) {
            // Near the limit: rest until it has cooled well below it, so the pace does not flap at the edge.
            RecognitionStatus.pausedReason.value = RecognitionStatus.HOT
            while (headroom() >= WorkGatePolicy.COOLED || (power?.currentThermalStatus ?: 0) >= WorkGatePolicy.WARM_THERMAL ||
                batteryTenths() >= WorkGatePolicy.BATTERY_WARM_TENTHS) delay(RECHECK_MS)
            return awaitAllowed()
        }
        RecognitionStatus.pausedReason.value = when {
            wait <= 0 -> null
            saving && temperature < WorkGatePolicy.BATTERY_WARM_TENTHS && status < WorkGatePolicy.WARM_THERMAL &&
                !(headroom >= WorkGatePolicy.WARM) -> RecognitionStatus.SAVER
            else -> RecognitionStatus.WARM
        }
        if (wait > 0) delay(wait)
    }

    private var loggedAt = 0L

    /** The battery's own temperature in tenths of a degree, from Android's sticky battery broadcast. */
    private fun batteryTenths(): Int =
        runCatching {
            appContext.registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        }.getOrDefault(0)
    private var headroomAt = 0L
    private var lastHeadroom = Float.NaN
    private var lightThreshold = Float.NaN

    /** Android answers this at most about once a second; asked more often it says NaN, so the last answer is kept for 2 s. */
    private fun headroom(): Float {
        val now = android.os.SystemClock.elapsedRealtime()
        if (headroomAt == 0L || now - headroomAt >= 2_000L) {
            headroomAt = now
            lastHeadroom = runCatching { power?.getThermalHeadroom(10) ?: Float.NaN }.getOrDefault(Float.NaN)
            if (Build.VERSION.SDK_INT >= 35) {
                lightThreshold = runCatching {
                    power?.thermalHeadroomThresholds?.get(PowerManager.THERMAL_STATUS_LIGHT)
                }.getOrNull() ?: Float.NaN
            }
        }
        return WorkGatePolicy.thermalLoad(lastHeadroom, lightThreshold)
    }

    private companion object {
        const val RECHECK_MS = 15_000L
    }
}

/** One worker, one note at a time. Only the audio without a confirmed stream needs the file worker. */
internal class NoteQueue(
    scope: CoroutineScope,
    private val transcriber: Transcriber,
    private val waitForGate: suspend () -> Unit,
    private val onChange: () -> Unit,
    private val onNoteDone: (String) -> Unit = {},
) {
    private class Job(
        val noteId: String,
        val live: (() -> LiveTake?)?,
        /** A recording or a short file: never asked to step aside. A long import is, however early it stands in the queue. */
        val quick: Boolean,
    )

    private val inFlight = ConcurrentHashMap<String, AtomicInteger>()
    private val pending = AtomicInteger(0)

    // Fresh recordings first: a note just recorded never waits behind an hour-long import, which steps aside and goes on after it.
    private val urgent = Channel<Job>(Channel.UNLIMITED)
    private val channel = Channel<Job>(Channel.UNLIMITED)

    @Volatile private var working: Job? = null

    @Volatile private var workingUrgent = false

    val isIdle: Boolean get() = pending.get() == 0

    fun isWorking(noteId: String): Boolean = (inFlight[noteId]?.get() ?: 0) > 0

    init {
        scope.launch {
            while (true) {
                val job =
                    urgent.tryReceive().getOrNull()
                        ?: kotlinx.coroutines.selects.select {
                            urgent.onReceive { it }
                            channel.onReceive { it }
                        }
                working = job
                workingUrgent = job.quick
                var again = false
                try {
                    // The sound is made safe and playable first; recognition, live or from the file, comes after.
                    transcriber.archiveEarly(job.noteId)
                    val live = job.live?.invoke()
                    val result = live?.ready()
                    if (result != null) {
                        transcriber.finishWithText(job.noteId, result.text, result.phrases, fromLive = true)
                    } else {
                        waitForGate()
                        again = !transcriber.recognizeNote(job.noteId, live, fresh = job.live != null)
                    }
                    if (!again) onNoteDone(job.noteId)
                } finally {
                    RecognitionStatus.pausedReason.value = null
                    working = null
                    inFlight[job.noteId]?.decrementAndGet()
                    pending.decrementAndGet()
                    // It gave way to a recording: it goes on right after the recordings, before other imports.
                    if (again) enqueue(job.noteId, null, urgent = true, quick = false)
                    onChange()
                }
            }
        }
    }

    /** A note that just stopped recording; [live] waits for the streamed text, null means use the file. It goes first. */
    fun submit(
        noteId: String,
        live: (() -> LiveTake?)? = null,
    ) {
        enqueue(noteId, live, urgent = true)
    }

    private fun enqueue(
        noteId: String,
        live: (() -> LiveTake?)?,
        urgent: Boolean,
        quick: Boolean = urgent,
    ) {
        if (quick) working?.takeIf { !workingUrgent && it.noteId != noteId }?.let { transcriber.yieldTo(it.noteId) }
        inFlight.getOrPut(noteId) { AtomicInteger(0) }.incrementAndGet()
        if (pending.incrementAndGet() > 1) transcriber.markQueued(noteId)
        (if (urgent) this.urgent else channel).trySend(Job(noteId, live, quick))
        onChange()
    }

    /** Retry or crash recovery. */
    fun requeue(
        noteId: String,
        urgent: Boolean = false,
    ) {
        if ((inFlight[noteId]?.get() ?: 0) > 0) return
        enqueue(noteId, null, urgent)
    }
}
