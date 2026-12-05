package com.jaswanth.convoy

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.OpenableColumns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Listen-together music. A song is uploaded once to the server, every phone downloads it,
 * and playback position is kept in sync using the server clock:
 *   expected position = pos + (serverNow - at)   while playing
 */
class MusicSync(
    private val ctx: Context,
    private val serverNow: () -> Long,
    private val onChange: () -> Unit,
) {
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    private var player: MediaPlayer? = null
    private var loadedTrack: String? = null
    var state: MusicState? = null
        private set
    var status: String = ""
        private set
    var baseUrl: String = ""
    @Volatile private var ducked = false
    val isDucked: Boolean get() = ducked

    val isReady: Boolean get() = player != null

    val durationMs: Long get() = player?.duration?.toLong()?.coerceAtLeast(0L) ?: 0L

    val positionMs: Long
        get() {
            val p = player
            return if (p != null) p.currentPosition.toLong() else expectedPosition()
        }

    fun expectedPosition(): Long {
        val s = state ?: return 0L
        // `at` can be in the future (scheduled start): until then the song sits at `pos`.
        val pos = if (s.playing) s.pos + maxOf(0L, serverNow() - s.at) else s.pos
        return pos.coerceAtLeast(0L)
    }

    fun apply(newState: MusicState?) {
        state = newState
        if (newState == null || newState.kind != "file") {
            // Link songs play in each person's own music app; live streams play in MusicStream.kt.
            releasePlayer()
            loadedTrack = null
            status = ""
            onChange()
            return
        }
        if (newState.trackId != loadedTrack) {
            load(newState)
        } else {
            sync(force = true)
        }
        onChange()
    }

    private fun trackFile(trackId: String) = File(ctx.cacheDir, "track_$trackId")

    private fun load(s: MusicState) {
        releasePlayer()
        loadedTrack = s.trackId
        val file = trackFile(s.trackId)
        if (file.exists() && file.length() > 0) {
            prepare(file, s.trackId)
            return
        }
        status = "Downloading \"${s.title}\"…"
        val url = baseUrl + s.url
        Thread {
            try {
                val tmp = File(ctx.cacheDir, "dl_${s.trackId}.part")
                http.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw RuntimeException("HTTP ${resp.code}")
                    val body = resp.body ?: throw RuntimeException("empty body")
                    tmp.outputStream().use { out -> body.byteStream().copyTo(out) }
                }
                if (!tmp.renameTo(file)) throw RuntimeException("rename failed")
                main.post {
                    if (loadedTrack == s.trackId) prepare(file, s.trackId)
                }
            } catch (e: Exception) {
                main.post {
                    if (loadedTrack == s.trackId) {
                        status = "Download failed: ${e.message}"
                        loadedTrack = null // allow retry on next state update
                        onChange()
                    }
                }
            }
        }.start()
    }

    private fun prepare(file: File, trackId: String) {
        status = "Loading…"
        try {
            val mp = MediaPlayer()
            mp.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            mp.setDataSource(file.absolutePath)
            mp.setOnPreparedListener { prepared ->
                if (loadedTrack != trackId) {
                    prepared.release()
                    return@setOnPreparedListener
                }
                player = prepared
                status = ""
                applyVolume()
                sync(force = true)
                onChange()
            }
            mp.setOnErrorListener { _, _, _ ->
                status = "Can't play this file on this phone"
                releasePlayer()
                onChange()
                true
            }
            mp.prepareAsync()
        } catch (e: Exception) {
            status = "Can't open song: ${e.message}"
            onChange()
        }
    }

    private val scheduledStart = Runnable { sync(force = false) }
    private var speed = 1f

    /** Correct drift. Called on state changes (force) and periodically. */
    fun sync(force: Boolean) {
        val mp = player ?: return
        val s = state ?: return
        main.removeCallbacks(scheduledStart)
        try {
            val target = expectedPosition()
            val dur = mp.duration.toLong()
            if (s.playing) {
                if (dur in 1..target) {
                    if (mp.isPlaying) mp.pause()
                    return
                }
                val wait = s.at - serverNow()
                if (wait > 20) {
                    // Scheduled start: park at `pos` and start on the shared clock, so no phone has to jump.
                    if (mp.isPlaying) mp.pause()
                    mp.seekTo(s.pos, MediaPlayer.SEEK_CLOSEST)
                    main.postDelayed(scheduledStart, wait)
                    return
                }
                val drift = mp.currentPosition - target
                if (force || abs(drift) > 300) {
                    mp.seekTo(target, MediaPlayer.SEEK_CLOSEST)
                    setSpeed(mp, 1f)
                } else {
                    // Small drift: speed up / slow down 3% (inaudible) instead of seeking (audible hiccup).
                    setSpeed(mp, if (drift > 40) 0.97f else if (drift < -40) 1.03f else 1f)
                }
                if (!mp.isPlaying) mp.start()
            } else {
                if (mp.isPlaying) mp.pause()
                if (force) mp.seekTo(target, MediaPlayer.SEEK_CLOSEST)
            }
        } catch (_: IllegalStateException) {
        }
    }

    private fun setSpeed(mp: MediaPlayer, v: Float) {
        if (v == speed || !mp.isPlaying) return // setPlaybackParams on a paused player would start it
        try {
            mp.playbackParams = PlaybackParams().setSpeed(v).setPitch(1f)
            speed = v
        } catch (_: Exception) {}
    }

    /** Lower music while someone is talking. */
    fun setDucked(duck: Boolean) {
        if (duck == ducked) return
        ducked = duck
        applyVolume()
    }

    private fun applyVolume() {
        val v = if (ducked) DUCK_VOLUME else 1f
        try { player?.setVolume(v, v) } catch (_: IllegalStateException) {}
    }

    private fun releasePlayer() {
        main.removeCallbacks(scheduledStart)
        try { player?.release() } catch (_: Exception) {}
        player = null
        speed = 1f
    }

    fun release() {
        releasePlayer()
        loadedTrack = null
        state = null
    }

    /** Copies the picked song into cache, uploads it, and returns the server trackId. */
    fun upload(uri: Uri, room: String, done: (trackId: String?, title: String, error: String?) -> Unit) {
        val title = displayName(uri)
        status = "Uploading \"$title\"…"
        onChange()
        Thread {
            var tmp: File? = null
            try {
                val f = File(ctx.cacheDir, "upload_${System.currentTimeMillis()}")
                tmp = f
                val input = ctx.contentResolver.openInputStream(uri) ?: throw RuntimeException("can't read file")
                input.use { inp -> f.outputStream().use { out -> inp.copyTo(out) } }
                if (f.length() > 40L * 1024 * 1024) throw RuntimeException("song is larger than 40 MB")
                val req = Request.Builder()
                    .url("$baseUrl/upload?room=" + URLEncoder.encode(room, "UTF-8"))
                    .post(f.asRequestBody("application/octet-stream".toMediaType()))
                    .build()
                val trackId = http.newCall(req).execute().use { resp ->
                    val text = resp.body?.string() ?: ""
                    if (!resp.isSuccessful) {
                        val msg = try { JSONObject(text).optString("error", "HTTP ${resp.code}") } catch (_: Exception) { "HTTP ${resp.code}" }
                        throw RuntimeException(msg)
                    }
                    JSONObject(text).getString("trackId")
                }
                // keep our copy so the uploader doesn't download it again
                f.renameTo(trackFile(trackId))
                main.post {
                    status = ""
                    done(trackId, title, null)
                }
            } catch (e: Exception) {
                tmp?.delete()
                main.post {
                    status = "Upload failed: ${e.message}"
                    done(null, title, e.message)
                }
            }
        }.start()
    }

    private fun displayName(uri: Uri): String {
        var name = "Song"
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) name = c.getString(idx) ?: name
                }
            }
        } catch (_: Exception) {
        }
        return name.substringBeforeLast('.').take(80).ifBlank { "Song" }
    }
}

/** Music volume while someone talks (0..1). Raise it if music disappears too much. */
internal const val DUCK_VOLUME = 0.015f
