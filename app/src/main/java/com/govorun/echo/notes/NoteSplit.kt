package com.govorun.echo.notes

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.util.UUID

/**
 * Takes a joined note apart into the notes it was made of. The joined note keeps a passport of its parts (their text,
 * name, start, tags, which pieces of sound are theirs and where their words begin); the sound is not recompressed, the pieces
 * just go back to their notes, so a split gives the same folders as before the join: meta.json, text.txt, segments.json, chunks/.
 */
internal object NoteSplit {
    /** Only while nothing was added to the joined note: its sound is exactly the parts' sound. */
    fun canSplit(meta: JSONObject): Boolean {
        val parts = meta.optJSONArray("parts") ?: return false
        if (parts.length() < 2 || meta.has("appendFromMs") || meta.optString("state") != NoteStore.STATE_DONE) return false
        val owned = (0 until parts.length()).flatMap { i -> parts.getJSONObject(i).optJSONArray("files")?.let { f -> (0 until f.length()).map { f.getString(it) } }.orEmpty() }.toSet()
        val audio = meta.optJSONObject("audio")?.keys()?.asSequence()?.toSet().orEmpty()
        return owned == audio
    }

    /** The ids of the notes that came back, or null if this note cannot be split. */
    fun split(
        root: File,
        id: String,
        staging: File = root,
    ): List<String>? = synchronized(NoteStore) {
        val dir = File(root, id)
        val meta = runCatching { JSONObject(File(dir, "meta.json").readText()) }.getOrNull() ?: return null
        if (!canSplit(meta)) return null
        val work = Files.createTempDirectory(staging.toPath(), ".split-").toFile()
        val published = mutableListOf<File>()
        val made = try {
            val prepared = prepare(root, dir, meta, work)
            prepared.forEach { id ->
                val destination = File(root, id)
                check(!destination.exists())
                Files.move(File(work, id).toPath(), destination.toPath(), ATOMIC_MOVE)
                published += destination
            }
            prepared
        } catch (_: Exception) {
            published.forEach { it.deleteRecursively() }
            return null
        } finally {
            work.deleteRecursively()
        }
        NoteStore.remove(dir)
        made
    }

    private fun prepare(root: File, dir: File, meta: JSONObject, work: File): List<String> {
        val parts = meta.getJSONArray("parts")
        val phrases = NoteStore.readPhrases(dir)
        val tagsOfJoined = meta.optJSONArray("tags")
        val archived = meta.optBoolean("archived")
        val made = mutableListOf<String>()
        val added = CaptureAttachment.entries(dir).associateBy(File::getName).toMutableMap()
        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            val wanted = part.optString("id")
            val noteId = if (wanted.isNotEmpty() && File(wanted).name == wanted && wanted !in made && !File(root, wanted).exists()) wanted
                         else "${System.currentTimeMillis()}-${UUID.randomUUID().toString().take(8)}"
            val target = File(work, noteId).apply { mkdirs() }
            File(target, "chunks").mkdirs()
            val audio = JSONObject()
            val files = part.optJSONArray("files") ?: JSONArray()
            for (k in 0 until files.length()) {
                val name = files.getString(k)
                val ms = meta.getJSONObject("audio").optLong(name)
                val newName = "%03d.%s".format(k, name.substringAfterLast('.'))
                com.govorun.echo.UserFiles.linkOrCopy(File(dir, "chunks/$name"), File(target, "chunks/$newName"))
                audio.put(newName, ms)
            }
            part.optJSONObject("attachments")?.let { owned ->
                owned.keys().forEach { original ->
                    added.remove(owned.getString(original))?.let { CaptureAttachment.copyEntry(it, target, original) }
                }
            }
            File(target, "text.txt").writeText(part.optString("text"))
            val offset = part.optLong("offsetMs")
            val end = offset + part.optLong("audioMs")
            val own = phrases.filter { it.startMs >= offset && it.startMs < end }.map { it.shifted(-offset) }
            if (own.isNotEmpty()) NoteStore.writePhrases(target, own)
            val tags = part.optJSONArray("tags")?.takeIf { it.length() > 0 } ?: tagsOfJoined
            NoteStore.writeMeta(
                target,
                JSONObject()
                    .put("state", NoteStore.STATE_DONE)
                    .put("mode", part.optString("mode").ifEmpty { "note" })
                    .put("startedAtMs", part.optLong("startedAtMs"))
                    .put("durationMs", part.optLong("durationMs"))
                    .put("bytes", 0)
                    .put("audio", audio)
                    .put("archived", archived)
                    .apply { part.optLong("modifiedAtMs").takeIf { it > part.optLong("startedAtMs") }?.let { put("modifiedAtMs", it) } }
                    .apply {
                        part.optJSONArray("appends")?.takeIf { it.length() > 0 }?.let { put("appends", it) }
                        part.optJSONArray("parts")?.let { put("parts", it) }
                        part.optJSONObject("fair")?.let { put("fair", it) }
                        part.optString("about").takeIf(String::isNotBlank)?.let { put("about", it) }
                    }
                    .apply { if (tags != null && tags.length() > 0) put("tags", tags) }
                    .apply { part.optString("title").takeIf { it.isNotBlank() }?.let { put("title", it).also { if (part.optBoolean("titleAuto")) put("titleAuto", true) } } },
            )
            made += noteId
        }
        added.values.forEach { entry ->
            val position = CaptureAttachment.position(entry)
            val owner = if (position == null) 0 else (0 until parts.length()).lastOrNull {
                parts.getJSONObject(it).optLong("offsetMs") <= position
            } ?: 0
            val offset = parts.getJSONObject(owner).optLong("offsetMs")
            CaptureAttachment.copyEntry(entry, File(work, made[owner]),
                if (position == null) entry.name else CaptureAttachment.at(entry, (position - offset).coerceAtLeast(0)))
        }
        return made
    }
}
