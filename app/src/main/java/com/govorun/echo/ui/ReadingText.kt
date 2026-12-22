package com.govorun.echo.ui

import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.contextmenu.builder.item
import androidx.compose.foundation.text.contextmenu.data.ProcessTextKey
import androidx.compose.foundation.text.contextmenu.data.TextContextMenuKeys
import androidx.compose.foundation.text.contextmenu.modifier.appendTextContextMenuComponents
import androidx.compose.foundation.text.contextmenu.modifier.filterTextContextMenuComponents
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.adamglin.PhosphorIcons
import com.adamglin.phosphoricons.Regular
import com.adamglin.phosphoricons.regular.Pause
import com.adamglin.phosphoricons.regular.Play
import com.govorun.echo.R
import com.govorun.echo.formatDuration
import com.govorun.echo.notes.CaptureAttachment
import com.govorun.echo.notes.CutModel
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.notes.WordFix
import com.govorun.echo.playback.NotePlayer

/**
 * A note's text to read and listen to. It is Android's own read-only text: a long press takes a word, the handles stretch the
 * selection, and the menu over it copies it and, in a settled note, offers «Исправить»: the words chosen are typed anew in a small
 * window, where ▶ plays them again, and a note that was playing goes on from where it stopped. With timed words a tap on a word
 * plays from it, the word being spoken is lit and kept in view, and each paragraph has its time on the left.
 */
