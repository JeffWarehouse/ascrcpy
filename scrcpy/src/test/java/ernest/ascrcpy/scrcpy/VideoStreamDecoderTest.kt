package ernest.ascrcpy.scrcpy

import ernest.ascrcpy.adb.AdbChannel
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class VideoStreamDecoderTest {
    @Test fun udpInputRetryCountsBothDrainsInFps(): Unit = runBlocking {
        val output = FakeCodecHandle()
        val meter = VideoMeter(true, 0)
        var attempts = 0
        val codec = object : VideoCodecHandle by output {
            override fun queueInput(packet: ByteArray, presentationTimeUs: Long, flags: Int, timeoutUs: Long) {
                if (flags == 0 && attempts++ == 0) throw InputUnavailable()
                output.queueInput(packet, presentationTimeUs, flags, timeoutUs)
            }
        }
        var sent = false
        val source = object : VideoSource {
            override suspend fun next(): VideoEvent {
                if (sent) error("end")
                sent = true
                return VideoEvent.Frame(AccessUnit(0, VideoSize(640, 360), 1, byteArrayOf(1), byteArrayOf(2)))
            }
            override fun lostReference() = error("unexpected reset")
        }
        val decoder = VideoStreamDecoder(source, FakeSurface(), {}) { _, _ -> codec }
        decoder.meter = meter
        assertEquals("end", runCatching { decoder.run() }.exceptionOrNull()?.message)
        assertEquals(2, attempts)
        assertEquals(listOf(2, 0), output.queuedFlags)
        meter.sample(1000)
        assertEquals(2, meter.stats.value.fps)
    }

    @Test fun udpReportsStreamingOnlyAfterConfigAndKeyAreQueued(): Unit = runBlocking {
        val size = VideoSize(2048, 930)
        val codec = FakeCodecHandle()
        var state: ScrcpyState = ScrcpyState.ConnectingStreams
        var calls = 0
        val source = object : VideoSource {
            override suspend fun next(): VideoEvent {
                if (calls++ == 0) {
                    assertEquals(ScrcpyState.ConnectingStreams, state)
                    return VideoEvent.Frame(AccessUnit(1, size, 50, byteArrayOf(1), byteArrayOf(2)))
                }
                error("end")
            }
        }
        val decoder = VideoStreamDecoder(source, FakeSurface(), {
            assertEquals(listOf(2, 0), codec.queuedFlags)
            assertEquals(listOf(true), codec.drainedRenders)
            state = ScrcpyState.Streaming(it)
        }) { _, _ -> codec }
        assertEquals("end", runCatching { decoder.run() }.exceptionOrNull()?.message)
        assertEquals(ScrcpyState.Streaming(size), state)
    }

    @Test fun udpUpdatesVideoSizeBeforeDrainingRotatedIdrAndRejectsMismatchedPFrame(): Unit = runBlocking {
        val landscape = VideoSize(2048, 930)
        val portrait = VideoSize(930, 2048)
        val codecs = mutableListOf<FakeCodecHandle>()
        val observedSizes = mutableListOf<Pair<VideoSize, Int>>()
        var lostRefCount = 0
        var step = 0
        val source = object : VideoSource {
            override suspend fun next(): VideoEvent = when (step++) {
                0 -> VideoEvent.Frame(AccessUnit(0, landscape, 10, byteArrayOf(1), byteArrayOf(2)))
                1 -> VideoEvent.Frame(AccessUnit(1, portrait, 20, null, byteArrayOf(3))) // mismatched P-frame
                2 -> VideoEvent.Frame(AccessUnit(2, portrait, 30, byteArrayOf(4), byteArrayOf(5))) // rotated IDR
                else -> error("end")
            }

            override fun lostReference() {
                lostRefCount++
            }
        }
        val decoder = VideoStreamDecoder(source, FakeSurface(), { newSize ->
            val currentCodecDrains = codecs.last().drainedRenders.size
            observedSizes.add(newSize to currentCodecDrains)
        }) { _, _ -> FakeCodecHandle().also { codecs.add(it) } }

        assertEquals("end", runCatching { decoder.run() }.exceptionOrNull()?.message)
        assertEquals(1, lostRefCount)
        assertEquals(2, codecs.size)
        // First IDR reports after drain (1); rotated IDR reports before drain (0) so UI updates aspect early.
        assertEquals(listOf(landscape to 1, portrait to 0), observedSizes)
    }

    @Test fun detachStopsRenderingAndReattachRebindsWithoutRecreatingCodec(): Unit = runBlocking {
        val surface1 = FakeSurface()
        val surface2 = FakeSurface()
        val firstFrameReceived = CompletableDeferred<Unit>()
        val allowSecondFrame = CompletableDeferred<Unit>()
        val allowThirdFrame = CompletableDeferred<Unit>()
        val frames = listOf(
            videoSizePacket(1080, 1920),
            framePacket(ptsAndFlags = 1L shl 62, payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67)),
            framePacket(ptsAndFlags = 100L, payload = byteArrayOf(0x01, 0x02, 0x03)),
            framePacket(ptsAndFlags = 200L, payload = byteArrayOf(0x04, 0x05, 0x06)),
        )
        val channel = ScriptedChannel(
            initial = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(0x68323634).array(),
            chunks = listOf(
                frames[0] + frames[1],
                frames[2],
                frames[3],
            ),
            gates = listOf(null, allowSecondFrame, allowThirdFrame),
        )
        val createdCodecs = mutableListOf<FakeCodecHandle>()
        val decoder = VideoStreamDecoder(
            channel = channel,
            initialSurface = surface1,
            onVideoSize = { firstFrameReceived.complete(Unit) },
            codecFactory = { _, _ ->
                FakeCodecHandle().also { createdCodecs.add(it) }
            },
        )

        val job = launch { decoder.run() }
        firstFrameReceived.await()
        // Wait until first config frame is drained.
        while (createdCodecs.firstOrNull()?.drainedRenders?.isEmpty() != false) {
            kotlinx.coroutines.delay(5)
        }
        assertEquals(1, createdCodecs.size)
        assertEquals(listOf(true), createdCodecs[0].drainedRenders)

        // Detach surface (e.g. app moved to background): frames continue decoding with render=false.
        decoder.setSurface(null)
        allowSecondFrame.complete(Unit)
        while (createdCodecs[0].drainedRenders.size < 2) {
            kotlinx.coroutines.delay(5)
        }
        assertEquals(listOf(true, false), createdCodecs[0].drainedRenders)
        assertEquals(1, createdCodecs.size)

        // Reattach new surface (app returned to foreground): setOutputSurface is called and rendering resumes.
        decoder.setSurface(surface2)
        assertEquals(listOf<VideoSurfaceTarget>(surface2), createdCodecs[0].reboundSurfaces)
        allowThirdFrame.complete(Unit)
        while (createdCodecs[0].drainedRenders.size < 3) {
            kotlinx.coroutines.delay(5)
        }
        assertEquals(listOf(true, false, true), createdCodecs[0].drainedRenders)
        assertEquals(1, createdCodecs.size)
        assertSame(surface2, createdCodecs[0].reboundSurfaces.single())

        job.cancel()
        job.join()
    }

    @Test fun defersCodecCreationUntilSurfaceAttachesAndReplaysConfig(): Unit = runBlocking {
        val surface = FakeSurface()
        val sizeSeen = CompletableDeferred<VideoSize>()
        val allowFrame = CompletableDeferred<Unit>()
        val channel = ScriptedChannel(
            initial = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(0x68323634).array(),
            chunks = listOf(
                videoSizePacket(720, 1280) +
                    framePacket(ptsAndFlags = 1L shl 62, payload = byteArrayOf(0x67, 0x42)),
                framePacket(ptsAndFlags = 50L, payload = byteArrayOf(0x65)),
            ),
            gates = listOf(null, allowFrame),
        )
        val createdCodecs = mutableListOf<FakeCodecHandle>()
        val decoder = VideoStreamDecoder(
            channel = channel,
            initialSurface = null,
            onVideoSize = { sizeSeen.complete(it) },
            codecFactory = { _, _ -> FakeCodecHandle().also { createdCodecs.add(it) } },
        )

        val job = launch { decoder.run() }
        assertEquals(VideoSize(720, 1280), sizeSeen.await())
        // Give the loop a moment to process the config packet while surface is still null.
        kotlinx.coroutines.delay(20)
        assertEquals(0, createdCodecs.size)

        // Now attach a valid surface: codec is created and buffered config packet is queued immediately.
        decoder.setSurface(surface)
        assertEquals(1, createdCodecs.size)
        assertEquals(1, createdCodecs[0].queuedFlags.size)

        allowFrame.complete(Unit)
        while (createdCodecs[0].drainedRenders.isEmpty()) {
            kotlinx.coroutines.delay(5)
        }
        assertEquals(listOf(true), createdCodecs[0].drainedRenders)

        job.cancel()
        job.join()
    }

    @Test fun rebuildsDecoderAndReplaysConfigWhenSetOutputSurfaceFails(): Unit = runBlocking {
        val surface1 = FakeSurface()
        val surface2 = FakeSurface()
        val firstFrameReceived = CompletableDeferred<Unit>()
        val allowSecondFrame = CompletableDeferred<Unit>()
        val frames = listOf(
            videoSizePacket(1080, 1920),
            framePacket(ptsAndFlags = 1L shl 62, payload = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67)),
            framePacket(ptsAndFlags = 100L, payload = byteArrayOf(0x01, 0x02, 0x03)),
        )
        val channel = ScriptedChannel(
            initial = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(0x68323634).array(),
            chunks = listOf(
                frames[0] + frames[1],
                frames[2],
            ),
            gates = listOf(null, allowSecondFrame),
        )
        val createdCodecs = mutableListOf<FakeCodecHandle>()
        val decoder = VideoStreamDecoder(
            channel = channel,
            initialSurface = surface1,
            onVideoSize = { firstFrameReceived.complete(Unit) },
            codecFactory = { _, _ ->
                FakeCodecHandle(failOnSetOutputSurface = createdCodecs.isEmpty()).also { createdCodecs.add(it) }
            },
        )

        val job = launch { decoder.run() }
        firstFrameReceived.await()
        while (createdCodecs.firstOrNull()?.drainedRenders?.isEmpty() != false) {
            kotlinx.coroutines.delay(5)
        }
        assertEquals(1, createdCodecs.size)

        // Detach and reattach: first codec throws on setOutputSurface, so decoder is rebuilt and config replayed.
        decoder.setSurface(null)
        decoder.setSurface(surface2)
        assertEquals(true, createdCodecs[0].released)
        assertEquals(2, createdCodecs.size)
        assertEquals(listOf(android.media.MediaCodec.BUFFER_FLAG_CODEC_CONFIG), createdCodecs[1].queuedFlags)

        // Next video frame renders to the rebuilt codec on surface2.
        allowSecondFrame.complete(Unit)
        while (createdCodecs[1].drainedRenders.isEmpty()) {
            kotlinx.coroutines.delay(5)
        }
        assertEquals(listOf(true), createdCodecs[1].drainedRenders)

        job.cancel()
        job.join()
    }

    @Test fun rebuildsOnceOnNextPacketAfterCodecFailureWithoutExceptionStorm(): Unit = runBlocking {
        val surface1 = FakeSurface()
        val firstFrameReceived = CompletableDeferred<Unit>()
        val allowSecondFrame = CompletableDeferred<Unit>()
        val allowThirdFrame = CompletableDeferred<Unit>()
        val frames = listOf(
            videoSizePacket(1080, 1920),
            framePacket(ptsAndFlags = 1L shl 62, payload = byteArrayOf(0x67, 0x42)),
            framePacket(ptsAndFlags = 100L, payload = byteArrayOf(0x01)),
            framePacket(ptsAndFlags = 200L, payload = byteArrayOf(0x02)),
        )
        val channel = ScriptedChannel(
            initial = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(0x68323634).array(),
            chunks = listOf(
                frames[0] + frames[1],
                frames[2],
                frames[3],
            ),
            gates = listOf(null, allowSecondFrame, allowThirdFrame),
        )
        val createdCodecs = mutableListOf<FakeCodecHandle>()
        var factoryCalls = 0
        val decoder = VideoStreamDecoder(
            channel = channel,
            initialSurface = surface1,
            onVideoSize = { firstFrameReceived.complete(Unit) },
            codecFactory = { _, _ ->
                factoryCalls++
                if (factoryCalls == 2) error("Transient codec failure")
                FakeCodecHandle(failOnDrain = factoryCalls == 1).also { createdCodecs.add(it) }
            },
        )

        val job = launch { decoder.run() }
        firstFrameReceived.await()
        while (createdCodecs.firstOrNull()?.released != true) {
            kotlinx.coroutines.delay(5)
        }
        // First codec failed on drain and released; needsReconfigure is set.
        assertEquals(1, factoryCalls)

        // Second frame triggers one fallback rebuild attempt, which fails transiently and clears needsReconfigure.
        allowSecondFrame.complete(Unit)
        kotlinx.coroutines.delay(30)
        assertEquals(2, factoryCalls)

        // Third frame does not trigger another rebuild attempt (no exception storm).
        allowThirdFrame.complete(Unit)
        kotlinx.coroutines.delay(30)
        assertEquals(2, factoryCalls)

        job.cancel()
        job.join()
    }

    private fun videoSizePacket(width: Int, height: Int): ByteArray =
        ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
            .putInt(Int.MIN_VALUE)
            .putInt(width)
            .putInt(height)
            .array()

    private fun framePacket(ptsAndFlags: Long, payload: ByteArray): ByteArray =
        ByteArrayOutputStream().apply {
            write(ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN).putLong(ptsAndFlags).putInt(payload.size).array())
            write(payload)
        }.toByteArray()

    private class FakeSurface(override var isValid: Boolean = true) : VideoSurfaceTarget

    private class FakeCodecHandle(
        private val failOnSetOutputSurface: Boolean = false,
        private val failOnDrain: Boolean = false,
    ) : VideoCodecHandle {
        val reboundSurfaces = mutableListOf<VideoSurfaceTarget>()
        val queuedFlags = mutableListOf<Int>()
        val drainedRenders = mutableListOf<Boolean>()
        var released = false

        override fun setOutputSurface(surface: VideoSurfaceTarget) {
            if (failOnSetOutputSurface) error("setOutputSurface unsupported")
            reboundSurfaces.add(surface)
        }

        override fun queueInput(packet: ByteArray, presentationTimeUs: Long, flags: Int, timeoutUs: Long) {
            queuedFlags.add(flags)
        }

        override fun drainOutput(render: Boolean): Int {
            if (failOnDrain) error("drain failed")
            drainedRenders.add(render)
            return 1
        }

        override fun release() {
            released = true
        }
    }

    private class ScriptedChannel(
        initial: ByteArray,
        private val chunks: List<ByteArray>,
        private val gates: List<CompletableDeferred<Unit>?>,
    ) : AdbChannel {
        private var current = initial
        private var offset = 0
        private var chunkIndex = 0

        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            while (this.offset >= current.size) {
                if (chunkIndex >= chunks.size) {
                    CompletableDeferred<Unit>().await()
                }
                gates[chunkIndex]?.await()
                current = chunks[chunkIndex]
                this.offset = 0
                chunkIndex++
            }
            val count = minOf(length, current.size - this.offset)
            System.arraycopy(current, this.offset, buffer, offset, count)
            this.offset += count
            return count
        }

        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) = Unit
        override fun close() = Unit
    }
}
