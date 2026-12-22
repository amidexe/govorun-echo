package com.govorun.echo.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.govorun.echo.NetworkPolicy
import com.govorun.echo.R
import com.govorun.echo.speakers.*
import com.product.ui.*
import kotlinx.coroutines.CancellationException
import java.io.File

private enum class Step { CHECK, CHOOSE, DOWNLOAD, FAILED, READY }

@Composable
internal fun SpeakerSheet(close: () -> Unit, ready: (File) -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    var step by remember { mutableStateOf(Step.CHECK) }
    var progress by remember { mutableFloatStateOf(0f) }
    var error by remember { mutableIntStateOf(0) }
    var request by remember { mutableIntStateOf(0) }
    var source by remember { mutableStateOf<Uri?>(null) }
    fun load(uri: Uri?) {
        source = uri
        step = Step.DOWNLOAD
        request++
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) load(uri)
    }
    LaunchedEffect(request) {
        error = 0
        progress = 0f
        try {
            val model = if (step == Step.DOWNLOAD) {
                VoiceModel.install(app, source) { progress = it.toFloat() / VoiceModel.SIZE }
            } else VoiceModel.installed(app)
            if (model == null) {
                step = Step.CHOOSE
                return@LaunchedEffect
            }
            step = Step.READY
            ready(model)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.w("EchoSpeakers", "step=$step cause=${e.javaClass.simpleName} line=${e.stackTrace.firstOrNull()?.lineNumber}")
            if (step == Step.DOWNLOAD) {
                error = if (e is IllegalArgumentException) R.string.speaker_bad_model else R.string.speaker_download_failed
                step = Step.CHOOSE
            } else step = Step.FAILED
        } catch (e: LinkageError) {
            android.util.Log.w("EchoSpeakers", "step=$step cause=${e.javaClass.simpleName}")
            step = Step.FAILED
        }
    }
    when (step) {
        Step.CHECK, Step.READY -> Unit
        Step.CHOOSE -> ProductSheet(stringResource(R.string.speaker_model_title), close) {
            val network by NetworkPolicy.state.collectAsState()
            Text(stringResource(R.string.speaker_model_info))
            if (error != 0) Text(stringResource(error), color = MaterialTheme.colorScheme.error)
            network.reason?.let { NetworkNotice(it) }
            Button({ load(null) }, Modifier.fillMaxWidth(), enabled = network.reason == null) {
                Text(stringResource(R.string.speaker_load))
            }
            OutlinedButton({ picker.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.speaker_model_file))
            }
            TextButton(close, Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_cancel)) }
        }
        Step.FAILED -> ProductSheet(stringResource(R.string.speaker_analyze), close) {
            Text(stringResource(R.string.speaker_failed))
            Button({ step = Step.CHECK; request++ }, Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.speaker_retry))
            }
            TextButton(close, Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_close)) }
        }
        Step.DOWNLOAD -> ProductSheet(stringResource(R.string.speaker_loading), close) {
            ThinProgress(progress.takeIf { it > 0f })
            TextButton(close, Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_cancel)) }
        }
    }
}
