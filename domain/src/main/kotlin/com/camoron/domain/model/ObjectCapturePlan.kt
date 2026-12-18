package com.camoron.domain.model

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * When to take each photo of an AR object capture: the user walks once around an object, keeping
 * it in view, and a photo is taken at each of [SHOTS] evenly spaced angles around it. Walking round
 * an object while pointing at it turns the phone a full circle, so the angle reached is how far
 * the phone's heading has turned since the first photo.
 *
 * The photos form a set for building a 3D model of the object: each is named with its angle.
 */
object ObjectCapturePlan {
    /** Photos in one full circle: one every 15°. */
    const val SHOTS = 24

    /** Angle (radians) between neighbouring photos. */
    val STEP: Float = (2 * PI / SHOTS).toFloat()

    /** How close (radians) to a photo's angle the phone must be for it to be taken: a quarter of a step either side. */
    val TOLERANCE: Float = STEP / 4

    /**
     * Turning faster than this (radians a second, about 40°/s) blurs the photo, so the user is asked
     * to slow down and the photo waits.
     */
    const val MAX_TURN_RATE = 0.7f

    /** [radians] brought into 0..2π. */
    fun normalise(radians: Float): Float {
        val full = (2 * PI).toFloat()
        val a = radians % full
        return if (a < 0f) a + full else a
    }

    /** The photo slot (0 until [SHOTS]) nearest the angle [around] (radians from the first photo). */
    fun slotAt(around: Float): Int = (normalise(around) / STEP).roundToInt() % SHOTS

    /**
     * The slot to take now at angle [around], or null when none is due: the nearest slot, if it hasn't
     * been taken ([taken]) and the phone is within [TOLERANCE] of it.
     */
    fun due(around: Float, taken: Set<Int>): Int? {
        val slot = slotAt(around)
        if (slot in taken) return null
        val off = abs(wrap(normalise(around) - slot * STEP))
        return slot.takeIf { off <= TOLERANCE }
    }

    /** Every angle has its photo. */
    fun complete(taken: Set<Int>): Boolean = taken.size >= SHOTS

    /** The slot's angle in whole degrees, for its file name. */
    fun degrees(slot: Int): Int = slot * 360 / SHOTS

    private fun wrap(radians: Float): Float = PanoramaPlan.wrap(radians)
}
