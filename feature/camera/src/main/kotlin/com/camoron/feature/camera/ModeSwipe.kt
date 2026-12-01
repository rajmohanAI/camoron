package com.camoron.feature.camera

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import kotlin.math.abs

/**
 * A quick one-finger swipe sideways across the preview changes mode, like the phone's own camera:
 * [onSwipe] gets +1 for the next mode (finger moving left) or -1 for the previous one. It only
 * watches, never takes the touch, so tap-to-focus and pinch-to-zoom keep working; two fingers,
 * slow drags and mostly-vertical moves are ignored.
 */
internal fun Modifier.modeSwipe(enabled: Boolean, onSwipe: (Int) -> Unit): Modifier =
    if (!enabled) {
        this
    } else {
        // Keyed on nothing, so recomposing never restarts a swipe in progress; [onSwipe] must
        // read its state when called (see rememberUpdatedState at the call site).
        pointerInput(Unit) {
            val distance = SWIPE_DISTANCE.toPx()
            awaitEachGesture {
                val down = awaitFirstDown(requireUnconsumed = false)
                var multiTouch = false
                var end = down.position
                var upTime = down.uptimeMillis
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.changes.count { it.pressed } > 1) multiTouch = true
                    event.changes.firstOrNull { it.id == down.id }?.let {
                        end = it.position
                        upTime = it.uptimeMillis
                    }
                    if (event.changes.none { it.pressed }) break
                }
                val dx = end.x - down.position.x
                val dy = end.y - down.position.y
                val quick = upTime - down.uptimeMillis <= SWIPE_MAX_MS
                if (!multiTouch && quick && abs(dx) >= distance && abs(dx) > SWIPE_SLANT * abs(dy)) {
                    onSwipe(if (dx < 0) 1 else -1)
                }
            }
        }
    }

/** The mode [step] places along the mode row from [current], or null at either end. */
internal fun swipedMode(current: CaptureMode, available: Set<CaptureMode>, step: Int): CaptureMode? {
    val row = modeRowEntries(current, available).filterNotNull()
    val index = row.indexOf(current)
    if (index < 0) return null
    return row.getOrNull(index + step)
}

private val SWIPE_DISTANCE = 72.dp
private const val SWIPE_MAX_MS = 600L

/** How much more sideways than up or down a swipe must be. */
private const val SWIPE_SLANT = 1.5f
