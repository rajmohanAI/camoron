package com.camoron.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camoron.domain.model.CameraExtension
import com.camoron.domain.model.CameraSettings
import com.camoron.domain.model.DeviceProfile
import com.camoron.domain.model.LensFacing
import com.camoron.domain.model.TrialStatus
import com.camoron.domain.repository.CameraController
import com.camoron.domain.repository.SettingsRepository
import com.camoron.domain.usecase.ObserveTrial
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SettingsUiState(
    val settings: CameraSettings = CameraSettings(),
    val profile: DeviceProfile? = null,
    /** The free trial, for the countdown at the top of Profile; null until read. */
    val trial: TrialStatus? = null,
) {
    /** Japan, Korea and some other regions require an audible shutter; the switch is locked there. */
    val shutterSoundLocked: Boolean get() = profile?.mustPlayShutterSound == true

    /** Phone's HDR uses the maker's own HDR (or automatic) mode, so it is offered only where one exists. */
    val showPhoneHdr: Boolean
        get() = profile?.cameras.orEmpty().any { CameraExtension.HDR in it.extensions || CameraExtension.AUTO in it.extensions }

    /** Focus tracking follows a tapped subject, which needs a camera that can focus on a chosen spot. */
    val showAfTracking: Boolean get() = profile?.cameras.orEmpty().any { it.supportsTapToFocus }

    /** Mirroring only applies to selfies, so it needs a front camera. */
    val showSelfieMirror: Boolean get() = profile?.bestCamera(LensFacing.FRONT) != null
}

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val repository: SettingsRepository,
    private val camera: CameraController,
    observeTrial: ObserveTrial,
) : ViewModel() {

    private val profile = MutableStateFlow<DeviceProfile?>(null)

    val uiState: StateFlow<SettingsUiState> = combine(repository.settings, profile, observeTrial(), ::SettingsUiState)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    init {
        viewModelScope.launch { profile.value = runCatching { camera.deviceProfile() }.getOrNull() }
    }

    fun setSelfieMirror(on: Boolean) = update { it.copy(selfieMirror = on) }
    fun setShutterSound(on: Boolean) {
        if (uiState.value.shutterSoundLocked) return
        update { it.copy(shutterSound = on) }
    }
    fun setAutoFocusTracking(on: Boolean) = update { it.copy(autoFocusTracking = on) }
    fun setGrid(on: Boolean) = update { it.copy(grid = on) }
    fun setLeveller(on: Boolean) = update { it.copy(leveller = on) }
    fun setPhoneHdr(on: Boolean) = update { it.copy(phoneHdr = on) }
    fun setGeotag(on: Boolean) = update { it.copy(geotag = on) }

    fun reset() {
        viewModelScope.launch { repository.reset() }
    }

    private fun update(transform: (CameraSettings) -> CameraSettings) {
        viewModelScope.launch { repository.update(transform) }
    }
}
