package com.jaswanth.convoy

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AudioEffect
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.NoiseSuppressor
import android.os.Process
import android.os.SystemClock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Voice: captures the mic while transmitting (push-to-talk or open mic), encodes 40 ms
 * ADPCM frames and hands them to [sendFrame]. Incoming frames are played through one
 * AudioTrack per speaker so several people can talk at once.
 */
class AudioEngine(private val sendFrame: (ByteArray) -> Unit) {

    companion object {
        const val SAMPLE_RATE = 16_000
        const val FRAME_SAMPLES = 640 // 40 ms
        private const val MAX_QUEUE = 10 // ~400 ms; older audio is dropped to keep latency low
    }

    private val lock = Any()
    @Volatile private var transmitting = false
    private var recordThread: Thread? = null
    private val players = ConcurrentHashMap<String, VoicePlayer>()
    @Volatile private var released = false

    /** Last time (elapsedRealtime) we received voice from each member. */
    val lastVoiceAt = ConcurrentHashMap<String, Long>()

    @Volatile var micError: String? = null
        private set

    fun setTransmit(on: Boolean) {
        synchronized(lock) {
            transmitting = on
            if (on && recordThread == null && !released) {
                val t = Thread({ recordLoop() }, "convoy-rec")
                recordThread = t
                t.start()
            }
        }
    }

    val isTransmitting: Boolean get() = transmitting

    @SuppressLint("MissingPermission")
    private fun recordLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val effects = ArrayList<AudioEffect>()
        var rec: AudioRecord? = null
        try {
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuf, FRAME_SAMPLES * 2 * 4)
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                micError = "Microphone unavailable"
                return
            }
            micError = null
            val session = rec.audioSessionId
            try {
                if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(session)?.let { it.setEnabled(true); effects.add(it) }
                if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(session)?.let { it.setEnabled(true); effects.add(it) }
                if (AutomaticGainControl.isAvailable()) AutomaticGainControl.create(session)?.let { it.setEnabled(true); effects.add(it) }
            } catch (_: Exception) {
            }

            val encoder = Adpcm.Encoder()
            val buf = ShortArray(FRAME_SAMPLES)
            rec.startRecording()
            var idleSince = 0L
            while (!released) {
                var off = 0
                while (off < FRAME_SAMPLES) {
                    val n = rec.read(buf, off, FRAME_SAMPLES - off)
                    if (n <= 0) {
                        micError = "Microphone read error"
                        return
                    }
                    off += n
                }
                if (transmitting) {
                    idleSince = 0L
                    sendFrame(encoder.encode(buf, FRAME_SAMPLES))
                } else {
                    // keep the mic warm for a few seconds so quick PTT taps don't lose the first word
                    val now = SystemClock.elapsedRealtime()
                    if (idleSince == 0L) {
                        idleSince = now
                    } else if (now - idleSince > 3_000) {
                        synchronized(lock) {
                            if (!transmitting) {
                                recordThread = null
                                return
                            }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            micError = "Microphone error: ${e.message}"
        } finally {
            effects.forEach { try { it.release() } catch (_: Exception) {} }
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
            synchronized(lock) {
                if (recordThread === Thread.currentThread()) recordThread = null
            }
        }
    }

    /** Called from the network thread for every incoming voice frame. */
    fun onIncoming(senderId: String, data: ByteArray) {
        if (released) return
        val pcm = Adpcm.decode(data) ?: return
        lastVoiceAt[senderId] = SystemClock.elapsedRealtime()
        val player = players.computeIfAbsent(senderId) { VoicePlayer(it) }
        player.push(pcm)
    }

    fun dropSpeaker(id: String) {
        players.remove(id)?.stop()
        lastVoiceAt.remove(id)
    }

    fun isAnyoneTalking(windowMs: Long = 700): Boolean {
        val now = SystemClock.elapsedRealtime()
        return lastVoiceAt.values.any { now - it < windowMs }
    }

    fun release() {
        released = true
        transmitting = false
        players.values.forEach { it.stop() }
        players.clear()
    }

    private inner class VoicePlayer(private val id: String) {
        private val queue = LinkedBlockingQueue<ShortArray>()
        @Volatile private var alive = true
        @Volatile private var lastPush = SystemClock.elapsedRealtime()
        private val thread = Thread({ loop() }, "convoy-play")

        init {
            thread.start()
        }

        fun push(pcm: ShortArray) {
            lastPush = SystemClock.elapsedRealtime()
            while (queue.size >= MAX_QUEUE) queue.poll()
            queue.offer(pcm)
        }

        fun stop() {
            alive = false
            thread.interrupt()
        }

        private fun loop() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            var track: AudioTrack? = null
            var boost: LoudnessEnhancer? = null
            try {
                val minBuf = AudioTrack.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                val t = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(SAMPLE_RATE)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .build()
                    )
                    .setBufferSizeInBytes(maxOf(minBuf, FRAME_SAMPLES * 2 * 3))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                track = t
                // Make friends' voices louder than the music; the limiter in LoudnessEnhancer avoids clipping.
                boost = try {
                    LoudnessEnhancer(t.audioSessionId).apply { setTargetGain(VOICE_BOOST_MB); enabled = true }
                } catch (_: Exception) { null }
                t.play()
                var buffering = true
                while (alive) {
                    if (buffering) {
                        // small jitter buffer (~120 ms) before starting each talk burst
                        val quiet = SystemClock.elapsedRealtime() - lastPush
                        if (queue.size >= 3 || (queue.isNotEmpty() && quiet > 150)) {
                            buffering = false
                        } else {
                            if (quiet > 60_000) break // speaker silent for a minute: free the track
                            Thread.sleep(10)
                            continue
                        }
                    }
                    val frame = queue.poll(250, TimeUnit.MILLISECONDS)
                    if (frame == null) {
                        buffering = true
                        continue
                    }
                    t.write(frame, 0, frame.size)
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            } finally {
                try { track?.stop() } catch (_: Exception) {}
                try { track?.release() } catch (_: Exception) {}
                try { boost?.release() } catch (_: Exception) {}
                players.remove(id, this)
            }
        }
    }
}

/** Extra loudness for incoming voice, in millibels (600 = +6 dB, about 2x). */
private const val VOICE_BOOST_MB = 1200
