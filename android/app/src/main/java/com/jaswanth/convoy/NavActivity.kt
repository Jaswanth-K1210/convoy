package com.jaswanth.convoy

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.IBinder
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.GoogleMap
import com.google.android.gms.maps.model.LatLngBounds
import com.google.android.libraries.navigation.NavigationApi
import com.google.android.libraries.navigation.NavigationView
import com.google.android.libraries.navigation.Navigator
import com.google.android.libraries.navigation.RoutingOptions
import com.google.android.libraries.navigation.Waypoint

/**
 * Turn-by-turn navigation inside Convoy (Google Navigation SDK): voice directions, lanes, re-routing,
 * with the walkie-talkie still on screen. Billed per destination (first 1,000 a month free).
 */
class NavActivity : Activity(), ConvoyService.Listener {

    companion object {
        const val EXTRA_LAT = "lat"
        const val EXTRA_LNG = "lng"
        const val EXTRA_NAME = "name"

        fun start(a: Activity, lat: Double, lng: Double, name: String) =
            a.startActivity(Intent(a, NavActivity::class.java).putExtra(EXTRA_LAT, lat).putExtra(EXTRA_LNG, lng).putExtra(EXTRA_NAME, name))

        /** Fallback: the Google Maps app (or the browser). */
        fun openGoogleMaps(a: Activity, lat: Double, lng: Double) {
            val nav = Intent(Intent.ACTION_VIEW, Uri.parse("google.navigation:q=$lat,$lng")).setPackage("com.google.android.apps.maps")
            try { a.startActivity(nav) } catch (_: Exception) {
                try { a.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/maps/dir/?api=1&destination=$lat,$lng"))) } catch (_: Exception) {}
            }
        }
    }

    private lateinit var navView: NavigationView
    private lateinit var talkPill: TextView
    private lateinit var pttBtn: TextView
    private var navigator: Navigator? = null
    private var svc: ConvoyService? = null
    private var bound = false
    private val arrival = Navigator.ArrivalListener {
        Toast.makeText(this, "🏁 You've arrived", Toast.LENGTH_LONG).show()
        navigator?.stopGuidance()
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            svc = (binder as ConvoyService.LocalBinder).service.also { it.addListener(this@NavActivity) }
            onConvoyUpdate()
        }
        override fun onServiceDisconnected(name: ComponentName?) { svc = null }
    }

    private val lat get() = intent.getDoubleExtra(EXTRA_LAT, 0.0)
    private val lng get() = intent.getDoubleExtra(EXTRA_LNG, 0.0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_nav)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        navView = findViewById(R.id.navView)
        talkPill = findViewById(R.id.navTalk)
        pttBtn = findViewById(R.id.navPtt)
        navView.onCreate(savedInstanceState)
        findViewById<Button>(R.id.navEnd).setOnClickListener { finish() }
        findViewById<Button>(R.id.previewCancel).setOnClickListener { finish() }
        findViewById<Button>(R.id.previewStart).setOnClickListener { startGuidance() }
        setupPtt()

