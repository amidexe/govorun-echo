package com.govorun.echo.ui

import android.util.Patterns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.insert
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.govorun.echo.R
import com.govorun.echo.formatDuration
import com.govorun.echo.notes.CaptureAttachment
import com.govorun.echo.notes.NoteChanges
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.notes.SharedImages
import com.govorun.echo.playback.NotePlayer
import com.product.ui.ProductTokens
import com.product.ui.ProductModalSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val captureRowHeight = 48.dp
private val quoteLineHeight = 20.sp

@Composable
internal fun captureQuoteHeight() = with(LocalDensity.current) { quoteLineHeight.toDp() * 2 + 16.dp }

private fun captureRows(attachments: List<CaptureAttachment>): List<List<CaptureAttachment>> =
    attachments.groupBy(CaptureAttachment::positionMs).values.flatMap { at ->
        buildList {
            val images = at.filter(CaptureAttachment::isImage)
            if (images.isNotEmpty()) add(images)
            at.filterNot(CaptureAttachment::isImage).forEach { add(listOf(it)) }
        }
    }

@Composable
internal fun rememberCaptureAttachments(note: NoteStore.Entry): List<CaptureAttachment> {
    if (!note.hasAttachments) return emptyList()
    val context = LocalContext.current
    val attachments by produceState<Pair<String, List<CaptureAttachment>>?>(null, note.id) {
        NoteChanges.events.onSubscription { emit(Unit) }.collect {
            value = note.id to withContext(Dispatchers.IO) { CaptureAttachment.read(NoteStore.noteDir(context, note.id)) }
        }
    }
    return attachments?.takeIf { it.first == note.id }?.second.orEmpty()
}

