package com.jaswanth.convoy

import org.junit.Assert.assertEquals
import org.junit.Test

class PolylineTest {
    @Test
    fun decodesGoogleDocExample() {
        // Example from Google's "Encoded Polyline Algorithm Format" docs.
        val pts = decodePolyline("_p~iF~ps|U_ulLnnqC_mqNvxq`@")
        assertEquals(3, pts.size)
        assertEquals(38.5, pts[0].latitude, 1e-9); assertEquals(-120.2, pts[0].longitude, 1e-9)
        assertEquals(40.7, pts[1].latitude, 1e-9); assertEquals(-120.95, pts[1].longitude, 1e-9)
        assertEquals(43.252, pts[2].latitude, 1e-9); assertEquals(-126.453, pts[2].longitude, 1e-9)
    }
}
