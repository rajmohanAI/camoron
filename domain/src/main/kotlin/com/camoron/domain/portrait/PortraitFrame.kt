package com.camoron.domain.portrait

/**
 * One finished frame of Portrait's live viewfinder: [pixels] (ARGB, the size of the frame it was
 * made from) with the subject sharp and the background blurred, and [coverage], how much of the
 * frame the subject fills (0 to 1), which sets how soft the next frames are.
 */
class PortraitFrame(val pixels: IntArray, val coverage: Float)
