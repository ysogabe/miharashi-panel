// Ported from echo-muse (https://github.com/nuitsjp/echo-muse, commit a3bbd45, MIT License).
// See THIRD_PARTY_NOTICES.md for license details and docs/muse-direct/design.md §3.6 for Panel-specific changes.
package io.github.ysogabe.miharashi.panel.muse

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.ArrayDeque
import java.util.Base64
import java.util.UUID
import kotlin.math.sqrt

sealed class VoiceCallEvent {
    data object Ready : VoiceCallEvent()
    class WorkingChanged(val working: Boolean) : VoiceCallEvent() {
        override fun toString(): String = "WorkingChanged(working=$working)"
    }
    class ResponseCreated(val responseId: String?) : VoiceCallEvent() {
        override fun toString(): String = "ResponseCreated(redacted)"
    }
    class ResponseDone(val responseId: String?) : VoiceCallEvent() {
        override fun toString(): String = "ResponseDone(redacted)"
    }
    class TranscriptDelta(val responseId: String?, val text: String) : VoiceCallEvent() {
        override fun toString(): String = "TranscriptDelta(redacted, len=${text.length})"
    }
    class TranscriptDone(val responseId: String?, val text: String) : VoiceCallEvent() {
        override fun toString(): String = "TranscriptDone(redacted, len=${text.length})"
    }
    class UserTranscript(val text: String) : VoiceCallEvent() {
        override fun toString(): String = "UserTranscript(redacted, len=${text.length})"
    }
    class AudioLevel(val micRms: Int, val speaking: Boolean) : VoiceCallEvent() {
        override fun toString(): String = "AudioLevel(micRms=$micRms, speaking=$speaking)"
    }
    class PlaybackDrained(val responseId: String?) : VoiceCallEvent() {
        override fun toString(): String = "PlaybackDrained(redacted)"
    }
    class ResponseAudioAccepted(val responseId: String?) : VoiceCallEvent() {
        override fun toString(): String = "ResponseAudioAccepted(redacted)"
    }
    data object SpeechStarted : VoiceCallEvent()
    data object LocalSpeechDetected : VoiceCallEvent()
    data object PlaybackFlushed : VoiceCallEvent()
    data object InputSuppressed : VoiceCallEvent()
}

interface VoicePcmSource {
    /** Reads the next 24 kHz mono PCM16LE frame (up to 1920 bytes = 960 samples). Null = EOF. */
    suspend fun nextFrame(): ByteArray?
    /** Queued pre-roll / startup backlog bytes, or null if live unqueued capture. */
    fun backlogBytes(): Int? = null
    /** Whether capture is currently open and permitted to emit mic frames. */
    fun isCaptureOpen(): Boolean = true
}

interface VoicePcmSink {
    /** Maximum bytes the hardware/playback queue holds. */
    val queueCapacityBytes: Int
    /** Currently queued unplayed bytes. */
    val queuedBytes: Int
    /** Enqueues 24 kHz mono PCM16LE bytes and returns total bytes currently queued. */
    fun writePcm(pcm: ByteArray, responseId: String? = null): Int
    /** Immediately stops and discards queued audio, returning discarded byte count. */
    fun flushPcm(): Int
    /** Called after the last audio frame of a response is enqueued so short replies (< HW buffer) can start playing. */
    fun finishResponse() {}
    /** Called once playback has fully drained and gone idle so HW track and audio focus can be released. */
    fun releaseIdle() {}
}

