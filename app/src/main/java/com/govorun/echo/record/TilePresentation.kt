package com.govorun.echo.record

import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.quicksettings.TileService
import com.govorun.echo.BuildConfig
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Presentation callbacks for the active app and the native Quick Settings dialog. */
internal object TilePresentation {
    data class Pill(val recording: RecordingState.Recording, val hidden: Boolean)

    private val pillState = MutableStateFlow<Pill?>(null)
    val pill = pillState.asStateFlow()
    private val appVisibleState = MutableStateFlow(false)
    val appVisible = appVisibleState.asStateFlow()
    private val lockedStartState = MutableStateFlow<Long?>(null)
    val lockedStart = lockedStartState.asStateFlow()
    var inApp: (((Intent) -> Unit) -> Boolean)? = null
        set(value) {
            field = value
            appVisibleState.value = value != null
        }
    var show: ((TileService) -> Boolean)? = null
    var showPill: ((TileService, RecordingState.Recording) -> Boolean)? = null

    fun requestLockedStart(): Long? {
        if (lockedStartState.value != null) return null
        val request = SystemClock.elapsedRealtimeNanos()
        lockedStartState.value = request
        // Recover if the system never opens the recording window.
        Handler(Looper.getMainLooper()).postDelayed({ releaseLockedStart(request) }, 5_000L)
        return request
    }

    fun releaseLockedStart(request: Long) {
        lockedStartState.compareAndSet(request, null)
    }

    fun trackPill(recording: RecordingState.Recording) {
        if (pillState.value?.recording !== recording) pillState.value = Pill(recording, hidden = false)
    }

    fun hidePill(recording: RecordingState.Recording): Boolean {
        if (RecordingBus.state.value !== recording || RecordingBus.stopping.value) return false
        pillState.value = Pill(recording, hidden = true)
        return true
    }

    fun releasePill() {
        if (pillState.value?.hidden == false) pillState.value = null
    }

    val compactAvailable: Boolean
        get() = BuildConfig.CAPTURE_EXPERIMENT && Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM
}
