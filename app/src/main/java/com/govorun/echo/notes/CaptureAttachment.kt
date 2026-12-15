package com.govorun.echo.notes

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

internal data class CaptureAttachment(val positionMs: Long, val file: File) {
    val isImage: Boolean get() = file.extension != "txt"

    companion object {
        private val extensions = setOf("png", "jpg", "txt")

        fun entries(dir: File): List<File> = attachmentDir(dir).listFiles().orEmpty()
            .sortedWith(compareBy(::receivedAt, File::getName))

        fun position(entry: File): Long? = entry.name.substringBefore('_').toLongOrNull()

        fun receivedAt(entry: File): Long =
            entry.name.substringAfter('_', "").substringBefore('_').toLongOrNull() ?: entry.lastModified()

        fun copyEntry(source: File, note: File, name: String = source.name) {
            require(File(name).name == name && name != "." && name != "..")
            check(source.exists())
            val target = File(attachmentDir(note), name)
            check(!target.exists() && source.copyRecursively(target)) { "attachment_copy_failed" }
            check(target.setLastModified(source.lastModified()))
        }

        fun at(source: File, positionMs: Long): String = "${positionMs}_${source.name.substringAfter('_', source.name)}"

        fun attachmentDir(dir: File) = File(dir, "attachments")

        fun exists(dir: File): Boolean {
            val folder = attachmentDir(dir)
            return folder.exists() && folder.list()?.isNotEmpty() != false
        }

        fun read(dir: File): List<CaptureAttachment> =
            entries(dir).flatMap { entry ->
                val position = position(entry) ?: return@flatMap emptyList()
                val files = if (entry.isDirectory) entry.listFiles().orEmpty().sortedBy(File::getName) else listOf(entry)
                files.filter { it.isFile && it.extension in extensions }.map { CaptureAttachment(position, it) }
            }.sortedBy(CaptureAttachment::positionMs)

        fun editQuote(dir: File, attachment: CaptureAttachment, text: String) = synchronized(NoteStore) {
            check(!attachment.isImage && attachment in read(dir) && !File(dir, "undo").exists())
            val stamp = attachment.file.lastModified()
            com.govorun.echo.UserFiles.replaceText(attachment.file, text, durable = true)
            attachment.file.setLastModified(stamp)
            NoteChanges.signal()
        }

        fun save(
            context: Context,
            positionMs: Long,
            extension: String,
            destinationNote: () -> File?,
            write: (FileOutputStream) -> Unit,
        ) {
            val receivedAt = System.currentTimeMillis()
            val temporary = File.createTempFile("attachment-", ".part", context.cacheDir)
            try {
                FileOutputStream(temporary).use { out ->
                    write(out)
                    out.fd.sync()
                }
                check(temporary.length() > 0)
                synchronized(NoteStore) {
                    val note = checkNotNull(destinationNote())
                    check(note.isDirectory)
                    val folder = File(note, "attachments")
                    check(folder.isDirectory || folder.mkdir())
                    val destination = File(folder, "${positionMs}_${receivedAt}_${UUID.randomUUID()}.$extension")
                    Files.move(temporary.toPath(), destination.toPath(), StandardCopyOption.ATOMIC_MOVE)
                    NoteChanges.signal()
                }
            } finally {
                temporary.delete()
            }
        }
    }
}
