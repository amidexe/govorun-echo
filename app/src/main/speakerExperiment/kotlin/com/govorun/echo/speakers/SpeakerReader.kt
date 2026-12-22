package com.govorun.echo.ui

import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.adamglin.PhosphorIcons
import com.adamglin.phosphoricons.Regular
import com.adamglin.phosphoricons.regular.Users
import com.adamglin.phosphoricons.regular.Trash
import com.govorun.echo.R
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.speakers.*
import com.product.ui.*
import kotlinx.coroutines.*

@Composable
internal fun rememberSpeakerPane(
    note: NoteStore.Entry, actions: NotesActions, active: Boolean, dismiss: () -> Unit,
): SpeakerPane? {
    if (note.state != NoteStore.STATE_DONE || note.appending || note.archiving ||
        note.audio.isEmpty() || note.phrases.isEmpty() || note.phrases.any { it.words.isEmpty() && it.text.isNotBlank() }) return null
    return key(note.id, note.phrases, note.audio) {
        SpeakerReader(note, actions, active, dismiss)
    }
}

@Composable
private fun SpeakerReader(
    note: NoteStore.Entry, actions: NotesActions, active: Boolean, dismiss: () -> Unit,
): SpeakerPane? {
    val context = LocalContext.current
    val app = context.applicationContext
    val scope = rememberCoroutineScope()
    var feedback by remember { mutableIntStateOf(0) }
    var saved by remember { mutableStateOf<Dialogue?>(null) }
    var current by remember { mutableStateOf<Dialogue?>(null) }
    var loaded by remember { mutableStateOf(false) }
    var analyzing by remember { mutableStateOf(false) }
    val request by SpeakerWork.running.collectAsState()
    val finished by SpeakerWork.finished.collectAsState()
    val own = request?.takeIf { it.matches(note) }
    val latest = if (active && own != null && own.before == null) own.preview.collectAsState().value else null
    // Keep a stable page while new breaks are far below it. A reopened reader
    // always starts at the latest snapshot. Completion bypasses this buffer.
    var shown by remember(own, active) { mutableStateOf(latest) }
    if (shown == null && latest != null) SideEffect { shown = latest }
    val preview = shown ?: latest
    val pending = remember(preview, latest) {
        if (preview == null || latest == null || latest === preview) null
        else PendingBreaks(preview.lastBreak) { shown = latest }
    }
    var options by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<SpeakerEdit?>(null) }
    var saving by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf(false) }
    val enoughWords = remember { note.phrases.sumOf { it.words.size } >= 2 }
    fun toast(id: Int) = Toast.makeText(context, id, Toast.LENGTH_SHORT).show()
    LaunchedEffect(finished) {
        val done = finished?.takeIf { it.id == note.id }
        if (!loaded || done?.error == 0) {
            val (stored, cached) = withContext(Dispatchers.IO) {
                val dir = NoteStore.noteDir(app, note.id)
                val existing = runCatching { SpeakerMarks.read(dir, note) }.getOrNull()
                // Preserve previously completed previews. Opening a note never starts the encoder.
                val old = if (existing == null && !note.hasSpeakerMarks)
                    SpeakerMarks.cached(app, note)?.takeIf { it.hasConversation() } else null
                existing to old?.let(ReplyLayout::withVoices)
            }
            saved = stored
            current = stored ?: cached
            loaded = true
            if (done?.error == 0 && stored != null) actions.onChanged()
        }
        if (done != null && SpeakerWork.finished.compareAndSet(done, null)) {
            feedback = if (done.error == R.string.action_cancel) 0 else done.error
        }
    }
    if (!enoughWords) return null
    if (!loaded) return if (note.hasSpeakerMarks) SpeakerPane.Loading else null
    val reading = remember(current) { current?.forReading() }
    fun persist(edited: Dialogue?) {
        if (saving) return
        // Edits target the visible reply. Keep the saved word boundaries even
        // when a single visible phrase spans several manual corrections.
        val restored = if (reading === current) edited else edited?.withCutsFrom(current)
        val value = restored?.takeUnless { it.turns.size == 1 && it.names.isEmpty() }
        saving = true
        val before = saved
        // A confirmed change must finish even if the reader leaves composition.
        // Keep the draft and the sheet on a failed write, so it cannot look saved.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val ok = withContext(NonCancellable + Dispatchers.IO) {
                val stored = runCatching {
                    SpeakerMarks.save(NoteStore.noteDir(app, note.id), note, before, value)
                }.isSuccess
                if (stored) {
                    runCatching { SpeakerMarks.evict(app, note) }
                    com.govorun.echo.backup.BackupFolder.syncAsync(app)
                }
                stored
            }
            saving = false
            if (ok) {
                saved = value
                current = value
                editing = null
                actions.onChanged()
            } else toast(R.string.speaker_save_failed)
        }
    }
    if (analyzing) SpeakerSheet({ analyzing = false }) { file ->
        analyzing = false
        feedback = 0
        if (!SpeakerWork.start(app, note, file, saved)) toast(R.string.speaker_busy)
    }
    val dialog = reading ?: remember { ReplyLayout.fromText(note.phrases.flatMap { it.words }) }
    val ids = remember(dialog) { dialog?.turns?.map { it.speaker }?.filter { it >= 0 }?.distinct()?.sorted().orEmpty() }
    val starts = remember(dialog) {
        var i = 0
        dialog?.turns?.map { val start = i; i += it.words.size; start }.orEmpty()
    }
    val labels = remember(ids, context) {
        ids.associateWith { context.getString(R.string.speaker_name, it + 1) }
    }
    val model = remember(dialog, labels, current == null) {
        when {
            dialog == null -> null
            current == null -> DraftText.of(note.phrases, dialog.headings())
            else -> DraftText.conversation(note.phrases, dialog, labels::getValue)
        }
    }
    fun label(id: Int) = dialog?.names?.get(id) ?: labels[id] ?: if (id < 0) context.getString(R.string.speaker_unknown)
        else context.getString(R.string.speaker_name, id + 1)
    val target = editing
    if (dialog != null && target != null) {
        val people = remember(dialog, labels) { ids.associateWith(::label) }
        SpeakerName(target, dialog, people, saving, { if (!saving) editing = it }, ::persist)
    }
    if (options) ProductSheet(stringResource(R.string.speaker_people), { options = false }) {
        if (ids.isNotEmpty()) ProductRowGroup {
            for (id in ids) ProductRow(title = label(id),
                modifier = Modifier.clickable { options = false; editing = SpeakerEdit.Rename(id) },
                trailing = {
                    BarAction(PhosphorIcons.Regular.Trash, stringResource(R.string.speaker_remove_person, label(id)),
                        MaterialTheme.colorScheme.onSurfaceVariant) {
                        options = false
                        editing = SpeakerEdit.Remove(id)
                    }
                })
        }
        if (dialog == null || ids.isEmpty()) Button({ options = false; analyzing = true }, Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.speaker_analyze))
        }
        if (current != null && dialog != null) {
            if (saved == null) Button({ options = false; persist(dialog) }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.speaker_commit))
            }
            TextButton({ options = false; removing = true }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.speaker_remove), color = MaterialTheme.colorScheme.error)
            }
        }
    }
    if (removing) AlertDialog(
        onDismissRequest = { removing = false },
        title = { Text(stringResource(R.string.speaker_confirm_remove)) },
        text = { Text(stringResource(R.string.speaker_keep_original)) },
        confirmButton = { TextButton({
            removing = false
            if (saved != null) persist(null) else {
                current = null
                scope.launch(Dispatchers.IO) { SpeakerMarks.evict(app, note) }
            }
        }) { Text(stringResource(R.string.speaker_remove)) } },
        dismissButton = { TextButton({ removing = false }) { Text(stringResource(R.string.action_cancel)) } },
    )
    val menuTitle = when {
        own != null -> R.string.speaker_stop
        current != null -> R.string.speaker_people
        else -> R.string.speaker_analyze
    }
    val menu = ProductMenuAction(PhosphorIcons.Regular.Users, stringResource(menuTitle)) {
        dismiss()
        if (!saving) when (menuTitle) {
            R.string.speaker_stop -> own?.let(SpeakerWork::stop)
            R.string.speaker_people -> options = true
            else -> analyzing = true
        }
    }
    val indicator: (@Composable () -> Unit)? = when {
        own != null -> { { SpeakerProgress(own, preview != null) } }
        feedback != 0 -> { {
            Text(stringResource(feedback), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        } }
        else -> null
    }
    return SpeakerPane(menu, model, preview?.text, pending, indicator, rename = { i ->
        val index = starts.binarySearch(i)
        if (!saving && own == null && dialog != null && index >= 0) editing = SpeakerEdit.label(dialog, index)
    }, edit = { i ->
        val index = starts.binarySearch(i)
        if (!saving && own == null && index >= 0) editing = SpeakerEdit.Choose(index)
    })
}
