package com.camoron.domain

import com.camoron.domain.portrait.PortraitMotionCheck
import com.camoron.domain.portrait.PortraitTracker
import com.google.common.truth.Truth.assertThat
import org.junit.Test

class PortraitTrackerTest {

    private val w = 120
    private val h = 200

    @Test
    fun `a still subject keeps its mask, with only a thin margin`() {
        val truth = PortraitMotionCheck.subject(w, h, 60f, 80f)
        val luma = PortraitMotionCheck.frame(w, h, truth, 60f, 80f)
        val tracker = PortraitTracker()
        tracker.setSubject(truth, luma, w, h)
        val mask = tracker.follow(luma, w, h)!!
        assertThat(tracker.offset).isEqualTo(0 to 0)
        assertThat(PortraitMotionCheck.cropped(truth, mask)).isEqualTo(0f)
        assertThat(PortraitMotionCheck.sharpBackground(truth, mask)).isLessThan(0.03f)
    }

    @Test
    fun `the mask follows a subject that moved since it was made`() {
        val before = PortraitMotionCheck.subject(w, h, 50f, 80f)
        val tracker = PortraitTracker()
        tracker.setSubject(before, PortraitMotionCheck.frame(w, h, before, 50f, 80f), w, h)
        val after = PortraitMotionCheck.subject(w, h, 62f, 76f)
        val mask = tracker.follow(PortraitMotionCheck.frame(w, h, after, 62f, 76f), w, h)!!
        assertThat(tracker.offset).isEqualTo(12 to -4)
        assertThat(PortraitMotionCheck.cropped(after, mask)).isLessThan(0.005f)
        // Without following, a good part of the subject would have been blurred.
        assertThat(PortraitMotionCheck.cropped(after, before)).isGreaterThan(0.1f)
    }

    @Test
    fun `a moving subject is never cut into, where the stale mask would be`() {
        val result = PortraitMotionCheck.run(frames = 60, speed = 4f, lag = 4, every = 3)
        println("moving: $result")
        assertThat(result.croppedStale).isGreaterThan(0.05f)
        assertThat(result.croppedTracked).isLessThan(0.02f)
        assertThat(result.lostFrames).isEqualTo(0)
        // Only a modest sharp margin is left around the subject.
        assertThat(result.sharpBackground).isLessThan(0.08f)
    }

    @Test
    fun `a fast subject still keeps sharp`() {
        val result = PortraitMotionCheck.run(frames = 40, speed = 9f, lag = 5, every = 4)
        println("fast: $result")
        assertThat(result.croppedTracked).isLessThan(0.03f)
    }

    @Test
    fun `nothing to follow without a subject, or once cleared`() {
        val tracker = PortraitTracker()
        val luma = FloatArray(w * h)
        assertThat(tracker.follow(luma, w, h)).isNull()
        val truth = PortraitMotionCheck.subject(w, h, 60f, 80f)
        tracker.setSubject(truth, PortraitMotionCheck.frame(w, h, truth, 60f, 80f), w, h)
        tracker.clear()
        assertThat(tracker.follow(luma, w, h)).isNull()
    }

    @Test
    fun `a frame of another size is not followed`() {
        val truth = PortraitMotionCheck.subject(w, h, 60f, 80f)
        val tracker = PortraitTracker()
        tracker.setSubject(truth, PortraitMotionCheck.frame(w, h, truth, 60f, 80f), w, h)
        assertThat(tracker.follow(FloatArray(h * w), h, w)).isNull()
    }

    @Test
    fun `a whole new scene is let go rather than blurred wrongly`() {
        val truth = PortraitMotionCheck.subject(w, h, 60f, 80f)
        val tracker = PortraitTracker()
        tracker.setSubject(truth, PortraitMotionCheck.frame(w, h, truth, 60f, 80f), w, h)
        val other = FloatArray(w * h) { if ((it / 7 + it % w / 5) % 2 == 0) 0.05f else 0.95f }
        assertThat(tracker.follow(other, w, h)).isNull()
    }

    @Test
    fun `max filter matches a plain search`() {
        val src = FloatArray(17 * 11) { ((it * 37) % 101) / 100f }
        for (r in 0..6) {
            val fast = PortraitTracker.maxFilter(src, 17, 11, r)
            for (y in 0 until 11) for (x in 0 until 17) {
                var m = 0f
                for (yy in (y - r).coerceAtLeast(0)..(y + r).coerceAtMost(10)) for (xx in (x - r).coerceAtLeast(0)..(x + r).coerceAtMost(16)) {
                    m = maxOf(m, src[yy * 17 + xx])
                }
                assertThat(fast[y * 17 + x]).isEqualTo(m)
            }
        }
    }
}
