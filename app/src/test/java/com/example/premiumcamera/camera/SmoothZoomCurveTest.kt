package com.example.premiumcamera.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class SmoothZoomCurveTest {
    @Test
    fun endpointsArePreserved() {
        assertEquals(0.5f, SmoothZoomCurve.ratioAt(0.5f, 1f, 0f), 0.0001f)
        assertEquals(1f, SmoothZoomCurve.ratioAt(0.5f, 1f, 1f), 0.0001f)
    }

    @Test
    fun midpointIsGeometricMean() {
        val midpoint = SmoothZoomCurve.ratioAt(0.5f, 1f, 0.5f)
        assertEquals(kotlin.math.sqrt(0.5f), midpoint, 0.0001f)
    }

    @Test
    fun progressIsClamped() {
        assertEquals(0.5f, SmoothZoomCurve.ratioAt(0.5f, 1f, -1f), 0.0001f)
        assertEquals(1f, SmoothZoomCurve.ratioAt(0.5f, 1f, 2f), 0.0001f)
    }

    @Test
    fun zoomIsReversible() {
        val forward = SmoothZoomCurve.ratioAt(0.5f, 1f, 0.35f)
        val reverse = SmoothZoomCurve.ratioAt(1f, 0.5f, 0.65f)
        assertEquals(forward, reverse, 0.0001f)
    }
}