        if (NavigationApi.areTermsAccepted(application)) initNavigator()
        else NavigationApi.showTermsAndConditionsDialog(this, "Convoy") { accepted ->
            if (accepted) initNavigator() else finish()
        }
    }

    private fun initNavigator() {
        NavigationApi.getNavigator(this, object : NavigationApi.NavigatorListener {
            override fun onNavigatorReady(n: Navigator) {
                if (isFinishing || isDestroyed) return
                navigator = n
                n.addArrivalListener(arrival)
                val dest = Waypoint.builder().setLatLng(lat, lng).setTitle(intent.getStringExtra(EXTRA_NAME) ?: "Destination").build()
                n.setDestination(dest, RoutingOptions().travelMode(RoutingOptions.TravelMode.DRIVING)).setOnResultListener { status ->
                    if (status == Navigator.RouteStatus.OK) showPreview(n) else {
                        fail("No route: $status")
                    }
                }
            }

            override fun onError(code: Int) {
                fail(when (code) {
                    NavigationApi.ErrorCode.NOT_AUTHORIZED -> "Navigation isn't enabled for this app's Google key"
                    NavigationApi.ErrorCode.TERMS_NOT_ACCEPTED -> "Google's navigation terms weren't accepted"
                    NavigationApi.ErrorCode.NETWORK_ERROR -> "No internet for navigation"
                    NavigationApi.ErrorCode.LOCATION_PERMISSION_MISSING -> "Navigation needs location permission"
                    else -> "Navigation error $code"
                })
            }
        })
    }

    /** Whole route on the map with traffic, distance and drive time; navigation starts on ▶ Start. */
    private fun showPreview(n: Navigator) {
        findViewById<TextView>(R.id.previewTitle).text = intent.getStringExtra(EXTRA_NAME) ?: "Destination"
        n.currentTimeAndDistance?.let { td ->
            val km = td.meters / 1000.0
            val dist = if (km < 10) "%.1f km".format(km) else "${km.toInt()} km"
            val min = (td.seconds + 59) / 60
            val time = if (min < 60) "$min min" else "${min / 60} h ${min % 60} min"
            val traffic = when (td.delaySeverity) {
                com.google.android.libraries.navigation.TimeAndDistance.DELAY_HEAVY -> " · heavy traffic"
                com.google.android.libraries.navigation.TimeAndDistance.DELAY_MEDIUM -> " · some traffic"
                else -> ""
            }
            findViewById<TextView>(R.id.previewInfo).text = "$time  ($dist)$traffic"
        }
        findViewById<View>(R.id.previewCard).visibility = View.VISIBLE
        navView.getMapAsync { map ->
            map.isTrafficEnabled = true
            val pts = n.routeSegments.flatMap { it.latLngs }
            if (pts.size > 1) {
                val b = LatLngBounds.builder().apply { pts.forEach { include(it) } }.build()
                navView.post {
                    try { map.animateCamera(CameraUpdateFactory.newLatLngBounds(b, (64 * resources.displayMetrics.density).toInt())) } catch (_: Exception) {}
                }
            }
        }
    }

    private fun startGuidance() {
        val n = navigator ?: return
        findViewById<View>(R.id.previewCard).visibility = View.GONE
        n.setAudioGuidance(Navigator.AudioGuidance.VOICE_ALERTS_AND_GUIDANCE)
        n.startGuidance()
        navView.getMapAsync { it.followMyLocation(GoogleMap.CameraPerspective.TILTED) }
    }

    /** Can't navigate in-app: say why and hand over to the Google Maps app. */
    private fun fail(why: String) {
        if (isFinishing) return
        Toast.makeText(this, "$why. Opening Google Maps.", Toast.LENGTH_LONG).show()
        openGoogleMaps(this, lat, lng)
        finish()
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupPtt() {
        pttBtn.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> svc?.takeIf { it.hasMicPermission() }?.setPtt(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> svc?.setPtt(false)
            }
            true
        }
    }

    override fun onConvoyUpdate() {
        val s = svc ?: return
        val talking = s.members.values.filter { s.isTalking(it.id) }.map { it.name }
        talkPill.visibility = if (talking.isEmpty()) View.GONE else View.VISIBLE
        talkPill.text = "🔊 ${talking.joinToString(", ")}"
        pttBtn.setBackgroundResource(if (s.pttDown || s.openMic) R.drawable.ptt_live else R.drawable.ptt_idle)
        pttBtn.text = when { s.openMic -> "MIC\nLIVE"; s.pttDown -> "TALK…"; else -> "HOLD\nTO TALK" }
    }

    override fun onNotice(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    override fun onLeft() = finish()

    override fun onStart() {
        super.onStart()
        navView.onStart()
        bound = bindService(Intent(this, ConvoyService::class.java), connection, 0)
    }

    override fun onResume() { super.onResume(); navView.onResume() }
    override fun onPause() { navView.onPause(); super.onPause() }

    override fun onStop() {
        svc?.setPtt(false)
        svc?.removeListener(this)
        if (bound) try { unbindService(connection) } catch (_: Exception) {}
        bound = false
        svc = null
        navView.onStop()
        super.onStop()
    }

    override fun onDestroy() {
        navigator?.run {
            removeArrivalListener(arrival)
            stopGuidance()
            clearDestinations()
        }
        navView.onDestroy()
        super.onDestroy()
    }

    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); navView.onSaveInstanceState(outState) }
    override fun onConfigurationChanged(c: Configuration) { super.onConfigurationChanged(c); navView.onConfigurationChanged(c) }
    override fun onTrimMemory(level: Int) { super.onTrimMemory(level); navView.onTrimMemory(level) }
}
