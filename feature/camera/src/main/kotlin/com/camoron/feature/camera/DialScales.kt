package com.camoron.feature.camera

import com.camoron.domain.model.Histogram
import com.camoron.domain.model.WhiteBalance
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** One click of a Pro dial: the value it sets, how it reads, and whether it is a whole stop. */
data class DialStop(val value: Long, val label: String, val major: Boolean)

/**
 * The clicks a Pro dial moves through, as a camera's own dials have them: ISO and shutter in
 * third stops with the whole stops marked, EV in the camera's own steps, colour temperature in
 * 100 K steps. Every stop is one the camera can actually set.
 */
class DialScale(val stops: List<DialStop>, private val logarithmic: Boolean) {

    val lastIndex: Int get() = stops.lastIndex

    /** The click nearest [value]: by ratio on ISO and shutter, by difference on the others. */
    fun indexOf(value: Long): Int {
        if (stops.isEmpty()) return 0
        return stops.indices.minBy { distance(stops[it].value, value) }
    }

    operator fun get(index: Int): DialStop = stops[index.coerceIn(0, lastIndex)]

    private fun distance(a: Long, b: Long): Double =
        if (logarithmic) abs(ln(a.coerceAtLeast(1).toDouble() / b.coerceAtLeast(1).toDouble())) else abs((a - b).toDouble())
}

object DialScales {

    /** ISO in third stops between the camera's limits, with its own lowest and highest ISO as ends. */
    fun iso(range: IntRange): DialScale {
        val stops = withEnds(ISO_THIRDS.filter { it in range.first.toLong()..range.last.toLong() }, range.first.toLong(), range.last.toLong())
            .map { DialStop(it, it.toString(), it in ISO_WHOLE) }
        return DialScale(stops, logarithmic = true)
    }

    /** Shutter speeds in third stops, fastest first (as camera dials turn), within the camera's limits. */
    fun shutter(rangeNs: LongRange): DialScale {
        val stops = withEnds(SHUTTER_THIRDS_NS.filter { it in rangeNs }, rangeNs.first, rangeNs.last)
            .map { DialStop(it, ExposureScale.formatShutter(it), it in SHUTTER_WHOLE_NS) }
        return DialScale(stops, logarithmic = true)
    }

    /** Exposure compensation in the camera's own steps; whole EVs are marked. */
    fun ev(range: IntRange, stepSize: Float): DialScale {
        val stops = range.map { steps ->
            val ev = steps * stepSize
            DialStop(steps.toLong(), ExposureScale.formatEv(steps, stepSize), abs(ev - ev.roundToInt()) < 0.01f)
        }
        return DialScale(stops, logarithmic = false)
    }

    /** Colour temperature from warm light to shade, in 100 K steps, marked every 1000 K. */
    fun kelvin(): DialScale {
        val stops = (WhiteBalance.Kelvin.MIN..WhiteBalance.Kelvin.MAX step KELVIN_STEP).map {
            DialStop(it.toLong(), "${it}K", it % 1000 == 0)
        }
        return DialScale(stops, logarithmic = false)
    }

    /** Adds the camera's own limits as the dial's ends, so its whole range can be reached. */
    private fun withEnds(stops: List<Long>, low: Long, high: Long): List<Long> =
        (stops + listOf(low, high).filter { it > 0 }).distinct().sorted()

    private const val KELVIN_STEP = 100

    private val ISO_THIRDS = listOf<Long>(
        25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000, 2500,
        3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 20000, 25600, 32000, 40000, 51200, 64000, 80000, 102400,
    )
    private val ISO_WHOLE = setOf<Long>(25, 50, 100, 200, 400, 800, 1600, 3200, 6400, 12800, 25600, 51200, 102400)

    private fun fraction(denominator: Int) = (1_000_000_000.0 / denominator).roundToLong()
    private fun seconds(s: Double) = (s * 1_000_000_000.0).roundToLong()

    private val SHUTTER_THIRDS_NS: List<Long> = listOf(
        16000, 12800, 10000, 8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000, 800, 640, 500, 400, 320, 250,
        200, 160, 125, 100, 80, 60, 50, 40, 30, 25, 20, 15, 13, 10, 8, 6, 5, 4,
    ).map(::fraction) + listOf(0.3, 0.4, 0.5, 0.6, 0.8, 1.0, 1.3, 1.6, 2.0, 2.5, 3.2, 4.0, 5.0, 6.0, 8.0, 10.0, 13.0, 15.0, 20.0, 25.0, 30.0)
        .map(::seconds)

    private val SHUTTER_WHOLE_NS: Set<Long> = (
        listOf(16000, 8000, 4000, 2000, 1000, 500, 250, 125, 60, 30, 15, 8, 4).map(::fraction) +
            listOf(0.5, 1.0, 2.0, 4.0, 8.0, 15.0, 30.0).map(::seconds)
        ).toSet()
}

/**
 * A light meter from the preview's luminance histogram: how many stops brighter (+) or darker (−)
 * the frame is than middle grey, the way a camera's exposure scale reads in manual mode.
 */
object ExposureMeter {

    /** Stops from middle grey, clamped to ±[LIMIT]; null when there is no picture to meter. */
    fun offsetEv(histogram: Histogram?): Float? {
        val bins = histogram?.bins ?: return null
        val total = bins.sum()
        if (total == 0) return null
        var linear = 0.0
        bins.forEachIndexed { index, count ->
            val level = (index + 0.5) / bins.size
            linear += count * level.pow(GAMMA)
        }
        val mean = linear / total
        if (mean <= 0.0) return -LIMIT
        return log2(mean / MIDDLE_GREY).toFloat().coerceIn(-LIMIT, LIMIT)
    }

    /** "+0.7", "0.0", "−1.3": to the nearest third of a stop. */
    fun format(ev: Float): String {
        val thirds = (ev * 3).roundToInt() / 3f
        val rounded = (thirds * 10).roundToInt() / 10f
        return when {
            rounded > 0 -> "+$rounded"
            rounded < 0 -> "−${-rounded}"
            else -> "0.0"
        }
    }

    const val LIMIT = 3f
    private const val GAMMA = 2.2
    private const val MIDDLE_GREY = 0.18
}
