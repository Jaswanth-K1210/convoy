package com.jaswanth.convoy

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.Uri
import android.os.Binder
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.util.Log
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Runs the whole convoy session in the background (foreground service), so voice,
 * location sharing and music keep working with the screen off or another app open.
 */
class ConvoyService : Service(), ConvoyClient.Callback {

    companion object {
        private const val TAG = "Convoy"
        const val ACTION_START = "com.jaswanth.convoy.START"
        const val ACTION_STOP = "com.jaswanth.convoy.STOP"
        private const val CHANNEL_ID = "convoy"
        private const val NOTIFICATION_ID = 42
        const val PREFS = "convoy"

        @Volatile var running = false
            private set

        fun normalizeServer(raw: String): String {
            var s = raw.trim().trimEnd('/')
            if (s.isEmpty()) return s
            if (!s.startsWith("http://") && !s.startsWith("https://")) s = "https://$s"
            return s
        }
    }

    interface Listener {
        fun onConvoyUpdate()
        /** Short notice for the user (shown as a toast): streaming problems, destination set, server errors. */
        fun onNotice(text: String)
        fun onLeft()
    }

    inner class LocalBinder : Binder() {
        val service: ConvoyService get() = this@ConvoyService
    }

    private val binder = LocalBinder()
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<Listener>()

    lateinit var myId: String
        private set
    var myName = ""
        private set
    var room = ""
        private set
    var server = ""
        private set

    val members = LinkedHashMap<String, Member>()
    var dest: Destination? = null
        private set
    var myLocation: Location? = null
        private set
    var mySpeedKmh = 0.0
        private set
    var connected = false
        private set

    var pttDown = false
        private set
    var openMic = false
        private set
    var micMuted = false
        private set

    private var client: ConvoyClient? = null
    private var audio: AudioEngine? = null
    lateinit var music: MusicSync
        private set

    private var clockOffset = 0L
    private val clockSamples = ArrayList<Pair<Long, Long>>() // rtt to offset
    private var lastLocSent = 0L
    private var prevFix: Location? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var tone: ToneGenerator? = null

    // Live music streaming (MusicStream.kt)
    private var streamSender: StreamSender? = null
    private var streamPlayer: StreamPlayer? = null
    private var projection: MediaProjection? = null
    private var projecting = false
    private var tick = 0

