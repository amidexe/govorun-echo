package com.govorun.echo.speakers

import java.io.Closeable
import java.io.File

/** One local ERes2Net session per analysis. The engine is loaded only on first use. */
internal class VoiceEncoder(model: File) : Closeable {
    private var handle = create(model.absolutePath).also { check(it != 0L) }
    private external fun create(path: String): Long
    private external fun process(handle: Long, samples: FloatArray): FloatArray
    private external fun destroy(handle: Long)

    @Synchronized fun compute(samples: FloatArray): FloatArray {
        check(handle != 0L)
        return process(handle, samples)
    }

    @Synchronized override fun close() {
        if (handle != 0L) destroy(handle)
        handle = 0L
    }

    companion object {
        init { System.loadLibrary("echo_voice") }
    }
}
