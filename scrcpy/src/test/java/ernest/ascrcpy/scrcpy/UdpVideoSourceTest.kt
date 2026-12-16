package ernest.ascrcpy.scrcpy

import com.backblaze.erasure.ReedSolomon
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UdpVideoSourceTest {
    private val token = ByteArray(16) { 7 }
    private val key = "07070707070707070707070707070707"
    private val cfg = byteArrayOf(0, 0, 1, 103, 0, 0, 1, 104)
    private val data = ByteArray(1200) { (it + 1).toByte() }.apply {
        byteArrayOf(0, 0, 1, 101).copyInto(this)
    }

    private fun idrPackets(
        number: Int,
        startSeq: Int,
        width: Int,
        height: Int,
    ): List<ByteArray> {
        val payload = cfg + data
        val count = (payload.size + 1099) / 1100
        val parity = 5
        val shards = Array(count + parity) { ByteArray(1100) }
        for (i in 0 until count) {
            val offset = i * 1100
            payload.copyInto(shards[i], 0, offset, minOf(payload.size, offset + 1100))
        }
        ReedSolomon.create(count, parity).encodeParity(shards, 0, 1100)
        return shards.mapIndexed { i, bytes ->
            ByteBuffer.allocate(1152).putInt(0x41535631).put(token).putInt(startSeq + i)
                .putInt(number).putLong(123456).putInt(payload.size)
                .putShort(width.toShort()).putShort(height.toShort())
                .putInt(cfg.size).putShort(0).put(i.toByte()).put(1.toByte()).put(bytes).array()
        }
    }

    private fun sendAll(gateway: DatagramSocket, clientPort: Int, packets: List<ByteArray>) {
        val addr = InetAddress.getByName("127.0.0.1")
        packets.forEach { gateway.send(DatagramPacket(it, it.size, addr, clientPort)) }
    }

    private fun receiveReports(gateway: DatagramSocket, expectedCount: Int): List<String> {
        gateway.soTimeout = 1000
        val buf = ByteArray(128)
        val pkt = DatagramPacket(buf, buf.size)
        return List(expectedCount) {
            gateway.receive(pkt)
            String(pkt.data, 0, pkt.length)
        }
    }

    @Test fun silentSyncedStreamRequestsIdrAndRecoversAfterOldTimeout(): Unit = runBlocking {
        val loop = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loop).use { gateway ->
            DatagramSocket(0, loop).use { client ->
                client.connect(loop, gateway.localPort)
                var now = 0L
                val meter = VideoMeter(true, now)
                val source = UdpVideoSource(UdpSession(client, token, key), meter, { now }) {
                    sendAll(gateway, client.localPort, idrPackets(2, 7, 2048, 930).take(2))
                }
                sendAll(gateway, client.localPort, idrPackets(0, 0, 2048, 930).take(2))
                assertEquals(0, (source.next() as VideoEvent.Frame).unit.number)
                now = 6500
                val recovered = kotlinx.coroutines.withTimeout(2000) { source.next() as VideoEvent.Frame }
                assertEquals(2, recovered.unit.number)
                assertEquals(1, meter.resets)
            }
        }
    }

    @Test fun permanentSilenceStillFailsAfterRecoveryWindow(): Unit = runBlocking {
        val loop = InetAddress.getByName("127.0.0.1")
        DatagramSocket(0, loop).use { gateway ->
            DatagramSocket(0, loop).use { client ->
                client.connect(loop, gateway.localPort)
                var now = 0L
                val source = UdpVideoSource(UdpSession(client, token, key), clockMs = { now }) {
                    now += 6000
                }
                now = 2000
                val failure = runCatching { kotlinx.coroutines.withTimeout(2000) { source.next() } }.exceptionOrNull()
                assertEquals("UDP video timeout", failure?.message)
            }
        }
    }

    @Test fun idleReportSendsZeroLossAndNormalLossTracksSpanAcrossWindows(): Unit = runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { gateway ->
            val client = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
            client.connect(InetAddress.getByName("127.0.0.1"), gateway.localPort)
            var now = 1000L
            UdpSession(client, token, key).use { session ->
                val meter = VideoMeter(true, now)
                val source = UdpVideoSource(session, meter, clockMs = { now }) {}

                // Window 1: idle for 1s (span == 0) -> must report 0, NOT 10000.
                now = 2000L
                val p0 = idrPackets(0, startSeq = 0, width = 2048, height = 930)
                // Send seq 0 and seq 2 (drop seq 1) -> span=3, received=2 -> loss = 10000 * 1 / 3 = 3333.
                sendAll(gateway, client.localPort, listOf(p0[0], p0[2]))
                val event0 = source.next() as VideoEvent.Frame
                assertEquals(0, event0.unit.number)
                meter.sample(now)
                assertEquals(0, meter.stats.value.lossBps)

                // Window 2: advance 1s -> reports 3333, base advances to 3, then frame 1 arrives with seq 3,4.
                now = 3000L
                val p1 = idrPackets(1, startSeq = 3, width = 2048, height = 930)
                sendAll(gateway, client.localPort, listOf(p1[0], p1[1]))
                val event1 = source.next() as VideoEvent.Frame
                assertEquals(1, event1.unit.number)
                meter.sample(now)
                assertEquals(3333, meter.stats.value.lossBps)

                // Window 3: advance 1s -> reports 0 for frame 1 (span=2, received=2).
                now = 4000L
                val p2 = idrPackets(2, startSeq = 5, width = 2048, height = 930)
                sendAll(gateway, client.localPort, listOf(p2[0], p2[1]))
                val event2 = source.next() as VideoEvent.Frame
                assertEquals(2, event2.unit.number)
                meter.sample(now)
                assertEquals(0, meter.stats.value.lossBps)

                val reports = receiveReports(gateway, 3)
                assertEquals("REPORT $key 0", reports[0])
                assertEquals("REPORT $key 3333", reports[1])
                assertEquals("REPORT $key 0", reports[2])
            }
        }
    }

    @Test fun emitsSizeEventImmediatelyOnFirstShardOfRotatedIdr(): Unit = runBlocking {
        DatagramSocket(0, InetAddress.getByName("127.0.0.1")).use { gateway ->
            val client = DatagramSocket(0, InetAddress.getByName("127.0.0.1"))
            client.connect(InetAddress.getByName("127.0.0.1"), gateway.localPort)
            var now = 1000L
            UdpSession(client, token, key).use { session ->
                val source = UdpVideoSource(session, clockMs = { now }) {}

                sendAll(gateway, client.localPort, idrPackets(0, startSeq = 0, width = 2048, height = 930))
                val first = source.next() as VideoEvent.Frame
                assertEquals(VideoSize(2048, 930), first.unit.size)

                // Send only the first shard of the rotated IDR first: VideoEvent.Size must arrive immediately.
                val rotated = idrPackets(1, startSeq = 7, width = 930, height = 2048)
                sendAll(gateway, client.localPort, listOf(rotated.first()))
                val sizeEvent = source.next()
                assertTrue(sizeEvent is VideoEvent.Size)
                assertEquals(VideoSize(930, 2048), (sizeEvent as VideoEvent.Size).value)

                // Send remaining shards: VideoEvent.Frame completes with the new size.
                sendAll(gateway, client.localPort, rotated.drop(1))
                val frameEvent = source.next() as VideoEvent.Frame
                assertEquals(VideoSize(930, 2048), frameEvent.unit.size)
            }
        }
    }
}
