package com.jaswanth.convoy

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.location.Location
import android.os.Bundle
import android.os.IBinder
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.MapView
import com.google.android.gms.maps.model.BitmapDescriptor
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.LatLng
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.gms.maps.model.Marker
import com.google.android.gms.maps.model.MarkerOptions
import com.google.android.gms.maps.model.Polyline
import com.google.android.gms.maps.model.PolylineOptions
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import com.google.android.libraries.places.api.Places
import com.google.android.libraries.places.api.model.Place
import com.google.android.libraries.places.api.model.CircularBounds
import com.google.android.libraries.places.api.net.SearchByTextRequest
import kotlin.math.abs

class MainActivity : Activity(), ConvoyService.Listener {

    companion object {
        const val EXTRA_STARTING = "starting"
        private const val REQ_PICK_SONG = 11
        /** SHA-1 of the signing key (android/app/convoy.keystore); the Maps key is restricted to it. */
        private const val SIGNING_SHA1 = "9803462EE2579036D123E44939D7B8D86368445D"
        private const val REQ_CAPTURE = 12
        private const val APK_URL = "https://github.com/Jaswanth-K1210/convoy/releases/latest/download/Convoy.apk"
        private val APP_NAMES = linkedMapOf("spotify" to "Spotify", "appleMusic" to "Apple Music", "youtubeMusic" to "YouTube Music")
        private const val REQ_PERMS = 12
        private val PALETTE = intArrayOf(
            0xFF1E88E5.toInt(), 0xFF43A047.toInt(), 0xFF8E24AA.toInt(), 0xFFF4511E.toInt(),
            0xFF00ACC1.toInt(), 0xFFD81B60.toInt(), 0xFF6D4C41.toInt(), 0xFF3949AB.toInt(),
        )
    }

    private var svc: ConvoyService? = null
    private var bound = false

    private lateinit var map: MapView
    private lateinit var roomTitle: TextView
    private lateinit var connStatus: TextView
    private lateinit var mySpeed: TextView
    private lateinit var talkLine: TextView
    private lateinit var musicTitle: TextView
    private lateinit var musicSeek: SeekBar
    private lateinit var musicTime: TextView
    private lateinit var playBtn: Button
    private lateinit var pickSongBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var openMicSwitch: Switch
    private lateinit var openMicLabel: TextView
    private lateinit var pttBtn: TextView

    private var gmap: GoogleMap? = null
    private lateinit var destBtn: Button
    private val markers = HashMap<String, Marker>()
    private var myMarker: Marker? = null
    private var destMarker: Marker? = null

    // Route to the shared destination (Routes API), drawn on our map with distance + ETA.
    private val http by lazy { OkHttpClient() }
    private var routeLine: Polyline? = null
    private var routeKey: String? = null
    private var routeFrom: Location? = null
    private var routeAt = 0L
    private var routeBusy = false
    private var routeInfo = ""
    private val iconCache = HashMap<String, BitmapDescriptor>()
    private var didAutoFit = false
    private var userSeeking = false
    private var rendering = false

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val s = (binder as ConvoyService.LocalBinder).service
            svc = s
            s.addListener(this@MainActivity)
            render()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            svc = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        map = findViewById(R.id.map)
        roomTitle = findViewById(R.id.roomTitle)
        connStatus = findViewById(R.id.connStatus)
        mySpeed = findViewById(R.id.mySpeed)
        talkLine = findViewById(R.id.talkLine)
        musicTitle = findViewById(R.id.musicTitle)
        musicSeek = findViewById(R.id.musicSeek)
        musicTime = findViewById(R.id.musicTime)
        playBtn = findViewById(R.id.playBtn)
        pickSongBtn = findViewById(R.id.pickSongBtn)
        stopBtn = findViewById(R.id.stopBtn)
        openMicSwitch = findViewById(R.id.openMicSwitch)
        openMicLabel = findViewById(R.id.openMicLabel)
        pttBtn = findViewById(R.id.pttBtn)

