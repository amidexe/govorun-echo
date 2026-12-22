package com.govorun.echo.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import com.adamglin.PhosphorIcons
import com.adamglin.phosphoricons.Regular
import com.adamglin.phosphoricons.regular.Plus
import com.govorun.echo.R
import com.govorun.echo.speakers.Dialogue

/** A typed name never creates a new voice unless the user chose Add. */
internal sealed interface SpeakerEdit {
    data class Rename(val person: Int, val reply: Choose? = null) : SpeakerEdit
    data class Choose(val turn: Int) : SpeakerEdit {
        fun pick(dialogue: Dialogue, id: Int): Dialogue {
            require(dialogue.turns.any { it.speaker == id && id >= 0 })
            return if (dialogue.turns[turn].speaker == id) dialogue else dialogue.assign(turn, 0, id)
        }
    }
    data class Add(val turn: Int) : SpeakerEdit
    data class Remove(val person: Int) : SpeakerEdit

    companion object {
        fun label(dialogue: Dialogue, index: Int): SpeakerEdit =
            dialogue.turns[index].speaker.let { if (it < 0) Choose(index) else Rename(it, Choose(index)) }

        private val spaces = Regex("[\\s\\p{Z}]+")
        fun clean(value: String) = value.trim().replace(spaces, " ")
        fun duplicate(names: Map<Int, String>, value: String, except: Int?) =
            names.any { (id, name) -> id != except && clean(name).equals(clean(value), ignoreCase = true) }
    }
}

@Composable
internal fun SpeakerName(
    target: SpeakerEdit, dialogue: Dialogue, labels: Map<Int, String>,
    saving: Boolean, change: (SpeakerEdit?) -> Unit, save: (Dialogue) -> Unit,
) {
    val dismiss = { change(null) }
    if (target is SpeakerEdit.Remove) {
        AlertDialog(
            onDismissRequest = dismiss,
            title = { Text(stringResource(R.string.speaker_remove_person, labels.getValue(target.person))) },
            text = { Text(stringResource(R.string.speaker_keep_turns)) },
            confirmButton = {
                TextButton({ save(dialogue.withoutPerson(target.person)) }) {
                    Text(stringResource(R.string.speaker_remove_action), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.action_cancel)) } },
        )
        return
    }
    val choice = when (target) {
        is SpeakerEdit.Choose -> target
        is SpeakerEdit.Rename -> target.reply
        else -> null
    }
    val chooseOnly = target is SpeakerEdit.Choose
    val person = (target as? SpeakerEdit.Rename)?.person
    val initial = person?.let { dialogue.names[it] }.orEmpty()
    var name by remember(target) { mutableStateOf(TextFieldValue(initial, TextRange(0, initial.length))) }
    val focus = remember { FocusRequester() }
    val value = SpeakerEdit.clean(name.text)
    val duplicate = value.isNotBlank() && SpeakerEdit.duplicate(labels, value, person)
    val canSave = !saving && value.isNotBlank() && !duplicate && value != initial && (initial.isNotEmpty() || value != labels[person])
    fun submit() {
        if (!canSave) return
        when (target) {
            is SpeakerEdit.Rename -> save(dialogue.rename(target.person, value))
            is SpeakerEdit.Add -> save(dialogue.addPerson(target.turn, value))
            else -> return
        }
    }
    AlertDialog(
        onDismissRequest = dismiss,
        title = {
            Text(stringResource(when {
                choice != null -> R.string.speaker_assign
                person == null -> R.string.speaker_new_person
                else -> R.string.speaker_rename
            }))
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (!chooseOnly) {
                    OutlinedTextField(
                        name, { input ->
                            val clean = input.text.filterNot(Char::isISOControl).take(64)
                            name = if (clean == input.text) input else input.copy(text = clean)
                        },
                        label = if (choice == null) null else ({ Text(stringResource(R.string.speaker_name_in_note)) }),
                        placeholder = { Text(person?.let { labels[it] } ?: stringResource(R.string.speaker_first_name)) },
                        singleLine = true,
                        readOnly = saving,
                        isError = duplicate,
                        supportingText = if (duplicate) ({ Text(stringResource(R.string.speaker_duplicate)) }) else null,
                        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
                        keyboardActions = KeyboardActions(onDone = { submit() }),
                        modifier = Modifier.fillMaxWidth().focusRequester(focus),
                        textStyle = MaterialTheme.typography.bodyLarge,
                    )
                    LaunchedEffect(target) { focus.requestFocus() }
                }
                // A label has a turn as well as a voice. Only a tap on a row
                // changes the turn. Saving the field always renames the voice.
                if (choice != null) {
                    for ((id, title) in labels) {
                        if (id == dialogue.turns[choice.turn].speaker) continue
                        TextButton({ save(choice.pick(dialogue, id)) }, Modifier.fillMaxWidth()) {
                            Text(title, Modifier.fillMaxWidth())
                        }
                    }
                    if (labels.size < 10_000) TextButton(
                        { change(SpeakerEdit.Add(choice.turn)) }, Modifier.fillMaxWidth()
                    ) {
                        Icon(PhosphorIcons.Regular.Plus, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text(stringResource(R.string.speaker_add_person), Modifier.weight(1f))
                    }
                }
            }
        },
        confirmButton = {
            if (!chooseOnly) TextButton(::submit, enabled = canSave) {
                Text(stringResource(if (person == null) R.string.action_add else R.string.action_save))
            }
        },
        dismissButton = { TextButton(dismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