class ReplyGate(
    private val allowVoiceBargeIn: Boolean = false,
) {
    companion object {
        const val MAX_IDS = 128
        const val STALE = 0
        const val WAITING = 1
        const val PLAYING = 2
        const val CONTINUING = 3

        const val VERDICT_DROP = 0
        const val VERDICT_HOLD = 1
        const val VERDICT_PLAY = 2

        fun identifier(value: Any?): String? {
            val s = value as? String ?: return null
            if (s.isEmpty() || '\u0000' in s) return null
            return if (s.toByteArray(Charsets.UTF_8).size <= 128) s else null
        }

        fun providerId(event: JSONObject): String? {
            if (event.optString("type", "") != "continuous_audio_video.delta") return null
            return identifier(event.opt("response_id"))
        }
    }

    val ids = LinkedHashMap<String, Int>()
    private val items = HashSet<String>()
    var fenced = false
        private set
    var item: String? = null
        private set
    var confirmed = false
        private set
    var blocked = false
        private set
    private var turnFresh = false
    private var flushPlaying = false
    private var flushWaiting = false
    var openResponse: String? = null
        private set
    private var wordsFenced = false
    var wordsIds = mutableListOf<String>()
        private set

    val waiting: Boolean
        get() = ids.values.any { it == WAITING }

    val playing: Boolean
        get() = ids.values.any { it == PLAYING || it == CONTINUING }

    val holding: Boolean
        get() = fenced && item != null && !blocked && !confirmed

    fun interrupt(newItem: String? = null) {
        fenced = true
        wordsFenced = true
        for (k in ids.keys.toList()) {
            ids[k] = STALE
        }
        item = newItem
        confirmed = false
        blocked = false
        turnFresh = false
        openResponse = null
        flushPlaying = true
        flushWaiting = true
    }

    private fun replaceStates(targets: Set<Int>, replacement: Int) {
        for ((k, v) in ids.entries) {
            if (v in targets) ids[k] = replacement
        }
    }

    fun takeFlush(): Pair<Boolean, Boolean> {
        val res = flushPlaying to flushWaiting
        flushPlaying = false
        flushWaiting = false
        return res
    }

    fun markDrained(responseId: String?) {
        var retiredPlaying = false
        if (responseId != null) {
            val cur = ids[responseId]
            if (cur == PLAYING || cur == CONTINUING) {
                ids[responseId] = STALE
                retiredPlaying = true
            }
        } else {
            replaceStates(setOf(PLAYING, CONTINUING), STALE)
        }
        if (retiredPlaying && openResponse == null && !playing && !waiting) {
            fenced = false
            item = null
            confirmed = false
            blocked = false
            turnFresh = false
        }
    }

    fun onEvent(event: JSONObject) {
        when (event.optString("type", "")) {
            "input_audio_buffer.speech_started" -> {
                // §3.6: In half-duplex mode, remote speech_started must not discard active reply playback.
                if (!allowVoiceBargeIn && (playing || openResponse != null)) {
                    return
                }
                val itId = identifier(event.opt("item_id"))
                if (itId != null) {
                    if (itId in items) return
                    check(items.size < MAX_IDS) { "Too many caller input identities" }
                    items.add(itId)
                }
                interrupt(itId)
            }
            "hatch.voice.turn_started" -> {
                val itId = identifier(event.opt("item_id"))
                val curItem = item
                if (curItem == null || itId == null || identifier(event.opt("submission_message_id")) == null) {
                    return
                }
                if (itId != curItem) {
                    flushWaiting = flushWaiting || waiting
                    flushPlaying = flushPlaying || ids.values.any { it == CONTINUING }
                    replaceStates(setOf(WAITING, CONTINUING), STALE)
                    blocked = true
                    turnFresh = false
                    return
                }
                val hadReply = waiting || playing
                replaceStates(setOf(WAITING, CONTINUING), PLAYING)
                confirmed = true
                blocked = false
                turnFresh = !hadReply
            }
            "hatch.voice.input_suppressed" -> {
                if (item != null && identifier(event.opt("item_id")) == item) {
                    interrupt(null)
                }
            }
            "response.created", "response.done", "response.completed" -> {
                val kind = event.optString("type", "")
                if (kind == "response.created") {
                    wordsFenced = false
                    wordsIds = mutableListOf()
                }
                val prevOpen = openResponse
                val respId = identifier(event.optJSONObject("response")?.opt("id"))
                if (respId != null) {
                    if (kind == "response.created") {
                        openResponse = respId
                    } else if (respId == openResponse) {
                        openResponse = null
                    }
                }
                if (kind != "response.created" && respId != null && respId == prevOpen && openResponse == null && !playing && !waiting) {
                    fenced = false
                    item = null
                    confirmed = false
                    blocked = false
                    turnFresh = false
                }
            }
        }
    }

    fun wordsVerdict(): Int {
        if (wordsFenced) return VERDICT_DROP
        if (wordsIds.isNotEmpty()) {
            val states = wordsIds.mapNotNull { ids[it] }.toSet()
            if (PLAYING in states || CONTINUING in states) return VERDICT_PLAY
            return if (WAITING in states) VERDICT_HOLD else VERDICT_DROP
        }
        if (fenced && (item == null || blocked)) return VERDICT_DROP
        return if (holding) VERDICT_HOLD else VERDICT_PLAY
    }

    fun audioVerdict(event: JSONObject): Int {
        val respId = providerId(event) ?: return if (fenced) VERDICT_DROP else VERDICT_PLAY
        val existing = ids[respId]
        if (existing != null) {
            return when (existing) {
                WAITING -> VERDICT_HOLD
                STALE -> VERDICT_DROP
                else -> VERDICT_PLAY
            }
        }
        check(ids.size < MAX_IDS) { "Too many provider response identities" }
        val state = when {
            !fenced -> PLAYING
            item == null || blocked -> STALE
            confirmed -> {
                flushPlaying = flushPlaying || playing
                replaceStates(setOf(PLAYING, CONTINUING), STALE)
                val s = if (turnFresh) PLAYING else CONTINUING
                turnFresh = false
                s
            }
            else -> {
                flushWaiting = flushWaiting || waiting
                replaceStates(setOf(WAITING), STALE)
                WAITING
            }
        }
        ids[respId] = state
        wordsIds.add(respId)
        return when (state) {
            WAITING -> VERDICT_HOLD
            STALE -> VERDICT_DROP
            else -> VERDICT_PLAY
        }
    }

    override fun toString(): String = "ReplyGate(redacted)"
}

