package com.camoron.data.settings

import com.camoron.domain.model.AspectRatioSetting
import com.camoron.domain.model.CameraSettings
import com.camoron.domain.model.FlashMode
import com.camoron.domain.model.NightSetting
import com.camoron.domain.model.ShotLook
import com.camoron.domain.model.SkyObjectSize
import com.camoron.domain.model.TimelapseSpeed
import com.camoron.domain.model.TimerSetting
import com.camoron.domain.model.VideoResolution
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

class StoredCameraSettingsTest {

    @Test
    fun `round trips through the serializer`() = runBlocking {
        val settings = CameraSettings(
            flash = FlashMode.AUTO,
            timer = TimerSetting.FIVE,
            aspectRatio = AspectRatioSetting.FULL_SCREEN,
            selfieMirror = false,
            grid = true,
            night = NightSetting.AUTO,
            look = ShotLook.STUDIO,
            enhance = false,
            videoResolution = VideoResolution.UHD,
            timelapseSpeed = TimelapseSpeed.X60,
            skyObjectSize = SkyObjectSize.HUGE,
            skyMusic = false,
        )
        val out = ByteArrayOutputStream()
        StoredCameraSettingsSerializer.writeTo(StoredCameraSettings.from(settings), out)
        val read = StoredCameraSettingsSerializer.readFrom(ByteArrayInputStream(out.toByteArray()))
        assertThat(read.toDomain()).isEqualTo(settings)
    }

    @Test
    fun `unknown enum names fall back to defaults`() {
        val stored = StoredCameraSettings(flash = "STROBE", timer = "TEN", grid = true)
        assertThat(stored.toDomain()).isEqualTo(CameraSettings(grid = true))
    }

    @Test
    fun `night saved as off before auto became the default moves to auto once`() {
        assertThat(StoredCameraSettings(night = "OFF").toDomain().night).isEqualTo(NightSetting.AUTO)
        val chosenSince = StoredCameraSettings.from(CameraSettings(night = NightSetting.OFF))
        assertThat(chosenSince.toDomain().night).isEqualTo(NightSetting.OFF)
    }

    @Test
    fun `photos saved as 3 by 4 before full screen became the default move to full screen once`() {
        assertThat(StoredCameraSettings(aspectRatio = "RATIO_3_4", version = 2).toDomain().aspectRatio)
            .isEqualTo(AspectRatioSetting.FULL_SCREEN)
        val chosenSince = StoredCameraSettings.from(CameraSettings(aspectRatio = AspectRatioSetting.RATIO_3_4))
        assertThat(chosenSince.toDomain().aspectRatio).isEqualTo(AspectRatioSetting.RATIO_3_4)
        assertThat(StoredCameraSettings(aspectRatio = "RATIO_9_16", version = 2).toDomain().aspectRatio)
            .isEqualTo(AspectRatioSetting.RATIO_9_16)
    }

    @Test
    fun `empty record is the defaults`() {
        assertThat(StoredCameraSettings().toDomain()).isEqualTo(CameraSettings())
    }
}
