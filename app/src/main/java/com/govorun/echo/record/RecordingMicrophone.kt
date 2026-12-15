package com.govorun.echo.record

import android.app.AppOpsManager
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.govorun.echo.AppSettings
import com.govorun.echo.Journal
import com.govorun.echo.R

/** Owns the current input, optional Bluetooth route and temporary media focus.
 * Never changes mode or volume. Android's actual input is checked before any buffer is saved.
 */
internal class RecordingMicrophone(
    context: Context,
    preference: String,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val audio = context.getSystemService(AudioManager::class.java)
    private val appOps = context.getSystemService(AppOpsManager::class.java)
    private val packageName = context.packageName
    private val handler = Handler(Looper.getMainLooper())
    private val playback = RecordingPlayback(AppSettings.pauseMusic(context))
    private data class Candidate(val device: MicrophoneDevice, val input: AudioDeviceInfo?, val communication: AudioDeviceInfo? = null)
    @Volatile private var available = emptyList<Candidate>()
    private val choice = MicrophoneChoice(preference == AppSettings.MICROPHONE_HEADSET, emptyList())
    @Volatile private var target: MicrophoneDevice? = null
    @Volatile private var activeTarget: MicrophoneDevice? = null
    @Volatile private var activeInput: AudioDeviceInfo? = null
    @Volatile private var activeRecord: AudioRecord? = null
    @Volatile private var closed = false
    private var routeActive = false
    private var communicationId: Int? = null
    private var fallbackReported = false
    // Keep this input stable until manual pause/stop. A music conflict is not a broken headset.
    private var protectBluetooth = false
    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) = refresh()
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) = refresh()
    }
    private val modes = AudioManager.OnModeChangedListener {
        if (it != AudioManager.MODE_NORMAL && target?.type in BLUETOOTH) fallback() else refresh()
    }
    private val communication = AudioManager.OnCommunicationDeviceChangedListener { refresh() }

    init {
        audio.registerAudioDeviceCallback(devices, handler)
        audio.addOnModeChangedListener(context.mainExecutor, modes)
        audio.addOnCommunicationDeviceChangedListener(context.mainExecutor, communication)
    }

    private fun enumerate(): List<Candidate> {
        val inputs = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).toList()
        val mode = audio.mode
        val communication = if (mode == AudioManager.MODE_NORMAL && !protectBluetooth)
            audio.availableCommunicationDevices else emptyList()
        val result = inputs.filter {
            it.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO && (!protectBluetooth || it.type !in BLUETOOTH) &&
                MicrophoneChoice.usable(it.type, mode)
        }
            .map { Candidate(MicrophoneDevice(it.id, it.type), it) }.toMutableList()
        // Some headsets expose an input only after the communication route opens.
        communication.filter { sink ->
            MicrophoneChoice.needsCommunication(sink.type, communicationId == sink.id, inputs.any { matches(it, sink) })
        }.forEach { sink ->
            result += Candidate(MicrophoneDevice(sink.id, sink.type), inputs.firstOrNull { matches(it, sink) }, sink)
        }
        return result
    }

    @Synchronized private fun refresh() {
        if (closed || !routeActive) return
        available = enumerate()
        val old = target
        target = choice.current(available.map { it.device })
        if (old != target) {
            clearCommunication()
            if (!protectBluetooth && old?.phone == false && target?.phone == true) reportFallback()
            if (target?.phone == false) fallbackReported = false
        }
    }

    @Synchronized private fun fallback(failed: MicrophoneDevice? = target) {
        if (closed || !routeActive || target != failed) return
        val external = target?.phone == false
        clearCommunication()
        available = enumerate()
        target = choice.fallback(available.map { it.device })
        if (external && target?.phone == true) reportFallback()
    }

    private fun reportFallback() {
        if (!fallbackReported) {
            fallbackReported = true
            val message = if (protectBluetooth) R.string.microphone_music_fallback else R.string.journal_microphone_fallback
            Journal.add(appContext, Journal.RECORDING, appContext.getString(message))
            if (protectBluetooth) handler.post {
                android.widget.Toast.makeText(appContext, message, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    @Synchronized private fun requestCommunication(device: AudioDeviceInfo): Boolean {
        if (closed || protectBluetooth || target?.id != device.id || audio.mode != AudioManager.MODE_NORMAL) return false
        if (communicationId == device.id && audio.communicationDevice?.id == device.id) return true
        return runCatching { audio.setCommunicationDevice(device) }.getOrDefault(false).also { accepted ->
            if (accepted) communicationId = device.id
        }
    }

    @Synchronized private fun clearCommunication() {
        if (communicationId != null) {
            communicationId = null
            runCatching { audio.clearCommunicationDevice() }
        }
    }

    /** Called on the capture worker, including after audio-server errors. Never waits on the UI thread. */
    fun open(bufferBytes: Int, cancelled: () -> Boolean): AudioRecord? {
        synchronized(this) {
            if (closed || cancelled()) return null
            // Android can create a silenced recorder and publish its configuration later.
            // Check explicit denials before interrupting playback. Android still enforces the actual permission.
            if (!routeActive) {
                val op = appOps.unsafeCheckOpRawNoThrow(AppOpsManager.OPSTR_RECORD_AUDIO, android.os.Process.myUid(), packageName)
                if (op == AppOpsManager.MODE_IGNORED || op == AppOpsManager.MODE_ERRORED) return null
            }
            playback.start(audio)
            routeActive = true
        }
        while (!closed && !cancelled()) {
            refresh()
            val selected = target ?: return null
            val candidate = available.firstOrNull { it.device == selected } ?: continue
            fun stale() = closed || cancelled() || target != selected
            fun protectMusic() = synchronized(this) {
                if (!stale()) {
                    protectBluetooth = true
                    refresh()
                }
            }
            if (selected.type in BLUETOOTH && !playback.canOpenBluetooth(audio, ::stale)) {
                protectMusic()
                continue
            }
            var input = candidate.input
            val communication = candidate.communication
            if (communication != null) {
                if (!requestCommunication(communication)) {
                    fallback(selected)
                    continue
                }
                val deadline = SystemClock.elapsedRealtime() + BLUETOOTH_WAIT_MS
                while (!closed && !cancelled() && target == selected && SystemClock.elapsedRealtime() < deadline) {
                    input = audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { matches(it, communication) }
                    if (audio.communicationDevice?.id == communication.id && input != null) break
                    Thread.sleep(50)
                }
                if (closed || cancelled()) return null
                if (target != selected) continue
                if (audio.communicationDevice?.id != communication.id || input == null) {
                    fallback(selected)
                    continue
                }
            }
            if (input == null) {
                if (selected.phone) return null
                fallback(selected)
                continue
            }
            val record = Microphone.open(bufferBytes, input) {
                if (selected.type in BLUETOOTH && !playback.readyToSelect(audio)) protectMusic()
                !stale()
            }
            if (record == null) {
                if (stale()) continue
                if (selected.phone) return null
                fallback(selected)
                continue
            }
            val deadline = SystemClock.elapsedRealtime() + INPUT_WAIT_MS
            while (!closed && !cancelled() && target == selected && !routedTo(record, input) && SystemClock.elapsedRealtime() < deadline) Thread.sleep(25)
            if (!closed && !cancelled() && target == selected && routedTo(record, input)) {
                // Startup can include a transient system route: none of that queued sound belongs in the note.
                val discard = ByteArray(bufferBytes)
                var remaining = bufferBytes * 8
                while (remaining > 0) {
                    val read = record.read(discard, 0, discard.size, AudioRecord.READ_NON_BLOCKING)
                    if (read <= 0) break
                    remaining -= read
                }
                activeTarget = selected
                activeInput = input
                activeRecord = record
                if (selected.phone) synchronized(this) {
                    if (protectBluetooth && !closed && target == selected) reportFallback()
                }
                return record
            }
            runCatching { record.stop() }
            record.release()
            if (closed || cancelled()) return null
            if (selected.phone && target == selected) return null
            fallback(selected)
        }
        return null
    }

    /** If Android overrules the preference, drop the buffer and reopen on the session's chosen input. */
    fun accepts(record: AudioRecord): Boolean =
        !closed && target == activeTarget && activeInput?.let { routedTo(record, it) } == true

    @Synchronized
    fun releaseRoute() {
        routeActive = false
        protectBluetooth = false
        fallbackReported = false
        target = null
        activeRecord = null
        activeTarget = null
        activeInput = null
        clearCommunication()
        playback.end()
    }

    override fun close() {
        synchronized(this) {
            if (closed) return
            closed = true
            runCatching { activeRecord?.stop() }
            releaseRoute()
            runCatching { audio.unregisterAudioDeviceCallback(devices) }
            runCatching { audio.removeOnModeChangedListener(modes) }
            runCatching { audio.removeOnCommunicationDeviceChangedListener(communication) }
        }
    }

    companion object {
        private const val BLUETOOTH_WAIT_MS = 5_000L
        private const val INPUT_WAIT_MS = 1_500L
        private val BLUETOOTH = setOf(AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET)

        private fun matches(input: AudioDeviceInfo, output: AudioDeviceInfo): Boolean =
            input.type == output.type && (input.address == output.address || input.address.isEmpty() || output.address.isEmpty())

        private fun routedTo(record: AudioRecord, input: AudioDeviceInfo): Boolean =
            runCatching { record.routedDevice?.let { it.id == input.id || (input.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.type == input.type) } == true }.getOrDefault(false)
    }
}
