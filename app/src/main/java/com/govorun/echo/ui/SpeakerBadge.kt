package com.govorun.echo.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextGeometricTransform
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Draw one token in the space of the original selectable prefix. The
 * transcript, accessibility text, word positions and copy stay untouched. */
internal class SpeakerBadge(
    val space: SpanStyle,
    private val caption: TextLayoutResult,
    private val badgeSize: Size,
    private val color: Color,
    private val unknown: Boolean,
) {
    fun draw(scope: DrawScope, left: Float, middle: Float) = with(scope) {
        val radius = badgeSize.height / 2
        val border = if (unknown) 1.dp.toPx() else 0f
        drawRoundRect(
            color, Offset(left + border / 2, middle - radius + border / 2),
            Size(badgeSize.width - border, badgeSize.height - border), CornerRadius(radius),
            style = if (unknown) Stroke(border) else Fill,
        )
        drawText(caption, topLeft = Offset(left + (badgeSize.width - caption.size.width) / 2, middle - caption.size.height / 2f))
    }
}

@Composable
internal fun rememberSpeakerBadges(
    model: DraftText, style: TextStyle,
): Map<DraftText.SpeakerLabel, SpeakerBadge> {
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    val ink = MaterialTheme.colorScheme.onSurface
    val fill = MaterialTheme.colorScheme.surfaceContainerHighest
    val outline = MaterialTheme.colorScheme.outline
    val caption = MaterialTheme.typography.labelLarge.copy(color = ink, letterSpacing = 0.sp)
    return remember(model, style, measurer, density, fill, outline, caption) {
        val diameter = with(density) { 20.sp.toPx() }
        val gap = with(density) { 6.sp.toPx() }
        val cache = mutableMapOf<Pair<String, Int>, SpeakerBadge>()
        buildMap {
            for (label in model.labels) {
                val mark = label.badge ?: continue
                // A leading dash already in the audio tokens supplies its own space.
                val badge = cache.getOrPut(mark to (label.end - label.start)) {
                    val raw = model.text.substring(label.start, label.end)
                    val width = measurer.measure(raw, style, softWrap = false).size.width.coerceAtLeast(1)
                    val text = measurer.measure(mark, caption, softWrap = false)
                    val size = Size(maxOf(diameter, text.size.width + gap), diameter)
                    val reserved = size.width + if (raw.endsWith(' ') || raw.endsWith('\u00a0')) gap else 0f
                    // No font run for a generated label. Only real names use semibold.
                    val space = SpanStyle(
                        color = Color.Transparent,
                        textGeometricTransform = TextGeometricTransform(scaleX = reserved / width),
                    )
                    SpeakerBadge(space, text, size, if (mark == "?") outline else fill, mark == "?")
                }
                put(label, badge)
            }
        }
    }
}
