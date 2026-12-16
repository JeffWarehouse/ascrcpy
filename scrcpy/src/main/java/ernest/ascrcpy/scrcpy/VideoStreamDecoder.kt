package ernest.ascrcpy.scrcpy

import android.media.MediaCodec
import android.media.MediaFormat
import android.view.Surface
import ernest.ascrcpy.adb.AdbChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

internal interface VideoSurfaceTarget {
    val isValid: Boolean
}

internal class AndroidVideoSurfaceTarget(val surface: Surface) : VideoSurfaceTarget {
    override val isValid: Boolean get() = surface.isValid
}

internal class VideoStreamDecoder(
    private val source: VideoSource,
    initialSurface: VideoSurfaceTarget?,
    private val onVideoSize: (VideoSize) -> Unit,
    private val codecFactory: (VideoSize, VideoSurfaceTarget) -> VideoCodecHandle = ::createMediaCodecHandle,
) {
    constructor(
        channel: AdbChannel,
        initialSurface: VideoSurfaceTarget?,
        onVideoSize: (VideoSize) -> Unit,
        codecFactory: (VideoSize, VideoSurfaceTarget) -> VideoCodecHandle = ::createMediaCodecHandle,
    ) : this(TcpVideoSource(channel), initialSurface, onVideoSize, codecFactory)

    private val codecLock = Any()
    private var currentSurface: VideoSurfaceTarget? = initialSurface?.takeIf { it.isValid }
    private var decoder: VideoCodecHandle? = null
    private var size: VideoSize? = null
    private var pendingConfigPacket: ByteArray? = null
    private var needsReconfigure = false

    var meter: VideoMeter? = null

    fun setVisible(visible: Boolean) {
        if (source !is UdpVideoSource) return
        synchronized(codecLock) {
            source.setVisible(visible, currentSurface?.isValid == true)
        }
    }

    fun setSurface(surface: VideoSurfaceTarget?) {
        val validSurface = surface?.takeIf { it.isValid }
        synchronized(codecLock) {
            currentSurface = validSurface
            if (source is UdpVideoSource && source.surfaceChanged(validSurface != null)) return
            if (validSurface == null) return
            val codec = decoder
            val configuredSize = size
            if (codec != null) {
                val rebound = runCatching { codec.setOutputSurface(validSurface) }.isSuccess
                if (!rebound) {
                    releaseDecoderLocked()
                    source.lostReference()
                    if (configuredSize != null) {
                        rebuildDecoderLocked(configuredSize, validSurface)
                    } else {
                        needsReconfigure = true
                    }
                }
            } else if (configuredSize != null) {
                rebuildDecoderLocked(configuredSize, validSurface)
            }
        }
    }

    suspend fun run() {
        try {
            while (currentCoroutineContext().isActive) {
                when (val event = source.next()) {
                    VideoEvent.DiscardDecoder -> releaseDecoder()
                    is VideoEvent.Size -> {
                        synchronized(codecLock) {
                            if (source !is UdpVideoSource || source.live) {
                                configure(event.value)
                                onVideoSize(event.value)
                            }
                        }
                    }
                    is VideoEvent.Packet -> {
                        queue(event.bytes, event.flags)
                        drain()
                    }
                    is VideoEvent.Frame -> decodeFrame(event.unit)
                }
            }
        } finally {
            releaseDecoder()
        }
    }

    private fun decodeFrame(frame: AccessUnit) {
        var notifyEarlySize = false
        val accepted = synchronized(codecLock) {
            if (source is UdpVideoSource && !source.live) return
            if (frame.config == null && size != null && frame.size != size) {
                return@synchronized false
            }
            if (frame.config != null) {
                val sizeChanged = size != null && size != frame.size
                configure(frame.size)
                notifyEarlySize = sizeChanged && decoder != null
                queue(frame.config, FLAG_CONFIG)
            }
            if (decoder == null) return@synchronized false
            if (notifyEarlySize) onVideoSize(frame.size)
            queue(frame.data, frame.pts)
            drain()
            decoder != null
        }
        if (!accepted) source.lostReference()
        else if (frame.config != null && !notifyEarlySize) onVideoSize(frame.size)
    }

    private fun configure(newSize: VideoSize) {
        synchronized(codecLock) {
            if (size == newSize && decoder != null) return
            size = newSize
            val surface = currentSurface
            if (surface != null && surface.isValid) {
                rebuildDecoderLocked(newSize, surface, replayConfig = false)
            } else {
                releaseDecoderLocked()
            }
        }
    }

    private fun rebuildDecoderLocked(
        size: VideoSize,
        surface: VideoSurfaceTarget,
        replayConfig: Boolean = true,
    ): Boolean = runCatching {
        configureLocked(size, surface)
        if (replayConfig) {
            pendingConfigPacket?.let { queueLocked(it, FLAG_CONFIG) }
        }
        needsReconfigure = false
        true
    }.getOrElse {
        releaseDecoderLocked()
        needsReconfigure = true
        false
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
            if (decoder == null && needsReconfigure) {
                val configuredSize = size
                val surface = currentSurface?.takeIf { it.isValid }
                if (configuredSize != null && surface != null) {
                    // Clear before attempting so a failing codec never triggers a per-packet exception storm.
                    needsReconfigure = false
                    runCatching {
                        configureLocked(configuredSize, surface)
                        if (!config) {
                            pendingConfigPacket?.let { queueLocked(it, FLAG_CONFIG) }
                        }
                    }.onFailure {
                        releaseDecoderLocked()
                    }
                }
            }
            if (decoder == null) return
            runCatching {
                queueLocked(packet, ptsAndFlags)
            }.onFailure {
                if (it is InputUnavailable) {
                    if (source is TcpVideoSource) return
                    val retried = runCatching {
                        val render = currentSurface?.isValid == true
                        val count = decoder?.drainOutput(render) ?: 0
                        if (render) meter?.rendered(count)
                        queueLocked(packet, ptsAndFlags)
                    }.isSuccess
                    if (retried) return
                }
                releaseDecoderLocked()
                needsReconfigure = true
            }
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
            runCatching {
                val count = codec.drainOutput(render)
                if (render) meter?.rendered(count)
            }.onFailure {
                releaseDecoderLocked()
                needsReconfigure = true
            }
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
        const val FLAG_CONFIG = 1L shl 62
        const val FLAG_KEY_FRAME = 1L shl 61
        const val PTS_MASK = FLAG_KEY_FRAME - 1
        const val INPUT_TIMEOUT_US = 10_000L
    }
}

internal interface VideoCodecHandle {
    fun setOutputSurface(surface: VideoSurfaceTarget)
    fun queueInput(packet: ByteArray, presentationTimeUs: Long, flags: Int, timeoutUs: Long)
    fun drainOutput(render: Boolean): Int
    fun release()
}

internal class InputUnavailable : Exception()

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
            if (index < 0) throw InputUnavailable()
            codec.getInputBuffer(index)!!.apply { clear(); put(packet) }
            codec.queueInputBuffer(index, 0, packet.size, presentationTimeUs, flags)
        }

        override fun drainOutput(render: Boolean): Int {
            var count = 0
            while (true) {
                val index = codec.dequeueOutputBuffer(info, 0)
                if (index < 0) return count
                codec.releaseOutputBuffer(index, render)
                count++
            }
        }

        override fun release() {
            codec.runCatching { stop() }
            codec.release()
        }
    }
}