    fun serverNow(): Long = System.currentTimeMillis() + clockOffset

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate() {
        super.onCreate()
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        myId = prefs.getString("id", null) ?: UUID.randomUUID().toString().replace("-", "").take(16).also {
            prefs.edit().putString("id", it).apply()
        }
        music = MusicSync(this, ::serverNow) { notifyUpdate() }
        try {
            tone = ToneGenerator(AudioManager.STREAM_MUSIC, 70)
        } catch (_: Exception) {
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            leave()
            return START_NOT_STICKY
        }
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val newServer = normalizeServer(prefs.getString("server", "") ?: "")
        val newRoom = (prefs.getString("room", "") ?: "").uppercase()
        val newName = prefs.getString("name", "Rider") ?: "Rider"

        startInForeground()
        if (running && newServer == server && newRoom == room && newName == myName) return START_NOT_STICKY

        server = newServer
        room = newRoom
        myName = newName
        running = true
        music.baseUrl = server

        if (audio == null) audio = AudioEngine { frame -> client?.sendAudio(frame) }
        client?.close()
        members.clear()
        music.apply(null)
        val wsUrl = server.replaceFirst("https://", "wss://").replaceFirst("http://", "ws://") + "/ws"
        client = ConvoyClient(this).also { it.connect(wsUrl) }

        acquireWakeLock()
        startLocation()
        main.removeCallbacks(ticker)
        main.post(ticker)
        notifyUpdate()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        shutdown()
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Convoy session", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Shows while you're connected to your convoy"
                }
            )
        }
        val notification = buildNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (hasLocationPermission()) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasMicPermission()) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            // Only while the DJ streams, and only after they approved Android's capture prompt (required on 14+).
            if (projecting) types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            try {
                startForeground(NOTIFICATION_ID, notification, types)
                Log.i(TAG, "foreground types=0x${Integer.toHexString(types)} projecting=$projecting")
            } catch (e: Exception) {
                Log.w(TAG, "startForeground(types=0x${Integer.toHexString(types)}) failed, falling back", e)
                if (projecting) notice("⚠ Android didn't allow music capture in the background: ${e.message}")
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK)
            }
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, ConvoyService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val state = if (connected) "${members.size + 1} in convoy" else "Connecting…"
        val text = buildString {
            append(state)
            if (myLocation != null) append(" · ${mySpeedKmh.toInt()} km/h")
            if (openMic && !micMuted) append(" · mic ON")
        }
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif)
            .setContentTitle(if (room.isNotEmpty()) "Convoy · room $room" else "Convoy")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Leave", stop).build())
            .build()
    }

    private fun refreshNotification() {
        if (!running) return
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "convoy:session").apply {
            setReferenceCounted(false)
            acquire(12 * 60 * 60 * 1000L)
        }
    }

    /** Leave the room and stop the service. */
    fun leave() {
        shutdown()
        listeners.forEach { it.onLeft() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun shutdown() {
        if (!running && client == null) return
        running = false
        main.removeCallbacks(ticker)
        stopLocation()
        client?.close()
        client = null
        audio?.release()
        audio = null
        stopStreaming(sendStop = false)
        streamPlayer?.stop()
        streamPlayer = null
        music.release()
        try { tone?.release() } catch (_: Exception) {}
        tone = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        connected = false
        members.clear()
    }

    /** Call from the UI (while visible) after the user grants mic/location permission. */
    fun onPermissionsChanged() {
        if (!running) return
        startInForeground()
        startLocation()
        updateTransmit()
    }

    // ------------------------------------------------------------------ listeners (UI)

    fun addListener(l: Listener) { listeners.add(l) }
    fun removeListener(l: Listener) { listeners.remove(l) }

    private fun notifyUpdate() {
        listeners.forEach { it.onConvoyUpdate() }
    }

    // ------------------------------------------------------------------ periodic work

    private val ticker = object : Runnable {
        override fun run() {
            if (!running) return
            tick++
            val a = audio
            updateDuck()
            if (tick % 3 == 0) music.sync(force = false)
            if (tick % 10 == 1 && connected) sendPing()
            if (tick % 5 == 0) refreshNotification()
            notifyUpdate()
            main.postDelayed(this, 1000)
        }
    }

    private fun sendPing() {
        client?.send(JSONObject().put("t", "ping").put("c", System.currentTimeMillis()))
    }

    // ------------------------------------------------------------------ server callbacks

    override fun onConnected() {
        connected = true
        clockSamples.clear()
        client?.send(JSONObject().put("t", "join").put("room", room).put("id", myId).put("name", myName).put("caps", JSONArray().put("stream")))
        // a few quick pings for a good clock estimate
        for (i in 0 until 5) main.postDelayed({ if (connected) sendPing() }, 300L * i)
        refreshNotification()
        notifyUpdate()
    }

    override fun onDisconnected() {
        connected = false
        refreshNotification()
        notifyUpdate()
    }

    override fun onMessage(msg: JSONObject) {
        when (msg.optString("t")) {
            "welcome" -> {
                // Burst of clock probes so the offset is accurate within ~1 s of joining, not after minutes.
                for (i in 0 until 5) main.postDelayed({ if (connected) sendPing() }, i * 300L)
                members.clear()
                val arr = msg.optJSONArray("members")
                if (arr != null) {
                    for (i in 0 until arr.length()) {
                        val o = arr.optJSONObject(i) ?: continue
                        val id = o.optString("id")
                        if (id.isEmpty() || id == myId) continue
                        members[id] = Member(id, o.optString("name", "Rider")).also { it.update(o) }
                    }
                }
                if (msg.has("serverTime") && clockSamples.isEmpty()) {
                    clockOffset = msg.optLong("serverTime") - System.currentTimeMillis()
                }
                applyMusic(MusicState.from(msg.optJSONObject("music")))
                dest = Destination.from(msg.optJSONObject("dest"))
                myLocation?.let { sendLocation(it, force = true) }
            }
            "member" -> {
                val o = msg.optJSONObject("m") ?: return
                val id = o.optString("id")
                if (id.isEmpty() || id == myId) return
                val m = members.getOrPut(id) { Member(id, o.optString("name", "Rider")) }
                m.update(o)
            }
            "left" -> {
                val id = msg.optString("id")
                members.remove(id)
                audio?.dropSpeaker(id)
            }
            "music" -> applyMusic(MusicState.from(msg.optJSONObject("s")))
            "pong" -> onPong(msg.optLong("c"), msg.optLong("s"))
            "error" -> notice("⚠ ${msg.optString("msg")}")
            "dest" -> {
                dest = Destination.from(msg.optJSONObject("d"))
                dest?.let { notice("🧭 ${it.by} set the destination: ${it.name}") }
            }
        }
        notifyUpdate()
    }

    override fun onAudio(senderId: String, data: ByteArray) {
        if (isStreamFrame(data)) {
            if (music.state?.isStream == true && senderId != myId) {
                val p = streamPlayer ?: StreamPlayer().also { streamPlayer = it }
                p.volume = if (music.isDucked) DUCK_VOLUME else 1f
                p.push(data)
            }
            return
        }
        audio?.onIncoming(senderId, data)
        // Duck on the first frame, not at the next 1 s tick, so the first words aren't drowned out.
        if (!music.isDucked) main.post { updateDuck() }
    }

    /** Music drops while a friend talks, or while you hold push-to-talk (so your mic doesn't send the music). */
    private fun updateDuck() {
        // ponytail: open mic doesn't duck (it would keep music low the whole time); add voice detection if needed
        val duck = audio?.isAnyoneTalking() == true || pttDown
        music.setDucked(duck)
        streamPlayer?.volume = if (duck) DUCK_VOLUME else 1f
        setOtherAppsDucked(duck)
    }

    // Spotify / Apple Music / YouTube Music play outside Convoy. Taking "may duck" audio focus makes
    // Android lower them while someone talks; releasing it brings them back.
    private val duckFocus by lazy {
        AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .build()
    }
    private var holdingDuckFocus = false

    private fun setOtherAppsDucked(duck: Boolean) {
        if (duck == holdingDuckFocus) return
        holdingDuckFocus = duck
        val am = getSystemService(AudioManager::class.java) ?: return
        if (duck) am.requestAudioFocus(duckFocus) else am.abandonAudioFocusRequest(duckFocus)
    }

    private fun onPong(clientSent: Long, serverTime: Long) {
        if (clientSent <= 0 || serverTime <= 0) return
        val now = System.currentTimeMillis()
        val rtt = now - clientSent
        if (rtt < 0 || rtt > 10_000) return
        clockSamples.add(rtt to (serverTime + rtt / 2 - now))
        while (clockSamples.size > 10) clockSamples.removeAt(0)
        // the sample with the smallest round-trip is the most accurate
        clockOffset = clockSamples.minByOrNull { it.first }!!.second
    }

    // ------------------------------------------------------------------ voice

    fun hasMicPermission() = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun setPtt(down: Boolean) {
        if (down == pttDown) return
        pttDown = down
        if (down) beep()
        updateTransmit()
    }

    fun setOpenMic(on: Boolean) {
        openMic = on
        micMuted = false
        updateTransmit()
        refreshNotification()
    }

    fun setMicMuted(muted: Boolean) {
        micMuted = muted
        updateTransmit()
    }

    private fun updateTransmit() {
        val tx = hasMicPermission() && (pttDown || (openMic && !micMuted))
        audio?.setTransmit(tx)
        updateDuck()
        notifyUpdate()
    }

    val isTransmitting: Boolean get() = audio?.isTransmitting == true

    val micError: String? get() = audio?.micError

    /** elapsedRealtime of this member's last voice frame, or null if they haven't spoken. */
    fun lastSpokeAt(memberId: String): Long? = audio?.lastVoiceAt?.get(memberId)

    fun isTalking(memberId: String, windowMs: Long = 700): Boolean {
        val t = audio?.lastVoiceAt?.get(memberId) ?: return false
        return SystemClock.elapsedRealtime() - t < windowMs
    }

    private fun beep() {
        try { tone?.startTone(ToneGenerator.TONE_PROP_BEEP, 60) } catch (_: Exception) {}
    }

    // ------------------------------------------------------------------ music controls

    private fun notice(text: String) {
        Log.i(TAG, "notice: $text")
        main.post { listeners.forEach { it.onNotice(text) } }
    }

    fun musicPlay() = sendMusic("play", music.positionMs)
    fun musicPause() = sendMusic("pause", music.positionMs)
    fun musicSeek(posMs: Long) = sendMusic("seek", posMs)
    fun musicStop() = sendMusic("stop", 0)
    /** Music state from the server; also starts/stops live-stream playback and capture to match it. */
    private fun applyMusic(s: MusicState?) {
        music.apply(s)
        if (s?.isStream != true) {
            streamPlayer?.stop()
            streamPlayer = null
        }
        if (s?.isStream != true || s.djId != myId) stopStreaming(sendStop = false)
    }

    /** DJ: stream whatever this phone's music apps play. [data] is the result of Android's capture prompt. */
    fun startStreaming(resultCode: Int, data: Intent) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        stopStreaming(sendStop = false)
        projecting = true
        startInForeground() // must carry the mediaProjection type before getMediaProjection on Android 14+
        Log.i(TAG, "stream: consent ok, getting projection")
        val p = try {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.w(TAG, "stream: getMediaProjection failed", e)
            null
        }
        if (p == null) {
            projecting = false
            startInForeground()
            notice("⚠ Couldn't start music streaming (Android refused the capture)")
            notifyUpdate()
            return
        }
        // Fires when the user taps "Stop sharing" in the status bar.
        p.registerCallback(object : MediaProjection.Callback() {
            // Only react if this is still the current session: a previous session's late onStop
            // used to kill the new one (stream heard only the first time).
            override fun onStop() { main.post { if (projection === p) stopStreaming(sendStop = true) } }
        }, main)
        projection = p
        Log.i(TAG, "stream: capture starting")
        streamSender = StreamSender(p, { frame -> client?.sendAudio(frame) }) { err ->
            Log.w(TAG, "stream: sender error: $err")
            main.post {
                notice("⚠ Music streaming stopped: $err")
                stopStreaming(sendStop = true)
            }
        }.also { it.start() }
        client?.send(JSONObject().put("t", "music").put("a", "stream"))
        notifyUpdate()
    }

    fun stopStreaming(sendStop: Boolean) {
        val wasStreaming = streamSender != null || projection != null
        if (wasStreaming) Log.i(TAG, "stream: stopping (sendStop=$sendStop)")
        streamSender?.stop()
        streamSender = null
        val p = projection
        projection = null
        try { p?.stop() } catch (_: Exception) {}
        if (projecting) {
            projecting = false
            if (running) startInForeground()
        }
        val st = music.state
        if (sendStop && wasStreaming && st?.isStream == true && st.djId == myId) sendMusic("stop", 0)
        notifyUpdate()
    }

    /** For the music card: what the DJ / listeners should see about the live stream. */
    val streamStatus: String
        get() {
            val tx = streamSender
            return when {
                tx != null && tx.hearingSound -> "sending music"
                tx != null -> "silence: play a song in Spotify / YouTube Music (some apps block capture)"
                streamPlayer?.buffering != false -> "buffering…"
                else -> "live"
            }
        }

    fun shareDest(name: String, lat: Double, lng: Double) {
        client?.send(JSONObject().put("t", "dest").put("name", name).put("lat", lat).put("lng", lng))
    }

    fun clearDest() {
        client?.send(JSONObject().put("t", "dest").put("clear", true))
    }

    fun shareLink(url: String) {
        client?.send(JSONObject().put("t", "music").put("a", "link").put("url", url))
    }

    private fun sendMusic(action: String, pos: Long) {
        client?.send(JSONObject().put("t", "music").put("a", action).put("pos", pos))
    }

    fun shareSong(uri: Uri, done: (String?) -> Unit) {
        music.upload(uri, room) { trackId, title, error ->
            if (trackId != null) {
                client?.send(JSONObject().put("t", "music").put("a", "load").put("trackId", trackId).put("title", title))
            }
            done(error)
        }
    }

    // ------------------------------------------------------------------ location + speed

    fun hasLocationPermission() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private val locationListener = object : LocationListener {
        override fun onLocationChanged(location: Location) = onFix(location)
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    private var locationStarted = false

    @SuppressLint("MissingPermission")
    fun startLocation() {
        if (locationStarted || !hasLocationPermission()) return
        val lm = getSystemService(LocationManager::class.java) ?: return
        var any = false
        for ((provider, interval) in listOf(LocationManager.GPS_PROVIDER to 1000L, LocationManager.NETWORK_PROVIDER to 5000L)) {
            try {
                lm.requestLocationUpdates(provider, interval, 0f, locationListener, Looper.getMainLooper())
                any = true
            } catch (_: Exception) {
            }
        }
        locationStarted = any
        try {
            val last = lm.getLastKnownLocation(LocationManager.GPS_PROVIDER)
                ?: lm.getLastKnownLocation(LocationManager.NETWORK_PROVIDER)
            if (last != null && myLocation == null) onFix(last)
        } catch (_: Exception) {
        }
    }

    private fun stopLocation() {
        try { getSystemService(LocationManager::class.java)?.removeUpdates(locationListener) } catch (_: Exception) {}
        locationStarted = false
    }

    private fun onFix(loc: Location) {
        val current = myLocation
        // prefer GPS: ignore a coarse network fix if we had a good GPS fix in the last 10 s
        if (current != null && loc.provider != LocationManager.GPS_PROVIDER &&
            current.provider == LocationManager.GPS_PROVIDER && loc.time - current.time < 10_000
        ) return

        val speedMs: Double = if (loc.hasSpeed()) {
            loc.speed.toDouble()
        } else {
            val prev = prevFix
            if (prev != null && loc.time > prev.time) {
                prev.distanceTo(loc) / ((loc.time - prev.time) / 1000.0)
            } else 0.0
        }
        prevFix = loc
        myLocation = loc
        mySpeedKmh = (speedMs * 3.6).let { if (it < 1.5) 0.0 else it } // hide GPS jitter when parked
        sendLocation(loc, force = false)
        notifyUpdate()
    }

    private fun sendLocation(loc: Location, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastLocSent < 2000) return
        if (client?.isOpen != true) return
        lastLocSent = now
        val o = JSONObject()
            .put("t", "loc")
            .put("lat", loc.latitude)
            .put("lng", loc.longitude)
            .put("speed", Math.round(mySpeedKmh * 10) / 10.0)
            .put("acc", loc.accuracy.toDouble())
        if (loc.hasBearing()) o.put("heading", loc.bearing.toDouble())
        client?.send(o)
    }
}
