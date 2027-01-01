package com.example.premiumcamera.camera

import kotlin.math.exp
import kotlin.math.ln

/**
 * Interpolates zoom in logarithmic space.
 *
 * Equal progress steps represent equal proportional changes in magnification, which
 * generally looks more natural than adding a constant number of zoom units per frame.
 */
internal object SmoothZoomCurve {
    fun ratioAt(startRatio: Float, targetRatio: Float, progress: Float): Float {
        require(startRatio > 0f) { "startRatio must be positive" }
        require(targetRatio > 0f) { "targetRatio must be positive" }

        val t = progress.coerceIn(0f, 1f)
        val start = ln(startRatio.toDouble())
        val end = ln(targetRatio.toDouble())
        return exp(start + (end - start) * t).toFloat()
    }
}
