package com.govorun.echo.ui

import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.*
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.lifecycleScope
import android.content.Intent
import android.content.Context
import com.govorun.echo.record.FileImport
import com.govorun.echo.record.SavedNotice
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.view.WindowManager
import android.widget.Toast
import com.govorun.echo.R
import com.govorun.echo.AppEntry
import com.govorun.echo.AppSettings
import com.govorun.echo.BuildConfig
import com.govorun.echo.CapturePurpose
import com.govorun.echo.notes.CaptureAttachment
import com.govorun.echo.notes.NoteStore
import com.govorun.echo.notes.NoteText
import com.govorun.echo.notes.SharedImages
import com.govorun.echo.record.RecordingBus
import com.govorun.echo.record.RecordingState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Owns the short-lived image grants with a transparent, non-interactive window. */
class SharedImageImportActivity : ImportActivity()

/** Receives shared media or text and hands it to the appropriate importer. */
open class ImportActivity : ComponentActivity() {
    private var acceptingShare = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState?.getBoolean("acceptingShare") == true) {
            finish()
            return
        }
        if (intent.type?.startsWith("image/") == true) {
            if (BuildConfig.HAS_IMAGE_IMPORT) {
                skipActivityAnimations()
                window.addFlags(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
                window.attributes = window.attributes.apply { alpha = 0f }
                acceptImages()
            } else finish()
            return
        }
        val text = if (intent.action == Intent.ACTION_SEND && intent.type?.startsWith("text/") == true) {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
        } else null
        if (!text.isNullOrBlank()) {
            val subject = intent.getStringExtra(Intent.EXTRA_SUBJECT).orEmpty()
            val active = activeShareTarget()
            if (active != null) {
                attachToRecording(active, RecordingBus.writtenPositionMs, text, subject)
            } else {
                createSharedNote(text, subject)
            }
            return
        }
        val uris =
            when (intent.action) {
                Intent.ACTION_SEND -> listOfNotNull(sharedFile())
                Intent.ACTION_SEND_MULTIPLE -> sharedFiles()
                else -> listOfNotNull(intent.data)
            }
        if (uris.isEmpty()) { finish(); return }
        setContent {
            com.govorun.echo.ui.EchoTheme(
                com.govorun.echo.AppSettings.themeMode(this),
                com.govorun.echo.AppSettings.dynamicColors(this),
            ) {
                var supported by remember { mutableStateOf<Boolean?>(null) }
                LaunchedEffect(Unit) {
                    supported = com.govorun.echo.recognition.RecognitionClient(this@ImportActivity).supportsFileSpeechFilter()
                    if (supported == false) importFiles(uris, false)
                }
                if (supported == true) ImportModeSheet(
                    onSelected = { importFiles(uris, it) },
                    onDismissRequest = { finish() },
                )
            }
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean("acceptingShare", acceptingShare)
    }

    private fun activeShareTarget(): RecordingState.Recording? =
        (RecordingBus.state.value as? RecordingState.Recording)?.takeIf {
            BuildConfig.CAPTURE_EXPERIMENT && it.purpose == CapturePurpose.NOTE &&
                !RecordingBus.stopping.value && AppSettings.attachSharedText(this)
        }

    private fun activeShareDirectory(recording: RecordingState.Recording) =
        recording.takeIf { it == RecordingBus.state.value && !RecordingBus.stopping.value }
            ?.let { NoteStore.noteDir(this, it.noteId) }

    private fun createSharedNote(text: String, subject: String) {
        runCatching {
            val id = NoteText.create(NoteStore.root(this), text, subject)
            openSharedNote(id)
        }.onFailure { android.util.Log.w("Echo", "event=text_share_failed", it) }
        finish()
    }

    private fun openSharedNote(id: String) {
        startActivity(SavedNotice.open(this, id, byUser = false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }

    private fun attachToRecording(recording: RecordingState.Recording, positionMs: Long, text: String, subject: String) {
        acceptingShare = true
        val content = if (subject.isBlank() || text.contains(subject)) text else "$subject\n\n$text"
        lifecycleScope.launch {
            withContext(Dispatchers.IO + NonCancellable) {
                val attached = runCatching {
                    CaptureAttachment.save(this@ImportActivity, positionMs, "txt", { activeShareDirectory(recording) }) {
                        it.write(content.toByteArray())
                    }
                }.isSuccess
                if (!attached) {
                    // The recording may have ended during the share. Keep the accepted text.
                    runCatching { NoteText.create(NoteStore.root(this@ImportActivity), text, subject) }
                        .onFailure { android.util.Log.w("Echo", "event=text_share_failed", it) }
                }
            }
            finish()
        }
    }

    private fun acceptImages() {
        val streams = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(sharedFile())
            Intent.ACTION_SEND_MULTIPLE -> sharedFiles()
            else -> emptyList()
        }
        val clip = intent.clipData
        val uris = streams.ifEmpty { (0 until (clip?.itemCount ?: 0)).mapNotNull { clip?.getItemAt(it)?.uri } }.distinct()
        if (uris.isEmpty()) { finish(); return }
        val recording = activeShareTarget()
        val position = RecordingBus.writtenPositionMs
        val title = intent.getStringExtra(Intent.EXTRA_SUBJECT)?.takeIf(String::isNotBlank)
            ?: getString(R.string.capture_shared_images_title)
        val caption = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        acceptingShare = true
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO + NonCancellable) {
                runCatching { SharedImages.accept(this@ImportActivity, uris, position, title, caption) {
                    recording?.let(::activeShareDirectory)
                } }
                    .onFailure { android.util.Log.w("SharedImages", "image_import_failed type=${it.javaClass.simpleName}") }
                    .getOrNull()
            }
            when {
                result == null || result.kept == 0 -> imageNotice(getString(R.string.capture_shared_images_failed))
                result.skipped > 0 -> imageNotice(getString(R.string.capture_shared_images_partial, result.kept, uris.size))
                result.newNoteId != null && recording != null -> imageNotice(getString(R.string.capture_shared_images_separate))
            }
            if (recording == null) result?.newNoteId?.let(::openSharedNote)
            finish()
        }
    }

    private fun imageNotice(message: String) = Toast.makeText(this, message, Toast.LENGTH_SHORT).show()

    private fun importFiles(uris: List<Uri>, fast: Boolean) {
        if (FileImport.start(this, uris, fast)) {
            startActivity(AppEntry.intent(this).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        }
        finish()
    }

    companion object {
    /** From «Добавить файлы»: the picked files stay readable for the minutes their decoding may take. */
    fun picked(
        context: Context,
        uris: List<Uri>,
    ): Boolean {
        uris.forEach { runCatching { context.contentResolver.takePersistableUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION) } }
        if (uris.isEmpty()) return false
        return runCatching {
            context.startActivity(Intent(context, ImportActivity::class.java)
                .setAction(Intent.ACTION_SEND_MULTIPLE)
                .putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                .apply {
                    clipData = android.content.ClipData.newRawUri("", uris.first()).also { data ->
                        uris.drop(1).forEach { data.addItem(android.content.ClipData.Item(it)) }
                    }
                })
        }.isSuccess
    }

    }

    private fun sharedFiles(): List<Uri> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java).orEmpty()
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableArrayListExtra<Parcelable>(Intent.EXTRA_STREAM).orEmpty().filterIsInstance<Uri>()
        }

    /** The typed call came in Android 13 but is unreliable there, so as in AndroidX's IntentCompat it is used from Android 14 on. */
    private fun sharedFile(): Uri? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent.getParcelableExtra<Parcelable>(Intent.EXTRA_STREAM) as? Uri
        }
}

@Composable
internal fun ImportModeSheet(onSelected: (Boolean) -> Unit, onDismissRequest: () -> Unit) {
    val full = stringResource(R.string.import_recognition_full)
    val fast = stringResource(R.string.import_recognition_fast)
    val fullDescription = stringResource(R.string.import_recognition_full_description)
    val fastDescription = stringResource(R.string.import_recognition_fast_description)
    com.product.ui.ProductChoiceSheet(
        title = stringResource(R.string.import_recognition_mode),
        selected = false,
        options = listOf(false, true),
        optionLabel = { if (it) fast else full },
        optionDescription = { if (it) fastDescription else fullDescription },
        onSelected = onSelected,
        onDismissRequest = onDismissRequest,
    )
}