/** Slots in the visual transcript. The selectable text and its saved word offsets stay intact. */
internal class CaptureTranscriptLayout(
    model: DraftText,
    attachments: List<CaptureAttachment>,
    imageLines: Int,
    quoteLines: Int,
    labelStyle: SpanStyle? = null,
    badges: Map<DraftText.SpeakerLabel, SpeakerBadge> = emptyMap(),
) {
    data class Row(val offset: Int, val visualStart: Int, val newlineCount: Int, val items: List<CaptureAttachment>)

    val rows: List<Row>
    val visualLength: Int
    val transformation: OutputTransformation?

    init {
        val paragraphStarts = model.paragraphs.map { it.first }.toSet()
        val labels = if (attachments.isEmpty()) emptyMap() else model.labels.associate { it.word to it.start }
        // Keep sentences readable. The next sentence boundary places the frame beside the
        // surrounding comment; the viewer still seeks to the actual capture position.
        val anchors = if (attachments.isEmpty()) emptyList() else model.words.mapIndexedNotNull { index, word ->
            val offset = labels[index] ?: model.rangeOf(index).min
            val previous = model.words.getOrNull(index - 1)?.text?.trimEnd('»', '”', '"', ')', ']')
            if (index in labels || offset in paragraphStarts || previous?.lastOrNull() in setOf('.', '!', '?', '…')) {
                offset to word.startMs
            } else null
        }
        var added = 0
        rows = attachments.groupBy { attachment ->
            anchors.firstOrNull { (_, startMs) -> startMs >= attachment.positionMs }?.first ?: model.text.length
        }.map { (offset, items) ->
            val leadingBreak = if (offset > 0 && model.text[offset - 1] != '\n') 1 else 0
            val length = leadingBreak + captureRows(items).sumOf { if (it.first().isImage) imageLines else quoteLines }
            Row(offset, offset + added + leadingBreak, length, items).also { added += length }
        }
        visualLength = model.text.length + added
        transformation = if (rows.isEmpty() && (labelStyle == null || model.labels.isEmpty())) null else
            OutputTransformation {
                rows.asReversed().forEach { row -> insert(row.offset, "\n".repeat(row.newlineCount)) }
                if (labelStyle != null) for (label in model.labels) {
                    val start = visualOffset(label.start)
                    addStyle(badges[label]?.space ?: labelStyle, start, start + label.end - label.start)
                }
            }
    }

    private fun withRows(offset: Int, inclusive: Boolean): Int {
        var result = offset
        for (row in rows) {
            if (row.offset > offset || (!inclusive && row.offset == offset)) break
            result += row.newlineCount
        }
        return result
    }

    fun visualOffset(offset: Int) = withRows(offset, true)

    fun visualRange(range: TextRange): TextRange = TextRange(
        visualOffset(range.min),
        withRows(range.max, false),
    )

    fun textOffset(visual: Int): Int {
        var inserted = 0
        for (row in rows) {
            val start = row.offset + inserted
            if (visual < start) break
            if (visual < start + row.newlineCount) return row.offset
            inserted += row.newlineCount
        }
        return visual - inserted
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun CaptureAttachmentBlocks(
    attachments: List<CaptureAttachment>,
    note: NoteStore.Entry,
    onPlayFrom: ((String, Long) -> Unit)?,
    modifier: Modifier = Modifier,
    editQuotes: Boolean = false,
) {
    if (attachments.isEmpty()) return
    var openedPath by rememberSaveable(note.id) { mutableStateOf<String?>(null) }
    val rows = remember(attachments) { captureRows(attachments) }
    val quoteHeight = captureQuoteHeight()
    Column(modifier.fillMaxWidth()) {
        rows.forEach { row ->
            androidx.compose.runtime.key(row.first().file.path) {
                val first = row.first()
                if (first.isImage) {
                    LazyRow(
                        Modifier.fillMaxWidth().height(captureRowHeight).clipToBounds(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        items(row, key = { it.file.path }) { attachment ->
                            val image = stringResource(R.string.capture_attachment_image)
                            val label = if (note.audio.isEmpty()) image else "$image · ${formatDuration(attachment.positionMs)}"
                            AttachmentThumbnail(
                                attachment, label,
                                modifier = Modifier.size(captureRowHeight).clickable(role = Role.Button) { openedPath = attachment.file.path }
                                    .padding(4.dp).clip(RoundedCornerShape(ProductTokens.Radius.Sm)),
                            )
                        }
                    }
                } else {
                    val quote by attachmentText(first)
                    Surface(
                        onClick = { openedPath = first.file.path },
                        modifier = Modifier.fillMaxWidth().height(quoteHeight).padding(vertical = 4.dp),
                        shape = RoundedCornerShape(ProductTokens.Radius.Sm),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.fillMaxHeight().width(3.dp).background(MaterialTheme.colorScheme.outlineVariant))
                            Text(
                                quote.trim().replace(Regex("\\s+"), " "),
                                Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                                style = MaterialTheme.typography.bodyMedium.copy(lineHeight = quoteLineHeight),
                            )
                        }
                    }
                }
            }
        }
    }
    attachments.firstOrNull { it.file.path == openedPath }?.let { attachment ->
        val close = { openedPath = null }
        if (attachment.isImage) {
            val play = onPlayFrom?.takeIf { note.audio.isNotEmpty() }?.let { from ->
                { close(); from(note.id, attachment.positionMs) }
            }
            AttachmentImageViewer(attachment, play, close)
        } else {
            if (editQuotes) {
                EditAttachmentQuote(note.id, attachment, close)
                return@let
            }
            val quote by attachmentText(attachment)
            val linkColor = MaterialTheme.colorScheme.primary
            val linked = remember(quote, linkColor) {
                buildAnnotatedString {
                    append(quote)
                    val matches = Patterns.WEB_URL.matcher(quote)
                    while (matches.find()) {
                        val url = matches.group() ?: continue
                        if (!url.startsWith("https://", ignoreCase = true) && !url.startsWith("http://", ignoreCase = true)) continue
                        addLink(LinkAnnotation.Url(url, TextLinkStyles(style = SpanStyle(color = linkColor,
                            textDecoration = TextDecoration.Underline))), matches.start(), matches.end())
                    }
                }
            }
            ProductModalSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState()) {
                Column(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 20.dp, vertical = 12.dp)) {
                    SelectionContainer(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                        Text(linked, style = MaterialTheme.typography.bodyLarge)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        if (note.audio.isNotEmpty() && onPlayFrom != null) {
                            TextButton(onClick = { close(); onPlayFrom(note.id, attachment.positionMs) }) {
                                Text(formatDuration(attachment.positionMs))
                            }
                        }
                        TextButton(onClick = close) { Text(stringResource(R.string.action_close)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun attachmentText(attachment: CaptureAttachment) =
    produceState("", attachment.file) {
        suspend fun read() = withContext(Dispatchers.IO) { runCatching { attachment.file.readText() }.getOrDefault("") }
        value = read()
        NoteChanges.events.collect { value = read() }
    }

@Composable
@OptIn(ExperimentalMaterial3Api::class)
private fun EditAttachmentQuote(id: String, attachment: CaptureAttachment, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val quote by attachmentText(attachment)
    var saving by remember { mutableStateOf(false) }
    val draft = remember(attachment, quote) { TextFieldState(quote) }
    ProductModalSheet(onDismissRequest = { if (!saving) close() }, sheetState = rememberModalBottomSheetState()) {
        Column(Modifier.padding(16.dp).fillMaxWidth()) {
            TextEditor(draft, Modifier.heightIn(min = 80.dp, max = 220.dp), readOnly = saving, formatted = true)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = close, enabled = !saving) { Text(stringResource(R.string.action_cancel)) }
                TextButton(enabled = !saving && draft.text.isNotBlank(), onClick = {
                    val text = draft.text.toString()
                    saving = true
                    scope.launch {
                        val saved = withContext(Dispatchers.IO + NonCancellable) {
                            runCatching { CaptureAttachment.editQuote(NoteStore.noteDir(context, id), attachment, text) }.isSuccess
                        }
                        if (saved) close()
                        else {
                            saving = false
                            Toast.makeText(context, R.string.fair_save_failed, Toast.LENGTH_SHORT).show()
                        }
                    }
                }) { Text(stringResource(R.string.action_save)) }
            }
        }
    }
}

@Composable
internal fun rememberNoteImagePicker(note: NoteStore.Entry, onChanged: () -> Unit): (() -> Unit)? {
    if (!com.govorun.echo.BuildConfig.HAS_IMAGE_IMPORT || note.state != NoteStore.STATE_DONE) return null
    val context = LocalContext.current
    val keyboard = LocalSoftwareKeyboardController.current
    val scope = rememberCoroutineScope()
    var position by androidx.compose.runtime.saveable.rememberSaveable(note.id) { mutableStateOf(0L) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(SharedImages.MAX_COUNT)) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            val result = withContext(Dispatchers.IO + NonCancellable) {
                runCatching { SharedImages.accept(context, uris, position, "", "", savedNoteId = note.id) }.getOrNull()
            }
            when {
                result == null || result.kept == 0 -> Toast.makeText(context, R.string.capture_shared_images_failed, Toast.LENGTH_SHORT).show()
                result.skipped > 0 -> Toast.makeText(context,
                    context.getString(R.string.capture_shared_images_partial, result.kept, uris.size), Toast.LENGTH_SHORT).show()
            }
            if (result != null && result.kept > 0) onChanged()
        }
    }
    return {
        val player = NotePlayer.get(context).state.value.takeIf { it.noteId == note.id }
        position = player?.positionMs ?: note.audio.sumOf { it.ms }
        keyboard?.hide()
        picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }
}
