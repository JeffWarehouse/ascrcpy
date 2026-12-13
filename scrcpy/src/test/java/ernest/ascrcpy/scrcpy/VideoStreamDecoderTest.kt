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

    private class FakeCodecHandle : VideoCodecHandle {
        val reboundSurfaces = mutableListOf<VideoSurfaceTarget>()
        val queuedFlags = mutableListOf<Int>()
        val drainedRenders = mutableListOf<Boolean>()
        var released = false

        override fun setOutputSurface(surface: VideoSurfaceTarget) {
            reboundSurfaces.add(surface)
        }

        override fun queueInput(packet: ByteArray, presentationTimeUs: Long, flags: Int, timeoutUs: Long) {
            queuedFlags.add(flags)
        }

        override fun drainOutput(render: Boolean) {
            drainedRenders.add(render)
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
