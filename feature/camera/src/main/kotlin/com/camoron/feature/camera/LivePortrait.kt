package com.camoron.feature.camera

/**
 * Portrait's live background blur, in two halves that run side by side so the blur keeps up with
 * a moving subject: finding the subject takes the models a moment, blurring around it takes a few
 * milliseconds and happens on every frame.
 */
interface LivePortrait {
    /** Works out the subject of a small upright frame (ARGB, width, height). Slow; one at a time. */
    suspend fun findSubject(pixels: IntArray, width: Int, height: Int)

    /**
     * The overlay for this frame: the blurred background, the subject left transparent where it
     * is now. Null shows the sharp picture (nothing to keep sharp, or the subject can't be followed).
     */
    suspend fun render(pixels: IntArray, width: Int, height: Int): IntArray?

    /**
     * How long to wait after a [findSubject] before the next, asked on every frame: none once the
     * user taps another subject, short while the subject moves, long while it holds still (the
     * tracker keeps the blur on it in between), and a pause while a photo is being taken, so the
     * models never compete with the shot or keep the phone busy for nothing.
     */
    fun findGapMs(): Long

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
