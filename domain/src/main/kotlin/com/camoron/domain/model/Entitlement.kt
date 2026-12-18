package com.camoron.domain.model

/** What the user may use right now. */
sealed interface Entitlement {
    /** Inside the 90-day free trial, or bought Camoron Plus: every feature. */
    data object Plus : Entitlement

    /** Trial over and Plus not bought: only the Free features in [com.camoron.domain.usecase.FeatureGate]. */
    data object Free : Entitlement
}

/**
 * Everything the Free/Plus split can lock. Which of these stay Free after the trial is decided by one
 * list, [com.camoron.domain.usecase.FeatureGate.FREE_FEATURES].
 */
enum class Feature {
    PRO_MODE_CONTROLS,
    /** RAW files, and Detail mode's multi-frame RAW merge. */
    RAW_CAPTURE,
    LENS_DISTORTION_CORRECTION,
    CLASSICAL_NOISE_REDUCTION,
    AI_NOISE_REDUCTION,
    /** AI upscaling, used by Optimise. */
    AI_UPSCALING,
    SAVE_WITH_EXIF,
    /** Multi-frame night merge (the phone maker's Night extension counts too). */
    NIGHT_MODE,
    /** Normal and Black & White looks. */
    BASIC_LOOKS,
    /** Vivid, Cool, Warm and Studio. */
    ALL_LOOKS,
    /** Scene-adaptive tone, colour and detail enhancement. */
    AUTO_ENHANCE,
    /** Video at 1080p. */
    VIDEO,
    /** 4K video. */
    VIDEO_4K,
    CINEMATIC_VIDEO,
    TIMELAPSE,
    SLOW_MOTION,
    PORTRAIT,
    /** High-Res mode: the sensor's full resolution. */
    HIGH_RES,
    /** Front and back cameras at once. */
    DUAL_CAMERA,
    GEO_TAG_MODE,
    PANORAMA,
    SKY_VIEW,
    /** Object mode: a guided ring of photos around an object, for a 3D model. */
    OBJECT_CAPTURE,
    /** Building a 3D model from an Object set. */
    SCAN_3D,
    /** The editor's Looks, Adjust and Crop. */
    PHOTO_EDITING,
    MAGIC_ERASER,
    VIRTUAL_TRY_ON,
}
