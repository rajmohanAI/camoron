package com.camoron.core.designsystem

import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.exponentialDecay
import androidx.compose.animation.core.calculateTargetValue
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** One click on a [ScaleDial]: its text, and whether it is a whole stop (taller, labelled). */
@Immutable
data class DialTick(val label: String, val major: Boolean)

/**
 * A Pro mode dial, like the scale on a camera's control wheel: a ruler of clicks that glides under
 * a fixed pointer. Drag it, fling it (it coasts and settles on a click), tap a click to jump there,
 * or nudge one click with − and +. Each click passed gives a light haptic tick and is applied at
 * once, so the preview follows the finger; the ruler itself redraws without recomposing.
 *
 * [index] is the click the camera is on. While [isAuto], the dial follows the camera's own choice
 * and its pointer is dimmed; touching it takes over. Double-tap the ruler or press Auto to give the
 * control back to the camera.
 */
@Composable
fun ScaleDial(
    label: String,
    valueText: String,
    ticks: List<DialTick>,
    index: Int,
    onIndexChange: (Int) -> Unit,
    modifier: Modifier = Modifier,
    isAuto: Boolean = false,
    onAuto: (() -> Unit)? = null,
    enabled: Boolean = true,
    disabledReason: String? = null,
    /** Colours under the ruler, low to high (e.g. a warm-to-cool band for colour temperature). */
    trackColors: List<Color>? = null,
    /** Extra line under the title, e.g. a light meter; its own composable, so it redraws alone. */
    detail: (@Composable () -> Unit)? = null,
) {
    if (ticks.isEmpty()) return
    val last = ticks.lastIndex
    val density = LocalDensity.current
    val spacingPx = with(density) { TICK_SPACING.toPx() }
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val textMeasurer = rememberTextMeasurer()
    val currentOnChange by rememberUpdatedState(onIndexChange)

    // Fractional position of the ruler under the pointer; read only while drawing.
    var position by remember { mutableFloatStateOf(index.coerceIn(0, last).toFloat()) }
    // True from the finger touching down until the ruler settles: only then do clicks set the value.
    var interacting by remember { mutableStateOf(false) }
    var motion by remember { mutableStateOf<Job?>(null) }
    // The last click handed to [onIndexChange] (or set from outside), so none is sent twice or lost.
    var sent by remember { mutableIntStateOf(index) }
    val click by remember(last) { derivedStateOf { position.roundToInt().coerceIn(0, last) } }

    fun send(target: Int) {
        if (target == sent) return
        sent = target
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        currentOnChange(target)
    }

    fun glideTo(target: Int, velocity: Float = 0f, byUser: Boolean) {
        motion?.cancel()
        if (byUser) interacting = true
        motion = scope.launch {
            animate(
                initialValue = position,
                targetValue = target.coerceIn(0, last).toFloat(),
                initialVelocity = velocity,
                animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
            ) { value, _ -> position = value }
            if (byUser) {
                // The frame that reached the last click may not have been seen yet: send it now.
                send(target.coerceIn(0, last))
                interacting = false
            }
        }
    }

    // Each click the ruler passes while the user moves it is applied straight away.
    LaunchedEffect(last) {
        snapshotFlow { position.roundToInt().coerceIn(0, last) }
            .distinctUntilChanged()
            .collect { passed -> if (interacting) send(passed) }
    }
    // The camera (Auto, a preset) moved the value: follow it, unless the user is holding the dial.
    LaunchedEffect(index, last) {
        if (interacting) return@LaunchedEffect
        sent = index
        if (index.coerceIn(0, last) != click) glideTo(index, byUser = false)
    }

    val primary = MaterialTheme.colorScheme.primary
    val onSurface = MaterialTheme.colorScheme.onSurface
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val labelStyle = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp)

    Column(
        modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 2.dp)
            .semantics {
                contentDescription = label
                stateDescription = if (enabled) valueText else disabledReason.orEmpty()
                progressBarRangeInfo = ProgressBarRangeInfo(index.toFloat(), 0f..last.toFloat(), (last - 1).coerceAtLeast(0))
                if (enabled) {
                    setProgress { target ->
                        currentOnChange(target.roundToInt().coerceIn(0, last))
                        true
                    }
                }
            },
    ) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.labelLarge)
                if (detail != null && enabled) detail()
            }
            Text(
                if (enabled) valueText else disabledReason.orEmpty(),
                style = if (enabled) MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.SemiBold) else MaterialTheme.typography.labelMedium,
                color = if (enabled && !isAuto) primary else muted,
            )
            if (onAuto != null && enabled) {
                FilterChip(
                    selected = isAuto,
                    onClick = { if (!isAuto) onAuto() },
                    label = { Text("Auto") },
                    modifier = Modifier.padding(start = 8.dp).height(28.dp),
                )
            }
        }
        Row(Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.38f), verticalAlignment = Alignment.CenterVertically) {
            IconButton(
                onClick = { glideTo(click - 1, byUser = true) },
                enabled = enabled && click > 0,
                modifier = Modifier.size(40.dp),
            ) { Icon(Icons.Filled.Remove, contentDescription = null) }
            Box(
                Modifier
                    .weight(1f)
                    .height(RULER_HEIGHT)
                    .then(
                        if (!enabled) {
                            Modifier
                        } else {
                            Modifier
                                .draggable(
                                    state = rememberDraggableState { delta ->
                                        position = (position - delta / spacingPx).coerceIn(-OVERSCROLL, last + OVERSCROLL)
                                    },
                                    orientation = Orientation.Horizontal,
                                    onDragStarted = {
                                        motion?.cancel()
                                        interacting = true
                                    },
                                    onDragStopped = { velocity ->
                                        // Coast as a flung wheel would, then settle on the click it stops nearest.
                                        val clicksPerSecond = -velocity / spacingPx
                                        val coastTo = exponentialDecay<Float>(frictionMultiplier = FRICTION)
                                            .calculateTargetValue(position, clicksPerSecond)
                                        glideTo(coastTo.roundToInt(), clicksPerSecond, byUser = true)
                                    },
                                )
                                .pointerInput(last) {
                                    detectTapGestures(
                                        onTap = { tap ->
                                            val clicks = (tap.x - size.width / 2f) / spacingPx
                                            glideTo((position + clicks).roundToInt(), byUser = true)
                                        },
                                        onDoubleTap = { onAuto?.invoke() },
                                    )
                                }
                        },
                    ),
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val centre = size.width / 2f
                    val baseline = size.height - 6.dp.toPx()
                    val majorHeight = 20.dp.toPx()
                    val minorHeight = 10.dp.toPx()
                    val stroke = 1.5.dp.toPx()
                    val pos = position

                    trackColors?.takeIf { it.size >= 2 }?.let { colors ->
                        // The band moves with the ruler, so each colour stays under its own clicks.
                        val startX = centre - pos * spacingPx
                        val endX = centre + (last - pos) * spacingPx
                        drawRoundRect(
                            brush = Brush.horizontalGradient(colors, startX = startX, endX = endX),
                            topLeft = Offset(startX.coerceAtLeast(0f), baseline + 1.dp.toPx()),
                            size = Size((endX.coerceAtMost(size.width) - startX.coerceAtLeast(0f)).coerceAtLeast(0f), 3.dp.toPx()),
                            cornerRadius = CornerRadius(2.dp.toPx()),
                            alpha = 0.85f,
                        )
                    }

                    val halfSpan = centre / spacingPx + 1
                    val from = floor(pos - halfSpan).toInt().coerceAtLeast(0)
                    val to = ceil(pos + halfSpan).toInt().coerceAtMost(last)
                    val nearest = pos.roundToInt().coerceIn(0, last)
                    for (i in from..to) {
                        val x = centre + (i - pos) * spacingPx
                        // Clicks fade out towards the edges, like a wheel turning away.
                        val edge = (abs(x - centre) / centre).coerceIn(0f, 1f)
                        val fade = (1f - edge * edge).coerceIn(0f, 1f)
                        if (fade <= 0.02f) continue
                        val tick = ticks[i]
                        val height = if (tick.major) majorHeight else minorHeight
                        val colour = if (i == nearest && !isAuto) primary else onSurface
                        drawLine(
                            color = colour.copy(alpha = fade * if (tick.major) 0.95f else 0.55f),
                            start = Offset(x, baseline),
                            end = Offset(x, baseline - height),
                            strokeWidth = stroke,
                            cap = StrokeCap.Round,
                        )
                        if (tick.major) {
                            val layout = textMeasurer.measure(tick.label, labelStyle)
                            drawText(
                                layout,
                                color = onSurface.copy(alpha = fade * 0.9f),
                                topLeft = Offset(x - layout.size.width / 2f, baseline - majorHeight - layout.size.height - 2.dp.toPx()),
                            )
                        }
                    }

                    // The fixed pointer: a bar with a small notch on top, dimmed while the camera decides.
                    val pointer = if (isAuto) muted else primary
                    drawLine(
                        color = pointer,
                        start = Offset(centre, baseline + 3.dp.toPx()),
                        end = Offset(centre, baseline - majorHeight - 4.dp.toPx()),
                        strokeWidth = 3.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                    val notch = 5.dp.toPx()
                    val top = 2.dp.toPx()
                    drawPath(
                        Path().apply {
                            moveTo(centre - notch, top)
                            lineTo(centre + notch, top)
                            lineTo(centre, top + notch)
                            close()
                        },
                        color = pointer,
                    )
                }
            }
            IconButton(
                onClick = { glideTo(click + 1, byUser = true) },
                enabled = enabled && click < last,
                modifier = Modifier.size(40.dp),
            ) { Icon(Icons.Filled.Add, contentDescription = null) }
        }
    }
}

private val TICK_SPACING = 12.dp
private val RULER_HEIGHT = 56.dp
private const val OVERSCROLL = 0.4f
private const val FRICTION = 2.5f
