package com.govorun.echo.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.net.Uri
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID
import kotlin.math.roundToInt
import org.json.JSONObject

/** Prepares one share off the UI thread, then makes its entire batch visible with one rename. */
internal object SharedImages {
    const val MAX_COUNT = 20
    private const val MAX_INPUT_BYTES = 32L * 1024 * 1024
    private const val MAX_IMAGE_BYTES = 4L * 1024 * 1024
    private const val MAX_NOTE_IMAGE_BYTES = 32L * 1024 * 1024
    private const val MAX_CAPTION = 16_384
    private const val PHOTO_SIDE = 2_048
    private const val SCREENSHOT_SIDE = 3_200

    data class Result(val newNoteId: String?, val kept: Int, val skipped: Int)

    fun accept(
        context: Context,
        uris: List<Uri>,
        positionMs: Long,
        title: String,
        caption: String,
        savedNoteId: String? = null,
        activeNote: () -> File? = { null },
    ): Result {
        val receivedAt = System.currentTimeMillis()
        val work = Files.createTempDirectory(context.cacheDir.toPath(), "shared-images-").toFile()
        try {
            val batch = File(work, "batch").apply { check(mkdir()) }
            var budget = MAX_NOTE_IMAGE_BYTES
            val images = uris.take(MAX_COUNT).mapIndexedNotNull { index, uri ->
                val file = runCatching { prepare(context, uri, work, batch, index) }
                    .onFailure { Log.w("SharedImages", "image_rejected type=${it.javaClass.simpleName}") }
                    .getOrNull() ?: return@mapIndexedNotNull null
                if (file.length() <= budget) {
                    budget -= file.length()
                    file
                } else {
                    check(file.delete())
                    null
                }
            }
            if (images.isEmpty()) return Result(null, 0, uris.size)
            if (caption.isNotBlank()) {
                FileOutputStream(File(batch, "source.txt")).use { out ->
                    out.write(caption.take(MAX_CAPTION).toByteArray())
                    out.fd.sync()
                }
            }

            return synchronized(NoteStore) {
                val current = if (savedNoteId != null) {
                    val target = NoteStore.noteDir(context, savedNoteId)
                    val meta = JSONObject(File(target, "meta.json").readText())
                    check(meta.optString("state") == NoteStore.STATE_DONE && !File(target, "undo").exists())
                    target
                } else activeNote()?.takeIf(File::isDirectory)
                if (current == null) {
                    check(batch.setLastModified(receivedAt))
                    val id = createNote(context, work, batch, title, receivedAt)
                    Result(id, images.size, uris.size - images.size)
                } else {
                    var free = MAX_NOTE_IMAGE_BYTES -
                        CaptureAttachment.read(current).filter(CaptureAttachment::isImage).sumOf { it.file.length() }
                    var kept = 0
                    for (image in images) {
                        if (image.length() <= free) {
                            free -= image.length()
                            kept++
                        } else {
                            check(image.delete())
                        }
                    }
                    if (kept > 0) {
                        check(batch.setLastModified(receivedAt))
                        placeBatch(batch, current, positionMs.coerceAtLeast(0), receivedAt)
                        NoteChanges.signal()
                    }
                    Result(null, kept, uris.size - kept)
                }
            }
        } finally {
            work.deleteRecursively()
        }
    }

    private fun createNote(context: Context, work: File, batch: File, title: String, receivedAt: Long): String {
        val now = System.currentTimeMillis()
        val id = "$now-${UUID.randomUUID().toString().take(8)}"
        val note = File(work, "note").apply { check(mkdir()) }
        placeBatch(batch, note, 0, receivedAt)
        NoteStore.writeMeta(note, JSONObject()
            .put("state", NoteStore.STATE_DONE)
            .put("mode", NoteText.MODE)
            .put("startedAtMs", now)
            .put("modifiedAtMs", now)
            .put("unseen", true)
            .put("title", NoteStore.cleanTitle(title)), touched = false, durable = true)
        Files.move(note.toPath(), File(NoteStore.root(context), id).toPath(), ATOMIC_MOVE)
        NoteChanges.signal()
        return id
    }

    private fun placeBatch(batch: File, note: File, positionMs: Long, receivedAt: Long) {
        val attachments = File(note, "attachments")
        check(attachments.isDirectory || attachments.mkdir())
        val destination = File(attachments, "${positionMs}_${receivedAt}_${UUID.randomUUID()}")
        Files.move(batch.toPath(), destination.toPath(), ATOMIC_MOVE)
    }

    private fun prepare(context: Context, uri: Uri, work: File, batch: File, index: Int): File {
        require(uri.scheme == "content")
        val input = File(work, "input")
        val output = File(work, "output")
        try {
            checkNotNull(context.contentResolver.openInputStream(uri)).use { stream ->
                input.outputStream().use { out ->
                    val buffer = ByteArray(32 * 1024)
                    var bytes = 0L
                    while (true) {
                        val count = stream.read(buffer)
                        if (count < 0) break
                        bytes += count
                        require(bytes <= MAX_INPUT_BYTES) { "image_too_large" }
                        out.write(buffer, 0, count)
                    }
                }
            }
            var lossless = false
            var bitmap = ImageDecoder.decodeBitmap(ImageDecoder.createSource(input)) { decoder, info, _ ->
                lossless = info.mimeType == "image/png"
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val side = if (lossless) SCREENSHOT_SIDE else PHOTO_SIDE
                val scale = (side.toFloat() / maxOf(info.size.width, info.size.height)).coerceAtMost(1f)
                if (scale < 1f) {
                    decoder.setTargetSize((info.size.width * scale).roundToInt().coerceAtLeast(1),
                        (info.size.height * scale).roundToInt().coerceAtLeast(1))
                }
            }
            try {
                lossless = lossless || bitmap.hasAlpha()
                val format = if (lossless) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
                repeat(3) { attempt ->
                    FileOutputStream(output).use { out ->
                        check(bitmap.compress(format, 85, out))
                        out.fd.sync()
                    }
                    if (output.length() in 1..MAX_IMAGE_BYTES) {
                        val file = File(batch, "${index.toString().padStart(3, '0')}.${if (lossless) "png" else "jpg"}")
                        Files.move(output.toPath(), file.toPath(), ATOMIC_MOVE)
                        return file
                    }
                    if (attempt < 2) {
                        val smaller = Bitmap.createScaledBitmap(bitmap, (bitmap.width * .67f).roundToInt().coerceAtLeast(1),
                            (bitmap.height * .67f).roundToInt().coerceAtLeast(1), true)
                        if (smaller !== bitmap) bitmap.recycle()
                        bitmap = smaller
                    }
                }
                error("compressed_image_too_large")
            } finally {
                bitmap.recycle()
            }
        } finally {
            input.delete()
            output.delete()
        }
    }
}
