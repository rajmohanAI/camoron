package com.camoron.data.settings

import androidx.datastore.core.CorruptionException
import androidx.datastore.core.Serializer
import com.camoron.domain.model.AspectRatioSetting
import com.camoron.domain.model.CameraSettings
import com.camoron.domain.model.FlashMode
import com.camoron.domain.model.NightSetting
import com.camoron.domain.model.ShotLook
import com.camoron.domain.model.SkyObjectSize
import com.camoron.domain.model.TimelapseSpeed
import com.camoron.domain.model.TimerSetting
import com.camoron.domain.model.VideoResolution
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.InputStream
import java.io.OutputStream

/**
 * Persisted camera preferences. Enums are stored by name so a renamed or removed value falls back
 * to its default instead of corrupting the file.
 */
@Serializable
internal data class StoredCameraSettings(
    val flash: String? = null,
    val timer: String? = null,
    val aspectRatio: String? = null,
    val selfieMirror: Boolean? = null,
    val shutterSound: Boolean? = null,
    val autoFocusTracking: Boolean? = null,
    val grid: Boolean? = null,
    val leveller: Boolean? = null,
    val night: String? = null,
    val look: String? = null,
    val enhance: Boolean? = null,
    val phoneHdr: Boolean? = null,
    val geotag: Boolean? = null,
    val videoResolution: String? = null,
    val timelapseSpeed: String? = null,
    val skyObjectSize: String? = null,
    val skyMusic: Boolean? = null,
    /** Format version; missing in files written before Night defaulted to Auto. 3 since full screen became the default shape. */
    val version: Int? = null,
) {
    fun toDomain(): CameraSettings {
        val defaults = CameraSettings()
        return CameraSettings(
            flash = enumOrNull<FlashMode>(flash) ?: defaults.flash,
            timer = enumOrNull<TimerSetting>(timer) ?: defaults.timer,
            // Photos used to default to 3:4, so older files hold 3:4 whether or not anyone chose it.
            // Move them to the new full screen default once, as Night below.
            aspectRatio = enumOrNull<AspectRatioSetting>(aspectRatio)
                ?.takeUnless { it == AspectRatioSetting.RATIO_3_4 && (version ?: 0) < FULL_SCREEN_VERSION }
                ?: defaults.aspectRatio,
            selfieMirror = selfieMirror ?: defaults.selfieMirror,
            shutterSound = shutterSound ?: defaults.shutterSound,
            autoFocusTracking = autoFocusTracking ?: defaults.autoFocusTracking,
            grid = grid ?: defaults.grid,
            leveller = leveller ?: defaults.leveller,
            // Night used to default to Off, so older files hold Off whether or not anyone chose it.
            // Move them to the new Auto default once; the next save records the current version.
            night = enumOrNull<NightSetting>(night)
                ?.takeUnless { it == NightSetting.OFF && (version ?: 0) < NIGHT_AUTO_VERSION }
                ?: defaults.night,
            look = enumOrNull<ShotLook>(look) ?: defaults.look,
            enhance = enhance ?: defaults.enhance,
            phoneHdr = phoneHdr ?: defaults.phoneHdr,
            geotag = geotag ?: defaults.geotag,
            videoResolution = enumOrNull<VideoResolution>(videoResolution) ?: defaults.videoResolution,
            timelapseSpeed = enumOrNull<TimelapseSpeed>(timelapseSpeed) ?: defaults.timelapseSpeed,
            skyObjectSize = enumOrNull<SkyObjectSize>(skyObjectSize) ?: defaults.skyObjectSize,
            skyMusic = skyMusic ?: defaults.skyMusic,
        )
    }

    companion object {
        fun from(settings: CameraSettings) = StoredCameraSettings(
            flash = settings.flash.name,
            timer = settings.timer.name,
            aspectRatio = settings.aspectRatio.name,
            selfieMirror = settings.selfieMirror,
            shutterSound = settings.shutterSound,
            autoFocusTracking = settings.autoFocusTracking,
            grid = settings.grid,
            leveller = settings.leveller,
            night = settings.night.name,
            look = settings.look.name,
            enhance = settings.enhance,
            phoneHdr = settings.phoneHdr,
            geotag = settings.geotag,
            videoResolution = settings.videoResolution.name,
            timelapseSpeed = settings.timelapseSpeed.name,
            skyObjectSize = settings.skyObjectSize.name,
            skyMusic = settings.skyMusic,
            version = CURRENT_VERSION,
        )

        /** The version in which Night's default became Auto. */
        private const val NIGHT_AUTO_VERSION = 2

        /** The version in which photos' default shape became full screen. */
        private const val FULL_SCREEN_VERSION = 3
        const val CURRENT_VERSION = FULL_SCREEN_VERSION
    }
}

private inline fun <reified T : Enum<T>> enumOrNull(name: String?): T? =
    name?.let { n -> enumValues<T>().firstOrNull { it.name == n } }

internal object StoredCameraSettingsSerializer : Serializer<StoredCameraSettings> {
    private val json = Json { ignoreUnknownKeys = true }

    override val defaultValue = StoredCameraSettings()

    override suspend fun readFrom(input: InputStream): StoredCameraSettings = try {
        json.decodeFromString(StoredCameraSettings.serializer(), input.readBytes().decodeToString())
    } catch (e: SerializationException) {
        throw CorruptionException("Unreadable camera settings", e)
    }

    override suspend fun writeTo(t: StoredCameraSettings, output: OutputStream) {
        output.write(json.encodeToString(StoredCameraSettings.serializer(), t).encodeToByteArray())
    }
}
