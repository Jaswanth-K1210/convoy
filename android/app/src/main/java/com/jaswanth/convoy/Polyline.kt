package com.jaswanth.convoy

import com.google.android.gms.maps.model.LatLng

/** Decodes Google's encoded polyline format (Routes API `encodedPolyline`). */
fun decodePolyline(s: String): List<LatLng> {
    val out = ArrayList<LatLng>()
    var i = 0
    var lat = 0
    var lng = 0
    fun next(): Int {
        var shift = 0
        var result = 0
        var b: Int
        do {
            b = s[i++].code - 63
            result = result or ((b and 0x1f) shl shift)
            shift += 5
        } while (b >= 0x20)
        return if ((result and 1) != 0) (result shr 1).inv() else result shr 1
    }
    while (i < s.length) {
        lat += next()
        lng += next()
        out.add(LatLng(lat / 1e5, lng / 1e5))
    }
    return out
}