        destBtn = findViewById(R.id.destBtn)
        map.onCreate(savedInstanceState?.getBundle("map"))
        map.getMapAsync { g ->
            gmap = g
            g.moveCamera(CameraUpdateFactory.newLatLngZoom(LatLng(20.59, 78.96), 4.5f))
            g.uiSettings.isMapToolbarEnabled = false
            // Tap a friend's / the destination's bubble to get turn-by-turn directions in Google Maps.
            g.setOnInfoWindowClickListener { m -> NavActivity.start(this, m.position.latitude, m.position.longitude, m.title ?: "Friend") }
            svc?.let { renderMap(it) }
        }
        if (BuildConfig.MAPS_API_KEY.isNotEmpty() && !Places.isInitialized()) {
            Places.initializeWithNewPlacesApiEnabled(applicationContext, BuildConfig.MAPS_API_KEY)
        }
        findViewById<Button>(R.id.searchBtn).setOnClickListener { searchPlaces() }
        // Expand: map takes the screen (header + music hidden; who's-talking and push-to-talk stay). Minimise: back.
        findViewById<Button>(R.id.expandBtn).setOnClickListener { b ->
            val expand = findViewById<View>(R.id.musicPanel).visibility == View.VISIBLE
            val v = if (expand) View.GONE else View.VISIBLE
            findViewById<View>(R.id.headerRow).visibility = v
            findViewById<View>(R.id.musicPanel).visibility = v
            (b as Button).text = if (expand) "▢ Minimise" else "⛶ Expand"
        }
        findViewById<Button>(R.id.locateBtn).setOnClickListener {
            val here = svc?.myLocation
            if (here == null) Toast.makeText(this, "No GPS fix yet", Toast.LENGTH_SHORT).show()
            else gmap?.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(here.latitude, here.longitude), 16f))
        }
        destBtn.setOnClickListener {
            val d = svc?.dest ?: return@setOnClickListener
            AlertDialog.Builder(this).setTitle("🧭 ${d.name}")
                .setItems(arrayOf("▶ Navigate", "📍 Show on map", "✕ Remove destination (for everyone)")) { _, i ->
                    when (i) {
                        0 -> NavActivity.start(this, d.lat, d.lng, d.name)
                        1 -> gmap?.animateCamera(CameraUpdateFactory.newLatLngZoom(LatLng(d.lat, d.lng), 15f))
                        2 -> svc?.clearDest()
                    }
                }.show()
        }

        findViewById<Button>(R.id.fitBtn).setOnClickListener { fitAll() }
        findViewById<Button>(R.id.shareBtn).setOnClickListener { invite() }
        findViewById<Button>(R.id.leaveBtn).setOnClickListener { confirmLeave() }
        pickSongBtn.setOnClickListener { pickSong() }
        playBtn.setOnClickListener {
            val s = svc ?: return@setOnClickListener
            val st = s.music.state
            when {
                st?.isLink == true -> openInMyApp(st, choose = false)
                st?.playing == true -> s.musicPause()
                else -> s.musicPlay()
            }
        }
        playBtn.setOnLongClickListener {
            val st = svc?.music?.state
            if (st?.isLink == true) openInMyApp(st, choose = true)
            true
        }
        stopBtn.setOnClickListener { svc?.musicStop() }
        musicSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) musicTime.text = "${fmtTime(progress * 1000L)} / ${fmtTime(svc?.music?.durationMs ?: 0L)}"
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                userSeeking = true
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                userSeeking = false
                svc?.musicSeek(musicSeek.progress * 1000L)
            }
        })
        openMicSwitch.setOnCheckedChangeListener { button, checked ->
            if (rendering) return@setOnCheckedChangeListener
            val s = svc ?: return@setOnCheckedChangeListener
            if (checked && !s.hasMicPermission()) {
                button.isChecked = false
                requestPerms()
                return@setOnCheckedChangeListener
            }
            s.setOpenMic(checked)
            if (checked) Toast.makeText(this, "Open mic is on. Earphones or car Bluetooth avoid echo.", Toast.LENGTH_SHORT).show()
        }
        setupPtt()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPtt() {
        pttBtn.setOnTouchListener { _, ev ->
            val s = svc
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    if (s != null) {
                        if (s.hasMicPermission()) s.setPtt(true) else requestPerms()
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    s?.setPtt(false)
                    true
                }
                else -> true
            }
        }
    }

    override fun onStart() {
        super.onStart()
        if (!ConvoyService.running && !intent.getBooleanExtra(EXTRA_STARTING, false)) {
            goToJoin()
            return
        }
        bound = bindService(Intent(this, ConvoyService::class.java), connection, 0)
        map.onStart()
    }

    override fun onStop() {
        svc?.setPtt(false)
        svc?.removeListener(this)
        if (bound) {
            try { unbindService(connection) } catch (_: Exception) {}
        }
        bound = false
        svc = null
        intent.removeExtra(EXTRA_STARTING)
        map.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        map.onDestroy()
        super.onDestroy()
    }

    override fun onLowMemory() {
        super.onLowMemory()
        map.onLowMemory()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBundle("map", Bundle().also { map.onSaveInstanceState(it) })
    }

    override fun onResume() {
        super.onResume()
        map.onResume()
    }

    override fun onPause() {
        map.onPause()
        super.onPause()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    // ------------------------------------------------------------------ service callbacks

    override fun onConvoyUpdate() {
        render()
    }

    override fun onNotice(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }

    override fun onLeft() {
        goToJoin()
    }

    // ------------------------------------------------------------------ rendering

    private fun render() {
        val s = svc ?: return
        rendering = true
        try {
            roomTitle.text = "Room ${s.room}"
            val count = s.members.size + 1
            connStatus.text = when {
                s.micError != null -> s.micError
                s.connected -> "Connected · $count in convoy"
                else -> "Connecting to server…"
            }
            connStatus.setTextColor(getColor(if (s.connected) R.color.ok else R.color.text_dim))

            mySpeed.text = when {
                !s.hasLocationPermission() -> "No GPS"
                s.myLocation == null -> "-- km/h"
                else -> "${s.mySpeedKmh.toInt()} km/h"
            }

            renderTalkLine(s)
            renderMap(s)
            renderMusic(s)

            openMicSwitch.isChecked = s.openMic
            openMicLabel.text = if (s.openMic) "Open mic\nON" else "Open mic\n(group call)"
            when {
                !s.hasMicPermission() -> {
                    pttBtn.setBackgroundResource(R.drawable.ptt_disabled)
                    pttBtn.text = "TAP TO ALLOW MIC"
                }
                s.isTransmitting -> {
                    pttBtn.setBackgroundResource(R.drawable.ptt_live)
                    pttBtn.text = if (s.pttDown) "TALKING…" else "MIC IS LIVE"
                }
                else -> {
                    pttBtn.setBackgroundResource(R.drawable.ptt_idle)
                    pttBtn.text = "HOLD TO TALK"
                }
            }
        } finally {
            rendering = false
        }
    }

    /** One line: who is talking now, else who spoke last, else how many are in the convoy. */
    private fun renderTalkLine(s: ConvoyService) {
        val talking = s.members.values.filter { s.isTalking(it.id) }.map { it.name }
        val now = android.os.SystemClock.elapsedRealtime()
        val last = s.members.values.mapNotNull { m -> s.lastSpokeAt(m.id)?.let { m to it } }.maxByOrNull { it.second }
        when {
            s.members.isEmpty() -> {
                talkLine.text = "Waiting for friends to join room ${s.room}…"
                talkLine.setTextColor(getColor(R.color.text_dim))
            }
            talking.isNotEmpty() -> {
                talkLine.text = "🔊 ${talking.joinToString(", ")} talking"
                talkLine.setTextColor(getColor(R.color.live))
            }
            last != null && now - last.second < 10 * 60_000 -> {
                talkLine.text = "${last.first.name} spoke ${fmtAgo((now - last.second) / 1000)} ago · ${s.members.size + 1} in convoy"
                talkLine.setTextColor(colorFor(last.first.id))
            }
            else -> {
                talkLine.text = "${s.members.size + 1} in convoy · nobody talking"
                talkLine.setTextColor(getColor(R.color.text_dim))
            }
        }
    }

    private fun renderMap(s: ConvoyService) {
        val d = s.dest
        destBtn.visibility = if (d == null) View.GONE else View.VISIBLE
        if (d != null) destBtn.text = "🧭 ${d.name}$routeInfo"
        val g = gmap ?: return
        val alive = HashSet<String>()
        for (m in s.members.values) {
            if (!m.hasLocation) continue
            alive.add(m.id)
            val speed = if (m.speedKmh.isNaN()) "" else "${m.speedKmh.toInt()} km/h · "
            placeMarker(markers[m.id], g, LatLng(m.lat, m.lng), m.name, "${speed}tap to navigate",
                markerIcon(m.name, colorFor(m.id), s.isTalking(m.id))).also { markers[m.id] = it }
        }
        for (id in markers.keys.filter { it !in alive }) markers.remove(id)?.remove()

        val loc = s.myLocation
        if (loc != null) {
            myMarker = placeMarker(myMarker, g, LatLng(loc.latitude, loc.longitude), "You", "${s.mySpeedKmh.toInt()} km/h",
                markerIcon("Me", 0xFFFFB300.toInt(), s.isTransmitting))
        }

        if (d == null) {
            destMarker?.remove()
            destMarker = null
        } else {
            val m = destMarker ?: g.addMarker(MarkerOptions().position(LatLng(d.lat, d.lng)))!!.also { destMarker = it }
            m.position = LatLng(d.lat, d.lng)
            m.title = "🧭 ${d.name}"
            m.snippet = "Set by ${d.by} · tap to navigate"
        }
        updateRoute(s, d)
        if (!didAutoFit && (loc != null || alive.isNotEmpty())) {
            didAutoFit = true
            map.post { fitAll() }
        }
    }

    /**
     * Keeps a route line from me to the shared destination. Every phone draws its own route, so the
     * whole convoy sees the way there. Refetched when the destination changes, after moving 500 m,
     * or every 2 minutes (traffic). Turn-by-turn voice stays in the Google Maps app (🧭 button).
     */
    private fun updateRoute(s: ConvoyService, d: Destination?) {
        if (d == null) {
            routeLine?.remove(); routeLine = null; routeKey = null; routeInfo = ""
            return
        }
        val here = s.myLocation ?: return
        val key = "${d.lat},${d.lng}"
        val moved = routeFrom?.distanceTo(here) ?: Float.MAX_VALUE
        val stale = android.os.SystemClock.elapsedRealtime() - routeAt > 120_000
        if (routeBusy || (key == routeKey && moved < 500 && !stale)) return
        routeBusy = true
        routeKey = key // set before fetching so a failure retries after 2 min, not every second
        routeAt = android.os.SystemClock.elapsedRealtime()
        routeFrom = Location(here)
        Thread {
            val r = fetchRoute(here.latitude, here.longitude, d.lat, d.lng)
            runOnUiThread {
                routeBusy = false
                if (routeKey != key) return@runOnUiThread // destination changed meanwhile
                routeLine?.remove()
                routeLine = null
                routeInfo = ""
                if (r != null && r.points.size > 1) {
                    routeLine = gmap?.addPolyline(
                        PolylineOptions().addAll(r.points).width(10 * resources.displayMetrics.density).color(0xFF1E88E5.toInt()).geodesic(false)
                    )
                    routeInfo = " · ${fmtDistance(r.meters)} · ${fmtDuration(r.seconds)}"
                }
                svc?.let { render() }
            }
        }.start()
    }

    private class Route(val points: List<LatLng>, val meters: Float, val seconds: Long)

    private fun fetchRoute(fromLat: Double, fromLng: Double, toLat: Double, toLng: Double): Route? = try {
        fun point(lat: Double, lng: Double) = JSONObject().put("location", JSONObject().put("latLng", JSONObject().put("latitude", lat).put("longitude", lng)))
        val body = JSONObject()
            .put("origin", point(fromLat, fromLng))
            .put("destination", point(toLat, toLng))
            .put("travelMode", "DRIVE")
            .put("routingPreference", "TRAFFIC_AWARE")
        val req = Request.Builder()
            .url("https://routes.googleapis.com/directions/v2:computeRoutes")
            .header("X-Goog-Api-Key", BuildConfig.MAPS_API_KEY)
            .header("X-Goog-FieldMask", "routes.distanceMeters,routes.duration,routes.polyline.encodedPolyline")
            // The key is restricted to this app: REST calls must name the package and signing certificate.
            .header("X-Android-Package", packageName)
            .header("X-Android-Cert", SIGNING_SHA1)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                android.util.Log.w("Convoy", "route: HTTP ${resp.code} $text")
                null
            } else {
                val r = JSONObject(text).getJSONArray("routes").getJSONObject(0)
                Route(
                    decodePolyline(r.getJSONObject("polyline").getString("encodedPolyline")),
                    r.optDouble("distanceMeters", 0.0).toFloat(),
                    r.optString("duration", "0s").removeSuffix("s").toLongOrNull() ?: 0L,
                )
            }
        }
    } catch (e: Exception) {
        android.util.Log.w("Convoy", "route failed", e)
        null
    }

    /** Creates or moves a convoy marker; the icon is swapped only when it changes (talking / colour). */
    private fun placeMarker(existing: Marker?, g: GoogleMap, pos: LatLng, title: String, snippet: String, icon: BitmapDescriptor): Marker {
        val m = existing ?: g.addMarker(MarkerOptions().position(pos).anchor(0.5f, 0.5f).icon(icon))!!
        m.position = pos
        m.title = title
        m.snippet = snippet
        if (m.tag !== icon) { m.setIcon(icon); m.tag = icon }
        return m
    }

    private fun renderMusic(s: ConvoyService) {
        val ms = s.music
        val st = ms.state
        musicTitle.text = when {
            st == null && ms.status.isNotEmpty() -> ms.status
            st == null -> "♪ No song. Tap \"Share a song\" to play one for everyone"
            ms.status.isNotEmpty() -> "♪ ${st.title} · ${ms.status}"
            else -> "♪ ${st.title}" + if (st.by.isNotEmpty()) " · DJ ${st.by}${if (st.playing) "" else " (paused)"}" else ""
        }
        // Mirrors the server's one-DJ rule so other members see disabled controls instead of dead buttons.
        val canControl = st == null || st.djId.isEmpty() || st.djId == s.myId || !s.members.containsKey(st.djId)
        pickSongBtn.isEnabled = canControl
        if (st != null && st.isStream) {
            val mine = st.djId == s.myId
            musicTitle.text = if (mine) "📻 Streaming your phone's music · ${s.streamStatus}" else "📻 ${st.title} · ${s.streamStatus}"
            playBtn.text = "Live"
            playBtn.isEnabled = false
            stopBtn.isEnabled = canControl
            musicSeek.isEnabled = false
            musicSeek.progress = 0
            musicTime.text = ""
            return
        }
        if (st != null && st.isLink) {
            musicTitle.text = "♪ ${st.title} · DJ ${st.by}"
            playBtn.text = "Open in my app"
            playBtn.isEnabled = true
            stopBtn.isEnabled = canControl
            musicSeek.isEnabled = false
            musicSeek.progress = 0
            musicTime.text = ""
            return
        }
        playBtn.text = if (st?.playing == true) "Pause" else "Play"
        playBtn.isEnabled = canControl && st != null && ms.isReady
        stopBtn.isEnabled = canControl && st != null
        musicSeek.isEnabled = canControl && st != null && ms.isReady
        val dur = ms.durationMs
        val pos = if (st == null) 0L else ms.positionMs
        if (!userSeeking) {
            musicSeek.max = maxOf(1, (dur / 1000).toInt())
            musicSeek.progress = (pos / 1000).toInt()
            musicTime.text = if (dur > 0) "${fmtTime(pos)} / ${fmtTime(dur)}" else "0:00"
        }
    }

    // ------------------------------------------------------------------ actions

    private fun fitAll() {
        val s = svc ?: return
        val g = gmap ?: return
        val points = ArrayList<LatLng>()
        s.myLocation?.let { points.add(LatLng(it.latitude, it.longitude)) }
        for (m in s.members.values) if (m.hasLocation) points.add(LatLng(m.lat, m.lng))
        s.dest?.let { points.add(LatLng(it.lat, it.lng)) }
        if (points.isEmpty()) {
            Toast.makeText(this, "No locations yet", Toast.LENGTH_SHORT).show()
            return
        }
        val first = points[0]
        val spread = points.any { abs(it.latitude - first.latitude) > 0.0005 || abs(it.longitude - first.longitude) > 0.0005 }
        if (!spread) {
            g.animateCamera(CameraUpdateFactory.newLatLngZoom(first, 16f))
        } else {
            val bounds = LatLngBounds.builder().apply { points.forEach { include(it) } }.build()
            g.animateCamera(CameraUpdateFactory.newLatLngBounds(bounds, (60 * resources.displayMetrics.density).toInt()))
        }
    }

    private fun invite() {
        val s = svc ?: return
        val text = "Join our road trip on Convoy!\n\n1. Install: $APK_URL\n2. Open Convoy, enter your name and room code ${s.room}, tap Join."
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "Invite friends"))
    }

    private fun confirmLeave() {
        AlertDialog.Builder(this)
            .setTitle("Leave the convoy?")
            .setMessage("You'll stop sharing your location and voice.")
            .setPositiveButton("Leave") { _, _ ->
                val s = svc
                if (s != null) s.leave() else goToJoin()
            }
            .setNegativeButton("Stay", null)
            .show()
    }

    /** Google place search (petrol pumps, dhabas, hotels…), biased to where you are. */
    private fun searchPlaces() {
        if (!Places.isInitialized()) {
            Toast.makeText(this, "Place search needs the Google Maps key in this build", Toast.LENGTH_LONG).show()
            return
        }
        // Suggestions while typing (Autocomplete on Places API New); "Search" runs a full text search
        // for category queries like "petrol pump" that match many places.
        val client = Places.createClient(this)
        val token = com.google.android.libraries.places.api.model.AutocompleteSessionToken.newInstance()
        val here = svc?.myLocation?.let { LatLng(it.latitude, it.longitude) }
        val pad = (16 * resources.displayMetrics.density).toInt()
        val input = EditText(this).apply {
            hint = "Petrol pump, dhaba, hotel, town…"
            isSingleLine = true
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        val predictions = ArrayList<com.google.android.libraries.places.api.model.AutocompletePrediction>()
        val adapter = run {
            object : android.widget.ArrayAdapter<CharSequence>(this, android.R.layout.simple_list_item_2, android.R.id.text1, ArrayList()) {
                override fun getCount() = predictions.size
                override fun getView(position: Int, convertView: View?, parent: android.view.ViewGroup): View {
                    val v = convertView ?: layoutInflater.inflate(android.R.layout.simple_list_item_2, parent, false)
                    val p = predictions[position]
                    v.findViewById<TextView>(android.R.id.text1).text = p.getPrimaryText(null)
                    val km = p.distanceMeters?.let { " · " + fmtDistance(it.toFloat()) } ?: ""
                    v.findViewById<TextView>(android.R.id.text2).text = "${p.getSecondaryText(null)}$km"
                    return v
                }
            }
        }
        val list = android.widget.ListView(this).apply { this.adapter = adapter }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, 0)
            addView(input)
            addView(list, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (320 * resources.displayMetrics.density).toInt()))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("Search places")
            .setView(box)
            .setPositiveButton("Search") { _, _ -> runPlaceSearch(input.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .create()

        var seq = 0 // only the newest query's answer is shown
        val ui = android.os.Handler(mainLooper)
        val fetch = Runnable {
            val q = input.text.toString().trim()
            val mine = ++seq
            if (q.length < 2) { predictions.clear(); adapter.notifyDataSetChanged(); return@Runnable }
            val req = com.google.android.libraries.places.api.net.FindAutocompletePredictionsRequest.builder()
                .setQuery(q)
                .setSessionToken(token)
                .apply { here?.let { setOrigin(it); setLocationBias(CircularBounds.newInstance(it, 50_000.0)) } }
                .build()
            client.findAutocompletePredictions(req)
                .addOnSuccessListener { r ->
                    if (mine != seq) return@addOnSuccessListener
                    predictions.clear(); predictions.addAll(r.autocompletePredictions); adapter.notifyDataSetChanged()
                }
                .addOnFailureListener { e -> android.util.Log.w("Convoy", "autocomplete failed", e) }
        }
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) { ui.removeCallbacks(fetch); ui.postDelayed(fetch, 250) }
        })
        input.setOnEditorActionListener { _, _, _ -> dialog.dismiss(); runPlaceSearch(input.text.toString().trim()); true }
        list.setOnItemClickListener { _, _, i, _ ->
            val p = predictions.getOrNull(i) ?: return@setOnItemClickListener
            dialog.dismiss()
            val fields = listOf(Place.Field.ID, Place.Field.DISPLAY_NAME, Place.Field.FORMATTED_ADDRESS, Place.Field.LOCATION)
            client.fetchPlace(com.google.android.libraries.places.api.net.FetchPlaceRequest.builder(p.placeId, fields).setSessionToken(token).build())
                .addOnSuccessListener { onPlacePicked(it.place) }
                .addOnFailureListener { e -> Toast.makeText(this, "Couldn't open place: ${e.message}", Toast.LENGTH_LONG).show() }
        }
        dialog.show()
        input.requestFocus()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    }

    // Text Search on Places API (New). (The SDK's Autocomplete widget still calls the legacy Places API,
    // which the key doesn't allow: "You're calling a legacy API".)
    private fun runPlaceSearch(query: String) {
        if (query.isEmpty()) return
        val here = svc?.myLocation
        val req = SearchByTextRequest.builder(query, listOf(Place.Field.ID, Place.Field.DISPLAY_NAME, Place.Field.FORMATTED_ADDRESS, Place.Field.LOCATION))
            .setMaxResultCount(10)
            .apply { here?.let { setLocationBias(CircularBounds.newInstance(LatLng(it.latitude, it.longitude), 50_000.0)) } }
            .build()
        Places.createClient(this).searchByText(req)
            .addOnSuccessListener { resp ->
                val places = resp.places.filter { it.location != null }
                if (places.isEmpty()) {
                    Toast.makeText(this, "No places found for \"$query\"", Toast.LENGTH_SHORT).show()
                    return@addOnSuccessListener
                }
                val labels = places.map { p ->
                    val km = here?.let { h ->
                        val d = FloatArray(1)
                        Location.distanceBetween(h.latitude, h.longitude, p.location!!.latitude, p.location!!.longitude, d)
                        " · " + fmtDistance(d[0])
                    } ?: ""
                    "${p.displayName}$km\n${p.formattedAddress ?: ""}"
                }
                AlertDialog.Builder(this)
                    .setTitle(query)
                    .setItems(labels.toTypedArray()) { _, i -> onPlacePicked(places[i]) }
                    .show()
            }
            .addOnFailureListener { e -> Toast.makeText(this, "Search failed: ${e.message}", Toast.LENGTH_LONG).show() }
    }

    private fun onPlacePicked(place: Place) {
        val pos = place.location ?: return
        val name = place.displayName ?: "Destination"
        gmap?.animateCamera(CameraUpdateFactory.newLatLngZoom(pos, 15f))
        AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage(place.formattedAddress ?: "")
            .setPositiveButton("Send to group") { _, _ -> svc?.shareDest(name, pos.latitude, pos.longitude) }
            .setNeutralButton("Navigate") { _, _ -> NavActivity.start(this, pos.latitude, pos.longitude, name) }
            .setNegativeButton("Cancel", null)
            .show()
    }


    private fun pickSong() {
        val options = mutableListOf<Pair<String, () -> Unit>>()
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
            options += "📻 Stream my phone's music (Spotify, YouTube Music…)" to { startCapture() }
        }
        options += "🔗 Share a song link" to { shareLinkDialog() }
        options += "📁 Pick an MP3 file (perfect sync)" to { pickSongFile() }
        AlertDialog.Builder(this)
            .setTitle("Play music for everyone")
            .setItems(options.map { it.first }.toTypedArray()) { _, i -> options[i].second() }
            .show()
    }

    /** Asks Android for permission to capture other apps' audio; the result goes to ConvoyService.startStreaming. */
    private fun startCapture() {
        val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
        val intent = if (android.os.Build.VERSION.SDK_INT >= 34) {
            // Whole-device capture, so the music app's audio is included.
            mpm.createScreenCaptureIntent(android.media.projection.MediaProjectionConfig.createConfigForDefaultDisplay())
        } else {
            mpm.createScreenCaptureIntent()
        }
        Toast.makeText(this, "Android will ask to record: tap Start. Only music audio is sent, not your screen.", Toast.LENGTH_LONG).show()
        @Suppress("DEPRECATION")
        startActivityForResult(intent, REQ_CAPTURE)
    }

    private fun shareLinkDialog() {
        val input = EditText(this).apply {
            hint = "Spotify, Apple Music or YouTube Music link"
            isSingleLine = true
            val clip = getSystemService(android.content.ClipboardManager::class.java)?.primaryClip
            val text = clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(this@MainActivity)?.toString().orEmpty()
            if (text.startsWith("https://")) setText(text.trim())
        }
        AlertDialog.Builder(this)
            .setTitle("Play a song for everyone")
            .setMessage("Paste a song link (in your music app: Share → Copy link). Everyone opens it in their own app.\n\nOr pick an MP3 from your phone for perfectly synced playback.")
            .setView(input)
            .setPositiveButton("Share link") { _, _ ->
                val url = input.text.toString().trim()
                if (url.startsWith("https://")) svc?.shareLink(url)
                else Toast.makeText(this, "Paste a link starting with https://", Toast.LENGTH_SHORT).show()
            }
            .setNeutralButton("Pick MP3 file") { _, _ -> pickSongFile() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Opens the DJ's song in the music app this person uses (asked once, remembered; long-press to change). */
    private fun openInMyApp(st: MusicState, choose: Boolean) {
        val prefs = getSharedPreferences(ConvoyService.PREFS, MODE_PRIVATE)
        val options = APP_NAMES.keys.filter { st.links.containsKey(it) }
        val saved = prefs.getString("musicApp", null)
        if (!choose && saved != null && st.links.containsKey(saved)) return openUrl(st.links.getValue(saved))
        if (options.isEmpty()) return openUrl(st.url) // song lookup failed: open the original link
        AlertDialog.Builder(this)
            .setTitle("Which music app do you use?")
            .setItems(options.map { APP_NAMES.getValue(it) }.toTypedArray()) { _, i ->
                prefs.edit().putString("musicApp", options[i]).apply()
                openUrl(st.links.getValue(options[i]))
            }
            .show()
    }

    private fun openUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, "No app can open this link", Toast.LENGTH_SHORT).show()
        }
    }

    private fun pickSongFile() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("audio/*")
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ_PICK_SONG)
        } catch (e: Exception) {
            Toast.makeText(this, "No file picker available", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_CAPTURE) {
            if (resultCode == RESULT_OK && data != null) svc?.startStreaming(resultCode, data)
            else Toast.makeText(this, "Music streaming cancelled", Toast.LENGTH_SHORT).show()
            return
        }
        if (requestCode != REQ_PICK_SONG || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val s = svc
        if (s == null) {
            Toast.makeText(this, "Not connected yet, try again", Toast.LENGTH_SHORT).show()
            return
        }
        s.shareSong(uri) { error ->
            if (error != null) Toast.makeText(this, "Upload failed: $error", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestPerms() {
        requestPermissions(
            arrayOf(
                Manifest.permission.RECORD_AUDIO,
                Manifest.permission.ACCESS_FINE_LOCATION,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ),
            REQ_PERMS
        )
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) svc?.onPermissionsChanged()
        render()
    }

    private fun goToJoin() {
        startActivity(Intent(this, JoinActivity::class.java))
        finish()
    }

    // ------------------------------------------------------------------ helpers

    private fun colorFor(id: String): Int = PALETTE[(id.hashCode() and 0x7fffffff) % PALETTE.size]

    private fun markerIcon(name: String, color: Int, talking: Boolean): BitmapDescriptor {
        val label = if (name == "Me") "Me" else name.trim().take(1).uppercase().ifEmpty { "?" }
        val key = "$label|$color|$talking"
        return iconCache.getOrPut(key) {
            val d = resources.displayMetrics.density
            val size = (40 * d).toInt()
            val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val c = Canvas(bmp)
            val p = Paint(Paint.ANTI_ALIAS_FLAG)
            val r = size / 2f
            p.color = if (talking) 0xFFE53935.toInt() else Color.WHITE
            c.drawCircle(r, r, r, p)
            p.color = color
            c.drawCircle(r, r, r - 3.5f * d, p)
            p.color = if (color == 0xFFFFB300.toInt()) Color.BLACK else Color.WHITE
            p.textSize = (if (label.length > 1) 13 else 18) * d
            p.textAlign = Paint.Align.CENTER
            p.typeface = Typeface.DEFAULT_BOLD
            c.drawText(label, r, r - (p.descent() + p.ascent()) / 2f, p)
            BitmapDescriptorFactory.fromBitmap(bmp)
        }
    }

    private fun fmtDuration(sec: Long): String {
        val min = (sec + 59) / 60
        return if (min < 60) "$min min" else "${min / 60} h ${min % 60} min"
    }

    private fun fmtDistance(meters: Float): String =
        if (meters < 1000) "${meters.toInt()} m" else String.format("%.1f km", meters / 1000f)

    private fun fmtAgo(sec: Long): String = when {
        sec < 60 -> "${sec}s"
        sec < 3600 -> "${sec / 60}m"
        else -> "${sec / 3600}h"
    }

    private fun fmtTime(ms: Long): String {
        val total = ms / 1000
        return "%d:%02d".format(total / 60, total % 60)
    }
}
