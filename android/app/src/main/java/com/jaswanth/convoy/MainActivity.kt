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
import com.google.android.libraries.places.api.Places
import com.google.android.libraries.places.api.model.Place
import com.google.android.libraries.places.api.model.CircularBounds
import com.google.android.libraries.places.api.net.SearchByTextRequest
import kotlin.math.abs

class MainActivity : Activity(), ConvoyService.Listener {

    companion object {
        const val EXTRA_STARTING = "starting"
        private const val REQ_PICK_SONG = 11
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
    private lateinit var memberList: LinearLayout
    private lateinit var musicTitle: TextView
    private lateinit var musicSeek: SeekBar
    private lateinit var musicTime: TextView
    private lateinit var playBtn: Button
    private lateinit var pickSongBtn: Button
    private lateinit var stopBtn: Button
    private lateinit var lastChat: TextView
    private lateinit var chatInput: EditText
    private lateinit var openMicSwitch: Switch
    private lateinit var openMicLabel: TextView
    private lateinit var pttBtn: TextView

    private var gmap: GoogleMap? = null
    private lateinit var destBtn: Button
    private val markers = HashMap<String, Marker>()
    private var myMarker: Marker? = null
    private var destMarker: Marker? = null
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
        memberList = findViewById(R.id.memberList)
        musicTitle = findViewById(R.id.musicTitle)
        musicSeek = findViewById(R.id.musicSeek)
        musicTime = findViewById(R.id.musicTime)
        playBtn = findViewById(R.id.playBtn)
        pickSongBtn = findViewById(R.id.pickSongBtn)
        stopBtn = findViewById(R.id.stopBtn)
        lastChat = findViewById(R.id.lastChat)
        chatInput = findViewById(R.id.chatInput)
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
            g.setOnInfoWindowClickListener { m -> navigateTo(m.position.latitude, m.position.longitude) }
            svc?.let { renderMap(it) }
        }
        if (BuildConfig.MAPS_API_KEY.isNotEmpty() && !Places.isInitialized()) {
            Places.initializeWithNewPlacesApiEnabled(applicationContext, BuildConfig.MAPS_API_KEY)
        }
        findViewById<Button>(R.id.searchBtn).setOnClickListener { searchPlaces() }
        destBtn.setOnClickListener { svc?.dest?.let { navigateTo(it.lat, it.lng) } }
        destBtn.setOnLongClickListener {
            AlertDialog.Builder(this).setMessage("Clear the destination for everyone?")
                .setPositiveButton("Clear") { _, _ -> svc?.clearDest() }.setNegativeButton("Cancel", null).show()
            true
        }

        findViewById<Button>(R.id.fitBtn).setOnClickListener { fitAll() }
        findViewById<Button>(R.id.shareBtn).setOnClickListener { invite() }
        findViewById<Button>(R.id.leaveBtn).setOnClickListener { confirmLeave() }
        pickSongBtn.setOnClickListener { pickSong() }
        findViewById<Button>(R.id.sendBtn).setOnClickListener { sendChat() }
        chatInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendChat()
                true
            } else false
        }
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

    override fun onChat(from: String, text: String) {
        if (from != svc?.myName) Toast.makeText(this, "$from: $text", Toast.LENGTH_SHORT).show()
        render()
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

            renderMembers(s)
            renderMap(s)
            renderMusic(s)

            lastChat.text = s.chatLog.takeLast(2).joinToString("\n")
            lastChat.visibility = if (s.chatLog.isEmpty()) View.GONE else View.VISIBLE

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

    private fun renderMembers(s: ConvoyService) {
        memberList.removeAllViews()
        val me = s.myLocation
        if (s.members.isEmpty()) {
            memberList.addView(row("Waiting for friends to join room ${s.room}…", getColor(R.color.text_dim)))
            return
        }
        val now = System.currentTimeMillis()
        for (m in s.members.values) {
            val talking = s.isTalking(m.id)
            val parts = ArrayList<String>()
            if (m.hasLocation) {
                parts.add(if (m.speedKmh.isNaN()) "-- km/h" else "${m.speedKmh.toInt()} km/h")
                if (me != null) {
                    val d = FloatArray(1)
                    Location.distanceBetween(me.latitude, me.longitude, m.lat, m.lng, d)
                    parts.add(fmtDistance(d[0]) + " away")
                }
                val ago = (now - m.updatedAt) / 1000
                if (ago > 15) parts.add("seen ${fmtAgo(ago)} ago")
            } else {
                parts.add("no location yet")
            }
            val prefix = if (talking) "🔊 " else "● "
            val color = if (talking) getColor(R.color.live) else colorFor(m.id)
            memberList.addView(row("$prefix${m.name}   " + parts.joinToString(" · "), color))
        }
    }

    private fun row(text: String, color: Int): TextView = TextView(this).apply {
        this.text = text
        setTextColor(color)
        textSize = 15f
        setPadding(0, 6, 0, 6)
        maxLines = 1
    }

    private fun renderMap(s: ConvoyService) {
        val d = s.dest
        destBtn.visibility = if (d == null) View.GONE else View.VISIBLE
        if (d != null) destBtn.text = "🧭 ${d.name}"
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
        if (!didAutoFit && (loc != null || alive.isNotEmpty())) {
            didAutoFit = true
            map.post { fitAll() }
        }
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

    private fun sendChat() {
        val text = chatInput.text.toString()
        if (text.isBlank()) return
        svc?.sendChat(text)
        chatInput.setText("")
    }

    /** Google place search (petrol pumps, dhabas, hotels…), biased to where you are. */
    private fun searchPlaces() {
        if (!Places.isInitialized()) {
            Toast.makeText(this, "Place search needs the Google Maps key in this build", Toast.LENGTH_LONG).show()
            return
        }
        val input = EditText(this).apply {
            hint = "Petrol pump, dhaba, hotel, town…"
            isSingleLine = true
        }
        AlertDialog.Builder(this)
            .setTitle("Search places")
            .setView(input)
            .setPositiveButton("Search") { _, _ -> runPlaceSearch(input.text.toString().trim()) }
            .setNegativeButton("Cancel", null)
            .show()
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
            .setNeutralButton("Navigate") { _, _ -> navigateTo(pos.latitude, pos.longitude) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /** Turn-by-turn in the Google Maps app (falls back to the browser if it isn't installed). */
    private fun navigateTo(lat: Double, lng: Double) {
        val nav = Intent(Intent.ACTION_VIEW, android.net.Uri.parse("google.navigation:q=$lat,$lng")).setPackage("com.google.android.apps.maps")
        try {
            startActivity(nav)
        } catch (_: Exception) {
            openUrl("https://www.google.com/maps/dir/?api=1&destination=$lat,$lng")
        }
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
