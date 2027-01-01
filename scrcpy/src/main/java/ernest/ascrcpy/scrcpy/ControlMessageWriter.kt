package ernest.ascrcpy.scrcpy

import ernest.ascrcpy.adb.AdbChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class ControlMessageWriter(private val channel: AdbChannel) {
    private val writeMutex = Mutex()

    private suspend fun writeMessage(message: ByteArray) {
        writeMutex.withLock {
            channel.write(message)
        }
    }
    suspend fun injectTouch(
        action: Int,
        pointerId: Long,
        x: Int,
        y: Int,
        screenSize: VideoSize,
        pressure: Float,
    ) {
        val fixedPressure = (pressure.coerceIn(0f, 1f) * 0xFFFF).toInt()
        val message = ByteBuffer.allocate(32).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_INJECT_TOUCH)
            .put(action.toByte())
            .putLong(pointerId)
            .putInt(x.coerceIn(0, screenSize.width - 1))
            .putInt(y.coerceIn(0, screenSize.height - 1))
            .putShort(screenSize.width.coerceAtMost(0xFFFF).toShort())
            .putShort(screenSize.height.coerceAtMost(0xFFFF).toShort())
            .putShort(fixedPressure.toShort())
            .putInt(0)
            .putInt(0)
            .array()
        writeMessage(message)
    }

    suspend fun injectKey(action: Int, keyCode: Int, repeat: Int = 0, metaState: Int = 0) {
        val message = ByteBuffer.allocate(14).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_INJECT_KEYCODE)
            .put(action.toByte())
            .putInt(keyCode)
            .putInt(repeat)
            .putInt(metaState)
            .array()
        writeMessage(message)
    }

    suspend fun injectKeyTap(keyCode: Int, count: Int = 1) {
        repeat(count.coerceAtLeast(0)) {
            injectKey(ACTION_DOWN, keyCode)
            injectKey(ACTION_UP, keyCode)
        }
    }

    suspend fun injectText(text: String) {
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val message = ByteBuffer.allocate(1 + 4 + textBytes.size).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_INJECT_TEXT)
            .putInt(textBytes.size)
            .put(textBytes)
            .array()
        writeMessage(message)
    }

    suspend fun setClipboard(text: String, paste: Boolean = false, sequence: Long = 0L) {
        val textBytes = text.toByteArray(Charsets.UTF_8)
        val message = ByteBuffer.allocate(1 + 8 + 1 + 4 + textBytes.size).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_SET_CLIPBOARD)
            .putLong(sequence)
            .put(if (paste) 1 else 0)
            .putInt(textBytes.size)
            .put(textBytes)
            .array()
        writeMessage(message)
    }

    internal suspend fun resetVideo() = writeMessage(byteArrayOf(17))

    suspend fun setVideoBitRate(bitRate: Int) {
        require(bitRate in MIN_VIDEO_BIT_RATE..MAX_VIDEO_BIT_RATE) {
            "Video bitrate out of range: $bitRate"
        }
        val message = ByteBuffer.allocate(5).order(ByteOrder.BIG_ENDIAN)
            .put(TYPE_SET_VIDEO_BITRATE)
            .putInt(bitRate)
            .array()
        writeMessage(message)
    }

    suspend fun setDisplayPower(on: Boolean) {
        writeMessage(byteArrayOf(10, if (on) 1 else 0))
    }

    private companion object {
        const val TYPE_INJECT_KEYCODE: Byte = 0
        const val TYPE_INJECT_TEXT: Byte = 1
        const val TYPE_INJECT_TOUCH: Byte = 2
        const val TYPE_SET_CLIPBOARD: Byte = 9
        const val TYPE_SET_VIDEO_BITRATE: Byte = 22
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val MIN_VIDEO_BIT_RATE = 200_000
        const val MAX_VIDEO_BIT_RATE = 50_000_000
    }
}
