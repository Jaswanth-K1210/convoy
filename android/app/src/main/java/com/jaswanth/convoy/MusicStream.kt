package com.jaswanth.convoy

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.annotation.TargetApi
import java.nio.ByteBuffer
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/*
 * Live music streaming. The DJ's phone captures what its music app plays (Spotify, YouTube Music…)
 * with AudioPlaybackCapture, encodes AAC, and sends the frames through the relay; listeners decode
 * and play them with a ~1.5 s buffer. Kill switch: this feature is one commit on top of git tag
 * `pre-capture`, so reverting that commit goes back to song links + MP3 sharing.
 */

/** Relay frames that start with these 4 bytes are music, not voice (server/server.js checks the same). */
private val STREAM_MAGIC = "CVM1".toByteArray()

fun isStreamFrame(b: ByteArray) =
    b.size > STREAM_MAGIC.size && (STREAM_MAGIC.indices).all { b[it] == STREAM_MAGIC[it] }

private const val RATE = 48_000
private const val AAC = MediaFormat.MIMETYPE_AUDIO_AAC
private const val BITRATE = 128_000
private const val FRAME_US = 1024L * 1_000_000 / RATE // one AAC frame = 1024 samples ≈ 21 ms
private val AAC_LC_48K_STEREO_CSD = byteArrayOf(0x11, 0x90.toByte())

/** DJ side: capture → AAC → [send]. Stops itself and calls [onError] if capture breaks. */
@TargetApi(Build.VERSION_CODES.Q)
class StreamSender(
    private val projection: MediaProjection,
    private val send: (ByteArray) -> Unit,
    private val onError: (String) -> Unit,
) {
    @Volatile private var running = true
    /** Last time the captured audio was not silent: tells the DJ whether their music app allows capture. */
    @Volatile var lastSoundAt = 0L
        private set
    val hearingSound: Boolean get() = SystemClock.elapsedRealtime() - lastSoundAt < 3000

    private val thread = Thread({ run() }, "convoy-stream-tx")

    fun start() = thread.start()

    fun stop() {
        running = false
    }

    @SuppressLint("MissingPermission") // RECORD_AUDIO is requested on the join screen
    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var rec: AudioRecord? = null
        var enc: MediaCodec? = null
        try {
            val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .excludeUid(Process.myUid()) // not Convoy's own voice playback
                .build()
            val minBuf = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            rec = AudioRecord.Builder()
                .setAudioPlaybackCaptureConfig(capture)
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, RATE * 4 / 2)) // 0.5 s
                .build()
            if (rec.state != AudioRecord.STATE_INITIALIZED) throw IllegalStateException("audio capture unavailable")

            enc = MediaCodec.createEncoderByType(AAC).apply {
                configure(
                    MediaFormat.createAudioFormat(AAC, RATE, 2).apply {
                        setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                        setInteger(MediaFormat.KEY_BIT_RATE, BITRATE)
                        setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
                    },
                    null, null, MediaCodec.CONFIGURE_FLAG_ENCODE,
                )
                start()
            }
            rec.startRecording()
            android.util.Log.i("Convoy", "stream: capturing 48 kHz stereo, encoding AAC ${BITRATE / 1000} kbps")
            var sent = 0

            val pcm = ByteArray(4096) // 1024 stereo 16-bit samples = one AAC frame
            val info = MediaCodec.BufferInfo()
            var ptsUs = 0L
            while (running) {
                val n = rec.read(pcm, 0, pcm.size)
                if (n < 0) throw IllegalStateException("capture error $n")
                if (n == 0) continue
                if (!isSilent(pcm, n)) lastSoundAt = SystemClock.elapsedRealtime()
                val inIdx = enc.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    enc.getInputBuffer(inIdx)!!.apply { clear(); put(pcm, 0, n) }
                    enc.queueInputBuffer(inIdx, 0, n, ptsUs, 0)
                    ptsUs += n / 4 * 1_000_000L / RATE
                }
                while (true) {
                    val outIdx = enc.dequeueOutputBuffer(info, 0)
                    if (outIdx < 0) break
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val frame = ByteArray(STREAM_MAGIC.size + info.size)
                        STREAM_MAGIC.copyInto(frame)
                        enc.getOutputBuffer(outIdx)!!.apply { position(info.offset); get(frame, STREAM_MAGIC.size, info.size) }
                        send(frame)
                        if (++sent == 50) android.util.Log.i("Convoy", "stream: 50 frames sent, sound=${hearingSound}")
                    }
                    enc.releaseOutputBuffer(outIdx, false)
                }
            }
        } catch (e: Exception) {
            android.util.Log.w("Convoy", "stream: capture failed", e)
            if (running) onError(e.message ?: e.javaClass.simpleName)
        } finally {
            running = false
            try { rec?.stop() } catch (_: Exception) {}
            try { rec?.release() } catch (_: Exception) {}
            try { enc?.stop() } catch (_: Exception) {}
            try { enc?.release() } catch (_: Exception) {}
        }
    }

    private fun isSilent(pcm: ByteArray, n: Int): Boolean {
        var i = 0
        while (i + 1 < n) {
            val s = (pcm[i].toInt() and 0xFF) or (pcm[i + 1].toInt() shl 8)
            if (abs(s.toShort().toInt()) > 64) return false
            i += 2
        }
        return true
    }
}

