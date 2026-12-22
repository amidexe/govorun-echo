package com.govorun.echo.speakers

import com.govorun.echo.notes.NoteStore
import java.io.DataOutputStream
import java.io.File
import java.io.OutputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import org.json.JSONArray
import org.json.JSONObject

/** An annotation refers to the original words. No duplicate transcript, voice print or audio. */
internal object SpeakerMarks {
    const val KEY = "speakerMarks"

    // Only derived word indices, never names, samples or embeddings. A cache miss is harmless.
    private fun cache(context: android.content.Context, note: NoteStore.Entry): File {
        val id = MessageDigest.getInstance("SHA-256").digest(note.id.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(context.cacheDir, "speakers-v2-$id.json")
    }

    fun evict(context: android.content.Context, note: NoteStore.Entry) {
        cache(context, note).delete()
    }

    fun ignore(context: android.content.Context, note: NoteStore.Entry) {
        remember(context, note, Dialogue(listOf(Turn(VoiceGroups.UNKNOWN, note.phrases.flatMap { it.words }))))
    }

    fun cached(context: android.content.Context, note: NoteStore.Entry): Dialogue? = runCatching {
        val file = cache(context, note)
        if (file.length() !in 1..1_048_576) return null
        val raw = JSONObject(file.readText())
        val result = decode(raw, note.phrases.flatMap { it.words }, note.audio) ?: return null
        // Discard stale predictions, preserving opt-outs and all explicitly saved marks.
        result.takeIf { raw.optInt("alignment") == 2 || !it.hasConversation() }
    }.getOrNull()

    fun remember(context: android.content.Context, note: NoteStore.Entry, result: Dialogue) {
        runCatching {
            val value = encode(result.copy(names = emptyMap()), note.phrases.flatMap { it.words }, note.audio)
            val text = value.put("alignment", 2).toString()
            if (text.length <= 1_048_576) cache(context, note).writeText(text)
        }
    }

    private fun fingerprint(words: List<NoteStore.Word>, audio: List<NoteStore.AudioPart>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        DataOutputStream(DigestOutputStream(object : OutputStream() { override fun write(b: Int) = Unit; override fun write(b: ByteArray, off: Int, len: Int) = Unit }, digest)).use { out ->
            out.writeInt(audio.size)
            for (p in audio) {
                out.writeUTF(p.file)
                out.writeLong(p.ms)
            }
            for (w in words) {
                out.writeLong(w.startMs)
                out.writeLong(w.endMs)
                val bytes = w.text.toByteArray()
                out.writeInt(bytes.size)
                out.write(bytes)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun encode(dialogue: Dialogue, words: List<NoteStore.Word>, audio: List<NoteStore.AudioPart>): JSONObject {
        require(words.isNotEmpty() && dialogue.turns.flatMap { it.words } == words)
        val rows = JSONArray()
        var start = 0
        for (turn in dialogue.turns) {
            require(turn.words.isNotEmpty() && turn.speaker in -1..9999)
            rows.put(JSONArray().put(start).put(turn.speaker))
            start += turn.words.size
        }
        val names = JSONObject()
        val used = dialogue.turns.mapTo(hashSetOf()) { it.speaker }
        dialogue.names.forEach { (id, name) ->
            if (id in used && id >= 0) {
                require(name.isNotBlank() && name.length <= 64 && name.none { it.isISOControl() })
                names.put(id.toString(), name)
            }
        }
        return JSONObject().put("version", 1).put("source", fingerprint(words, audio))
            .put("starts", rows).put("names", names)
    }

    fun decode(value: JSONObject, words: List<NoteStore.Word>, audio: List<NoteStore.AudioPart>): Dialogue? =
        runCatching {
            require(value.getInt("version") == 1 && value.getString("source") == fingerprint(words, audio))
            val rows = value.getJSONArray("starts")
            require(rows.length() in 1..words.size)
            val turns = List(rows.length()) { i ->
                val row = rows.getJSONArray(i)
                val start = row.getInt(0)
                val speaker = row.getInt(1)
                val end = if (i == rows.length() - 1) words.size else rows.getJSONArray(i + 1).getInt(0)
                require((i > 0 || start == 0) && end > start && speaker in -1..9999)
                Turn(speaker, words.subList(start, end))
            }
            val names = value.getJSONObject("names")
            val labels = mutableMapOf<Int, String>()
            for (id in turns.map { it.speaker }.distinct()) {
                if (id < 0 || !names.has(id.toString())) continue
                val name = names.getString(id.toString())
                require(name.isNotBlank() && name.length <= 64 && name.none { it.isISOControl() })
                labels[id] = name
            }
            Dialogue(turns, labels)
        }.getOrNull()

    fun read(dir: File, note: NoteStore.Entry): Dialogue? {
        val meta = JSONObject(File(dir, "meta.json").readText())
        val marks = meta.optJSONObject(KEY) ?: return null
        return decode(marks, note.phrases.flatMap { it.words }, note.audio)
    }

    /** Refuse a stale editor, a changed source or an unreadable metadata file. */
    fun save(dir: File, note: NoteStore.Entry, previous: Dialogue?, next: Dialogue?) {
        val words = note.phrases.flatMap { it.words }
        val value = next?.let { encode(it, words, note.audio) }
        synchronized(NoteStore) {
            val meta = JSONObject(File(dir, "meta.json").readText())
            check(dir.name == note.id && meta.getString("state") == NoteStore.STATE_DONE)
            check(NoteStore.audioParts(meta) == note.audio && NoteStore.readPhrases(dir) == note.phrases)
            if (meta.has(KEY)) {
                val old = meta.getJSONObject(KEY)
                check(old.optInt("version") == 1)
                check(decode(old, words, note.audio) == previous)
            } else check(previous == null)
            if (value == null) meta.remove(KEY) else meta.put(KEY, value)
            NoteStore.writeMeta(dir, meta, durable = true)
        }
    }
}
