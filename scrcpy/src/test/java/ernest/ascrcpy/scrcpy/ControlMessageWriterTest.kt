package ernest.ascrcpy.scrcpy

import ernest.ascrcpy.adb.AdbChannel
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class ControlMessageWriterTest {
    private class RecordingChannel : AdbChannel {
        val messages = mutableListOf<ByteArray>()
        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int = -1
        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) {
            messages += buffer.copyOfRange(offset, offset + length)
        }
        override fun close() = Unit
    }

    @Test fun resetUsesScrcpy4OpcodeOnly(): Unit = runBlocking {
        val channel = RecordingChannel()
        ControlMessageWriter(channel).resetVideo()
        assertArrayEquals(byteArrayOf(17), channel.messages.single())
    }

    @Test fun setVideoBitRateEncodesFiveByteBigEndianMessage(): Unit = runBlocking {
        val channel = RecordingChannel()
        val writer = ControlMessageWriter(channel)
        writer.setVideoBitRate(200_000)
        writer.setVideoBitRate(2_400_000)
        writer.setVideoBitRate(50_000_000)

        assertEquals(3, channel.messages.size)
        for ((index, expected) in listOf(200_000, 2_400_000, 50_000_000).withIndex()) {
            val packet = ByteBuffer.wrap(channel.messages[index]).order(ByteOrder.BIG_ENDIAN)
            assertEquals(5, packet.remaining())
            assertEquals(22.toByte(), packet.get())
            assertEquals(expected, packet.getInt())
        }
    }

    @Test(expected = IllegalArgumentException::class)
    fun setVideoBitRateRejectsBelowMinimum(): Unit = runBlocking {
        ControlMessageWriter(RecordingChannel()).setVideoBitRate(199_999)
    }

    @Test(expected = IllegalArgumentException::class)
    fun setVideoBitRateRejectsAboveMaximum(): Unit = runBlocking {
        ControlMessageWriter(RecordingChannel()).setVideoBitRate(50_000_001)
    }

    @Test fun displayPowerUsesScrcpy4BooleanPayload(): Unit = runBlocking {
        val channel = RecordingChannel()
        val writer = ControlMessageWriter(channel)
        writer.setDisplayPower(false)
        writer.setDisplayPower(true)
        writer.setDisplayPower(false)
        assertArrayEquals(byteArrayOf(10, 0), channel.messages[0])
        assertArrayEquals(byteArrayOf(10, 1), channel.messages[1])
        assertArrayEquals(byteArrayOf(10, 0), channel.messages[2])
    }

    @Test fun injectTextUsesScrcpy4BigEndianLengthAndUtf8Payload(): Unit = runBlocking {
        val channel = RecordingChannel()
        val writer = ControlMessageWriter(channel)
        val text = "Hello 世界"
        val utf8 = text.toByteArray(Charsets.UTF_8)

        writer.injectText(text)

        val packet = ByteBuffer.wrap(channel.messages.single()).order(ByteOrder.BIG_ENDIAN)
        assertEquals(1.toByte(), packet.get())
        assertEquals(utf8.size, packet.getInt())
        val payload = ByteArray(packet.remaining())
        packet.get(payload)
        assertArrayEquals(utf8, payload)
    }

    @Test fun setClipboardUsesScrcpy4SequencePasteAndUtf8Payload(): Unit = runBlocking {
        val channel = RecordingChannel()
        val writer = ControlMessageWriter(channel)
        val text = "剪贴板测试 123"
        val utf8 = text.toByteArray(Charsets.UTF_8)

        writer.setClipboard(text, paste = true, sequence = 0x0102030405060708L)
        writer.setClipboard("", paste = false, sequence = 0L)

        val pastePacket = ByteBuffer.wrap(channel.messages[0]).order(ByteOrder.BIG_ENDIAN)
        assertEquals(9.toByte(), pastePacket.get())
        assertEquals(0x0102030405060708L, pastePacket.getLong())
        assertEquals(1.toByte(), pastePacket.get())
        assertEquals(utf8.size, pastePacket.getInt())
        val pastePayload = ByteArray(pastePacket.remaining())
        pastePacket.get(pastePayload)
        assertArrayEquals(utf8, pastePayload)

        val copyPacket = ByteBuffer.wrap(channel.messages[1]).order(ByteOrder.BIG_ENDIAN)
        assertEquals(9.toByte(), copyPacket.get())
        assertEquals(0L, copyPacket.getLong())
        assertEquals(0.toByte(), copyPacket.get())
        assertEquals(0, copyPacket.getInt())
        assertEquals(0, copyPacket.remaining())
    }

    @Test fun injectKeyTapSendsPairedDownAndUpKeycodesForClearInput(): Unit = runBlocking {
        val channel = RecordingChannel()
        val writer = ControlMessageWriter(channel)
        val delKeyCode = 67
        val repeatCount = 40

        writer.injectKeyTap(delKeyCode, count = repeatCount)

        assertEquals(repeatCount * 2, channel.messages.size)
        for (i in 0 until repeatCount) {
            val down = ByteBuffer.wrap(channel.messages[i * 2]).order(ByteOrder.BIG_ENDIAN)
            assertEquals(14, down.remaining())
            assertEquals(0.toByte(), down.get())
            assertEquals(0.toByte(), down.get()) // ACTION_DOWN
            assertEquals(delKeyCode, down.getInt())
            assertEquals(0, down.getInt())
            assertEquals(0, down.getInt())

            val up = ByteBuffer.wrap(channel.messages[i * 2 + 1]).order(ByteOrder.BIG_ENDIAN)
            assertEquals(14, up.remaining())
            assertEquals(0.toByte(), up.get())
            assertEquals(1.toByte(), up.get()) // ACTION_UP
            assertEquals(delKeyCode, up.getInt())
            assertEquals(0, up.getInt())
            assertEquals(0, up.getInt())
        }
    }
}