internal class RealtimeVoiceCall(
    private val session: LinkSession,
    private val deviceId: String,
    private val silenceTimer: CallSilenceTimer,
    private val screen: Boolean = true,
    private val halfDuplex: Boolean = true,
    private val overallTimeoutSec: Double = 300.0,
    private val allowVoiceBargeIn: Boolean = false,
    private val disableInternalSilenceTimeout: Boolean = false,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val onRemoteCleanupFailed: ((callId: String, bodyBytes: ByteArray) -> Unit)? = null,
    private val onEvent: (VoiceCallEvent) -> Unit = {},
    private val stopInputOnEof: Boolean = false,
    private val onBeforeRemoteCleanup: (suspend () -> Unit)? = null,
) {
    companion object {
        const val SAMPLE_RATE = 24000
        const val FRAME_SAMPLES = 960
        const val FRAME_BYTES = FRAME_SAMPLES * 2 // 1920 bytes = 40 ms
        const val FRAME_MS = 40L
        const val CATCH_UP_RATE = 3.0
        const val MAX_AUDIO_BYTES = SAMPLE_RATE * 2 * 4
        const val MAX_PLAYBACK_BYTES = SAMPLE_RATE * 2 * 5
        const val SETTLE_MS = 250L

        const val END_REMOTE = "remote_end"
        const val END_REMOTE_STOP = "remote_stop"
        const val END_IDLE_TIMEOUT = "idle_timeout"
        const val END_OVERALL_TIMEOUT = "overall_timeout"
        const val END_READY_TIMEOUT = "ready_timeout"
        const val END_USER_HANGUP = "user_hangup"
        const val END_STREAM_ERROR = "stream_error"

        private val ISO_MS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'")
            .withZone(ZoneOffset.UTC)

        fun pcmRms(pcm: ByteArray): Int {
            if (pcm.size < 2) return 0
            val count = pcm.size / 2
            var sumSq = 0.0
            val bb = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) {
                val s = bb.short.toDouble()
                sumSq += s * s
            }
            return sqrt(sumSq / count).toInt()
        }

        fun extractAudioFromEvent(event: JSONObject): ByteArray? {
            val kind = event.optString("type", "")
            val encoded: String = when (kind) {
                "continuous_audio_video.delta" -> {
                    val audio = event.optJSONObject("audio_delta") ?: return null
                    val fmt = audio.optJSONObject("format")
                    if (fmt != null) {
                        val t = fmt.optString("type", "")
                        if (t.isNotEmpty() && t != "audio/pcm") throw IllegalArgumentException("Unsupported audio format")
                        if (fmt.optInt("rate", SAMPLE_RATE) != SAMPLE_RATE) throw IllegalArgumentException("Expected 24 kHz")
                    }
                    if (audio.optInt("num_channels", 1) != 1) throw IllegalArgumentException("Expected mono")
                    audio.optString("audio_frames", "")
                }
                "response.output_audio.delta", "response.audio.delta" -> event.optString("delta", "")
                else -> return null
            }
            if (encoded.isEmpty()) return null
            val pcm = try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid base64 audio")
            }
            require(pcm.size % 2 == 0 && pcm.size <= MAX_AUDIO_BYTES) { "Invalid PCM16 length" }
            return pcm
        }
    }

    val callId: String = UUID.randomUUID().toString()
    private val startedAt: Instant = Instant.now()
    private val ready = CompletableDeferred<Unit>()
    private val stopRequested = CompletableDeferred<String>()
    private val replyGate = ReplyGate(allowVoiceBargeIn = allowVoiceBargeIn)
    private val lock = Any()

    private var stream: DuplexNoiseStream? = null
    private var admissionSent = false

    @Volatile
    private var remoteEnded = false

    @Volatile
    private var heldByServer = false

    @Volatile
    private var micEpoch = 0

    @Volatile
    private var playingUntilMs = 0L

    @Volatile
    private var fatalStreamError: Throwable? = null

    private val activeTurns = LinkedHashMap<String, String>()
    private val settledTurns = LinkedHashMap<String, String>()
    private var latestResponseId: String? = null
    private var lastPlayedResponseId: String? = null
    private var working = false

    private class QueuedFrame(val pcm: ByteArray, val audible: Boolean, val responseId: String?)
    private val playbackQueue = ArrayDeque<QueuedFrame>()
    private var playbackBytes = 0
    private var audibleFrames = 0

    private sealed class HeldItem {
        class Audio(val pcm: ByteArray, val responseId: String?) : HeldItem()
        class Event(val ev: VoiceCallEvent) : HeldItem()
    }
    private val waitingItems = mutableListOf<HeldItem>()
    private var waitingBytes = 0

    private lateinit var sinkRef: VoicePcmSink

    @Volatile
    private var sourceRef: VoicePcmSource? = null

    @Volatile
    private var flushEpoch = 0L

    private class InputGatedException : Exception()

    fun requestHangup(reason: String = END_USER_HANGUP) {
        stopRequested.complete(reason)
    }

    fun bargeInSync(): String? = synchronized(lock) {
        val openResp = replyGate.openResponse
        replyGate.interrupt(null)
        applyReplyFlushLocked()
        openResp
    }

    suspend fun sendCancelResponse(openResp: String) {
        if (remoteEnded) return
        try {
            withTimeout(1000L) {
                sendEvent(JSONObject().put("type", "response.cancel").put("response_id", openResp))
            }
        } catch (_: Exception) {
        }
    }

    suspend fun bargeIn(): String? {
        val openResp = bargeInSync()
        if (openResp != null) {
            sendCancelResponse(openResp)
        }
        return openResp
    }

    suspend fun run(source: VoicePcmSource, sink: VoicePcmSink): String {
        sinkRef = sink
        sourceRef = source
        val startedMonoMs = clockMs()
        var endReason = END_REMOTE

        try {
            coroutineScope {
                val recvJob = launch { receiveLoop() }
                val inputJob = launch { inputLoop(source) }
                val playJob = launch { playLoop() }
                val watchdogJob = launch { watchdogLoop(startedMonoMs) }

                endReason = stopRequested.await()
                remoteEnded = true
                recvJob.cancel()
                inputJob.cancel()
                playJob.cancel()
                watchdogJob.cancel()
                withTimeoutOrNull(400L) {
                    recvJob.join()
                    inputJob.join()
                    playJob.join()
                    watchdogJob.join()
                }
            }
            fatalStreamError?.let { throw it }
        } catch (e: CancellationException) {
            remoteEnded = true
            throw e
        } finally {
            remoteEnded = true
            withContext(NonCancellable) {
                flushAllPlayback()
                try {
                    onBeforeRemoteCleanup?.invoke()
                } catch (_: Exception) {
                }
                cleanupRemoteCall()
            }
        }
        return endReason
    }

    private suspend fun startStream() {
        val encodedId = URLEncoder.encode(callId, "UTF-8")
        val s = session.openStreamRequest(
            "POST",
            "/voice/realtime?call_id=$encodedId",
            headers = listOf(NoiseHeader("Content-Type", "application/x-ndjson; charset=utf-8")),
        )
        stream = s
        val startRecord = JSONObject()
            .put("type", "hatch.voice.call.start")
            .put("call_id", callId)
            .put("device_id", deviceId)
            .put("call_media_type", "audio")
            .put("proactive_greeting_enabled", false)
            .apply {
                if (!screen) put("screen", false)
            }
        admissionSent = true
        sendEvent(startRecord)
        sendEvent(JSONObject().put("type", "hatch.voice.capability.offer").put("end_call_stop", 1))
        s.waitResponse()
    }

    private suspend fun sendEvent(event: JSONObject, isMicInput: Boolean = false) {
        val s = stream ?: throw IOException("Voice stream not open")
        val bytes = (event.toString() + "\n").toByteArray(Charsets.UTF_8)
        val epochSnap = micEpoch
        val checkFn: (() -> Unit)? = if (isMicInput) {
            {
                if (isMicGated() || epochSnap != micEpoch) {
                    throw InputGatedException()
                }
            }
        } else {
            null
        }
        s.sendBody(bytes, endBody = false, beforeEncryptCheck = checkFn)
    }

    private fun isMicGated(): Boolean {
        if (remoteEnded || heldByServer || sourceRef?.isCaptureOpen() == false) return true
        if (!halfDuplex) return false
        val hasQueuedAudible = synchronized(lock) { audibleFrames > 0 }
        val sinkActive = sinkRef.queuedBytes > 0
        return hasQueuedAudible || sinkActive || clockMs() < playingUntilMs
    }

    private suspend fun receiveLoop() {
        try {
            startStream()
            val s = stream ?: return
            val lineBuf = ByteArrayOutputStream()
            while (true) {
                val chunk = s.readChunk() ?: break
                var offset = 0
                while (offset < chunk.size) {
                    val nl = chunk.indexOf('\n'.code.toByte(), offset)
                    val end = if (nl < 0) chunk.size else nl + 1
                    if (lineBuf.size() + (end - offset) > 1024 * 1024) {
                        throw IOException("NDJSON line exceeded 1 MiB")
                    }
                    lineBuf.write(chunk, offset, end - offset)
                    offset = end
                    if (nl >= 0) {
                        val line = String(lineBuf.toByteArray(), Charsets.UTF_8).trim()
                        lineBuf.reset()
                        if (line.isNotEmpty()) {
                            handleNdjsonEvent(MuseValidation.parseJsonObjectSafe(line))
                        }
                    }
                }
            }
            if (!ready.isCompleted) {
                throw IOException("Voice stream ended before readiness")
            }
            drainPlayback()
            stopRequested.complete(END_REMOTE)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            val safeError = IOException(END_STREAM_ERROR)
            fatalStreamError = safeError
            if (!ready.isCompleted) ready.completeExceptionally(safeError)
            stopRequested.complete(END_STREAM_ERROR)
        }
    }

    private fun ByteArray.indexOf(target: Byte, fromIndex: Int): Int {
        for (i in fromIndex until size) {
            if (this[i] == target) return i
        }
        return -1
    }

    private suspend fun handleNdjsonEvent(event: JSONObject) {
        val kind = event.optString("type", "")
        val postEvents = mutableListOf<VoiceCallEvent>()
        when (kind) {
            "error" -> {
                val code = event.optJSONObject("error")?.optString("code", "")
                if (!ready.isCompleted || code == "session_dead") {
                    throw IOException("Voice session failed")
                }
                return
            }
            "hatch.voice.session" -> {
                if (ready.isCompleted || event.optString("call_id", "") != callId) {
                    throw IOException("Mismatched voice call identity")
                }
                val sid = event.optString("session_id", "").trim()
                if (sid.isEmpty()) throw IOException("Missing voice session_id")
                ready.complete(Unit)
                onEvent(VoiceCallEvent.Ready)
            }
            "hatch.voice.switch_input_hold" -> {
                val h = event.optBoolean("held", false)
                if (heldByServer != h) micEpoch += 1
                heldByServer = h
            }
            "input_audio_buffer.speech_started" -> {
                silenceTimer.speech()
                postEvents.add(VoiceCallEvent.SpeechStarted)
            }
            "conversation.item.input_audio_transcription.completed" -> {
                val transcript = MuseValidation.sanitizeSubtitle(event.optString("transcript", ""), 300)
                if (transcript.isNotEmpty()) {
                    postEvents.add(VoiceCallEvent.UserTranscript(transcript))
                }
            }
            "conversation.item.added" -> {
                val item = event.optJSONObject("item")
                val ctrlId = item?.optString("call_id", "") ?: ""
                if (item != null &&
                    item.optString("type", "") == "session_control" &&
                    ctrlId.length in 1..128 &&
                    item.optString("name", "").trim().lowercase() == "stop"
                ) {
                    drainPlayback()
                    stopRequested.complete(END_REMOTE_STOP)
                    return
                }
            }
            "hatch.voice.turn_started" -> {
                val subId = ReplyGate.identifier(event.opt("submission_message_id"))
                val itemId = ReplyGate.identifier(event.opt("item_id"))
                if (subId != null && itemId != null) {
                    silenceTimer.speech()
                    synchronized(lock) {
                        if (subId !in activeTurns && subId !in settledTurns) {
                            activeTurns[subId] = itemId
                        }
                        updateWorkingLocked(workingNow = true)
                    }
                }
            }
            "hatch.voice.turn_settled" -> {
                val msgId = ReplyGate.identifier(event.opt("response_message_id"))
                val pending = event.optInt("async_handoffs_pending", 0)
                synchronized(lock) {
                    if (msgId != null) {
                        val itemId = activeTurns[msgId]
                        if (itemId != null) {
                            val toSettle = mutableListOf<String>()
                            for ((k, it) in activeTurns) {
                                if (it == itemId) toSettle.add(k)
                                if (k == msgId) break
                            }
                            for (k in toSettle) {
                                settledTurns[k] = activeTurns.remove(k)!!
                            }
                        }
                    } else if (pending == 0) {
                        activeTurns.clear()
                    }
                    updateWorkingLocked(workingNow = pending == 0 && activeTurns.isNotEmpty())
                }
            }
            "response.created" -> {
                val respId = ReplyGate.identifier(event.optJSONObject("response")?.opt("id"))
                latestResponseId = respId
                postEvents.add(VoiceCallEvent.ResponseCreated(respId))
            }
            "response.done", "response.completed" -> {
                val respId = ReplyGate.identifier(event.optJSONObject("response")?.opt("id")) ?: latestResponseId
                synchronized(lock) {
                    if (activeTurns.isEmpty()) updateWorkingLocked(false)
                }
                postEvents.add(VoiceCallEvent.ResponseDone(respId))
            }
            "response.output_audio_transcript.delta", "response.output_text.delta", "response.text.delta" -> {
                val respId = ReplyGate.identifier(event.opt("response_id")) ?: latestResponseId
                val delta = event.optString("delta", "")
                if (delta.isNotEmpty()) {
                    handleWords(VoiceCallEvent.TranscriptDelta(respId, delta))
                }
            }
            "response.output_audio_transcript.done", "response.output_text.done", "response.text.done" -> {
                val respId = ReplyGate.identifier(event.opt("response_id")) ?: latestResponseId
                if (event.has("transcript")) {
                    handleWords(VoiceCallEvent.TranscriptDone(respId, event.optString("transcript", "")))
                } else if (event.has("text")) {
                    handleWords(VoiceCallEvent.TranscriptDone(respId, event.optString("text", "")))
                }
            }
        }

        for (ev in postEvents) onEvent(ev)

        var suppressed = false
        val toEmit = mutableListOf<VoiceCallEvent>()
        synchronized(lock) {
            val wasHolding = replyGate.holding
            val prevItem = replyGate.item
            replyGate.onEvent(event)
            applyReplyFlushLocked()
            if (wasHolding && !replyGate.holding) {
                if (replyGate.confirmed && waitingItems.isNotEmpty()) {
                    for (h in waitingItems) {
                        when (h) {
                            is HeldItem.Audio -> {
                                if (queuePcmLocked(h.pcm, h.responseId)) {
                                    toEmit.add(VoiceCallEvent.ResponseAudioAccepted(h.responseId))
                                }
                            }
                            is HeldItem.Event -> toEmit.add(h.ev)
                        }
                    }
                }
                waitingItems.clear()
                waitingBytes = 0
            }
            if (kind == "hatch.voice.input_suppressed" && prevItem != null && replyGate.item == null) {
                suppressed = true
            }
        }
        for (ev in toEmit) onEvent(ev)
        if (suppressed) onEvent(VoiceCallEvent.InputSuppressed)

        val pcm = extractAudioFromEvent(event)
        if (pcm != null && pcm.isNotEmpty()) {
            val respId = ReplyGate.providerId(event) ?: ReplyGate.identifier(event.opt("response_id")) ?: latestResponseId
            val allZero = pcm.all { it == 0.toByte() }
            var acceptedAudioEvent: VoiceCallEvent.ResponseAudioAccepted? = null
            var skipZero = false
            synchronized(lock) {
                if (allZero && playbackBytes == 0 && waitingBytes == 0) {
                    if (ready.isCompleted) {
                        replyGate.audioVerdict(event)
                        applyReplyFlushLocked()
                    }
                    skipZero = true
                } else {
                    val verdict = replyGate.audioVerdict(event)
                    applyReplyFlushLocked()
                    when (verdict) {
                        ReplyGate.VERDICT_DROP -> Unit
                        ReplyGate.VERDICT_HOLD -> {
                            if (waitingBytes + pcm.size <= MAX_PLAYBACK_BYTES) {
                                waitingItems.add(HeldItem.Audio(pcm, respId))
                                waitingBytes += pcm.size
                            }
                        }
                        else -> {
                            if (queuePcmLocked(pcm, respId)) {
                                acceptedAudioEvent = VoiceCallEvent.ResponseAudioAccepted(respId)
                            }
                        }
                    }
                }
            }
            if (skipZero) return
            acceptedAudioEvent?.let(onEvent)
        }
    }

    private fun updateWorkingLocked(workingNow: Boolean) {
        if (working != workingNow) {
            working = workingNow
            onEvent(VoiceCallEvent.WorkingChanged(workingNow))
        }
    }

    private fun handleWords(ev: VoiceCallEvent) {
        var emitNow = false
        synchronized(lock) {
            when (replyGate.wordsVerdict()) {
                ReplyGate.VERDICT_HOLD -> waitingItems.add(HeldItem.Event(ev))
                ReplyGate.VERDICT_PLAY -> emitNow = true
                else -> Unit
            }
        }
        if (emitNow) onEvent(ev)
    }

    private fun queuePcmLocked(pcm: ByteArray, responseId: String?): Boolean {
        if (playbackBytes + pcm.size > MAX_PLAYBACK_BYTES) return false
        var acceptedAudible = false
        var offset = 0
        while (offset < pcm.size) {
            val end = minOf(offset + FRAME_BYTES, pcm.size)
            val part = pcm.copyOfRange(offset, end)
            val audible = pcmRms(part) >= 300
            playbackQueue.addLast(QueuedFrame(part, audible, responseId))
            if (audible) {
                audibleFrames += 1
                acceptedAudible = true
                if (halfDuplex) micEpoch += 1
            }
            offset = end
        }
        playbackBytes += pcm.size
        return acceptedAudible
    }

    private fun applyReplyFlushLocked() {
        val (flushPlay, flushWait) = replyGate.takeFlush()
        if (flushPlay) {
            flushAllPlaybackLocked()
        } else if (flushWait) {
            waitingItems.clear()
            waitingBytes = 0
        }
    }

    private fun flushAllPlayback() {
        val flushed: Boolean
        synchronized(lock) {
            flushed = playbackQueue.isNotEmpty() || sinkRef.queuedBytes > 0
            flushAllPlaybackLocked()
        }
        if (flushed) onEvent(VoiceCallEvent.PlaybackFlushed)
    }

    private fun flushAllPlaybackLocked() {
        flushEpoch += 1
        waitingItems.clear()
        waitingBytes = 0
        playbackQueue.clear()
        playbackBytes = 0
        audibleFrames = 0
        lastPlayedResponseId = null
        playingUntilMs = 0L
        try {
            sinkRef.flushPcm()
        } catch (_: Exception) {
        }
    }

    private suspend fun drainPlayback() {
        remoteEnded = true
        val deadline = clockMs() + 5200L
        while (clockMs() < deadline) {
            val hasWork = synchronized(lock) { playbackQueue.isNotEmpty() } ||
                sinkRef.queuedBytes > 0 ||
                clockMs() < playingUntilMs
            if (!hasWork) break
            delay(FRAME_MS)
        }
    }

    private fun isSpeakingOrResponseOpen(): Boolean {
        val hasOpenOrQueued = synchronized(lock) {
            audibleFrames > 0 || replyGate.openResponse != null
        }
        return hasOpenOrQueued || sinkRef.queuedBytes > 0 || clockMs() < playingUntilMs
    }

    private suspend fun inputLoop(source: VoicePcmSource) {
        ready.await()
        val activity = SpeechActivity(FRAME_MS)
        var nextSendMs = clockMs()
        var eof = false

        while (!remoteEnded) {
            val rawFrame = if (!eof) {
                val f = source.nextFrame()
                if (f == null) {
                    if (stopInputOnEof) break
                    eof = true
                    ByteArray(FRAME_BYTES)
                } else {
                    f
                }
            } else {
                ByteArray(FRAME_BYTES)
            }

            if (!eof && isMicGated()) {
                activity.reset()
                if (sourceRef?.isCaptureOpen() != false) {
                    onEvent(VoiceCallEvent.AudioLevel(0, speaking = true))
                }
                continue
            }
            while (isMicGated() && !remoteEnded) {
                activity.reset()
                delay(FRAME_MS)
            }
            if (remoteEnded) break

            val epochSnap = micEpoch
            val rms = pcmRms(rawFrame)
            onEvent(VoiceCallEvent.AudioLevel(rms, speaking = isSpeakingOrResponseOpen()))

            if (activity.update(rms)) {
                silenceTimer.speech()
                onEvent(VoiceCallEvent.LocalSpeechDetected)
            }

            val backlog = source.backlogBytes()
            if (eof || backlog != null) {
                val sleepMs = nextSendMs - clockMs()
                if (sleepMs > 0) delay(sleepMs)
            }
            if (epochSnap != micEpoch || isMicGated()) continue

            try {
                val event = JSONObject()
                    .put("type", "input_audio_buffer.append")
                    .put("audio", Base64.getEncoder().encodeToString(rawFrame))
                    .put("send_timestamp_ms", System.currentTimeMillis())
                sendEvent(event, isMicInput = true)
            } catch (_: InputGatedException) {
                continue
            }

            val durMs = (rawFrame.size * 1000L) / (SAMPLE_RATE * 2)
            nextSendMs = if (backlog != null) {
                val step = if (backlog > FRAME_BYTES) (durMs / CATCH_UP_RATE).toLong() else durMs
                maxOf(nextSendMs + step, clockMs() - durMs)
            } else {
                clockMs() + durMs
            }
        }
    }

    private suspend fun playLoop() {
        var reportedSpeaking = false
        var finishedResponseId: String? = null
        var loopFlushEpoch = flushEpoch
        while (!remoteEnded || synchronized(lock) { playbackQueue.isNotEmpty() }) {
            var finishResponseNow = false
            var drainedToEmit: Pair<Boolean, String?>? = null
            var dequeued: Pair<QueuedFrame, Long>? = null
            synchronized(lock) {
                if (flushEpoch != loopFlushEpoch) {
                    loopFlushEpoch = flushEpoch
                    reportedSpeaking = false
                    finishedResponseId = null
                }
                val head = playbackQueue.peekFirst()
                if (head == null) {
                    val lastId = lastPlayedResponseId
                    if (replyGate.openResponse == null && lastId != null && finishedResponseId != lastId) {
                        finishedResponseId = lastId
                        finishResponseNow = true
                    } else {
                        val stillSpeaking = audibleFrames > 0 || replyGate.openResponse != null ||
                            sinkRef.queuedBytes > 0 || clockMs() < playingUntilMs
                        if (reportedSpeaking && !stillSpeaking) {
                            reportedSpeaking = false
                            val id = lastPlayedResponseId
                            lastPlayedResponseId = null
                            finishedResponseId = null
                            replyGate.markDrained(id)
                            drainedToEmit = true to id
                        }
                    }
                } else if (sinkRef.queuedBytes + head.pcm.size <= sinkRef.queueCapacityBytes) {
                    val removed = playbackQueue.pollFirst()!!
                    playbackBytes -= removed.pcm.size
                    if (removed.audible) audibleFrames -= 1
                    if (removed.responseId != null) lastPlayedResponseId = removed.responseId
                    dequeued = removed to flushEpoch
                }
            }
            if (finishResponseNow) {
                try {
                    sinkRef.finishResponse()
                } catch (_: Exception) {
                }
                delay(10L)
                continue
            }
            if (drainedToEmit != null) {
                try {
                    sinkRef.releaseIdle()
                } catch (_: Exception) {
                }
                onEvent(VoiceCallEvent.AudioLevel(0, speaking = false))
                onEvent(VoiceCallEvent.PlaybackDrained(drainedToEmit!!.second))
                delay(10L)
                continue
            }
            val item = dequeued
            if (item == null) {
                delay(10L)
                continue
            }
            val (frame, epoch) = item
            if (flushEpoch != epoch) {
                reportedSpeaking = false
                continue
            }
            val pendingBytes = sinkRef.writePcm(frame.pcm, frame.responseId)
            if (flushEpoch != epoch) {
                reportedSpeaking = false
                try {
                    sinkRef.flushPcm()
                } catch (_: Exception) {
                }
                continue
            }
            val now = clockMs()
            val heldMs = (pendingBytes * 1000L) / (SAMPLE_RATE * 2)
            if (frame.audible) {
                val accepted = synchronized(lock) {
                    if (flushEpoch == epoch) {
                        playingUntilMs = maxOf(playingUntilMs, now + heldMs + SETTLE_MS)
                        reportedSpeaking = true
                        true
                    } else {
                        false
                    }
                }
                if (accepted) {
                    onEvent(VoiceCallEvent.AudioLevel(0, speaking = true))
                }
            }
        }
    }

    private suspend fun watchdogLoop(startedMonoMs: Long) {
        val readyDeadlineMs = startedMonoMs + 35_000L
        val overallMs = (overallTimeoutSec * 1000).toLong()
        while (!remoteEnded) {
            val now = clockMs()
            if (now - startedMonoMs >= overallMs) {
                stopRequested.complete(END_OVERALL_TIMEOUT)
                return
            }
            if (!ready.isCompleted && now >= readyDeadlineMs) {
                stopRequested.complete(END_READY_TIMEOUT)
                return
            }
            if (!disableInternalSilenceTimeout) {
                val thinking = synchronized(lock) { working || activeTurns.isNotEmpty() }
                if (ready.isCompleted && silenceTimer.expired(thinking || heldByServer || isSpeakingOrResponseOpen(), now)) {
                    stopRequested.complete(END_IDLE_TIMEOUT)
                    return
                }
            }
            delay(100L)
        }
    }

    private suspend fun cleanupRemoteCall() {
        var bodyBytes: ByteArray? = null
        var acknowledged = false
        try {
            withTimeout(6_000L) {
                if (admissionSent) {
                    val endedAt = maxOf(Instant.now(), startedAt.plusMillis(1))
                    bodyBytes = JSONObject()
                        .put("call_id", callId)
                        .put("call_started_at", ISO_MS_FMT.format(startedAt))
                        .put("call_ended_at", ISO_MS_FMT.format(endedAt))
                        .toString()
                        .toByteArray(Charsets.UTF_8)
                    try {
                        if (session.isReadyAndOpen) {
                            val (status, resp) = session.request(
                                "POST",
                                "/voice/end-call",
                                body = bodyBytes!!,
                                headers = listOf(NoiseHeader("Content-Type", "application/json")),
                                timeoutMs = 4_500L,
                            )
                            if (status in 200..299) {
                                val json = runCatching {
                                    MuseValidation.parseJsonObjectSafe(String(resp, Charsets.UTF_8))
                                }.getOrNull()
                                val res = json?.optJSONObject("result")
                                if (json?.optBoolean("ok", false) == true && res?.optBoolean("ok", false) == true) {
                                    acknowledged = true
                                }
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
                try {
                    stream?.close()
                } catch (_: Exception) {
                }
            }
        } catch (_: Exception) {
        }
        if (admissionSent && !acknowledged && bodyBytes != null) {
            onRemoteCleanupFailed?.invoke(callId, bodyBytes!!)
        }
    }

    override fun toString(): String = "RealtimeVoiceCall(redacted)"
}
