package ernest.ascrcpy.scrcpy

import ernest.ascrcpy.adb.*
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Test

class ScrcpyAudioRoutingTest {
    @Test fun udpAudioBeforeControl() = verify(udp = true, audio = true)
    @Test fun udpControlOnly() = verify(udp = true, audio = false)
    @Test fun tcpVideoAudioControl() = verify(udp = false, audio = true)
    @Test fun tcpVideoControl() = verify(udp = false, audio = false)

    @Test fun udpAudioEofKeepsControlAndServerAlive() = verify(udp = true, audio = true, audioEof = true)

    private fun verify(udp: Boolean, audio: Boolean, audioEof: Boolean = false): Unit = runBlocking {
        val adb = RecordingAdb(udp, audioEof)
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val address = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, address).use { gateway ->
            gateway.soTimeout = 5000
            if (udp) launch(Dispatchers.IO) {
                while (true) {
                    val packet = DatagramPacket(ByteArray(1200), 1200)
                    gateway.receive(packet)
                    val text = String(packet.data, 0, packet.length)
                    if (text.startsWith("HELLO ")) {
                        packet.data = "READY ${text.substringAfterLast(' ')}".toByteArray()
                        gateway.send(packet)
                        break
                    }
                    gateway.send(packet)
                }
            }
            ScrcpyClient(adb) {
                events.add(it)
                if (it.startsWith("READY")) adb.ready = true
            }.use { client ->
                client.start(byteArrayOf().inputStream(), null, ScrcpyConfig(
                    audioEnabled = audio,
                    udpGatewayHost = if (udp) address.hostAddress else null,
                    udpGatewayPort = gateway.localPort,
                ))
                val command = withTimeout(2000) { adb.command.await() }
                assertTrue(command.contains(" audio=$audio "))
                assertEquals(audio, command.contains(" audio_codec=aac audio_source=output "))
                assertEquals(audio, command.contains("audio_codec="))
                assertTrue(command.contains("send_dummy_byte=$udp"))
                val id = command.substringAfter("scid=").substringBefore(' ')
                val roles = listOfNotNull(if (!udp) "video" else null, if (audio) "audio" else null, "control")
                assertEquals(roles.size, adb.channels.size)
                if (audioEof) {
                    withTimeout(2000) { while (!adb.channels.first().closed) delay(5) }
                    assertTrue(events.contains("audio: AAC header received"))
                    assertTrue(events.contains("audio failed: EOFException"))
                    assertFalse(adb.shellChannel.closed)
                    assertFalse(adb.channels.last().closed)
                    assertEquals(ScrcpyState.ConnectingStreams, client.state.value)
                }
                client.injectKey(0, 4)
                adb.channels.zip(roles).forEach { (channel, role) ->
                    assertEquals("localabstract:scrcpy_$id", channel.service)
                    assertEquals(udp, channel.afterReady)
                    if (role == "control") assertTrue(channel.written)
                    else {
                        assertFalse(channel.written)
                        // Only the matching reader accepts its codec ID and requests a packet header.
                        assertEquals(12, withTimeout(2000) { channel.readLength.await() })
                    }
                }
            }
            assertTrue(adb.channels.all { it.closed })
        }
    }

    private class Channel(val service: String, val afterReady: Boolean, private var header: ByteArray? = null, val eof: Boolean = false) : AdbChannel {
        val readLength = CompletableDeferred<Int>()
        var written = false
        @Volatile var closed = false
        override suspend fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            header?.let {
                check(length == it.size)
                it.copyInto(buffer, offset)
                header = null
                return it.size
            }
            readLength.complete(length)
            if (eof) return -1
            awaitCancellation()
        }
        override suspend fun write(buffer: ByteArray, offset: Int, length: Int) { written = true }
        override fun close() { closed = true }
    }

    private class RecordingAdb(private val udp: Boolean, private val audioEof: Boolean) : AdbClient {
        val shellChannel = Channel("shell", false)
        val channels = mutableListOf<Channel>()
        val command = CompletableDeferred<String>()
        var ready = false
        override val state = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected)
        override suspend fun open(service: String): AdbChannel {
            if (service.startsWith("shell:")) {
                command.complete(service)
                return shellChannel
            }
            val codec = if (!udp && channels.isEmpty()) "h264" else "\u0000aac"
            return Channel(service, ready, codec.toByteArray(), audioEof && channels.isEmpty()).also { channels.add(it) }
        }
        override suspend fun connect(endpoint: AdbEndpoint): AdbDevice = error("unused")
        override suspend fun disconnect() = Unit
        override suspend fun shell(command: String): AdbCommandResult = error("unused")
        override suspend fun push(source: InputStream, remotePath: String, mode: Int) = Unit
        override suspend fun pull(remotePath: String, destination: OutputStream) = Unit
        override fun close() = Unit
    }
}
