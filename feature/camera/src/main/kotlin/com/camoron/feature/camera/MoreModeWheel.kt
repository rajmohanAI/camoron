package com.camoron.feature.camera

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import com.camoron.core.designsystem.PlusLockBadge
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker1D
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.camoron.core.designsystem.Motion
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** One slot on the wheel: a More mode, or a tool such as the QR scanner. */
private class WheelEntry(val label: Int, val icon: ImageVector, val mode: CaptureMode?, val locked: Boolean = false, val onPick: () -> Unit)

/** Hub and icon ring as fractions of the wheel's radius. */
private const val HUB = 0.36f
private const val RING = 0.68f

/** How far a fling carries the wheel on, in seconds of its release speed. */
private const val FLING_SECONDS = 0.14f

/**
 * More, as a glossy translucent half wheel that slides in from the left edge. Turning it with a
 * finger brings each mode past the highlighted slot on the right, with a click of the vibration
 * motor per mode; the hub names that mode and opens it when tapped. Tapping any icon opens it at
 * once. Tapping outside the wheel, or Back, puts it away.
 */
@Composable
internal fun MoreModeWheel(
    selected: CaptureMode,
    onSelect: (CaptureMode) -> Unit,
    onDismiss: () -> Unit,
    tools: List<MoreTool> = emptyList(),
    available: Set<CaptureMode> = CaptureMode.entries.toSet(),
    /** Modes that need Camoron Plus now the trial is over; they show a lock. */
    locked: Set<CaptureMode> = emptySet(),
) {
    val entries = MoreWheel.modes(available).map { mode ->
        WheelEntry(modeLabel(mode), modeIcon(mode), mode, locked = mode in locked) { onSelect(mode) }
    } + tools.map { WheelEntry(it.label, it.icon, null, onPick = it.onClick) }
    val count = entries.size
    val step = MoreWheel.step(count)
    val start = entries.indexOfFirst { it.mode == selected }.coerceAtLeast(0)

    val haptics = rememberHaptics()
    val scope = rememberCoroutineScope()
    // Opens turned back a little and spins forward onto the mode in use, like a dial settling.
    val rotation = remember { Animatable(MoreWheel.clamp(count, (start - 1.5f) * step)) }
    val reveal = remember { Animatable(0f) }
    var closing by remember { mutableStateOf(false) }
    var dragging by remember { mutableStateOf(false) }
    val focused by remember(count) { derivedStateOf { MoreWheel.focusedIndex(count, rotation.value) } }

    LaunchedEffect(Unit) {
        launch { reveal.animateTo(1f, Motion.standard()) }
        rotation.animateTo(start * step, Motion.responsive())
    }
    // A detent click each time a new mode reaches the slot under the finger.
    LaunchedEffect(count) {
        snapshotFlow { focused }.distinctUntilChanged().drop(1).collect { if (dragging) haptics.tick() }
    }

    fun close(then: () -> Unit = {}) {
        if (closing) return
        closing = true
        scope.launch {
            then()
            reveal.animateTo(0f, tween(Motion.QUICK_MS, easing = Motion.Decelerate))
            onDismiss()
        }
    }

    fun pick(index: Int) {
        if (closing || index !in entries.indices) return
        haptics.tick()
        scope.launch {
            rotation.animateTo(MoreWheel.rotationToFocus(index, count, rotation.value), Motion.quick())
            close(entries[index].onPick)
        }
    }

    Dialog(
        onDismissRequest = { close() },
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        // The wheel draws its own scrim, which fades with it, so drop the window's sudden dim.
        val view = LocalView.current
        SideEffect { (view.parent as? DialogWindowProvider)?.window?.setDimAmount(0f) }

        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .graphicsLayer { alpha = reveal.value }
                .background(Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.62f), Color.Black.copy(alpha = 0.28f)))),
        ) {
            val radius = minOf(maxWidth * 0.86f, maxHeight * 0.40f)
            val density = LocalDensity.current
            val radiusPx = with(density) { radius.toPx() }
            val wheelDescription = stringResource(R.string.cd_more_wheel)
            // Taps outside the wheel put it away; taps on the wheel's glass do nothing.
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(radiusPx) {
                        detectTapGestures { pos ->
                            if (hypot(pos.x, pos.y - size.height / 2f) > radiusPx) close()
                        }
                    },
            )
            Box(
                Modifier
                    .align(Alignment.CenterStart)
                    .size(width = radius, height = radius * 2)
                    .graphicsLayer { translationX = -(1f - reveal.value) * radiusPx * 0.6f }
                    .semantics { contentDescription = wheelDescription }
                    .pointerInput(count) {
                        val tracker = VelocityTracker1D(isDataDifferential = false)
                        var lastAngle = 0f
                        var current = 0f
                        fun angleAt(p: Offset) = Math.toDegrees(atan2((p.y - size.height / 2f).toDouble(), p.x.toDouble())).toFloat()
                        fun settle() {
                            dragging = false
                            val velocity = tracker.calculateVelocity()
                            val target = MoreWheel.snap(count, current + velocity * FLING_SECONDS)
                            scope.launch { rotation.animateTo(target, Motion.responsive(), initialVelocity = velocity) }
                        }
                        detectDragGestures(
                            onDragStart = { p ->
                                dragging = true
                                lastAngle = angleAt(p)
                                current = rotation.value
                                tracker.resetTracking()
                                scope.launch { rotation.stop() }
                            },
                            onDragEnd = { settle() },
                            onDragCancel = { settle() },
                        ) { change, _ ->
                            change.consume()
                            val angle = angleAt(change.position)
                            // Finger moving clockwise turns the wheel clockwise, carrying earlier entries up into the slot.
                            current = MoreWheel.clamp(count, current - MoreWheel.normalise(angle - lastAngle))
                            lastAngle = angle
                            tracker.addDataPoint(change.uptimeMillis, current)
                            scope.launch { rotation.snapTo(current) }
                        }
                    },
            ) {
                Canvas(Modifier.fillMaxSize()) { drawWheel(count, step, rotation.value) }

                entries.forEachIndexed { index, entry ->
                    WheelItem(
                        entry = entry,
                        focused = index == focused,
                        current = entry.mode == selected,
                        modifier = Modifier.layout { measurable, constraints ->
                            val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
                            layout(placeable.width, placeable.height) {
                                val angle = MoreWheel.angleOf(index, count, rotation.value)
                                val rad = Math.toRadians(angle.toDouble())
                                val ring = radiusPx * RING
                                val x = (ring * cos(rad)).toFloat() - placeable.width / 2f
                                val y = radiusPx + (ring * sin(rad)).toFloat() - placeable.height / 2f
                                // Shown fully on the face of the wheel, fading as it turns out of sight at either end.
                                val fade = ((90f - abs(angle)) / 30f).coerceIn(0f, 1f)
                                placeable.placeWithLayer(IntOffset(x.roundToInt(), y.roundToInt())) { alpha = fade }
                            }
                        },
                        onClick = { pick(index) },
                    )
                }

                // The hub: names the mode in the slot and opens it.
                val hub = radius * HUB
                val inFocus = entries.getOrNull(focused)
                Box(
                    Modifier
                        .align(Alignment.CenterStart)
                        .offset(x = -hub)
                        .size(hub * 2)
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { pick(focused) },
                ) {
                    if (inFocus != null) {
                        Column(
                            Modifier
                                .align(Alignment.CenterEnd)
                                .width(hub - 14.dp)
                                .padding(end = 10.dp)
                                .upright(),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(inFocus.icon, contentDescription = null, tint = Glass.Accent, modifier = Modifier.size(26.dp))
                            Text(
                                stringResource(inFocus.label),
                                color = Color.White,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold,
                                textAlign = TextAlign.Center,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                stringResource(R.string.wheel_tap_to_open),
                                color = Color.White.copy(alpha = 0.55f),
                                fontSize = 10.sp,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun WheelItem(entry: WheelEntry, focused: Boolean, current: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val tint = if (focused || current) Glass.Accent else Color.White
    Column(
        modifier
            .width(76.dp)
            .clickable(role = Role.Button, interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClick)
            .upright(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Box(
            Modifier
                .size(if (focused) 50.dp else 42.dp)
                .clip(CircleShape)
                .background(
                    Brush.verticalGradient(
                        if (focused) {
                            listOf(Color.White.copy(alpha = 0.30f), Glass.Accent.copy(alpha = 0.16f))
                        } else {
                            listOf(Color.White.copy(alpha = 0.14f), Color.White.copy(alpha = 0.03f))
                        },
                    ),
                )
                .border(1.dp, if (focused) Glass.Accent.copy(alpha = 0.8f) else Color.White.copy(alpha = 0.18f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(entry.icon, contentDescription = null, tint = tint, modifier = Modifier.size(if (focused) 26.dp else 22.dp))
        }
        // The hub names the entry in the slot, so its own label steps aside.
        Row(
            Modifier.graphicsLayer { alpha = if (focused) 0f else 1f },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                stringResource(entry.label),
                color = if (current) Glass.Accent else Color.White.copy(alpha = 0.85f),
                fontSize = 11.sp,
                modifier = Modifier.weight(1f, fill = false),
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (entry.locked) PlusLockBadge(size = 10.dp)
        }
    }
}

/** The glass: body, gloss, focus slot, detent ticks, rim and hub. The wheel's centre is mid-left. */
private fun DrawScope.drawWheel(count: Int, step: Float, rotation: Float) {
    val r = size.height / 2f
    val centre = Offset(0f, r)
    val tint = Color(0xFF0E1116)
    val discTopLeft = Offset(-r, 0f)
    val disc = Size(r * 2, r * 2)
    val hub = r * HUB
    val ring = r * RING

    // Body: smoked glass, a little lighter towards the rim where light catches it.
    drawArc(
        brush = Brush.radialGradient(
            0f to tint.copy(alpha = 0.90f),
            HUB to tint.copy(alpha = 0.84f),
            0.92f to tint.copy(alpha = 0.74f),
            1f to Color.White.copy(alpha = 0.10f),
            center = centre,
            radius = r,
        ),
        startAngle = -90f, sweepAngle = 180f, useCenter = true, topLeft = discTopLeft, size = disc,
    )
    // Gloss: a soft reflection across the upper half, as on a curved glass dome.
    drawArc(
        brush = Brush.verticalGradient(
            0f to Color.White.copy(alpha = 0.16f),
            0.45f to Color.White.copy(alpha = 0.03f),
            0.5f to Color.Transparent,
            startY = 0f,
            endY = r * 2,
        ),
        startAngle = -90f, sweepAngle = 180f, useCenter = true, topLeft = discTopLeft, size = disc,
    )

    // The focus slot: a lit wedge on the right with an accent arc on its outer edge.
    drawArc(
        brush = Brush.radialGradient(
            listOf(Color.White.copy(alpha = 0.02f), Color.White.copy(alpha = 0.12f)),
            center = centre,
            radius = r,
        ),
        startAngle = -step / 2f, sweepAngle = step, useCenter = true, topLeft = discTopLeft, size = disc,
    )
    val arcInset = 7.dp.toPx()
    val arcTopLeft = Offset(-r + arcInset, arcInset)
    val arcSize = Size((r - arcInset) * 2, (r - arcInset) * 2)
    drawArc(
        color = Glass.Accent.copy(alpha = 0.25f),
        startAngle = -step * 0.38f, sweepAngle = step * 0.76f, useCenter = false,
        topLeft = arcTopLeft, size = arcSize, style = Stroke(width = 9.dp.toPx(), cap = StrokeCap.Round),
    )
    drawArc(
        color = Glass.Accent,
        startAngle = -step * 0.38f, sweepAngle = step * 0.76f, useCenter = false,
        topLeft = arcTopLeft, size = arcSize, style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round),
    )

    // Detent ticks between the entries, turning with the wheel.
    val tickHalf = 9.dp.toPx()
    val lastTick = if (MoreWheel.wraps(count)) count else count - 1
    for (i in 0 until lastTick) {
        val angle = MoreWheel.normalise(i * step + step / 2f - rotation)
        if (abs(angle) > 84f) continue
        val rad = Math.toRadians(angle.toDouble())
        val dir = Offset(cos(rad).toFloat(), sin(rad).toFloat())
        val fade = ((90f - abs(angle)) / 30f).coerceIn(0f, 1f)
        drawLine(
            color = Color.White.copy(alpha = 0.26f * fade),
            start = centre + dir * (ring - tickHalf),
            end = centre + dir * (ring + tickHalf),
            strokeWidth = 1.5.dp.toPx(),
            cap = StrokeCap.Round,
        )
    }

    // Rim: brighter at the top, like light on a glass edge.
    drawArc(
        brush = Brush.verticalGradient(
            listOf(Color.White.copy(alpha = 0.50f), Color.White.copy(alpha = 0.10f), Color.White.copy(alpha = 0.28f)),
        ),
        startAngle = -90f, sweepAngle = 180f, useCenter = false,
        topLeft = discTopLeft, size = disc, style = Stroke(width = 1.5.dp.toPx()),
    )

    // Hub: a deeper glass button with its own highlight.
    drawCircle(
        brush = Brush.radialGradient(
            listOf(Color(0xFF20242C).copy(alpha = 0.92f), tint.copy(alpha = 0.95f)),
            center = centre,
            radius = hub,
        ),
        radius = hub,
        center = centre,
    )
    drawCircle(
        brush = Brush.verticalGradient(
            0f to Color.White.copy(alpha = 0.18f),
            0.5f to Color.Transparent,
            startY = r - hub,
            endY = r + hub,
        ),
        radius = hub,
        center = centre,
    )
    drawCircle(color = Color.White.copy(alpha = 0.06f), radius = hub + 6.dp.toPx(), center = centre, style = Stroke(width = 10.dp.toPx()))
    drawCircle(color = Glass.Accent.copy(alpha = 0.55f), radius = hub, center = centre, style = Stroke(width = 1.5.dp.toPx()))
}
