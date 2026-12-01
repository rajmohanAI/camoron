package com.camoron.core.designsystem

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween

/**
 * Camoron's one set of motion timings, so menus, sheets, buttons and screens all move alike:
 * quick and decelerating, never slow fades. Use these instead of picking durations per screen.
 */
object Motion {
    /** Small changes: an icon appearing in a bar, a chip being picked. */
    const val QUICK_MS = 180

    /** Larger moves: panels sliding in, screens changing. */
    const val STANDARD_MS = 240

    /** Starts fast and settles gently, like the phone's own animations. */
    val Decelerate = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    fun <T> quick(): FiniteAnimationSpec<T> = tween(QUICK_MS, easing = Decelerate)

    fun <T> standard(): FiniteAnimationSpec<T> = tween(STANDARD_MS, easing = Decelerate)

    /** For things the finger moves directly (sizes, positions): a little give, no wobble. */
    fun <T> responsive(): FiniteAnimationSpec<T> =
        spring(dampingRatio = Spring.DampingRatioLowBouncy, stiffness = Spring.StiffnessMediumLow)
}
