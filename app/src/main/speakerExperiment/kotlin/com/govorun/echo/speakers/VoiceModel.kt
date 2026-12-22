package com.govorun.echo.speakers

import android.content.Context
import android.net.Uri
import com.govorun.echo.NetworkPolicy
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** Only an explicitly requested public model download can open a connection. */
internal object VoiceModel {
    const val SIZE = 26_485_264L
    private const val HASH = "c4947caf150b8502fdd75bbe4089b971ab1ec42e90ee3ba547faca2cde44d9ee"
    private const val SOURCE = "https://github.com/k2-fsa/sherpa-onnx/releases/download/speaker-recongition-models/3dspeaker_speech_eres2net_sv_en_voxceleb_16k.onnx"
    private val lock = Mutex()

    private fun path(context: Context) = File(context.noBackupFilesDir, "eres2net-voxceleb-$HASH.onnx")

    fun verified(file: File): Boolean {
        if (file.length() != SIZE) return false
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(65536)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                digest.update(bytes, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) } == HASH
    }

    suspend fun installed(context: Context): File? = withContext(Dispatchers.IO) {
        path(context).takeIf { it.isFile && verified(it) }
    }

    /** Partial, oversized or untrusted inputs never reach native inference. */
    fun stage(input: InputStream, target: File, check: () -> Unit, progress: (Long) -> Unit) {
        val temp = File(target.parentFile, target.name + ".part")
        try {
            var size = 0L
            temp.outputStream().use { out ->
                val buffer = ByteArray(65536)
                while (true) {
                    check()
                    val n = input.read(buffer)
                    if (n < 0) break
                    size += n
                    require(size <= SIZE)
                    out.write(buffer, 0, n)
                    progress(size)
                }
                out.fd.sync()
            }
            require(verified(temp))
            check()
            check(temp.renameTo(target))
        } finally {
            temp.delete()
        }
    }

    suspend fun install(context: Context, uri: Uri?, progress: (Long) -> Unit): File =
        withContext(Dispatchers.IO) {
            lock.withLock {
                val target = path(context)
                val job = currentCoroutineContext()
                if (uri == null) {
                    NetworkPolicy.request(SOURCE) { connection ->
                        connection.connectTimeout = 12_000
                        connection.readTimeout = 15_000
                        connection.useCaches = false
                        check(connection.responseCode == 200 && connection.url.protocol == "https")
                        connection.inputStream.use { stage(it, target, job::ensureActive, progress) }
                    }
                } else {
                    require(uri.scheme == "content")
                    NetworkPolicy.withFolderAccess(uri.authority) { access ->
                        checkNotNull(context.contentResolver.openInputStream(uri)).use {
                            stage(it, target, { job.ensureActive(); access() }, progress)
                        }
                    }
                }
                target
            }
        }
}
