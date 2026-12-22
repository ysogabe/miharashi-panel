// Gated PCM capture adapter for Muse Direct (docs/muse-direct/design.md §5.5, §5.6, AC34, AC35).
package io.github.ysogabe.miharashi.panel.muse

import io.github.ysogabe.miharashi.panel.AudioSource
import io.github.ysogabe.miharashi.panel.MicAudioSource
import io.github.ysogabe.miharashi.panel.VoiceErrorCode
import io.github.ysogabe.miharashi.panel.VoiceLimits
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

internal class GatedPcmSource(
    private val audio: AudioSource,
    private val sampleRateHz: Int = RealtimeVoiceCall.SAMPLE_RATE,
) : VoicePcmSource {
    private val lock = Any()
    private val queue = ArrayDeque<ByteArray>()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val maxQueueBytes = 2 * sampleRateHz * 2

    @Volatile
    private var gateOpen = false

    @Volatile
    private var closed = false

    private var openedOnce = false
    private var dropRemainingBytes = 0
    private var queuedBytes = 0
    private var startInFlight: CompletableDeferred<Unit>? = null
    private val activeStops = CopyOnWriteArrayList<CountDownLatch>()

    @Volatile
    var heardNonSilentMic: Boolean = false
        private set

    val isRecording: Boolean
        get() = !closed && gateOpen && audio.recording

    fun openGate(dropInitialMs: Long, onMicError: (VoiceErrorCode) -> Unit): Boolean {
        val started = CompletableDeferred<Unit>()
        synchronized(lock) {
            if (closed || openedOnce) return false
            openedOnce = true
            startInFlight = started
            dropRemainingBytes = ((dropInitialMs * sampleRateHz * 2L) / 1000L).toInt().coerceAtLeast(0)
            gateOpen = true
        }
        return try {
            audio.start(
                onPcm = ::onPcm,
                onError = { code -> if (!closed) onMicError(code) },
                isCurrent = { !closed },
            )
            !closed && audio.recording
        } catch (_: SecurityException) {
            if (!closed) onMicError(VoiceErrorCode.MIC_PERMISSION)
            false
        } catch (_: Exception) {
            if (!closed) onMicError(VoiceErrorCode.MIC_UNAVAILABLE)
            false
        } finally {
            val needStop: Boolean
            synchronized(lock) {
                needStop = closed
                if (closed) gateOpen = false
            }
            if (needStop) {
                try {
                    audio.stop()
                } catch (_: Exception) {
                }
            }
            started.complete(Unit)
        }
    }

    private fun onPcm(raw: ByteArray) {
        if (raw.isEmpty()) return
        synchronized(lock) {
            if (closed || !gateOpen) return
            var start = 0
            if (dropRemainingBytes > 0) {
                val drop = minOf(dropRemainingBytes, raw.size)
                dropRemainingBytes -= drop
                start = drop
            }
            if (start >= raw.size) return
            if (!heardNonSilentMic && rmsOf(raw, start, raw.size) > VoiceLimits.SILENT_RMS_MAX) {
                heardNonSilentMic = true
            }
            var offset = start
            while (offset < raw.size) {
                val end = minOf(offset + RealtimeVoiceCall.FRAME_BYTES, raw.size)
                val part = raw.copyOfRange(offset, end)
                while (queue.isNotEmpty() && queuedBytes + part.size > maxQueueBytes) {
                    val dropped = queue.removeFirst()
                    queuedBytes -= dropped.size
                }
                if (part.size <= maxQueueBytes) {
                    queue.addLast(part)
                    queuedBytes += part.size
                }
                offset = end
            }
            wake.trySend(Unit)
        }
    }

    override suspend fun nextFrame(): ByteArray? {
        while (true) {
            synchronized(lock) {
                if (closed) return null
                if (queue.isNotEmpty()) {
                    val frame = queue.removeFirst()
                    queuedBytes -= frame.size
                    return frame
                }
            }
            val result = wake.receiveCatching()
            if (result.isClosed) return null
        }
    }

    override fun backlogBytes(): Int? = null

    override fun isCaptureOpen(): Boolean = !closed && gateOpen

    fun closeNow() {
        val latch = CountDownLatch(1)
        synchronized(lock) {
            closed = true
            gateOpen = false
            queue.clear()
            queuedBytes = 0
            wake.close()
            activeStops.add(latch)
        }
        try {
            audio.stop()
        } catch (_: Exception) {
        } finally {
            latch.countDown()
            activeStops.remove(latch)
        }
    }

    suspend fun awaitMicReleased() {
        val pending = synchronized(lock) { startInFlight }
        pending?.await()
        val stops = activeStops.toList()
        if (stops.isNotEmpty() || audio is MicAudioSource) {
            withContext(Dispatchers.IO) {
                for (latch in stops) {
                    try {
                        latch.await(2_000L, TimeUnit.MILLISECONDS)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@withContext
                    }
                }
                (audio as? MicAudioSource)?.awaitReleased()
            }
        }
    }

    private fun rmsOf(buf: ByteArray, start: Int, end: Int): Double {
        val samples = (end - start) / 2
        if (samples <= 0) return 0.0
        var sumSq = 0.0
        var i = start
        val limit = start + samples * 2
        while (i < limit) {
            val sample = ((buf[i].toInt() and 0xFF) or (buf[i + 1].toInt() shl 8)).toShort().toDouble()
            sumSq += sample * sample
            i += 2
        }
        return sqrt(sumSq / samples)
    }

    override fun toString(): String = "GatedPcmSource(redacted)"
}
