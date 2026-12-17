package com.camoron.feature.editor

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.camoron.core.common.DiagnosticLog
import com.camoron.domain.model.ScanMath
import com.camoron.domain.model.ScanMesh
import com.camoron.domain.model.ScanSet
import com.camoron.domain.model.ScanShot
import com.camoron.domain.repository.ObjectScanner
import com.camoron.domain.repository.ScanBuildException
import com.camoron.domain.repository.ScanModel
import com.camoron.domain.repository.ScanProgress
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class Scan3dUiState(
    val loading: Boolean = true,
    val sets: List<ScanSet> = emptyList(),
    val models: List<ScanModel> = emptyList(),
    /** A build in progress, or null. */
    val building: ScanProgress? = null,
    val error: ScanBuildException.Reason? = null,
    /** The model shown in the viewer, with its mesh once loaded. */
    val open: ScanModel? = null,
    val openMesh: ScanMesh? = null,
)

@HiltViewModel
class Scan3dViewModel @Inject constructor(
    private val scanner: ObjectScanner,
) : ViewModel() {

    /** Whether this phone can build models; the 3D Scanner is hidden where it can't. */
    val supported: Boolean = scanner.isSupported()

    private val _state = MutableStateFlow(Scan3dUiState())
    val state: StateFlow<Scan3dUiState> = _state.asStateFlow()
    private var buildJob: Job? = null
    private var startedFor: String? = null

    /** Lists sets and models; with [setId] (from Object mode) builds that set straight away. */
    fun start(setId: String?) {
        viewModelScope.launch {
            refresh()
            if (setId != null && setId != startedFor) {
                startedFor = setId
                _state.value.sets.firstOrNull { it.id == setId }?.let(::build)
            }
        }
    }

    suspend fun refresh() {
        val sets = scanner.sets()
        val models = scanner.models()
        _state.update { it.copy(loading = false, sets = sets, models = models) }
    }

    fun build(set: ScanSet) {
        if (buildJob?.isActive == true) return
        buildJob = viewModelScope.launch {
            _state.update { it.copy(building = ScanProgress(ScanProgress.Stage.READING, 0f), error = null) }
            try {
                val model = scanner.build(set) { progress -> _state.update { it.copy(building = progress) } }
                refresh()
                _state.update { it.copy(building = null) }
                open(model)
            } catch (e: CancellationException) {
                _state.update { it.copy(building = null) }
                throw e
            } catch (e: ScanBuildException) {
                DiagnosticLog.record(TAG, "No model: ${e.message}", e)
                _state.update { it.copy(building = null, error = e.reason) }
            } catch (e: Exception) {
                DiagnosticLog.record(TAG, "Building the model failed", e)
                _state.update { it.copy(building = null, error = ScanBuildException.Reason.FAILED) }
            }
        }
    }

    /** Photos picked by hand, in order round the object: spread evenly over the circle. */
    fun buildFromPhotos(uris: List<String>) {
        if (uris.size < ScanMath.MIN_SHOTS) {
            _state.update { it.copy(error = ScanBuildException.Reason.TOO_FEW_PHOTOS) }
            return
        }
        val yaws = ScanMath.evenYaws(uris.size)
        build(ScanSet("picked-${System.currentTimeMillis()}", uris.mapIndexed { i, uri -> ScanShot(uri, yaws[i]) }))
    }

    fun cancelBuild() {
        buildJob?.cancel()
    }

    fun open(model: ScanModel) {
        _state.update { it.copy(open = model, openMesh = null) }
        viewModelScope.launch {
            val mesh = scanner.load(model)
            _state.update { if (it.open == model) it.copy(openMesh = mesh) else it }
        }
    }

    fun close() = _state.update { it.copy(open = null, openMesh = null) }

    fun delete(model: ScanModel) {
        viewModelScope.launch {
            scanner.delete(model)
            close()
            refresh()
        }
    }

    fun dismissError() = _state.update { it.copy(error = null) }

    private companion object {
        const val TAG = "Scan3d"
    }
}