/** Listener side: buffer → AAC decode → speaker. [volume] is lowered while someone talks. */
class StreamPlayer {
    private val queue = LinkedBlockingQueue<ByteArray>()
    @Volatile private var alive = true
    @Volatile var volume = 1f
    @Volatile var buffering = true
        private set

    private val thread = Thread({ loop() }, "convoy-stream-rx").apply { start() }

    fun push(aac: ByteArray) {
        // ponytail: drop-oldest trimming keeps latency bounded; a network burst can cause a short skip
        if (queue.size > TRIM_FRAMES) repeat(queue.size - START_FRAMES) { queue.poll() }
        queue.offer(aac)
    }

    fun stop() {
        alive = false
        thread.interrupt()
    }

    private fun loop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        var dec: MediaCodec? = null
        var track: AudioTrack? = null
        try {
            dec = MediaCodec.createDecoderByType(AAC).apply {
                configure(
                    MediaFormat.createAudioFormat(AAC, RATE, 2).apply {
                        setInteger(MediaFormat.KEY_IS_ADTS, 0)
                        setByteBuffer("csd-0", ByteBuffer.wrap(AAC_LC_48K_STEREO_CSD))
                    },
                    null, null, 0,
                )
                start()
            }
            val minBuf = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setBufferSizeInBytes(maxOf(minBuf, RATE * 4 / 4)) // 250 ms
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            track = t
            t.play()

            val info = MediaCodec.BufferInfo()
            var ptsUs = 0L
            var appliedVolume = -1f
            while (alive) {
                if (buffering) {
                    if (queue.size >= START_FRAMES) buffering = false else { Thread.sleep(20); continue }
                }
                val au = queue.poll(500, TimeUnit.MILLISECONDS)
                if (au == null) { buffering = true; continue } // signal dropped: rebuffer 1.5 s
                val inIdx = dec.dequeueInputBuffer(10_000)
                if (inIdx >= 0) {
                    val payload = au.size - STREAM_MAGIC.size
                    dec.getInputBuffer(inIdx)!!.apply { clear(); put(au, STREAM_MAGIC.size, payload) }
                    dec.queueInputBuffer(inIdx, 0, payload, ptsUs, 0)
                    ptsUs += FRAME_US
                }
                while (true) {
                    val outIdx = dec.dequeueOutputBuffer(info, 0)
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                    if (outIdx < 0) break
                    val pcm = ByteArray(info.size)
                    dec.getOutputBuffer(outIdx)!!.apply { position(info.offset); get(pcm) }
                    dec.releaseOutputBuffer(outIdx, false)
                    val v = volume
                    if (v != appliedVolume) { t.setVolume(v); appliedVolume = v }
                    t.write(pcm, 0, pcm.size) // blocks: paces playback
                }
            }
        } catch (_: InterruptedException) {
        } catch (_: Exception) {
        } finally {
            try { track?.stop() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
            try { dec?.stop() } catch (_: Exception) {}
            try { dec?.release() } catch (_: Exception) {}
        }
    }

    private companion object {
        const val START_FRAMES = 70 // ≈ 1.5 s of music buffered before playing (rides out weak signal)
        const val TRIM_FRAMES = 190 // ≈ 4 s: beyond this, drop back to 1.5 s so the delay doesn't grow
    }
}
