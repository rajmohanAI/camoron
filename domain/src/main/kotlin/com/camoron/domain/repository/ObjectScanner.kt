package com.camoron.domain.repository

import com.camoron.domain.model.ScanMesh
import com.camoron.domain.model.ScanSet

/** A 3D model the scanner has built and kept. */
data class ScanModel(
    val id: String,
    /** The .glb file, for viewing and sharing. */
    val glbPath: String,
    /** The same model as .ply, for 3D printing and point-cloud tools. */
    val plyPath: String,
    val triangles: Int,
    val createdMillis: Long,
    /** The first photo of the set it was built from, as a thumbnail; null if unknown. */
    val coverUri: String? = null,
)

/** How far a build has got, for the progress screen. */
data class ScanProgress(val stage: Stage, val fraction: Float) {
    enum class Stage { READING, FINDING_OBJECT, CARVING, SURFACE, COLOUR, SAVING }
}

/** Why a build gave no model. */
class ScanBuildException(val reason: Reason, message: String) : Exception(message) {
    enum class Reason { TOO_FEW_PHOTOS, NO_OBJECT_FOUND, FAILED }
}

/**
 * Camoron's 3D Scanner: turns photos taken all round an object (Object mode's sets, or photos the
 * user picks) into a coloured 3D model kept on the phone.
 */
interface ObjectScanner {
    /** Whether this phone can build models; the 3D Scanner is hidden where it can't. */
    fun isSupported(): Boolean

    /** Object mode's photo sets on the phone, newest first. */
    suspend fun sets(): List<ScanSet>

    /** Builds and keeps a model of [set]; throws [ScanBuildException] when it can't. */
    suspend fun build(set: ScanSet, onProgress: (ScanProgress) -> Unit = {}): ScanModel

    /** Models built so far, newest first. */
    suspend fun models(): List<ScanModel>

    /** [model]'s mesh, for the viewer; null if its file is gone or unreadable. */
    suspend fun load(model: ScanModel): ScanMesh?

    suspend fun delete(model: ScanModel)
}
