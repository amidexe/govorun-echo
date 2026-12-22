package com.govorun.echo.notes

import java.security.MessageDigest
import org.json.JSONObject

/** A summary refers to the note's stored turn map, never to the live reader. */
internal object BriefVoices {
    fun markdownName(name: String): String = buildString {
        for (c in name) {
            if (c in "\\*_~[]<>\u0060|&!") append('\\')
            append(c)
        }
    }

    const val KEY = "speakerSource"
    val reference = Regex("""(?iu)(?<![\p{L}\p{N}_])собеседник[ \u00a0]+(?:№[ \u00a0]*)?([1-9][0-9]{0,3})(?![\p{L}\p{N}_])""")

    // The fingerprint already covers timed words and audio. Include the turn
    // map but deliberately exclude names so a local rename needs no new task.
    fun stamp(marks: JSONObject?): String? {
        if (marks == null || marks.optInt("version") != 1) return null
        val source = marks.optString("source").takeIf { it.isNotBlank() } ?: return null
        val turns = marks.optJSONArray("starts") ?: return null
        return MessageDigest.getInstance("SHA-256").digest("1:$source:$turns".toByteArray())
            .joinToString("") { "%02x".format(it) }
    }

    /** Keep the saved answer anonymous. Resolve only exact numbered references
     * from the same speaker map, in one pass, including the legacy fields. */
    fun display(summary: NoteItogi, saved: String?, marks: JSONObject?): NoteItogi {
        if (saved == null) return summary
        if (marks == null || saved != stamp(marks)) return summary.copy(fresh = false)
        val names = marks.optJSONObject("names") ?: return summary
        if (names.length() == 0) return summary
        val starts = marks.optJSONArray("starts") ?: return summary
        val used = (0 until starts.length()).mapNotNull { starts.optJSONArray(it)?.optInt(1, -1) }.toSet()
        fun resolve(value: String, markdown: Boolean = false): String = reference.replace(value) { match ->
            val id = match.groupValues[1].toInt() - 1
            val name = names.opt(id.toString()) as? String
            when {
                id !in used || name.isNullOrBlank() || name.length > 64 || name.any(Char::isISOControl) -> match.value
                markdown -> markdownName(name)
                else -> name
            }
        }
        return summary.copy(
            nazvanie = resolve(summary.nazvanie), oChem = resolve(summary.oChem),
            body = resolve(summary.body, markdown = true), glavnoe = summary.glavnoe.map(::resolve),
            dela = summary.dela.map { NoteItogi.Delo(resolve(it.chto), resolve(it.podrobno), resolve(it.kto), resolve(it.srok)) },
            resheniya = summary.resheniya.map(::resolve), voprosy = summary.voprosy.map(::resolve),
        )
    }
}
