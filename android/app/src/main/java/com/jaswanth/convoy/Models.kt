package com.jaswanth.convoy

import org.json.JSONObject

class Member(val id: String, var name: String) {
    var lat: Double = Double.NaN
    var lng: Double = Double.NaN
    var speedKmh: Double = Double.NaN
    var heading: Double = Double.NaN
    var updatedAt: Long = 0L // local time of last location update

    val hasLocation: Boolean get() = !lat.isNaN() && !lng.isNaN()

    fun update(o: JSONObject) {
        name = o.optString("name", name)
        if (!o.isNull("lat") && !o.isNull("lng")) {
            lat = o.optDouble("lat", Double.NaN)
            lng = o.optDouble("lng", Double.NaN)
            speedKmh = if (o.isNull("speed")) Double.NaN else o.optDouble("speed", Double.NaN)
            heading = if (o.isNull("heading")) Double.NaN else o.optDouble("heading", Double.NaN)
            updatedAt = System.currentTimeMillis()
        }
    }
}

/** A place someone sent to the group ("Send to group" in place search). */
data class Destination(val name: String, val lat: Double, val lng: Double, val by: String) {
    companion object {
        fun from(o: JSONObject?): Destination? {
            if (o == null || !o.has("lat") || !o.has("lng")) return null
            return Destination(o.optString("name", "Destination"), o.optDouble("lat"), o.optDouble("lng"), o.optString("by", ""))
        }
    }
}

data class MusicState(
    val trackId: String,
    val title: String,
    val url: String,
    val playing: Boolean,
    val pos: Long, // position in ms at server time `at`
    val at: Long,  // server time (ms)
    val by: String,
    val djId: String, // only this member may control playback while they're in the room
    val kind: String = "file", // "file" = synced MP3; "link" = streaming-app song each phone opens itself
    val links: Map<String, String> = emptyMap(), // spotify / appleMusic / youtubeMusic
) {
    val isLink: Boolean get() = kind == "link"
    val isStream: Boolean get() = kind == "stream" // live audio from the DJ's phone (MusicStream.kt)
    companion object {
        fun from(o: JSONObject?): MusicState? {
            if (o == null) return null
            val id = o.optString("trackId", "")
            val kind = o.optString("kind", "file")
            if (id.isEmpty() && kind == "file") return null
            val linksObj = o.optJSONObject("links")
            val links = linksObj?.keys()?.asSequence()?.associateWith { linksObj.optString(it) }?.filterValues { it.startsWith("https://") } ?: emptyMap()
            return MusicState(
                trackId = id,
                title = o.optString("title", "Song"),
                url = o.optString("url", "/track/$id"),
                playing = o.optBoolean("playing", false),
                pos = o.optLong("pos", 0L),
                at = o.optLong("at", 0L),
                by = o.optString("by", ""),
                djId = o.optString("djId", ""),
                kind = kind,
                links = links,
            )
        }
    }
}
