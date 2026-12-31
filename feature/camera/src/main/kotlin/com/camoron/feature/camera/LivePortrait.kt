package com.camoron.feature.camera

/**
 * Portrait's live viewfinder, frame-locked: each frame is shown only once its own subject has been
 * found and its background blurred, from that frame's own pixels, so the cutout can never land
 * beside the subject. The viewfinder in Portrait updates as fast as that takes.
 */
interface LivePortrait {
    /**
     * The finished frame for [pixels] (ARGB, [width]×[height], upright, as on screen): opaque
     * ARGB of the same size, or null to show the plain live picture (nothing to keep sharp, or
     * the models can't run). One at a time.
     */
    suspend fun process(pixels: IntArray, width: Int, height: Int): IntArray?

    /** Portrait closed or the picture went away: start afresh next time. */
    fun stop()
}

/** One live Portrait frame as the camera saw it ([original]) and as the viewfinder showed it ([shown]). */
class PortraitSample(
    val width: Int,
    val height: Int,
    val original: IntArray,
    val shown: IntArray,
    /** Share of the frame kept sharp, 0..1. */
    val coverage: Float,
)

/** How the live Portrait blur has been doing, for the Camoron Tester's report. */
data class PortraitLiveStats(
    /** Frames blurred (or tried). */
    val frames: Int,
    /** Of those, frames that showed the blur. */
    val blurred: Int,
    val avgRenderMs: Float,
    /** Times the models looked for the subject. */
    val finds: Int,
    /** Of those, times they found one. */
    val found: Int,
    val avgFindMs: Float,
    /** Frames per second shown, over the time since the first frame. */
    val fps: Float,
)

internal class PortraitCounters {
    private var frames = 0
    private var blurred = 0
    private var renderNanos = 0L
    private var finds = 0
    private var found = 0
    private var findNanos = 0L
    private var firstAt = 0L
    private var lastAt = 0L

    @Synchronized
    fun rendered(nanos: Long, shown: Boolean) {
        val now = System.nanoTime()
        if (frames == 0) firstAt = now
        lastAt = now
        frames++
        if (shown) blurred++
        renderNanos += nanos
    }

    @Synchronized
    fun found(nanos: Long, success: Boolean) {
        finds++
        if (success) found++
        findNanos += nanos
    }

    @Synchronized
    fun reset() {
        frames = 0
        blurred = 0
        renderNanos = 0
        finds = 0
        found = 0
        findNanos = 0
    }

    @Synchronized
    fun snapshot(): PortraitLiveStats {
        val seconds = (lastAt - firstAt) / 1e9f
        return PortraitLiveStats(
            frames = frames,
            blurred = blurred,
            avgRenderMs = if (frames == 0) 0f else renderNanos / 1e6f / frames,
            finds = finds,
            found = found,
            avgFindMs = if (finds == 0) 0f else findNanos / 1e6f / finds,
            fps = if (frames > 1 && seconds > 0f) (frames - 1) / seconds else 0f,
        )
    }
}
