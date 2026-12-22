package com.camoron.feature.camera

/**
 * Portrait's live viewfinder. The GPU builds every frame itself (see [PreviewRenderer]): the
 * subject sharp, the background blurred, both from that same frame. This side finds the subject
 * on a small copy of a frame every so often and says how soft the background should be.
 */
interface LivePortrait {
    /**
     * The subject of a small upright frame (ARGB, width, height), as a mask of the same size (1
     * keep sharp, 0 blur), or null when there is nothing to keep sharp. One look missing the
     * subject (a blink, a turn of the head) gives back the last mask, so the blur doesn't blink.
     * Slow; one at a time.
     */
    suspend fun findSubject(pixels: IntArray, width: Int, height: Int): FloatArray?

    /**
     * The background blur for a frame shown at [nowNs], as a share of the picture's long side;
     * eased towards what the subject's size calls for ([com.camoron.domain.portrait.PortraitAutoBlur]).
     */
    fun blurShare(nowNs: Long): Float

    /**
     * How long to wait after a [findSubject] before the next, asked on every frame: none once the
     * user taps another subject, short while the subject moves, longer while it holds still, and
     * a pause while a photo is being taken, so the models never compete with the shot.
     */
    fun findGapMs(): Long

    /** A frame was drawn in [nanos]; [blurred] if it showed the blur. For the tester's report. */
    fun frameDrawn(nanos: Long, blurred: Boolean)

    /** Portrait closed or the picture went away: forget the subject. */
    fun stop()
}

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
