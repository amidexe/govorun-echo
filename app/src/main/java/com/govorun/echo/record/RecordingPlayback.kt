package com.govorun.echo.record

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build

/** One decision per active interval. Reopening an input must not pause a player twice. */
internal class RecordingPlayback(private val pauseMusic: Boolean) {
    private var started = false
    @Volatile private var abandon: (() -> Unit)? = null

    fun start(audio: AudioManager) {
        if (started || !pauseMusic) return
        val mode = runCatching { audio.mode }.getOrNull() ?: return
        start(mode, { audio.isMusicActive }, { requestPause(audio) })
    }

    internal fun start(
        mode: Int,
        playing: () -> Boolean,
        request: () -> (() -> Unit)?,
    ) {
        if (started || !pauseMusic || mode != AudioManager.MODE_NORMAL) return
        started = true
        if (runCatching(playing).getOrDefault(false)) abandon = runCatching(request).getOrNull()
    }

    /** A granted focus request can precede the player's pause. Only wait on the capture
     * worker when about to open a Bluetooth microphone, including a late connection. */
    fun canOpenBluetooth(audio: AudioManager, cancelled: () -> Boolean): Boolean =
        canOpenBluetooth({ mediaPlaying(audio) }, { bluetoothOutput(audio) }, cancelled) { Thread.sleep(it) }

    private fun mediaPlaying(audio: AudioManager) = audio.isMusicActive ||
        audio.activePlaybackConfigurations.any { it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA }

    // Route negotiation can take seconds. A previously idle player can restart while we wait.
    fun readyToSelect(audio: AudioManager): Boolean =
        readyToSelect({ mediaPlaying(audio) }, { bluetoothOutput(audio) })

    internal fun readyToSelect(playing: () -> Boolean, bluetooth: () -> Boolean): Boolean =
        runCatching { !playing() || !bluetooth() }.getOrDefault(false)

    internal fun canOpenBluetooth(
        playing: () -> Boolean,
        bluetooth: () -> Boolean,
        cancelled: () -> Boolean,
        sleep: (Long) -> Unit,
    ): Boolean {
        if (cancelled()) return false
        val active = runCatching(playing).getOrElse { return false }
        if (!active || !runCatching(bluetooth).getOrDefault(true)) return true
        if (abandon == null) return false
        // A single quiet sample during a transition is not enough. Cap the wait at 250 ms.
        var quiet = false
        repeat(10) {
            sleep(25L)
            if (cancelled()) return false
            val stopped = !runCatching(playing).getOrDefault(true)
            if (quiet && stopped) return true
            quiet = stopped
        }
        return false
    }

    fun end() {
        val release = abandon
        abandon = null
        started = false
        if (release != null) runCatching(release)
    }

    private fun requestPause(audio: AudioManager): (() -> Unit)? {
        val speech = AudioAttributes.Builder()
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .setUsage(AudioAttributes.USAGE_ASSISTANT)
            .build()
        // A new identity for every interval. Only the player decides whether to resume.
        val listener = object : AudioManager.OnAudioFocusChangeListener {
            override fun onAudioFocusChange(focusChange: Int) = Unit
        }
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
            .setAudioAttributes(speech)
            .setOnAudioFocusChangeListener(listener)
            .build()
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return null
        return { audio.abandonAudioFocusRequest(focus) }
    }

    private fun bluetoothOutput(audio: AudioManager): Boolean {
        if (Build.VERSION.SDK_INT < 33) return true
        val music = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
        val outputs = audio.getAudioDevicesForAttributes(music)
        return outputs.isEmpty() || outputs.any { isBluetoothOutput(it.type) }
    }

    companion object {
        fun isBluetoothOutput(type: Int) = when (type) {
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_BLE_BROADCAST -> true
            else -> false
        }
    }
}
