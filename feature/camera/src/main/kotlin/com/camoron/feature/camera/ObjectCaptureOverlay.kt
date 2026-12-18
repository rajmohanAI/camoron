package com.camoron.feature.camera

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.camoron.core.designsystem.Motion
import com.camoron.domain.model.ObjectCapturePlan
import kotlin.math.cos
import kotlin.math.sin

/**
 * The AR object capture guide: corner brackets where the object should stay, and a turntable ring
 * drawn in perspective under it. The ring has one segment for each photo angle; it turns as the
 * user walks round, so each segment sits where that photo was (or will be) taken from, with the
 * front of the ring where the phone is now. Taken angles light up. With no capture running
 * ([guide] null) the ring waits, dimmed, with a hint to start.
 */
@Composable
internal fun ObjectCaptureOverlay(guide: ObjectCaptureGuide?, modifier: Modifier = Modifier) {
    val active = guide != null
    val strength by animateFloatAsState(if (active) 1f else 0.55f, Motion.standard(), label = "object ring")
    Box(modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            drawBrackets(strength)
            drawRing(guide, strength)
        }
        val text = when {
            guide == null -> stringResource(R.string.object_start)
            guide.tooFast -> stringResource(R.string.object_too_fast)
            else -> stringResource(R.string.object_progress, guide.taken.size, ObjectCapturePlan.SHOTS)
        }
        Text(
            text,
            color = if (guide?.tooFast == true) Glass.Accent else Color.White,
            fontSize = 15.sp,
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 56.dp, start = 16.dp, end = 16.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.6f))
                .padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
}

/** Corner brackets around the middle of the preview: keep the object inside them. */
private fun DrawScope.drawBrackets(strength: Float) {
    val side = size.minDimension * BRACKET_SIZE
    val left = (size.width - side) / 2
    val top = size.height * RING_CENTRE_Y - side * 0.85f
    val arm = side * 0.16f
    val stroke = 3.dp.toPx()
    val colour = Color.White.copy(alpha = 0.85f * strength)
    val corners = listOf(
        Offset(left, top) to Offset(1f, 1f),
        Offset(left + side, top) to Offset(-1f, 1f),
        Offset(left, top + side) to Offset(1f, -1f),
        Offset(left + side, top + side) to Offset(-1f, -1f),
    )
    for ((corner, inward) in corners) {
        drawLine(colour, corner, corner + Offset(arm * inward.x, 0f), stroke, StrokeCap.Round)
        drawLine(colour, corner, corner + Offset(0f, arm * inward.y), stroke, StrokeCap.Round)
    }
}

/**
 * The turntable: an ellipse (a circle on the ground seen from above at an angle), with a segment
 * per photo angle. A segment at angle a around the object is drawn at (a − around), so the one
 * the phone is at now sits at the front, nearest the user. Segments behind the object are fainter.
 */
private fun DrawScope.drawRing(guide: ObjectCaptureGuide?, strength: Float) {
    val centre = Offset(size.width / 2, size.height * RING_CENTRE_Y)
    val rx = size.width * RING_WIDTH / 2
    val ry = rx * RING_TILT
    val around = guide?.around ?: 0f
    val taken = guide?.taken.orEmpty()
    fun at(theta: Float) = Offset(centre.x + rx * sin(theta), centre.y + ry * cos(theta))

    drawOval(
        Color.Black.copy(alpha = 0.25f * strength),
        topLeft = Offset(centre.x - rx, centre.y - ry),
        size = Size(rx * 2, ry * 2),
    )
    // Back first, so the front segments draw over them.
    val order = (0 until ObjectCapturePlan.SHOTS).sortedBy { cos(it * ObjectCapturePlan.STEP - around) }
    for (slot in order) {
        val theta = slot * ObjectCapturePlan.STEP - around
        val depth = (cos(theta) + 1f) / 2f // 0 at the back, 1 at the front
        val half = ObjectCapturePlan.STEP * SEGMENT_FILL / 2
        val done = slot in taken
        val colour = if (done) Glass.Accent else Color.White
        val alpha = (if (done) 0.55f + 0.45f * depth else 0.2f + 0.35f * depth) * strength
        val width = (3f + 4f * depth).dp.toPx()
        // A few points along the arc, so segments curve with the ellipse.
        val steps = 4
        for (i in 0 until steps) {
            val a = theta - half + 2 * half * i / steps
            val b = theta - half + 2 * half * (i + 1) / steps
            drawLine(colour.copy(alpha = alpha), at(a), at(b), width, StrokeCap.Round)
        }
    }
    // Where the phone is now: the front of the ring.
    val here = at(0f)
    val marker = if (guide?.tooFast == true) Glass.Recording else Color.White
    drawCircle(marker.copy(alpha = strength), radius = 9.dp.toPx(), center = here)
    drawCircle(Glass.Accent.copy(alpha = strength), radius = 5.dp.toPx(), center = here, style = Stroke(width = 3.dp.toPx()))
}

/** Where the ring's centre sits, as a fraction of the preview's height. */
private const val RING_CENTRE_Y = 0.66f

/** The ring's width as a fraction of the preview's. */
private const val RING_WIDTH = 0.78f

/** Height over width of the ring: how far it is tilted away, like a turntable seen from above. */
private const val RING_TILT = 0.3f

/** How much of each angle's share of the ring its segment fills; the rest is the gap. */
private const val SEGMENT_FILL = 0.7f

/** The brackets' side as a fraction of the preview's shorter side. */
private const val BRACKET_SIZE = 0.6f
