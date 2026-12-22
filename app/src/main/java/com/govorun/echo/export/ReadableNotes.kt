package com.govorun.echo.export

import com.govorun.echo.notes.CommandHistory
import com.govorun.echo.notes.CaptureAttachment
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.notes.NoteText
import org.json.JSONObject
import java.io.File
import java.io.OutputStream
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** A readable export contains the requested text format, its Markdown images and optionally its sound. */
internal object ReadableNotes {
    data class Options(val markdown: Boolean = false, val audio: Boolean = false)
    data class Document(val name: String, val mime: String, val text: ByteArray? = null, val file: File? = null) {
        fun write(output: OutputStream) {
            if (file != null) file.inputStream().use { it.copyTo(output) } else output.write(checkNotNull(text))
        }
    }

    fun eligible(dir: File, meta: JSONObject, options: Options = Options()): Boolean =
        !CommandHistory.isCommand(meta) && meta.optString("state") == NoteStore.STATE_DONE &&
            (File(dir, "text.txt").isFile || (options.markdown && CaptureAttachment.exists(dir)))

    fun matches(meta: JSONObject, tags: Set<String>?): Boolean {
        if (tags == null) return true
        val actual = meta.optJSONArray("tags") ?: return false
        return (0 until actual.length()).any { actual.optString(it) in tags }
    }

    fun documents(dir: File, meta: JSONObject, base: String, options: Options, firstAudioStem: String? = null): List<Document> {
        check(eligible(dir, meta, options)) { "note_unavailable" }
        val text = if (meta.optString("mode") == NoteText.MODE) NoteText.read(dir, meta)
                   else File(dir, "text.txt").takeIf(File::isFile)?.readText().orEmpty()
        val parts = if (options.audio) NoteStore.audioParts(meta) else emptyList()
        val sounds = parts.mapIndexed { index, part ->
            val file = File(dir, "chunks/${part.file}")
            check(file.isFile) { "sound_unavailable" }
            val stem = when {
                index == 0 && firstAudioStem != null -> firstAudioStem
                parts.size == 1 -> base
                else -> "${base}_${index + 1}"
            }
            val name = "$stem.${file.extension}"
            Document(name, com.govorun.echo.audio.AudioFormats.mimeOf(file.extension), file = file)
        }
        val images = mutableListOf<Document>()
        val attachments = if (options.markdown) CaptureAttachment.read(dir).map { attachment ->
            val file = attachment.file
            val block = if (attachment.isImage) {
                val key = UUID.nameUUIDFromBytes(file.relativeTo(dir).invariantSeparatorsPath.toByteArray())
                val name = "${base}_image-$key.${file.extension}"
                images += Document(name, if (file.extension == "png") "image/png" else "image/jpeg", file = file)
                "![Изображение]($name)"
            } else file.readText().lineSequence().joinToString("\n") { line -> if (line.isEmpty()) ">" else "> $line" }
            attachment.positionMs to block
        } else emptyList()
        val body = if (options.markdown) {
            NoteMarkdown.of(meta, text.trim(), sounds.map { it.name }, dir.name, attachments, DialogueMarkdown.read(dir, meta))
        } else text.trim()
        val document = if (options.markdown) Document("$base.md", "text/markdown", body.toByteArray())
                       else Document("$base.txt", "text/plain", body.toByteArray())
        return sounds + images + document
    }

    /** Explicit IDs keep notes created after the selection out of the saved ZIP. */
    fun zip(root: File, ids: List<String>, options: Options, output: OutputStream) {
        require(ids.isNotEmpty() && ids.distinct().size == ids.size)
        val names = HashMap<String, Int>()
        ZipOutputStream(output.buffered()).use { zip ->
            ids.forEach { id ->
                require(File(id).name == id && id != "." && id != "..")
                val dir = File(root, id)
                val meta = JSONObject(File(dir, "meta.json").readText())
                val date = Exporter.uniqueNames(listOf(ExportItem(meta.getLong("startedAtMs"), "", emptyList()))).single()
                val count = (names[date] ?: 0) + 1
                names[date] = count
                documents(dir, meta, if (count == 1) date else "$date-$count", options).forEach { doc ->
                    zip.putNextEntry(ZipEntry(doc.name))
                    doc.write(zip)
                    zip.closeEntry()
                }
            }
        }
    }
}
