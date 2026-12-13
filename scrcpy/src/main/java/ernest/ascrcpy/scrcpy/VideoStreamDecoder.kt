package ernest.ascrcpy.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import ernest.ascrcpy.adb.AdbChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

internal interface VideoSurfaceTarget {
    val isValid: Boolean
}

internal class AndroidVideoSurfaceTarget(val surface: Surface) : VideoSurfaceTarget {
    override val isValid: Boolean get() = surface.isValid
}

internal class VideoStreamDecoder(
    private val channel: AdbChannel,
    initialSurface: VideoSurfaceTarget?,
    private val onVideoSize: (VideoSize) -> Unit,
    private val codecFactory: (VideoSize, VideoSurfaceTarget) -> VideoCodecHandle = ::createMediaCodecHandle,
) {
    private val codecLock = Any()
    private var currentSurface: VideoSurfaceTarget? = initialSurface?.takeIf { it.isValid }
    private var decoder: VideoCodecHandle? = null
    private var size: VideoSize? = null
    private var pendingConfigPacket: ByteArray? = null

    fun setSurface(surface: VideoSurfaceTarget?) {
        val validSurface = surface?.takeIf { it.isValid }
        synchronized(codecLock) {
            currentSurface = validSurface
            val codec = decoder
            if (codec != null) {
                if (validSurface != null) {
                    runCatching { codec.setOutputSurface(validSurface) }
                        .onFailure { releaseDecoderLocked() }
                }
            } else {
                val configuredSize = size
                if (configuredSize != null && validSurface != null) {
                    configureLocked(configuredSize, validSurface)
                    pendingConfigPacket?.let { queueLocked(it, FLAG_CONFIG) }
                }
            }
        }
    }

    suspend fun run() {
        val codecId = ByteBuffer.wrap(channel.readExactly(4)).order(ByteOrder.BIG_ENDIAN).int
        if (codecId != CODEC_H264) error("Unsupported scrcpy video codec: 0x${codecId.toString(16)}")
        try {
            while (currentCoroutineContext().isActive) {
                val header = channel.readExactly(12)
                if ((header[0].toInt() and 0x80) != 0) {
                    val data = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                    data.int
                    val newSize = VideoSize(data.int, data.int)
                    configure(newSize)
                    onVideoSize(newSize)
                    continue
                }
                val data = ByteBuffer.wrap(header).order(ByteOrder.BIG_ENDIAN)
                val ptsAndFlags = data.long
                val packetSize = data.int
                require(packetSize in 1..MAX_PACKET_SIZE) { "Invalid video packet size: $packetSize" }
                val packet = channel.readExactly(packetSize)
                queue(packet, ptsAndFlags)
                drain()
            }
        } finally {
            releaseDecoder()
        }
    }

    private fun configure(newSize: VideoSize) {
        synchronized(codecLock) {
            if (size == newSize && decoder != null) return
            size = newSize
            val surface = currentSurface
            if (surface != null && surface.isValid) {
                configureLocked(newSize, surface)
            } else {
                releaseDecoderLocked()
            }
        }
    }

    private fun configureLocked(newSize: VideoSize, surface: VideoSurfaceTarget) {
        releaseDecoderLocked()
        decoder = codecFactory(newSize, surface)
    }

    private fun queue(packet: ByteArray, ptsAndFlags: Long) {
        val config = ptsAndFlags and FLAG_CONFIG != 0L
        synchronized(codecLock) {
            if (config) {
                pendingConfigPacket = packet.copyOf()
            }
            if (decoder == null) return
            queueLocked(packet, ptsAndFlags)
        }
    }

    private fun queueLocked(packet: ByteArray, ptsAndFlags: Long) {
        val codec = decoder ?: return
        val config = ptsAndFlags and FLAG_CONFIG != 0L
        val pts = if (config) 0L else ptsAndFlags and PTS_MASK
        codec.queueInput(packet, pts, if (config) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0, INPUT_TIMEOUT_US)
    }

    private fun drain() {
        synchronized(codecLock) {
            val codec = decoder ?: return
            val render = currentSurface?.isValid == true
            codec.drainOutput(render)
        }
    }

    private fun releaseDecoder() {
        synchronized(codecLock) {
            releaseDecoderLocked()
        }
    }

    private fun releaseDecoderLocked() {
        decoder?.release()
        decoder = null
    }

    private companion object {
        const val CODEC_H264 = 0x68323634
        const val FLAG_CONFIG = 1L shl 62
        const val FLAG_KEY_FRAME = 1L shl 61
        const val PTS_MASK = FLAG_KEY_FRAME - 1
        const val INPUT_TIMEOUT_US = 10_000L
        const val MAX_PACKET_SIZE = 16 * 1024 * 1024
    }
}

internal interface VideoCodecHandle {
    fun setOutputSurface(surface: VideoSurfaceTarget)
    fun queueInput(packet: ByteArray, presentationTimeUs: Long, flags: Int, timeoutUs: Long)
    fun drainOutput(render: Boolean)
    fun release()
}

private fun createMediaCodecHandle(size: VideoSize, target: VideoSurfaceTarget): VideoCodecHandle {
    val surface = (target as AndroidVideoSurfaceTarget).surface
    val codec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC).apply {
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, size.width, size.height)
        format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        configure(format, surface, null, 0)
        start()
    }
    val info = MediaCodec.BufferInfo()
    return object : VideoCodecHandle {
        override fun setOutputSurface(surface: VideoSurfaceTarget) {
            codec.setOutputSurface((surface as AndroidVideoSurfaceTarget).surface)
        }

        override fun queueInput(packet: ByteArray, presentationTimeUs: Long, flags: Int, timeoutUs: Long) {
            val index = codec.dequeueInputBuffer(timeoutUs)
            if (index < 0) return
            codec.getInputBuffer(index)!!.apply { clear(); put(packet) }
            codec.queueInputBuffer(index, 0, packet.size, presentationTimeUs, flags)
        }

        override fun drainOutput(render: Boolean) {
            while (true) {
                val index = codec.dequeueOutputBuffer(info, 0)
                if (index < 0) return
                codec.releaseOutputBuffer(index, render)
            }
        }

        override fun release() {
            codec.runCatching { stop() }
            codec.release()
        }
    }
}

private suspend fun AdbChannel.readExactly(length: Int): ByteArray {
    val result = ByteArray(length)
    var offset = 0
    while (offset < length) {
        val count = read(result, offset, length - offset)
        if (count < 0) error("Unexpected end of scrcpy stream")
        offset += count
    }
    return result
}
