package ernest.ascrcpy.scrcpy

import ernest.ascrcpy.adb.AdbChannel
import java.nio.ByteBuffer

internal sealed interface VideoEvent {
    data object DiscardDecoder : VideoEvent
    data class Size(val value: VideoSize) : VideoEvent
    data class Packet(val bytes: ByteArray, val flags: Long) : VideoEvent
    data class Frame(val unit: AccessUnit) : VideoEvent
}

internal interface VideoSource {
    suspend fun next(): VideoEvent
    fun lostReference() {}
}

internal class TcpVideoSource(private val channel: AdbChannel) : VideoSource {
    private var headerRead = false
    override suspend fun next(): VideoEvent {
        if (!headerRead) {
            val codec = ByteBuffer.wrap(channel.readExactly(4)).int
            check(codec == 0x68323634) { "Unsupported scrcpy video codec: 0x${codec.toString(16)}" }
            headerRead = true
        }
        val header = ByteBuffer.wrap(channel.readExactly(12))
        if (header.get(0) < 0) {
            header.int
            return VideoEvent.Size(VideoSize(header.int, header.int))
        }
        val flags = header.long
        val size = header.int
        require(size in 1..16 * 1024 * 1024) { "Invalid video packet size: $size" }
        return VideoEvent.Packet(channel.readExactly(size), flags)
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
