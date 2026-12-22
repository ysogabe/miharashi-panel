package io.github.ysogabe.miharashi.panel.muse

import io.github.ysogabe.miharashi.panel.AudioSource
import io.github.ysogabe.miharashi.panel.MicAudioSource
import io.github.ysogabe.miharashi.panel.PcmTrack
import io.github.ysogabe.miharashi.panel.PcmTrackFactory
import io.github.ysogabe.miharashi.panel.Recorder
import io.github.ysogabe.miharashi.panel.RecorderFactory
import io.github.ysogabe.miharashi.panel.VoiceErrorCode
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class MuseAudioComponentsTest {

    private fun pcmTone(samples: Int, amplitude: Short = 500): ByteArray {
        val bb = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until samples) {
            bb.putShort(if (i % 2 == 0) amplitude else (-amplitude).toShort())
        }
        return bb.array()
    }

    private class FakeAudioSource(
        private val onStartBlock: (() -> Unit)? = null,
        private val ignoreIsCurrent: Boolean = false,
    ) : AudioSource {
        var startCalls = 0
        var stopCalls = 0
        @Volatile override var recording = false
        private var pcmCb: ((ByteArray) -> Unit)? = null
        private var errCb: ((VoiceErrorCode) -> Unit)? = null

        override fun start(onPcm: (ByteArray) -> Unit, onError: (VoiceErrorCode) -> Unit) =
            start(onPcm, onError) { true }

        override fun start(onPcm: (ByteArray) -> Unit, onError: (VoiceErrorCode) -> Unit, isCurrent: () -> Boolean) {
            startCalls++
            pcmCb = onPcm
            errCb = onError
            onStartBlock?.invoke()
            if (!ignoreIsCurrent && !isCurrent()) {
                recording = false
                return
            }
            recording = true
        }

        override fun stop() {
            stopCalls++
            recording = false
        }

        fun emitPcm(bytes: ByteArray) {
            pcmCb?.invoke(bytes)
        }
    }

    @Test
    fun micAudioSourceUsesCustomChunkBytesFor24kHzWhileKeepingDefault16kHz() {
        val readLengths = mutableListOf<Int>()
        val done = CountDownLatch(1)
        val recorder = object : Recorder {
            override val initialized = true
            override var isRecording = false
            override fun startRecording() { isRecording = true }
            override fun read(buffer: ByteArray, length: Int): Int {
                readLengths += length
                isRecording = false
                done.countDown()
                return -1
            }
            override fun stop() { isRecording = false }
            override fun release() {}
        }
        val received = mutableListOf<ByteArray>()
        val src = MicAudioSource(
            hasPermission = { true },
            recorderFactory = RecorderFactory { recorder },
            chunkBytes = RealtimeVoiceCall.FRAME_BYTES,
        )
        src.start(onPcm = { received += it.copyOf() }, onError = {})
        assertTrue(done.await(2, TimeUnit.SECONDS))
        assertEquals(listOf(1920), readLengths)
        assertEquals(3200, MicAudioSource.CHUNK_BYTES)
    }

    @Test
    fun gatedPcmSourceNeverStartsBeforeGateDropsInitialAndEnforces2sCap() = runBlocking {
        val fake = FakeAudioSource()
        val gated = GatedPcmSource(fake, sampleRateHz = 24_000)

        assertNull("backlogBytes は常に null", gated.backlogBytes())
        assertEquals("関所前は start() 0 回", 0, fake.startCalls)
        assertFalse(gated.isRecording)
        assertTrue(gated.toString().contains("redacted"))

        assertTrue(gated.openGate(dropInitialMs = 200L) {})
        assertEquals(1, fake.startCalls)
        assertTrue(gated.isRecording)

        // 200ms @ 24kHz mono PCM16 = 9,600 bytes dropped
        fake.emitPcm(pcmTone(4800, amplitude = 1000))
        assertFalse(gated.heardNonSilentMic)

        // Emit 3 seconds (75 frames of 1920 bytes = 144,000 bytes); queue keeps latest 2s (50 frames = 96,000 bytes)
        for (i in 1..75) {
            fake.emitPcm(pcmTone(960, amplitude = (100 + i).toShort()))
        }
        assertTrue(gated.heardNonSilentMic)

        val firstKept = gated.nextFrame()
        assertNotNull(firstKept)
        assertEquals(1920, firstKept!!.size)
        val firstSample = ByteBuffer.wrap(firstKept).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        assertEquals("古いフレームが捨てられ 26 番目が先頭", 126, firstSample)

        gated.closeNow()
        assertFalse(gated.isRecording)
        assertTrue(fake.stopCalls >= 1)
        assertNull("closeNow 後は EOF", gated.nextFrame())
    }

    @Test
    fun gatedPcmSourceHandlesMidStartCancelAndAwaitsRelease() = runBlocking {
        val insideStart = CountDownLatch(1)
        val allowStartExit = CountDownLatch(1)
        val fake = FakeAudioSource(
            onStartBlock = {
                insideStart.countDown()
                allowStartExit.await(5, TimeUnit.SECONDS)
            },
            ignoreIsCurrent = true,
        )
        val gated = GatedPcmSource(fake)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val openFuture = pool.submit<Boolean> { gated.openGate(200L) {} }
            assertTrue(insideStart.await(2, TimeUnit.SECONDS))

            val awaitJob = async { gated.awaitMicReleased() }
            gated.closeNow()
            assertFalse("start() 完了前は awaitMicReleased が待っている", awaitJob.isCompleted)

            allowStartExit.countDown()
            assertFalse("取消された openGate は false", openFuture.get(2, TimeUnit.SECONDS))
            awaitJob.await()
            assertFalse(fake.recording)
            assertTrue("finally で stop() が呼ばれた", fake.stopCalls >= 2)
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun pcmStreamPlayerEnforces5sCapAndFlushStopsImmediately() {
        val created = AtomicInteger(0)
        val stoppedNow = AtomicInteger(0)
        val released = AtomicInteger(0)
        val now = AtomicLong(1_000L)
        val writeLatch = CountDownLatch(1)
        val factory = PcmTrackFactory { sampleRate, bufferBytes ->
            assertEquals(24_000, sampleRate)
            assertEquals(PcmStreamPlayer.DEFAULT_BUFFER_BYTES, bufferBytes)
            created.incrementAndGet()
            object : PcmTrack {
                override fun play() {}
                override fun write(data: ByteArray, offset: Int, length: Int): Int {
                    writeLatch.countDown()
                    return length
                }
                override val playedFrames = 0
                override fun stopAfterDrain() {}
                override fun stopNow() { stoppedNow.incrementAndGet() }
                override fun release() { released.incrementAndGet() }
            }
        }
        val player = PcmStreamPlayer(
            audioManager = null,
            trackFactory = factory,
            nowMs = { now.get() },
            attributes = null,
        )
        assertTrue(player.toString().contains("redacted"))
        assertEquals(240_000, player.queueCapacityBytes)

        // Write 6s of PCM; capacity stays <= 240,000 bytes
        val oneSec = pcmTone(24_000)
        var queued = 0
        repeat(6) {
            queued = player.writePcm(oneSec, "r1")
        }
        assertTrue("5 秒上限を超えない: $queued", queued <= 240_000)
        assertTrue(writeLatch.await(2, TimeUnit.SECONDS))

        player.flushPcm()
        assertEquals("flush 後は即 0 バイト", 0, player.queuedBytes)
        assertTrue("stopNow が呼ばれた", stoppedNow.get() >= 1)
        assertTrue("release が呼ばれた", released.get() >= 1)

        player.close()
        assertEquals(0, player.writePcm(oneSec, "r2"))
    }

    @Test
    fun gatedPcmSourceIsCaptureOpenAndAwaitReleasedWaitsForInFlightMicStop() = runBlocking {
        val stopEntered = CountDownLatch(1)
        val allowStopFinish = CountDownLatch(1)
        val releasedFlag = AtomicBoolean(false)
        val recorder = object : Recorder {
            override val initialized = true
            @Volatile override var isRecording = false
            override fun startRecording() { isRecording = true }
            override fun read(buffer: ByteArray, length: Int): Int {
                Thread.sleep(5)
                return 0
            }
            override fun stop() {
                isRecording = false
                stopEntered.countDown()
                allowStopFinish.await(5, TimeUnit.SECONDS)
            }
            override fun release() {
                releasedFlag.set(true)
            }
        }
        val mic = MicAudioSource(
            hasPermission = { true },
            recorderFactory = RecorderFactory { recorder },
            chunkBytes = RealtimeVoiceCall.FRAME_BYTES,
        )
        val gated = GatedPcmSource(mic)
        assertFalse("openGate 前は isCaptureOpen=false", gated.isCaptureOpen())
        assertTrue(gated.openGate(0L) {})
        assertTrue("openGate 後は isCaptureOpen=true", gated.isCaptureOpen())

        val pool = Executors.newSingleThreadExecutor()
        try {
            pool.execute { mic.stop() }
            assertTrue(stopEntered.await(2, TimeUnit.SECONDS))
            val waitJob = async { gated.awaitMicReleased() }
            Thread.sleep(50)
            assertFalse("release 完了前は awaitMicReleased が待つ", waitJob.isCompleted)
            assertFalse(releasedFlag.get())
            allowStopFinish.countDown()
            waitJob.await()
            assertTrue("release 完了後に戻る", releasedFlag.get())
            gated.closeNow()
            assertFalse("closeNow 後は isCaptureOpen=false", gated.isCaptureOpen())
        } finally {
            pool.shutdownNow()
        }
    }

    @Test
    fun pcmStreamPlayerQueuedBytesIncludesInFlightSlowWriteAndFlushClearsIt() {
        val writeEntered = CountDownLatch(1)
        val allowWriteFinish = CountDownLatch(1)
        val now = AtomicLong(1_000L)
        val factory = PcmTrackFactory { _, _ ->
            object : PcmTrack {
                override fun play() {}
                override fun write(data: ByteArray, offset: Int, length: Int): Int {
                    writeEntered.countDown()
                    allowWriteFinish.await(5, TimeUnit.SECONDS)
                    return length
                }
                override val playedFrames = 0
                override fun stopAfterDrain() {}
                override fun stopNow() {}
                override fun release() {}
            }
        }
        val player = PcmStreamPlayer(
            audioManager = null,
            trackFactory = factory,
            nowMs = { now.get() },
            attributes = null,
        )
        val chunk = pcmTone(960) // 40ms
        player.writePcm(chunk, "r1")
        assertTrue(writeEntered.await(2, TimeUnit.SECONDS))
        // Even if wall clock jumps way ahead while track.write is blocked, in-flight bytes keep queuedBytes > 0
        now.addAndGet(5_000L)
        assertTrue("write 中は queuedBytes > 0", player.queuedBytes > 0)
        player.flushPcm()
        assertEquals(0, player.queuedBytes)
        allowWriteFinish.countDown()
        player.close()
    }

    @Test
    fun pcmStreamPlayerFinishResponsePadsShortReplyAndSkipsLongReply() {
        val writtenBytes = java.util.Collections.synchronizedList(mutableListOf<Byte>())
        val shortDone = CountDownLatch(1)
        val longDone = CountDownLatch(1)
        val targetBuffer = 12 * 1024
        val now = AtomicLong(1_000L)
        val shortPcm = pcmTone(2_000, amplitude = 700)
        val longPcm = pcmTone(8_000, amplitude = 700)
        val track = object : PcmTrack {
            override val bufferBytes: Int = targetBuffer
            override fun play() {}
            override fun write(data: ByteArray, offset: Int, length: Int): Int {
                for (i in offset until offset + length) writtenBytes.add(data[i])
                if (writtenBytes.size >= targetBuffer) shortDone.countDown()
                if (writtenBytes.size >= longPcm.size) longDone.countDown()
                return length
            }
            override val playedFrames = 0
            override fun stopAfterDrain() {}
            override fun stopNow() {}
            override fun release() {}
        }
        val player = PcmStreamPlayer(
            audioManager = null,
            trackFactory = PcmTrackFactory { _, _ -> track },
            nowMs = { now.get() },
            attributes = null,
        )

        // Short reply (4,000 B < 12,288 B): finishResponse pads the remaining 8,288 B with zero silence
        player.writePcm(shortPcm, "r-short")
        player.finishResponse()
        assertTrue(shortDone.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(targetBuffer, writtenBytes.size)
        val padSlice = synchronized(writtenBytes) { writtenBytes.subList(shortPcm.size, targetBuffer).toList() }
        assertTrue("不足分がゼロ無音で埋められる", padSlice.all { it == 0.toByte() })

        // Long reply (16,000 B >= 12,288 B): finishResponse adds no extra silence padding
        player.flushPcm()
        writtenBytes.clear()
        player.writePcm(longPcm, "r-long")
        player.finishResponse()
        assertTrue(longDone.await(2, TimeUnit.SECONDS))
        Thread.sleep(50)
        assertEquals(longPcm.size, writtenBytes.size)
        player.close()
    }

    @Test
    fun pcmStreamPlayerReleaseIdleReleasesWhenIdleAndSkipsWhileQueued() {
        val stoppedNow = AtomicInteger(0)
        val released = AtomicInteger(0)
        val writeEntered = CountDownLatch(1)
        val allowWriteFinish = CountDownLatch(1)
        val factory = PcmTrackFactory { _, _ ->
            object : PcmTrack {
                override fun play() {}
                override fun write(data: ByteArray, offset: Int, length: Int): Int {
                    writeEntered.countDown()
                    allowWriteFinish.await(5, TimeUnit.SECONDS)
                    return length
                }
                override val playedFrames = 0
                override fun stopAfterDrain() {}
                override fun stopNow() { stoppedNow.incrementAndGet() }
                override fun release() { released.incrementAndGet() }
            }
        }
        val player = PcmStreamPlayer(
            audioManager = null,
            trackFactory = factory,
            attributes = null,
        )
        player.writePcm(pcmTone(960), "r1")
        assertTrue(writeEntered.await(2, TimeUnit.SECONDS))

        // While chunk write is in flight, releaseIdle must NOT release
        player.releaseIdle()
        assertEquals(0, stoppedNow.get())
        assertEquals(0, released.get())

        allowWriteFinish.countDown()
        val deadline = System.currentTimeMillis() + 2_000L
        while (System.currentTimeMillis() < deadline && stoppedNow.get() == 0) {
            player.releaseIdle()
            if (stoppedNow.get() == 0) Thread.sleep(10)
        }
        assertEquals(1, stoppedNow.get())
        assertEquals(1, released.get())
        player.close()
    }
}
