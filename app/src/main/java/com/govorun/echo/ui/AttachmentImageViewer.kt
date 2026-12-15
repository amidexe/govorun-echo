package com.govorun.echo.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import com.adamglin.PhosphorIcons
import com.adamglin.phosphoricons.Regular
import com.adamglin.phosphoricons.regular.DownloadSimple
import com.adamglin.phosphoricons.regular.ShareNetwork
import com.adamglin.phosphoricons.regular.X
import com.govorun.echo.R
import com.govorun.echo.export.ExportCache
import com.govorun.echo.formatDuration
import com.govorun.echo.notes.CaptureAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun AttachmentImageViewer(attachment: CaptureAttachment, play: (() -> Unit)?, close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val file = attachment.file
    val type = if (file.extension == "png") "image/png" else "image/jpeg"
    val name = stringResource(R.string.capture_image_file_name, file.extension)
    var busy by remember(file) { mutableStateOf(false) }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(type)) { uri ->
        if (uri == null) {
            busy = false
        } else scope.launch {
            busy = true
            val written = withContext(Dispatchers.IO + NonCancellable) { runCatching { saveImage(context, file, uri) }.isSuccess }
            busy = false
            Toast.makeText(context, if (written) R.string.export_saved else R.string.export_save_failed, Toast.LENGTH_SHORT).show()
        }
    }
    Dialog(
        onDismissRequest = close,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        val view = LocalView.current
        LaunchedEffect(view) {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@LaunchedEffect
            window.prepareCaptureInsets()
            WindowCompat.getInsetsController(window, view).isAppearanceLightNavigationBars = false
        }
        var showActions by rememberSaveable { mutableStateOf(true) }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            ZoomableAttachmentImage(file, onTap = { showActions = !showActions })
            Column(
                Modifier.fillMaxWidth().background(
                    Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.72f), 0.8f to Color.Black.copy(alpha = 0.52f), 1f to Color.Transparent),
                ).windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)),
            ) {
                if (showActions) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.End,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (play != null) TextButton(onClick = play) {
                            Text(formatDuration(attachment.positionMs), color = Color.White)
                        }
                        FairTool(PhosphorIcons.Regular.ShareNetwork, R.string.action_share, tint = Color.White, enabled = !busy) {
                            busy = true
                            scope.launch {
                                try {
                                    shareImage(context, file, name, type)
                                } catch (cancelled: CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    Toast.makeText(context, R.string.export_failed, Toast.LENGTH_SHORT).show()
                                } finally {
                                    busy = false
                                }
                            }
                        }
                        FairTool(PhosphorIcons.Regular.DownloadSimple, R.string.capture_save_image_file, tint = Color.White, enabled = !busy) {
                            busy = true
                            runCatching { save.launch(name) }.onFailure {
                                busy = false
                                Toast.makeText(context, R.string.export_save_failed, Toast.LENGTH_SHORT).show()
                            }
                        }
                        FairTool(PhosphorIcons.Regular.X, R.string.action_close, tint = Color.White, onClick = close)
                    }
                }
            }
            Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(
                Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.5f))),
            ).navigationBarsPadding().height(16.dp))
        }
    }
}

private suspend fun shareImage(context: Context, source: File, name: String, type: String) {
    var scratch: File? = null
    var handedOff = false
    try {
        val file = withContext(Dispatchers.IO) {
            val directory = ExportCache.create(context).also { scratch = it }
            source.copyTo(File(directory, name)).also { check(it.length() > 0) }
        }
        context.shareExportFiles(listOf(file), type)
        handedOff = true
    } finally {
        withContext(Dispatchers.IO + NonCancellable) { scratch?.let { ExportCache.finish(it, handedOff) } }
    }
}

private fun saveImage(context: Context, source: File, destination: Uri) {
    val resolver = context.contentResolver
    try {
        val expectedBytes = source.length()
        check(expectedBytes > 0)
        source.inputStream().use { input ->
            checkNotNull(resolver.openOutputStream(destination, "wt")).use { output ->
                check(input.copyTo(output) == expectedBytes)
            }
        }
    } catch (failure: Exception) {
        // CreateDocument allocates a new destination. Remove its incomplete copy if the provider allows it.
        runCatching { DocumentsContract.deleteDocument(resolver, destination) }
        throw failure
    }
}

@Composable
private fun attachmentBitmap(file: File, sampleSize: Int): Bitmap? {
    val bitmap by produceState<Bitmap?>(null, file, sampleSize) {
        value = withContext(Dispatchers.IO) {
            BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply {
                inSampleSize = sampleSize
            })
        }
    }
    return bitmap
}

@Composable
internal fun AttachmentThumbnail(attachment: CaptureAttachment, label: String, modifier: Modifier) {
    val bitmap = attachmentBitmap(attachment.file, sampleSize = 8)
    Surface(modifier, color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        bitmap?.let { Image(it.asImageBitmap(), label, contentScale = ContentScale.Fit) }
    }
}

@Composable
private fun ZoomableAttachmentImage(file: File, onTap: () -> Unit) {
    val bitmap = attachmentBitmap(file, sampleSize = 1) ?: return
    val image = remember(bitmap) { bitmap.asImageBitmap() }
    BoxWithConstraints(Modifier.fillMaxSize().clipToBounds()) {
        val viewport = Size(constraints.maxWidth.toFloat(), constraints.maxHeight.toFloat())
        val source = Size(bitmap.width.toFloat(), bitmap.height.toFloat())
        val fitted = source * ContentScale.Fit.computeScaleFactor(source, viewport).scaleX
        var scale by remember(file, viewport) { mutableFloatStateOf(1f) }
        var offset by remember(file, viewport) { mutableStateOf(Offset.Zero) }
        fun transform(focus: Offset, pan: Offset, requestedScale: Float) {
            val nextScale = requestedScale.coerceIn(1f, 5f)
            val center = Offset(viewport.width / 2, viewport.height / 2)
            val relativeFocus = focus - center
            val proposed = (offset - relativeFocus) * (nextScale / scale) + relativeFocus + pan
            val limitX = ((fitted.width * nextScale - viewport.width) / 2).coerceAtLeast(0f)
            val limitY = ((fitted.height * nextScale - viewport.height) / 2).coerceAtLeast(0f)
            offset = Offset(proposed.x.coerceIn(-limitX, limitX), proposed.y.coerceIn(-limitY, limitY))
            scale = nextScale
        }
        Image(
            bitmap = image,
            contentDescription = stringResource(R.string.capture_attachment_image),
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize()
                .pointerInput(file, viewport) {
                    detectTransformGestures { focus, pan, zoom, _ -> transform(focus, pan, scale * zoom) }
                }
                .pointerInput(file, viewport) {
                    detectTapGestures(
                        onTap = { onTap() },
                        onDoubleTap = { focus -> transform(focus, Offset.Zero, if (scale > 1f) 1f else 2.5f) },
                    )
                }
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                    translationX = offset.x
                    translationY = offset.y
                },
        )
    }
}