@Composable
internal fun ReadingText(
    note: NoteStore.Entry,
    player: NotePlayer.State?,
    actions: NotesActions,
    style: TextStyle,
    /** The search the note was opened from, while it is shown: its words lit, the current one brighter and kept in view. */
    find: FindInNote? = null,
    /** Whether the text keeps the spoken word in view; false once the person scrolled away to read ahead (TextCard). */
    follow: Boolean = true,
    attachments: List<CaptureAttachment> = emptyList(),
    speakers: SpeakerPane? = null,
    /** A word or a minute was tapped to play: the text follows the sound again. */
    onFollow: () -> Unit = {},
) {
    val context = LocalContext.current
    val timed = note.phrases.isNotEmpty() && note.audio.isNotEmpty()
    val model = speakers?.preview ?: speakers?.model ?: remember(note.phrases, note.text, timed) { noteText(note) }
    val quoteHeight = captureQuoteHeight()
    val (imageLines, quoteLines) = with(LocalDensity.current) {
        val line = style.lineHeight.toPx()
        kotlin.math.ceil(captureRowHeight.toPx() / line).toInt().coerceAtLeast(1) to
            kotlin.math.ceil(quoteHeight.toPx() / line).toInt().coerceAtLeast(1)
    }
    val labelStyle = if (model.labels.isEmpty()) null else SpanStyle(
        // Use the same ink as the words. Geist needs the matching variable
        // font family as well as a nominal weight to actually draw semibold.
        fontFamily = MaterialTheme.typography.titleSmall.fontFamily,
        fontWeight = MaterialTheme.typography.titleSmall.fontWeight,
    )
    val badges = if (labelStyle == null) emptyMap() else rememberSpeakerBadges(model, style)
    val media = remember(model, attachments, imageLines, quoteLines, labelStyle, badges) {
        CaptureTranscriptLayout(model, attachments, imageLines, quoteLines, labelStyle, badges)
    }
    val dialogue = model.labels.isNotEmpty()
    val timeStyle = MaterialTheme.typography.labelMedium
    val density = LocalDensity.current
    val lastTime = model.timeMarks.lastOrNull()?.second ?: 0L
    val timeWidth = if (dialogue && (lastTime >= 3_600_000L || density.fontScale > 1f)) {
        val measurer = androidx.compose.ui.text.rememberTextMeasurer()
        remember(measurer, timeStyle, lastTime, density) {
            val sample = formatDuration(lastTime).map { if (it.isDigit()) '8' else it }.joinToString("")
            val pixels = measurer.measure(sample, timeStyle, softWrap = false).size.width
            maxOf(40.dp, with(density) { pixels.toDp() })
        }
    } else 40.dp
    val gutter = if (timed) timeWidth + 12.dp else 0.dp
    // A settled note whose text is the words shown, one after another: the fix lands exactly on them.
    val fixable =
        remember(model, note.text, note.state, note.appending, note.archiving) {
            note.state == NoteStore.STATE_DONE && !note.appending && !note.archiving && model.words.isNotEmpty() &&
                (!timed || CutModel.textFollowsWords(note.text, model.words.map { it.text }))
        }
    val state = remember(model) { TextFieldState(model.text) }
    var layout by remember(model, media) { mutableStateOf<TextLayoutResult?>(null) }
    val position = player?.positionMs?.takeIf { timed }
    val spoken = position?.let { at -> model.words.indexOfLast { it.startMs <= at }.takeIf { it >= 0 } }
    val active = position?.let { at -> model.timeMarks.indexOfLast { it.second <= at }.takeIf { it >= 0 } }
    val notePlayer = remember { NotePlayer.get(context) }
    val focus = LocalFocusManager.current
    val current by rememberUpdatedState(player)
    val act by rememberUpdatedState(actions)
    val voice by rememberUpdatedState(speakers)
    // The words being fixed, how the player stood when the window opened (to stand so again) and whether they were played in it.
    var fixing by remember(note.id) { mutableStateOf<IntRange?>(null) }
    var before by remember(note.id) { mutableStateOf<NotePlayer.State?>(null) }
    var heard by remember(note.id) { mutableStateOf(false) }
    val startFix = { words: IntRange ->
        before = current
        heard = false
        if (current?.playing == true) notePlayer.pause()
        fixing = words
    }
    val endFix = {
        val was = before
        fixing = null
        when {
            was == null -> if (heard) notePlayer.stop()
            heard && was.playing -> act.onPlayFrom(note.id, was.positionMs)
            heard -> notePlayer.cue(note.id, NoteStore.noteDir(context, note.id), note.audio, was.positionMs)
            was.playing -> notePlayer.play()
        }
    }
    // A long note is taller than the screen: keep the word being spoken in view as the audio goes on.
    val requester = remember { BringIntoViewRequester() }
    val margin = with(LocalDensity.current) { 96.dp.toPx() }
    LaunchedEffect(spoken, layout, follow) {
        if (!follow) return@LaunchedEffect
        val result = layout ?: return@LaunchedEffect
        val word = spoken ?: return@LaunchedEffect
        val at = media.visualOffset(model.rangeOf(word).min)
        if (at < result.layoutInput.text.length) requester.bringIntoView(result.getBoundingBox(at).inflate(margin))
    }
    // The find being shown is kept in view as the arrows step through them.
    val shownFind = find?.let { it.finds.getOrNull(it.current)?.range }
    LaunchedEffect(shownFind, layout) {
        val result = layout ?: return@LaunchedEffect
        val range = shownFind ?: return@LaunchedEffect
        val at = media.visualOffset(range.min)
        if (at < result.layoutInput.text.length) requester.bringIntoView(result.getBoundingBox(at).inflate(margin))
    }
    val lit by rememberUpdatedState(spoken)
    val highlight = MaterialTheme.colorScheme.primaryContainer
    val found = MaterialTheme.colorScheme.tertiaryContainer
    val foundNow = MaterialTheme.colorScheme.tertiary.copy(alpha = 0.45f)
    val fixLabel = stringResource(R.string.fix_title)
    val assignLabel = stringResource(R.string.speaker_assign)
    val selectAllLabel = stringResource(android.R.string.selectAll)
    val processors = remember { runCatching { context.packageManager.queryIntentActivities(Intent(Intent.ACTION_PROCESS_TEXT).setType("text/plain"), 0) }.getOrDefault(emptyList()) }
    // A long meeting may have hundreds of timestamps. Compose only the ones
    // near the viewport. The text itself stays whole for selection and search.
    val track = speakers?.preview != null || (speakers?.model != null && model.timeMarks.size > 60)
    var band by remember(note.id, track) { mutableStateOf(0..0) }
    val view = LocalView.current
    val viewport = if (!track) Modifier else Modifier.onGloballyPositioned { coordinates ->
        val height = view.height.coerceAtLeast(1)
        // Saved dialogues can have a mark on every line. Keep one extra
        // band above and below the window, without composing three full screens.
        val step = if (dialogue) (height / 3).coerceAtLeast(1) else height
        val top = (-coordinates.positionInWindow().y).toInt().coerceAtLeast(0) / step * step
        band = (top - step).coerceAtLeast(0)..(top + height + 2 * step)
    }
    Box(Modifier.fillMaxWidth().then(viewport)) {
        BasicTextField(
            state = state,
            modifier =
                Modifier
                    .padding(start = gutter)
                    .fillMaxWidth()
                    .bringIntoViewRequester(requester)
                    .drawBehind {
                        val result = layout ?: return@drawBehind
                        val length = result.layoutInput.text.length
                        lit?.let { media.visualRange(model.rangeOf(it)) }?.let { range -> if (range.max <= length) drawPath(result.getPathForRange(range.min, range.max), highlight) }
                        // The search's words over the spoken one: they are what was asked for.
                        find?.let { f ->
                            f.finds.forEachIndexed { k, it ->
                                val range = media.visualRange(it.range)
                                if (range.max <= length) drawPath(result.getPathForRange(range.min, range.max), if (k == f.current) foundNow else found)
                            }
                        }
                        if (badges.isNotEmpty()) {
                            for (i in firstVisibleMark(result, media, model, if (track) band.first else 0) until model.labels.size) {
                                val label = model.labels[i]
                                val line = result.getLineForOffset(media.visualOffset(label.start))
                                val top = result.getLineTop(line)
                                if (track && top > band.last) break
                                badges[label]?.draw(this, result.getLineLeft(line), (top + result.getLineBottom(line)) / 2)
                            }
                        }
                    }.pointerInput(model, timed, media) {
                        // A tap, seen before the text takes it: it plays from the word and leaves any selection; a long press goes on
                        // to the text, which selects.
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) { waitForUpOrCancellation(PointerEventPass.Initial) } ?: return@awaitEachGesture
                            if ((up.position - down.position).getDistance() > viewConfiguration.touchSlop) return@awaitEachGesture
                            up.consume()
                            focus.clearFocus()
                            val result = layout ?: return@awaitEachGesture
                            if (!timed) return@awaitEachGesture
                            val line = result.getLineForVerticalPosition(up.position.y)
                            if (up.position.x < result.getLineLeft(line) || up.position.x > result.getLineRight(line)) return@awaitEachGesture
                            val offset = media.textOffset(result.getOffsetForPosition(up.position))
                            val label = model.labelAt(offset)
                            if (label != null && voice?.preview == null) {
                                voice?.rename?.invoke(label.word)
                                return@awaitEachGesture
                            }
                            val hit = model.wordAround(offset) ?: return@awaitEachGesture
                            // A printed dash can share its end with the first spoken word.
                            val word = if (dialogue && model.words[hit].text == "—" &&
                                hit < model.words.lastIndex && model.rangeOf(hit + 1).start == offset) hit + 1 else hit
                            onFollow()
                            act.onPlayFrom(note.id, model.words[word].startMs)
                        }
                    }.filterTextContextMenuComponents {
                        it.key != TextContextMenuKeys.SelectAllKey && it.key !is ProcessTextKey
                    }
                    .appendTextContextMenuComponents {
                        // Android's menu is copy, select all, then the apps that work on a selected text (read aloud, translate):
                        // «Исправить» goes right after copy, in the first row, and the rest follow it.
                        val selection = state.selection
                        val chosen = model.wordsIn(selection)
                        val pane = speakers?.takeIf { it.preview == null }
                        if (pane != null && chosen != null && model.inOneTurn(chosen)) {
                            item(key = AssignSpeaker, label = assignLabel) {
                                close()
                                focus.clearFocus()
                                pane.edit(chosen.first)
                            }
                        }
                        if (fixable && chosen != null) {
                            item(key = FixWords, label = fixLabel) {
                                close()
                                focus.clearFocus()
                                startFix(chosen)
                            }
                        }
                        if (state.selection.length < state.text.length) item(key = SelectAll, label = selectAllLabel) { state.edit { this.selection = TextRange(0, length) } }
                        if (!selection.collapsed) {
                            processors.forEach { app ->
                                item(key = app.activityInfo.name, label = app.loadLabel(context.packageManager).toString()) {
                                    close()
                                    val send =
                                        Intent(Intent.ACTION_PROCESS_TEXT)
                                            .setType("text/plain")
                                            .setClassName(app.activityInfo.packageName, app.activityInfo.name)
                                            .putExtra(Intent.EXTRA_PROCESS_TEXT, model.text.substring(selection.min, selection.max))
                                            .putExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, true)
                                    runCatching { context.startActivity(send) }
                                }
                            }
                        }
                    },
            readOnly = true,
            outputTransformation = media.transformation,
            textStyle = style.copy(color = MaterialTheme.colorScheme.onSurface),
            cursorBrush = SolidColor(Color.Transparent),
            onTextLayout = { result -> layout = result()?.takeIf { it.layoutInput.text.length == media.visualLength } },
        )
        val result = layout
        if (timed && result != null) {
            val pending = speakers?.pending
            if (pending != null && pending.afterWord in model.words.indices) {
                val offset = media.visualOffset(model.rangeOf(pending.afterWord).min)
                val y = result.getLineTop(result.getLineForOffset(offset))
                if (y <= band.last) LaunchedEffect(pending) { pending.apply() }
            }
            // Skip offscreen turns before asking Compose for their line positions.
            val marks = model.timeMarks
            val first = firstVisibleMark(result, media, model, if (track) band.first else 0)
            for (index in first until marks.size) {
                val (offset, ms) = marks[index]
                val y = result.getLineTop(result.getLineForOffset(media.visualOffset(offset))).toInt()
                if (track && y > band.last) break
                Text(
                    formatDuration(ms),
                    modifier =
                        Modifier
                            .offset { IntOffset(0, y) }
                            .width(timeWidth)
                            .padding(top = 3.dp)
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onFollow(); actions.onPlayFrom(note.id, ms) },
                    style = timeStyle,
                    color = if (index == active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            media.rows.forEach { row ->
                val y = result.getLineTop(result.getLineForOffset(row.visualStart)).toInt()
                CaptureAttachmentBlocks(
                    row.items, note, actions.onPlayFrom,
                    Modifier.offset { IntOffset(0, y) }.padding(start = gutter),
                )
            }
        }
    }
    fixing?.let { range ->
        val shown = model.words.subList(range.first, range.last + 1).map { it.text }
        val piecePlaying = player?.playing == true && player.rangeEndMs != null
        FixWordsDialog(
            words = shown.joinToString(" "),
            playing = piecePlaying,
            onListen =
                if (!timed) {
                    null
                } else {
                    {
                        if (piecePlaying) {
                            notePlayer.pause()
                        } else {
                            // The words are heard in their phrase, as Govorun split the speech: one word alone is too short to tell.
                            val first = model.words[range.first]
                            val last = model.words[range.last]
                            val from = note.phrases.firstOrNull { p -> p.words.any { it === first } }?.startMs ?: first.startMs
                            val to = note.phrases.lastOrNull { p -> p.words.any { it === last } }?.endMs ?: last.endMs
                            actions.onPlayPieces(note.id, listOf(from to to), from, note.audio.sumOf { it.ms })
                            heard = true
                        }
                    }
                },
            onDone = { typed ->
                if (WordFix.tokens(typed) != shown) actions.edits.fix(note.id, range.first, shown, typed)
                endFix()
            },
            onDismiss = endFix,
        )
    }
}

