package com.govorun.echo.ui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import com.govorun.echo.AppEntry
import com.govorun.echo.R
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.speakers.*
import kotlinx.coroutines.*

/** A single user-initiated offline pass, independent of the lifetime of the note screen. */
internal class SpeakerService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active: SpeakerWork.Request? = null

    override fun onBind(intent: Intent?): android.os.IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val request = SpeakerWork.running.value
        if (request == null || request.token != intent?.getLongExtra("request", -1L)) {
            if (active == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent.action == CANCEL) SpeakerWork.stop(request)
        if (active === request) return START_NOT_STICKY
        active = request
        val manager = getSystemService(NotificationManager::class.java)
        try {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.speaker_people),
                NotificationManager.IMPORTANCE_LOW).apply { setSound(null, null); enableVibration(false) })
            val type = if (Build.VERSION.SDK_INT >= 35) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROCESSING
                else ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            startForeground(NOTICE, notification(request, request.progress.value), type)
        } catch (_: RuntimeException) {
            finish(request, R.string.speaker_failed)
            return START_NOT_STICKY
        }
        request.worker = scope.launch {
            var error = R.string.speaker_failed
            var lock: PowerManager.WakeLock? = null
            val updates = launch {
                var last = SystemClock.elapsedRealtime()
                var stage = VoiceStage.SCAN
                request.progress.collect { value ->
                    val now = SystemClock.elapsedRealtime()
                    if (value.stage != stage || now - last >= 5000) {
                        stage = value.stage
                        last = now
                        runCatching { manager.notify(NOTICE, notification(request, value)) }
                    }
                }
            }
            try {
                if (request.cancelled) throw CancellationException()
                lock = getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "echo:voices")
                lock.acquire(60 * 60 * 1000L)
                withContext(Dispatchers.IO) {
                    val note = request.note
                    val dir = NoteStore.noteDir(applicationContext, request.id)
                    val result = SpeakerAnalysis.analyze(dir, note, request.model, { request.progress.value = it }) { headings, lastBreak ->
                        ensureActive()
                        request.preview.value = SpeakerWork.Preview(DraftText.of(note.phrases, headings), lastBreak)
                    }
                    ensureActive()
                    if (result.hasConversation()) {
                        val display = ReplyLayout.withVoices(result).withCutsFrom(request.before)
                        error = R.string.speaker_save_failed
                        ensureActive()
                        SpeakerMarks.save(dir, note, request.before, display)
                        com.govorun.echo.backup.BackupFolder.syncAsync(applicationContext)
                        error = 0
                        runCatching { SpeakerMarks.evict(applicationContext, note) }
                    } else error = R.string.speaker_no_voice
                }
            } catch (_: CancellationException) {
                if (error != 0) error = R.string.action_cancel
            } catch (_: Exception) {
                // Keep the stage-specific message. The source remains untouched.
            } catch (_: LinkageError) {
                error = R.string.speaker_failed
            } finally {
                updates.cancel()
                runCatching { if (lock?.isHeld == true) lock.release() }
                finish(request, error)
            }
        }
        return START_NOT_STICKY
    }

    private fun finish(request: SpeakerWork.Request, error: Int) {
        if (active !== request) return
        active = null
        SpeakerWork.finish(request, error)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        active?.let { SpeakerWork.stop(it) }
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun notification(request: SpeakerWork.Request, status: VoiceStatus): Notification {
        val open = PendingIntent.getActivity(this, NOTICE, AppEntry.note(this, request.id),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val cancel = PendingIntent.getService(this, NOTICE, Intent(this, SpeakerService::class.java)
            .setAction(CANCEL).putExtra("request", request.token).setIdentifier(request.token.toString()),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_recording)
            .setContentTitle(getString(status.label()))
            .setProgress(100, status.percent, status.stage == VoiceStage.RETRY)
            .setContentIntent(open)
            .setOngoing(true).setOnlyAlertOnce(true).setShowWhen(false)
            .addAction(Notification.Action.Builder(null, getString(R.string.action_cancel), cancel).build())
            .build()
    }

    private companion object {
        const val CHANNEL = "speakers"
        const val NOTICE = 85
        const val CANCEL = "cancel_speakers"
    }
}
