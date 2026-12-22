// Streaming PCM playback sink for Muse Direct (docs/muse-direct/design.md §4.1, §5.5, §5.6, AC32).
package io.github.ysogabe.miharashi.panel.muse

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import io.github.ysogabe.miharashi.panel.AudioTrackOutput
import io.github.ysogabe.miharashi.panel.PcmTrack
import io.github.ysogabe.miharashi.panel.PcmTrackFactory
import java.util.ArrayDeque

internal class PcmStreamPlayer internal constructor(
    private val audioManager: AudioManager?,
    private val trackFactory: PcmTrackFactory,
    private val sampleRateHz: Int = RealtimeVoiceCall.SAMPLE_RATE,
    private val bufferBytes: Int = DEFAULT_BUFFER_BYTES,
    private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    private val threadFactory: (Runnable) -> Thread = { r -> Thread(r, "muse-pcm-play").apply { isDaemon = true } },
    private val attributes: AudioAttributes? = AudioTrackOutput.ATTRIBUTES,
) : VoicePcmSink {
    constructor(context: Context) : this(
        audioManager = context.getSystemService(AudioManager::class.java),
        trackFactory = AudioTrackOutput.factory(),
    )

    private val lock = Object()
    private val queue = ArrayDeque<ByteArray>()
    private val bytesPerMs = maxOf(1L, sampleRateHz * 2L / 1000L)
    private var pendingQueueBytes = 0
    private var inFlightChunkBytes = 0
    private var trackWrittenBytes = 0L
    private var drainAtMs = 0L
    private var flushGen = 0L
    private var activeTrack: PcmTrack? = null
    private var focusRequest: AudioFocusRequest? = null
    private var focusLost = false
    private var padPending = false
    private var padInFlight = false
    private var writerStarted = false
    private var closed = false

    override val queueCapacityBytes: Int = MAX_QUEUE_BYTES

    override val queuedBytes: Int
        get() = synchronized(lock) {
            if (closed) return@synchronized 0
            queuedBytesLocked()
        }

    private fun queuedBytesLocked(): Int {
        val hwRemaining = hwRemainingBytesLocked()
        val total = (pendingQueueBytes.toLong() + inFlightChunkBytes.toLong() + hwRemaining)
            .coerceIn(0L, Int.MAX_VALUE.toLong())
            .toInt()
        return if ((padPending || padInFlight) && activeTrack != null && trackWrittenBytes > 0L) {
            maxOf(1, total)
        } else {
            total
        }
    }

    private fun hwRemainingBytesLocked(): Long {
        val now = nowMs()
        val wallRemaining = maxOf(0L, drainAtMs - now) * bytesPerMs
        val track = activeTrack
        val playedFrames = if (track != null) {
            try {
                track.playedFrames.toLong() and 0xFFFF_FFFFL
            } catch (_: Exception) {
                0L
            }
        } else {
            0L
        }
        if (track != null && playedFrames > 0L && now - drainAtMs < STALE_HEAD_CAP_MS) {
            val headRemaining = maxOf(0L, trackWrittenBytes - playedFrames * 2L)
            return maxOf(wallRemaining, headRemaining)
        }
        return wallRemaining
    }

    override fun writePcm(pcm: ByteArray, responseId: String?): Int {
        if (pcm.isEmpty()) return queuedBytes
        synchronized(lock) {
            if (closed) return 0
            val room = MAX_QUEUE_BYTES - (pendingQueueBytes + inFlightChunkBytes)
            if (room > 0) {
                val len = if (pcm.size <= room) pcm.size else (room / 2) * 2
                if (len > 0) {
                    queue.addLast(pcm.copyOf(len))
                    pendingQueueBytes += len
                    padPending = false
                    if (!writerStarted) {
                        writerStarted = true
                        try {
                            threadFactory(Runnable { writerLoop() }).start()
                        } catch (_: Exception) {
                            writerStarted = false
                        }
                    }
                    lock.notifyAll()
                }
            }
            return queuedBytesLocked()
        }
    }

    override fun flushPcm(): Int = flushInternal(keepFocusLost = false)

    override fun finishResponse() {
        synchronized(lock) {
            if (closed) return
            if (queue.isNotEmpty() || inFlightChunkBytes > 0 || (activeTrack != null && trackWrittenBytes > 0L)) {
                padPending = true
                lock.notifyAll()
            }
        }
    }

    override fun releaseIdle() {
        val track: PcmTrack?
        val focus: AudioFocusRequest?
        synchronized(lock) {
            if (closed || queue.isNotEmpty() || inFlightChunkBytes > 0 || padPending || padInFlight) return
            track = activeTrack
            focus = focusRequest
            if (track == null && focus == null) return
            activeTrack = null
            focusRequest = null
            trackWrittenBytes = 0L
            drainAtMs = 0L
            flushGen++
            lock.notifyAll()
        }
        if (track != null) releaseTrack(track)
        if (focus != null) releaseFocus(focus)
    }

    private fun flushInternal(keepFocusLost: Boolean): Int {
        val discarded: Int
        val track: PcmTrack?
        val focus: AudioFocusRequest?
        synchronized(lock) {
            discarded = pendingQueueBytes + inFlightChunkBytes
            queue.clear()
            pendingQueueBytes = 0
            inFlightChunkBytes = 0
            trackWrittenBytes = 0L
            drainAtMs = 0L
            padPending = false
            padInFlight = false
            flushGen++
            track = activeTrack
            activeTrack = null
            focus = focusRequest
            focusRequest = null
            if (!keepFocusLost) focusLost = false
            lock.notifyAll()
        }
        if (track != null) releaseTrack(track)
        if (focus != null) releaseFocus(focus)
        return discarded
    }

    fun close() {
        val track: PcmTrack?
        val focus: AudioFocusRequest?
        synchronized(lock) {
            closed = true
            queue.clear()
            pendingQueueBytes = 0
            inFlightChunkBytes = 0
            trackWrittenBytes = 0L
            drainAtMs = 0L
            padPending = false
            padInFlight = false
            flushGen++
            track = activeTrack
            activeTrack = null
            focus = focusRequest
            focusRequest = null
            focusLost = false
            lock.notifyAll()
        }
        if (track != null) releaseTrack(track)
        if (focus != null) releaseFocus(focus)
    }

    private fun writerLoop() {
        while (true) {
            val chunk: ByteArray?
            val gen: Long
            val doPad: Boolean
            synchronized(lock) {
                while (!closed && queue.isEmpty() && !padPending) {
                    try {
                        lock.wait()
                    } catch (_: InterruptedException) {
                        if (closed) return
                    }
                }
                if (closed) return
                if (queue.isNotEmpty()) {
                    chunk = queue.removeFirst()
                    pendingQueueBytes -= chunk.size
                    inFlightChunkBytes += chunk.size
                    gen = flushGen
                    doPad = false
                } else {
                    chunk = null
                    gen = flushGen
                    doPad = padPending
                    padPending = false
                    if (doPad) padInFlight = true
                }
            }
            if (chunk == null) {
                if (doPad) {
                    try {
                        padTrackForShortResponse(gen)
                    } finally {
                        synchronized(lock) {
                            if (flushGen == gen) padInFlight = false
                        }
                    }
                }
                continue
            }

            val track = ensureTrack(gen)
            if (track == null) {
                synchronized(lock) {
                    if (flushGen == gen) {
                        inFlightChunkBytes = maxOf(0, inFlightChunkBytes - chunk.size)
                        if (activeTrack == null && trackWrittenBytes == 0L) drainAtMs = 0L
                    }
                }
                continue
            }
            var offset = 0
            var zeroWrites = 0
            while (offset < chunk.size) {
                val stillValid = synchronized(lock) { !closed && flushGen == gen && activeTrack === track }
                if (!stillValid) break
                val n = try {
                    track.write(chunk, offset, minOf(WRITE_STEP, chunk.size - offset))
                } catch (_: Exception) {
                    -1
                }
                if (n < 0) {
                    discardTrackIfCurrent(track, gen)
                    break
                }
                if (n == 0) {
                    if (++zeroWrites > MAX_ZERO_WRITES) {
                        discardTrackIfCurrent(track, gen)
                        break
                    }
                    try {
                        sleepMs(POLL_MS)
                    } catch (_: InterruptedException) {
                        break
                    }
                    continue
                }
                zeroWrites = 0
                offset += n
                synchronized(lock) {
                    if (!closed && flushGen == gen && activeTrack === track) {
                        inFlightChunkBytes = maxOf(0, inFlightChunkBytes - n)
                        trackWrittenBytes += n
                        val durMs = (n + bytesPerMs - 1L) / bytesPerMs
                        drainAtMs = maxOf(drainAtMs, nowMs()) + durMs
                    }
                }
            }
            val remaining = chunk.size - offset
            if (remaining > 0) {
                synchronized(lock) {
                    if (flushGen == gen) {
                        inFlightChunkBytes = maxOf(0, inFlightChunkBytes - remaining)
                    }
                }
            }
        }
    }

    private fun padTrackForShortResponse(gen: Long) {
        val track: PcmTrack
        val written: Long
        synchronized(lock) {
            if (closed || flushGen != gen) return
            track = activeTrack ?: return
            written = trackWrittenBytes
            if (written <= 0L) return
        }
        val targetBytes = track.bufferBytes.toLong()
        if (targetBytes <= written) return
        val padTotal = (targetBytes - written).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val silence = ByteArray(minOf(WRITE_STEP, padTotal))
        var remaining = padTotal
        var zeroWrites = 0
        while (remaining > 0) {
            val stillValid = synchronized(lock) { !closed && flushGen == gen && activeTrack === track }
            if (!stillValid) return
            val n = try {
                track.write(silence, 0, minOf(silence.size, remaining))
            } catch (_: Exception) {
                -1
            }
            if (n < 0) {
                discardTrackIfCurrent(track, gen)
                return
            }
            if (n == 0) {
                if (++zeroWrites > MAX_ZERO_WRITES) {
                    discardTrackIfCurrent(track, gen)
                    return
                }
                try {
                    sleepMs(POLL_MS)
                } catch (_: InterruptedException) {
                    return
                }
                continue
            }
            zeroWrites = 0
            remaining -= n
        }
        synchronized(lock) {
            if (!closed && flushGen == gen && activeTrack === track) {
                val durMs = maxOf(1L, (written + bytesPerMs - 1L) / bytesPerMs)
                drainAtMs = maxOf(drainAtMs, nowMs() + durMs)
            }
        }
    }

    private fun ensureTrack(gen: Long): PcmTrack? {
        synchronized(lock) {
            if (closed || flushGen != gen || focusLost) return null
            activeTrack?.let { return it }
        }
        val needFocus = synchronized(lock) { focusRequest == null && audioManager != null && attributes != null }
        if (needFocus) {
            val req = requestFocus() ?: return null
            val accepted = synchronized(lock) {
                if (closed || flushGen != gen || focusLost) false
                else if (focusRequest == null) {
                    focusRequest = req
                    true
                } else {
                    false
                }
            }
            if (!accepted) {
                releaseFocus(req)
                if (synchronized(lock) { closed || flushGen != gen || focusLost }) return null
            }
        }
        val created = try {
            trackFactory.create(sampleRateHz, bufferBytes)
        } catch (_: Exception) {
            null
        } ?: return null
        try {
            created.play()
        } catch (_: Exception) {
            releaseTrack(created)
            return null
        }
        val published = synchronized(lock) {
            if (closed || flushGen != gen || focusLost || activeTrack != null) {
                false
            } else {
                activeTrack = created
                trackWrittenBytes = 0L
                true
            }
        }
        if (!published) {
            releaseTrack(created)
            return synchronized(lock) { if (!closed && flushGen == gen && !focusLost) activeTrack else null }
        }
        return created
    }

    private fun discardTrackIfCurrent(track: PcmTrack, gen: Long) {
        val mine = synchronized(lock) {
            if (activeTrack === track) {
                activeTrack = null
                trackWrittenBytes = 0L
                if (flushGen == gen) drainAtMs = 0L
                true
            } else {
                false
            }
        }
        if (mine) releaseTrack(track)
    }

    private fun requestFocus(): AudioFocusRequest? {
        val am = audioManager ?: return null
        val attrs = attributes ?: return null
        return try {
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { change ->
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS, AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                            synchronized(lock) { focusLost = true }
                            flushInternal(keepFocusLost = true)
                        }
                        AudioManager.AUDIOFOCUS_GAIN -> {
                            synchronized(lock) { focusLost = false }
                        }
                    }
                }
                .build()
            if (am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) req else null
        } catch (_: Exception) {
            null
        }
    }

    private fun releaseTrack(track: PcmTrack) {
        try {
            track.stopNow()
        } catch (_: Exception) {
        } finally {
            try {
                track.release()
            } catch (_: Exception) {
            }
        }
    }

    private fun releaseFocus(focus: AudioFocusRequest) {
        try {
            audioManager?.abandonAudioFocusRequest(focus)
        } catch (_: Exception) {
        }
    }

    override fun toString(): String = "PcmStreamPlayer(redacted)"

    companion object {
        const val MAX_QUEUE_BYTES = RealtimeVoiceCall.MAX_PLAYBACK_BYTES // 240_000 bytes (5s @ 24 kHz PCM16)
        const val DEFAULT_BUFFER_BYTES = 12 * 1024 // 6,144 frames = 256 ms @ 24 kHz
        private const val WRITE_STEP = 4 * 1024
        private const val POLL_MS = 10L
        private const val MAX_ZERO_WRITES = 100
        private const val STALE_HEAD_CAP_MS = 2_000L
    }
}
