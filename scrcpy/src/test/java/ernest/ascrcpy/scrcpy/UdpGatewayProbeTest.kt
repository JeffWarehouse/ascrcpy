package ernest.ascrcpy.scrcpy

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Test

class UdpGatewayProbeTest {
    @Test fun ignoresDuplicatesAndWrongReadyAndReportsMissingSequence() = runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { server ->
            server.soTimeout = 5000
            val logs = mutableListOf<String>()
            val peer = launch(Dispatchers.IO) {
                var hello = 0
                while (hello < 2) {
                    val packet = DatagramPacket(ByteArray(1200), 1200)
                    server.receive(packet)
                    val text = String(packet.data, 0, packet.length).trim()
                    when {
                        text.startsWith("HELLO 12345678 ") -> {
                            packet.data = if (++hello == 1) "READY 11111111".toByteArray()
                                else "READY ${text.substringAfterLast(' ')}".toByteArray()
                            server.send(packet)
                        }
                        text == "PROBE 12345678 7" -> Unit
                        text == "PROBE 12345678 8" -> repeat(2) { server.send(packet) }
                        else -> server.send(packet)
                    }
                }
            }
            UdpGatewayProbe.handshake("127.0.0.1", server.localPort, "12345678") { logs.add(it) }.close()
            peer.join()
            assertTrue(logs.first().contains("echo=99/100") && logs.first().endsWith("gaps=[7]"))
            assertTrue(logs.last().contains("2 HELLO"))
        }
    }
}
