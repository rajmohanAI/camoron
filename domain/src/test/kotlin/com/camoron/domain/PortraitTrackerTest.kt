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
    fun `auto exposure brightening the picture doesn't leave the background sharp`() {
        // Dec 2026: as auto exposure settled, the whole frame read as changed and a wide patch of
        // background around a still subject stayed sharp.
        val truth = PortraitMotionCheck.subject(w, h, 60f, 80f)
        val luma = PortraitMotionCheck.frame(w, h, truth, 60f, 80f)
        val tracker = PortraitTracker()
        tracker.setSubject(truth, luma, w, h)
        val brighter = FloatArray(luma.size) { (luma[it] * 1.15f).coerceAtMost(1f) }
        val mask = tracker.follow(brighter, w, h)!!
        assertThat(tracker.offset).isEqualTo(0 to 0)
        assertThat(PortraitMotionCheck.cropped(truth, mask)).isEqualTo(0f)
        assertThat(PortraitMotionCheck.sharpBackground(truth, mask)).isLessThan(0.03f)
    }

    @Test
    fun `a real viewfinder's grain, exposure swings and shaking hand keep a tight edge`() {
        val still = PortraitMotionCheck.run(frames = 40, speed = 0f, noise = 0.03f, shake = 2f, exposure = 0.15f)
        println("still, real: $still")
        assertThat(still.croppedTracked).isLessThan(0.01f)
        assertThat(still.lostFrames).isEqualTo(0)
        assertThat(still.sharpBackground).isLessThan(0.04f)
        val moving = PortraitMotionCheck.run(frames = 60, speed = 4f, noise = 0.03f, shake = 2f, exposure = 0.15f)
        println("moving, real: $moving")
        assertThat(moving.croppedTracked).isLessThan(0.02f)
        assertThat(moving.lostFrames).isEqualTo(0)
        assertThat(moving.sharpBackground).isLessThan(0.1f)
    }

    @Test
    fun `one unmatched frame holds the blur instead of blinking it off`() {
        val truth = PortraitMotionCheck.subject(w, h, 60f, 80f)
        val luma = PortraitMotionCheck.frame(w, h, truth, 60f, 80f)
        val tracker = PortraitTracker()
        tracker.setSubject(truth, luma, w, h)
        assertThat(tracker.follow(luma, w, h)).isNotNull()
        val other = FloatArray(w * h) { if ((it / 7 + it % w / 5) % 2 == 0) 0.05f else 0.95f }
        // A glitch: the last mask is held, a little wider, never narrower.
        val held = tracker.follow(other, w, h)!!
        assertThat(PortraitMotionCheck.cropped(truth, held)).isEqualTo(0f)
        // Back to normal straight after.
        assertThat(tracker.follow(luma, w, h)).isNotNull()
        // A lasting change is let go after a few frames.
        val answers = (0 until 6).map { tracker.follow(other, w, h) }
        assertThat(answers.last()).isNull()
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
        // Nothing shown yet to hold, so straight to the sharp picture.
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
