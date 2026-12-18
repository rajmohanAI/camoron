package com.camoron.feature.camera

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * The geometry of the More wheel: a ring of modes and tools, half of it showing from the left edge
 * of the screen. Angles are in degrees, measured clockwise from straight right, which is the
 * focus slot: the one entry picked by tapping the hub.
 *
 * [rotation] is how far the wheel has been turned: entry i sits at `i * step - rotation`, so a
 * rotation of `i * step` brings entry i into focus. With [MIN_SLOTS] entries or more the ring is
 * full and turns forever; with fewer it has a gap and stops at the first and last entries.
 *
 * Public so the Camoron Tester can check every More mode can be turned to.
 */
object MoreWheel {
    /** Fewest slots on the ring, so a short list still spaces its entries like a long one. */
    const val MIN_SLOTS = 10

    /** Tools after the modes on the wheel: the QR and document scanners. */
    const val TOOL_COUNT = 2

    /** The modes the wheel offers on this phone, in order: the same list the More sheet had before. */
    fun modes(available: Set<CaptureMode>): List<CaptureMode> = moreModes(available)

    /** Degrees between neighbouring entries. */
    fun step(count: Int): Float = 360f / max(count, MIN_SLOTS)

    /** Whether the ring is full, so it turns past the last entry back to the first. */
    fun wraps(count: Int): Boolean = count >= MIN_SLOTS

    /** Where entry [index] is on screen, in -180..180; -90..90 is the half that shows. */
    fun angleOf(index: Int, count: Int, rotation: Float): Float = normalise(index * step(count) - rotation)

    /** Whether entry [index] is on the visible half of the wheel. */
    fun isVisible(index: Int, count: Int, rotation: Float): Boolean = abs(angleOf(index, count, rotation)) < 90f

    /** The entry nearest the focus slot. */
    fun focusedIndex(count: Int, rotation: Float): Int {
        if (count <= 0) return 0
        val slot = (rotation / step(count)).roundToInt()
        return if (wraps(count)) Math.floorMod(slot, count) else slot.coerceIn(0, count - 1)
    }

    /** Keeps a wheel with a gap from turning past its first or last entry. */
    fun clamp(count: Int, rotation: Float): Float =
        if (wraps(count) || count <= 0) rotation else rotation.coerceIn(0f, (count - 1) * step(count))

    /** The nearest rotation that puts an entry exactly in focus. */
    fun snap(count: Int, rotation: Float): Float {
        if (count <= 0) return 0f
        val s = step(count)
        return clamp(count, (rotation / s).roundToInt() * s)
    }

    /** The rotation, reached the short way round from [from], that brings entry [index] into focus. */
    fun rotationToFocus(index: Int, count: Int, from: Float): Float {
        val s = step(count)
        if (!wraps(count)) return index * s
        return from + normalise(index * s - from)
    }

    /** An angle folded into -180..180. */
    fun normalise(degrees: Float): Float {
        val d = ((degrees % 360f) + 360f) % 360f
        return if (d > 180f) d - 360f else d
    }
}
