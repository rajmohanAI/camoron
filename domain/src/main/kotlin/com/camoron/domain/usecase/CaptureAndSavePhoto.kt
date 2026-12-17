package com.camoron.domain.usecase

import com.camoron.domain.model.CapturedImage
import com.camoron.domain.model.ImagePoint
import com.camoron.domain.model.PhotoAdjustments
import com.camoron.domain.repository.CameraController
import com.camoron.domain.repository.MediaRepository
import com.camoron.domain.repository.PhotoProcessor
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject

/**
 * Capture path: take the camera's own fully processed photo (or a merged burst for Night), match it
 * to the preview, give it a gentle auto-optimisation and save it.
 */
class CaptureAndSavePhoto @Inject constructor(
    private val camera: CameraController,
    private val media: MediaRepository,
    private val processor: PhotoProcessor,
) {
    /** One photo is processed and saved at a time, so quick shots don't pile up full-size images in memory. */
    private val saving = Mutex()

    /** Portrait's live viewfinder subject; see [PhotoProcessor.portraitSubject]. */
    suspend fun portraitSubject(pixels: IntArray, width: Int, height: Int, focus: ImagePoint? = null): FloatArray? =
        processor.portraitSubject(pixels, width, height, focus)

    /** Portrait's live viewfinder blur; see [PhotoProcessor.portraitOverlay]. */
    suspend fun portraitOverlay(pixels: IntArray, width: Int, height: Int, mask: FloatArray, strength: Float): IntArray? =
        processor.portraitOverlay(pixels, width, height, mask, strength)

    /**
     * Returns the gallery URI of the JPEG; the DNG, if any, is saved alongside it untouched (RAW keeps
     * the full sensor frame, so crop, look and mirror apply to the JPEG only).
     *
     * With [nightFrames] above 1 the photo is a merged night burst instead (no RAW). With
     * [detailFrames] above 1 it is a merged and developed RAW burst (Detail mode; no DNG is saved).
     *
     * [onCaptured] runs as soon as the camera has delivered the photo, before optimising and saving, with
     * the camera's photo, so the shot can be shown at once and the shutter is ready for the next one
     * straight away. A failed capture is retried once: some phones reject a still request issued
     * while the session is still settling.
     */
    suspend operator fun invoke(
        deviceRotationDegrees: Int,
        includeRaw: Boolean = false,
        adjustments: PhotoAdjustments = PhotoAdjustments.NONE,
        nightFrames: Int = 0,
        detailFrames: Int = 0,
        onCaptured: (CapturedImage) -> Unit = {},
        inset: (suspend () -> CapturedImage?)? = null,
    ): String {
        if (detailFrames > 1) {
            val burst = retryOnce { camera.captureRawBurst(deviceRotationDegrees, detailFrames) }
            onCaptured(burst.preview)
            return saving.withLock { media.save(adjust(processor.developRaw(burst), adjustments)) }
        }
        if (nightFrames > 1) {
            val frames = retryOnce { camera.captureBurst(deviceRotationDegrees, nightFrames) }
            onCaptured(frames.first())
            return saving.withLock { media.save(adjust(processor.mergeNight(frames, adjustments.cropAspect), adjustments)) }
        }
        // Dual capture takes the second camera's photo at the same moment.
        val (bundle, insetPhoto) = coroutineScope {
            val second = inset?.let { async { runCatching { it() }.getOrNull() } }
            val main = retryOnce { camera.capture(deviceRotationDegrees, includeRaw) }
            main to second?.await()
        }
        onCaptured(bundle.primary)
        val withInset = if (insetPhoto != null) adjustments.copy(inset = insetPhoto) else adjustments
        return saving.withLock {
            val uri = media.save(adjust(bundle.primary, withInset))
            bundle.raw?.let { media.save(it) }
            uri
        }
    }

    /** One panorama frame, kept in memory until [savePanorama]. */
    suspend fun captureFrame(deviceRotationDegrees: Int): CapturedImage =
        retryOnce { camera.capture(deviceRotationDegrees, includeRaw = false) }.primary

    /**
     * Stitches panorama [frames] taken at [yaws] (radians; tilts when [vertical]) and saves the
     * result with [adjustments]; returns its gallery URI, or null when the frames couldn't be stitched.
     */
    suspend fun savePanorama(
        frames: List<CapturedImage>,
        yaws: List<Float>,
        focalLength35mm: Float?,
        adjustments: PhotoAdjustments,
        vertical: Boolean = false,
    ): String? = saving.withLock {
        val stitched = processor.stitchPanorama(frames, yaws, focalLength35mm, vertical) ?: return@withLock null
        media.save(adjust(stitched, adjustments))
    }

    private suspend fun <T> retryOnce(block: suspend () -> T): T = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        delay(RETRY_DELAY_MS)
        block()
    }

    private suspend fun adjust(image: CapturedImage, adjustments: PhotoAdjustments): CapturedImage =
        if (adjustments.isIdentity) image else processor.apply(image, adjustments)

    private companion object {
        const val RETRY_DELAY_MS = 300L
    }
}