private fun firstVisibleMark(result: TextLayoutResult, media: CaptureTranscriptLayout, model: DraftText, top: Int): Int {
    if (top == 0) return 0
    val line = result.getLineForVerticalPosition(top.toFloat())
    val start = media.textOffset(result.getLineStart(line))
    val index = model.timeMarks.binarySearchBy(start) { it.first }
    return if (index >= 0) index else -index - 1
}

private object AssignSpeaker
private object FixWords

private object SelectAll

/**
 * The words chosen, to be typed anew: all of them selected, so typing replaces them; an empty field takes them away. ▶ plays the
 * phrase they are in once more.
 */
@Composable
private fun FixWordsDialog(
    words: String,
    playing: Boolean,
    onListen: (() -> Unit)?,
    onDone: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var value by remember { mutableStateOf(TextFieldValue(words, TextRange(0, words.length))) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.fix_title)) },
        text = {
            OutlinedTextField(
                value,
                { value = it },
                Modifier.fillMaxWidth().focusRequester(focus),
                textStyle = MaterialTheme.typography.bodyLarge,
                maxLines = 6,
                trailingIcon =
                    onListen?.let { listen ->
                        {
                            IconButton(onClick = listen) {
                                Icon(if (playing) PhosphorIcons.Regular.Pause else PhosphorIcons.Regular.Play, contentDescription = stringResource(if (playing) R.string.action_pause else R.string.fix_listen))
                            }
                        }
                    },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                keyboardActions = KeyboardActions(onDone = { onDone(value.text) }),
            )
        },
        confirmButton = { TextButton(onClick = { onDone(value.text) }) { Text(stringResource(R.string.action_done)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}
