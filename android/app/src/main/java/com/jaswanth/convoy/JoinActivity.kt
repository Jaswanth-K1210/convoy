package com.jaswanth.convoy

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast

// Relay server on Render (render.yaml). Change this and rebuild if the server moves.
private const val SERVER_URL = "https://convoy-server-60ll.onrender.com"

class JoinActivity : Activity() {

    private lateinit var nameInput: EditText
    private lateinit var roomInput: EditText
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (ConvoyService.running) {
            openMain()
            return
        }
        setContentView(R.layout.activity_join)
        nameInput = findViewById(R.id.nameInput)
        roomInput = findViewById(R.id.roomInput)
        status = findViewById(R.id.joinStatus)

        val prefs = getSharedPreferences(ConvoyService.PREFS, Context.MODE_PRIVATE)
        nameInput.setText(prefs.getString("name", ""))
        roomInput.setText(prefs.getString("room", ""))
        showRecentRooms(prefs.getString("recentRooms", "")!!)

        findViewById<Button>(R.id.newRoomBtn).setOnClickListener {
            val chars = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            roomInput.setText((1..5).map { chars.random() }.joinToString(""))
            status.text = "New room created. Share this code with your friends."
        }
        findViewById<Button>(R.id.joinBtn).setOnClickListener { tryJoin() }
    }

    private fun prefs() = getSharedPreferences(ConvoyService.PREFS, Context.MODE_PRIVATE)

    /** Newest first, no duplicates, last 6 rooms, stored comma-separated (room codes are A-Z0-9 only). */
    private fun addRecent(csv: String, room: String) =
        (listOf(room) + csv.split(',').filter { it.isNotEmpty() && it != room }).take(6).joinToString(",")

    private fun showRecentRooms(csv: String) {
        val rooms = csv.split(',').filter { it.isNotEmpty() }
        findViewById<View>(R.id.recentLabel).visibility = if (rooms.isEmpty()) View.GONE else View.VISIBLE
        val row = findViewById<LinearLayout>(R.id.recentRooms)
        for (r in rooms) {
            row.addView(Button(this).apply {
                text = r
                isAllCaps = false
                setOnClickListener { roomInput.setText(r); tryJoin() }
            })
        }
    }

    private fun tryJoin() {
        val name = nameInput.text.toString().trim()
        val room = roomInput.text.toString().trim().uppercase()
        val server = SERVER_URL
        when {
            name.isEmpty() -> { nameInput.error = "Enter your name"; return }
            !Regex("^[A-Z0-9]{3,12}$").matches(room) -> { roomInput.error = "3 to 12 letters/numbers"; return }
        }
        getSharedPreferences(ConvoyService.PREFS, Context.MODE_PRIVATE).edit()
            .putString("name", name)
            .putString("room", room)
            .putString("server", server)
            .putString("recentRooms", addRecent(prefs().getString("recentRooms", "")!!, room))
            .apply()

        val needed = mutableListOf(
            Manifest.permission.RECORD_AUDIO,
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        if (Build.VERSION.SDK_INT >= 33) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = needed.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) startSession() else requestPermissions(missing.toTypedArray(), 7)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != 7) return
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            Toast.makeText(this, "Without microphone you can listen but not talk", Toast.LENGTH_LONG).show()
        }
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            Toast.makeText(this, "Without location your friends can't see you on the map", Toast.LENGTH_LONG).show()
        }
        startSession()
    }

    private fun startSession() {
        val intent = Intent(this, ConvoyService::class.java).setAction(ConvoyService.ACTION_START)
        try {
            startForegroundService(intent)
        } catch (e: Exception) {
            status.text = "Couldn't start: ${e.message}"
            return
        }
        openMain(starting = true)
    }

    private fun openMain(starting: Boolean = false) {
        startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_STARTING, starting))
        finish()
    }
}
