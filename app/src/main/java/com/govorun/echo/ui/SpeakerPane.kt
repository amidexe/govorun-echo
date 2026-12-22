package com.govorun.echo.ui

import com.product.ui.ProductMenuAction

/** Optional annotations for the existing transcript. Playback, selection and search use one word map. */
internal class PendingBreaks(val afterWord: Int, val apply: () -> Unit)

internal class SpeakerPane(
    val menu: ProductMenuAction?,
    val model: DraftText?,
    // A provisional layout affects reading and find offsets only. Share and copy use model.
    val preview: DraftText?,
    val pending: PendingBreaks?,
    val progress: (@androidx.compose.runtime.Composable () -> Unit)?,
    val rename: (Int) -> Unit,
    val edit: (Int) -> Unit,
) {
    fun render() = checkNotNull(model).text

    companion object {
        // Only while validating saved marks. Invalid marks fall back to normal reading.
        val Loading = SpeakerPane(null, null, null, null, null, rename = {}, edit = {})
    }
}
