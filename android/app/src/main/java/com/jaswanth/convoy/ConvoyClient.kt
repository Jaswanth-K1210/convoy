package com.jaswanth.convoy

import android.os.Handler
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * WebSocket connection to the Convoy server with automatic reconnect.
 * Text callbacks run on the main thread; audio callbacks run on the network thread.
 */
class ConvoyClient(private val callback: Callback) {

    interface Callback {
        fun onConnected()
        fun onDisconnected()
        fun onMessage(msg: JSONObject)
        fun onAudio(senderId: String, data: ByteArray)
    }

    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .pingInterval(20, TimeUnit.SECONDS)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile private var socket: WebSocket? = null
    @Volatile private var generation = 0
    @Volatile var isOpen = false
        private set
    private var wanted = false
    private var attempt = 0
    private var url = ""

    fun connect(wsUrl: String) {
        url = wsUrl
        wanted = true
        attempt = 0
        open()
    }

    private fun open() {
        val gen = ++generation
        val request = Request.Builder().url(url).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                main.post {
                    if (gen != generation) return@post
                    attempt = 0
                    isOpen = true
                    callback.onConnected()
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val obj = try {
                    JSONObject(text)
                } catch (e: Exception) {
                    return
                }
                main.post { if (gen == generation) callback.onMessage(obj) }
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (gen != generation) return
                val b = bytes.toByteArray()
                if (b.isEmpty()) return
                val n = b[0].toInt() and 0xff
                if (b.size <= 1 + n) return
                val id = String(b, 1, n, Charsets.UTF_8)
                callback.onAudio(id, b.copyOfRange(1 + n, b.size))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                main.post { dropped(gen) }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                main.post { dropped(gen) }
            }
        })
    }

    private fun dropped(gen: Int) {
        if (gen != generation) return
        socket = null
        val wasOpen = isOpen
        isOpen = false
        if (wasOpen) callback.onDisconnected()
        if (!wanted) return
        val delay = minOf(15_000L, 1_000L shl minOf(attempt, 4))
        attempt++
        val next = generation
        main.postDelayed({ if (wanted && next == generation && socket == null) open() }, delay)
    }

    fun send(obj: JSONObject): Boolean = socket?.send(obj.toString()) ?: false

    fun sendAudio(data: ByteArray): Boolean = socket?.send(data.toByteString()) ?: false

    fun close() {
        wanted = false
        generation++
        isOpen = false
        socket?.close(1000, "bye")
        socket = null
        main.removeCallbacksAndMessages(null)
    }
}
