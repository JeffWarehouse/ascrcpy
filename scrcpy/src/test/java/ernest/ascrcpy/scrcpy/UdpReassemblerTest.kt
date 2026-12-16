package ernest.ascrcpy.scrcpy

import com.backblaze.erasure.ReedSolomon
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.security.MessageDigest
import org.junit.Assert.*
import org.junit.Test

class UdpReassemblerTest {
    private val token = ByteArray(16) { 7 }
    private val receiver = UdpReassembler(token, 0)
    private val cfg = byteArrayOf(0, 0, 1, 103, 0, 0, 1, 104)
    private val data = ByteArray(12121) { (it * it + 3 * it + 17).toByte() }.apply {
        byteArrayOf(0, 0, 1, 101).copyInto(this)
    }

    private fun packets(number: Int, key: Boolean = false): List<ByteArray> {
        val payload = if (key) cfg + data else data
        val parity = if (key) 5 else 3
        val result = mutableListOf<ByteArray>()
        val count = (payload.size + 1099) / 1100
        for (base in 0 until count step 10) {
            val k = minOf(10, count - base)
            val shards = Array(k + parity) { ByteArray(1100) }
            for (i in 0 until k) {
                val offset = (base + i) * 1100
                payload.copyInto(shards[i], 0, offset, minOf(payload.size, offset + 1100))
            }
            ReedSolomon.create(k, parity).encodeParity(shards, 0, 1100)
            shards.forEachIndexed { i, bytes ->
                result += ByteBuffer.allocate(1152).putInt(0x41535631).put(token).putInt(0)
                    .putInt(number).putLong(123456).putInt(payload.size).putShort(2048).putShort(930)
                    .putInt(if (key) cfg.size else 0).putShort(base.toShort()).put(i.toByte())
                    .put(if (key) 1 else 0).put(bytes).array()
            }
        }
        return result
    }

    @Test fun resumeDrainsQueuedKeyAndRequiresFreshKeyAfterOneReset() = runBlocking {
        val loopback = InetAddress.getLoopbackAddress()
        DatagramSocket(0, loopback).use { socket ->
            DatagramSocket(0, loopback).use { sender ->
                socket.connect(loopback, sender.localPort)
                fun send(number: Int, key: Boolean) {
                    packets(number, key).forEach {
                        sender.send(DatagramPacket(it, it.size, loopback, socket.localPort))
                    }
                }
                val meter = VideoMeter(true)
                var resets = 0
                val source = UdpVideoSource(UdpSession(socket, token, "test"), meter) {
                    resets++
                    send(3, false)
                    send(4, true)
                }
                withTimeout(3000) {
                    send(1, true)
                    assertEquals(1, (source.next() as VideoEvent.Frame).unit.number)
                    source.setVisible(false, true)
                    send(2, true)
                    source.setVisible(true, false)
                    assertFalse(source.live)
                    assertTrue(source.surfaceChanged(true))
                    source.setVisible(true, true)
                    assertSame(VideoEvent.DiscardDecoder, source.next())
                    assertEquals(4, (source.next() as VideoEvent.Frame).unit.number)
                    assertEquals(1, resets)
                    assertEquals(1, meter.resets)
                    assertEquals(20, socket.soTimeout)
                    assertFalse(source.surfaceChanged(true))
                }
            }
        }
    }

    @Test fun surfaceBeforeStartWaitsAndOrdinaryRebindDoesNotReset() = runBlocking {
        DatagramSocket().use { socket ->
            val source = UdpVideoSource(UdpSession(socket, token, "test"), VideoMeter(true)) {
                fail("unexpected reset")
            }
            source.setVisible(true, true)
            assertFalse(source.surfaceChanged(false))
            assertFalse(source.surfaceChanged(true))
            source.setVisible(false, false)
            assertTrue(source.surfaceChanged(true))
            assertFalse(source.live)
            source.setVisible(true, true)
            assertSame(VideoEvent.DiscardDecoder, source.next())
        }
    }

    @Test fun statsUseElapsedTimeAndExpireWhenIdle() {
        val meter = VideoMeter(false, 100)
        meter.rendered(45)
        meter.sample(1600)
        assertEquals(VideoStats(30, null, null), meter.stats.value)
        meter.sample(2600)
        assertEquals(0, meter.stats.value.fps)
        val udp = VideoMeter(true, 0)
        udp.lossBps = 125
        udp.resets = 2
        udp.sample(1000)
        assertEquals(VideoStats(0, 125, 2), udp.stats.value)
    }

    private fun feed(list: List<ByteArray>, now: Long = 1) {
        list.forEach { receiver.accept(it, it.size, now) }
    }

    @Test fun matchesNodeWasmAndRepairsFiveErasuresIncludingShortTail() {
        val key = packets(0, true)
        val hash = MessageDigest.getInstance("SHA-256")
        key.forEach { hash.update(it) }
        assertEquals("8b61cca4db6edb9ce17b9365c48f3286806c10596b02e6d529e6eba0aa07847b",
            hash.digest().joinToString("") { "%02x".format(it) })
        val shuffled = (key.subList(5, 15) + key.takeLast(2)).reversed()
        feed(shuffled + shuffled)
        val frame = receiver.poll(10)!!
        assertArrayEquals(cfg, frame.config)
        assertArrayEquals(data, frame.data)
        assertEquals(123456L, frame.pts)
        assertEquals(VideoSize(2048, 930), frame.size)
        assertNull(receiver.poll(11))
    }

    @Test fun repairsThreeAndOrdersAcrossUnsignedWrap() {
        feed(packets(-2, true))
        assertEquals(-2, receiver.poll(1)!!.number)
        feed(packets(0))
        assertNull(receiver.poll(10))
        feed(packets(-1).drop(3))
        assertArrayEquals(data, receiver.poll(12)!!.data)
        assertEquals(0, receiver.poll(13)!!.number)
        feed(packets(-2, true))
        assertNull(receiver.poll(14))
    }

    @Test fun incompleteAndMissingFramesRequireFreshIdr() {
        feed(packets(0, true))
        receiver.poll(1)
        feed(packets(1).drop(4), 10)
        feed(packets(2), 30)
        assertNull(receiver.poll(50))
        assertNull(receiver.poll(100))
        assertTrue(receiver.requestReset(100))
        assertFalse(receiver.requestReset(500))
        feed(packets(3), 501)
        assertNull(receiver.poll(501))
        feed(packets(4, true), 600)
        assertEquals(4, receiver.poll(600)!!.number)
        feed(packets(6), 620)
        assertNull(receiver.poll(710))
        assertFalse(receiver.requestReset(800))
        assertTrue(receiver.requestReset(1000))
    }

    @Test fun missingInitialKeyRetriesAndRejectsForeignOrMalformedPackets() {
        feed(packets(0, true).drop(6))
        assertNull(receiver.poll(100))
        assertFalse(receiver.requestReset(899))
        assertTrue(receiver.requestReset(900))
        assertTrue(receiver.requestReset(1800))
        val p = packets(2, true).first()
        assertNull(receiver.accept(p, 51, 1900))
        assertNull(receiver.accept(p.copyOf().apply { this[4] = 0 }, p.size, 1900))
        assertNull(receiver.accept(p.copyOf().apply { this[50] = 18 }, p.size, 1900))
        assertNull(receiver.accept(p.copyOf().apply { this[36] = 127 }, p.size, 1900))
        assertNull(receiver.poll(1900))
    }
}
