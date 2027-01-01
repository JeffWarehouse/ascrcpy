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

    private fun packets(number: Int, key: Boolean = false, width: Int = 2048, height: Int = 930): List<ByteArray> {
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
                    .putInt(number).putLong(123456).putInt(payload.size).putShort(width.toShort()).putShort(height.toShort())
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

    @Test fun udpTelemetryCountsInvalidPacketsAndReceiveLoopStalls() {
        val meter = VideoMeter(true, 0)
        val buffer = UdpReassembler(token, 0, meter)

        buffer.accept(ByteArray(10), 10, 0)
        meter.recordReceiveBlock(23)
        meter.recordLoopGap(45)
        meter.updateLink(UdpLinkSnapshot(900, 800, 700, false))

        val json = meter.sample(1000)!!
        assertTrue(json.contains(""""invalidPackets":1"""))
        assertTrue(json.contains(""""maxReceiveBlockMs":23"""))
        assertTrue(json.contains(""""maxNextLoopGapMs":45"""))
        assertTrue(json.contains(""""lastPacketAgeMs":100"""))
        assertTrue(json.contains(""""lastFrameAgeMs":200"""))
        assertTrue(json.contains(""""recoveryAgeMs":300"""))
        assertTrue(json.contains(""""reassemblerSynced":false"""))
    }

    @Test fun udpTelemetryCountsRecoveryAndOngoingGapsWithoutChangingFrames() {
        val meter = VideoMeter(true, 0)
        val buffer = UdpReassembler(token, 0, meter)
        fun receive(parts: List<ByteArray>, at: Long) {
            parts.forEach { buffer.accept(it, it.size, at) }
        }
        receive(packets(0, true).drop(1), 10)
        assertArrayEquals(data, buffer.poll(11)!!.data)
        receive(packets(2), 20)
        assertNull(buffer.poll(271))
        buffer.loseSync(272) // already unsynced
        meter.rendered(3, 100)
        meter.rendered(0, 900)
        meter.lossBps = 125
        meter.resets = 1
        val first = meter.sample(1000)!!
        println(first)
        assertTrue(first.contains(""""submittedBuffers":3,"submittedBuffersPerSec":3,"maxSubmitGapMs":900"""))
        assertTrue(first.contains(""""lossBps":125,"resets":1,"resetsTotal":1"""))
        assertTrue(first.contains(""""reassemblyTimeouts":1,"syncLosses":1,"fecRecoveredBlocks":1"""))
        meter.rendered(1, 1500)
        val next = meter.sample(2000)!!
        assertTrue(next.contains(""""maxSubmitGapMs":1400"""))
        assertTrue(next.contains(""""resets":0,"resetsTotal":1"""))
        assertTrue(next.contains(""""reassemblyTimeouts":0,"syncLosses":0,"fecRecoveredBlocks":0"""))
        meter.setLive(false)
        meter.setLive(true)
        meter.rendered(1, 2900)
        assertTrue(meter.sample(3000)!!.contains(""""maxSubmitGapMs":100"""))
        assertNull(VideoMeter(false, 0).sample(1000))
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
        // 90ms jitter should not falsely trigger reset
        assertNull(receiver.poll(100))
        assertFalse(receiver.requestReset(100))
        // After 250ms + size/1500 (~258ms) expires, loseSync triggers reset
        assertNull(receiver.poll(270))
        assertTrue(receiver.requestReset(270))
        assertFalse(receiver.requestReset(600))
        feed(packets(3), 601)
        assertNull(receiver.poll(601))
        feed(packets(4, true), 700)
        assertEquals(4, receiver.poll(700)!!.number)
        feed(packets(6), 720)
        assertNull(receiver.poll(980))
        assertFalse(receiver.requestReset(1000))
        assertTrue(receiver.requestReset(1170))
    }

    @Test fun normalJitterWithin250msRecoversWithoutReset() {
        feed(packets(0, true), 1)
        assertEquals(0, receiver.poll(1)!!.number)
        val p1 = packets(1)
        feed(p1.dropLast(4), 10)
        assertNull(receiver.poll(150))
        assertFalse(receiver.requestReset(150))
        feed(listOf(p1[p1.size - 4]), 160)
        assertEquals(1, receiver.poll(160)!!.number)
        assertFalse(receiver.requestReset(160))
    }

    @Test fun resetCooldownBacksOffAndResetsOnSync() {
        assertFalse(receiver.requestReset(899))
        assertTrue(receiver.requestReset(900))
        // Next reset allowed at 900 + 900 = 1800, which doubles cooldown to 1800ms
        assertFalse(receiver.requestReset(1799))
        assertTrue(receiver.requestReset(1800))
        // Next reset allowed at 1800 + 1800 = 3600, which doubles cooldown to 3600ms
        assertFalse(receiver.requestReset(3599))
        assertTrue(receiver.requestReset(3600))
        assertFalse(receiver.requestReset(7199))
        // Syncing on a fresh IDR resets cooldown back to 900ms
        feed(packets(0, true), 7200)
        assertEquals(0, receiver.poll(7200)!!.number)
        receiver.loseSync(7500)
        assertTrue(receiver.requestReset(7500))
        assertFalse(receiver.requestReset(8399))
        assertTrue(receiver.requestReset(8400))
    }

    @Test fun expiredOldIdrWhileUnsyncedDoesNotDropNewerArrivingIdr() {
        feed(packets(1, true).drop(6), 10)
        assertNull(receiver.poll(10))
        val newerIdr = packets(2, true)
        feed(newerIdr.take(5), 250)
        // At 280ms frame 1 expires, but frame 2 (arrived at 250ms) must survive.
        assertNull(receiver.poll(280))
        feed(newerIdr.drop(5), 290)
        assertEquals(2, receiver.poll(290)!!.number)
    }

    @Test fun sizeChangeSignalsImmediatelyOnNewIdrAndRejectsMismatchedPFrame() {
        feed(packets(0, true, width = 2048, height = 930), 1)
        assertEquals(VideoSize(2048, 930), receiver.poll(1)!!.size)
        assertNull(receiver.pollSizeChange())

        // Mismatched-size P-frame immediately loses sync without buffering
        feed(packets(1, key = false, width = 930, height = 2048), 20)
        assertNull(receiver.pollSizeChange())
        assertTrue(receiver.requestReset(20))

        // First shard of new-size IDR immediately signals pollSizeChange()
        val rotatedIdr = packets(2, key = true, width = 930, height = 2048)
        receiver.accept(rotatedIdr.first(), rotatedIdr.first().size, 50)
        assertEquals(VideoSize(930, 2048), receiver.pollSizeChange())
        assertNull(receiver.pollSizeChange())
        feed(rotatedIdr.drop(1), 60)
        val unit = receiver.poll(60)!!
        assertEquals(2, unit.number)
        assertEquals(VideoSize(930, 2048), unit.size)
    }

    @Test fun missingInitialKeyRetriesAndRejectsForeignOrMalformedPackets() {
        feed(packets(0, true).drop(6))
        assertNull(receiver.poll(100))
        assertFalse(receiver.requestReset(899))
        assertTrue(receiver.requestReset(900))
        assertFalse(receiver.requestReset(1799))
        assertTrue(receiver.requestReset(1800))
        assertFalse(receiver.requestReset(3599))
        val p = packets(2, true).first()
        assertNull(receiver.accept(p, 51, 1900))
        assertNull(receiver.accept(p.copyOf().apply { this[4] = 0 }, p.size, 1900))
        assertNull(receiver.accept(p.copyOf().apply { this[50] = 18 }, p.size, 1900))
        assertNull(receiver.accept(p.copyOf().apply { this[36] = 127 }, p.size, 1900))
        assertNull(receiver.poll(1900))
    }

    @Test fun nackTriggersForIdrMissingSixShardsRecoversAndRespectsLimits() {
        val idr = packets(10, key = true)
        // Drop first 6 shards of block base=0 (exceeds RS parity=5, so 9 shards remain, missing=1 for k=10).
        val firstBlock = idr.subList(0, 15)
        val tailBlock = idr.subList(15, idr.size)
        feed(firstBlock.drop(6), 100)
        // Too early and no higher base yet.
        assertTrue(receiver.pollNacks(144).isEmpty())
        // At +45ms, first NACK fires requesting 1 missing shard.
        val first = receiver.pollNacks(145)
        assertEquals(1, first.size)
        assertEquals(NackRequest(10, 0, listOf(0)), first[0])
        // Too soon for second NACK (< 75ms).
        assertTrue(receiver.pollNacks(219).isEmpty())
        // Second NACK fires at +75ms.
        val second = receiver.pollNacks(220)
        assertEquals(1, second.size)
        assertEquals(NackRequest(10, 0, listOf(0)), second[0])
        // Max 2 NACKs per block.
        assertTrue(receiver.pollNacks(300).isEmpty())

        // Supply the missing shard (index 0) and tail block -> full IDR assembles!
        receiver.accept(firstBlock[0], firstBlock[0].size, 230)
        feed(tailBlock, 230)
        val frame = receiver.poll(230)!!
        assertEquals(10, frame.number)
        assertArrayEquals(data, frame.data)
    }

    @Test fun nackSkipsNearExpiryAndPFrames() {
        val idr = packets(0, key = true)
        // Drop 6 shards of block 0 (expires = 10 + 250 + total/1500 = 268ms).
        feed(idr.subList(6, 15), 10)
        // When expires - now < 60 (now = 210 -> 58ms remaining), no NACK should be emitted.
        assertTrue(receiver.pollNacks(210).isEmpty())
        // Complete IDR to sync.
        feed(idr.subList(0, 6) + idr.subList(15, idr.size), 215)
        assertEquals(0, receiver.poll(215)!!.number)

        // P-frame missing 4 shards (> RS parity=3): must NEVER emit NACK.
        val pFrame = packets(1, key = false)
        feed(pFrame.subList(4, 13), 220)
        assertTrue(receiver.pollNacks(270).isEmpty())
        assertTrue(receiver.pollNacks(350).isEmpty())
    }

    @Test fun nackTriggersImmediatelyWhenHigherBaseArrives() {
        val idr = packets(5, key = true)
        feed(idr.subList(6, 15), 100)
        // Higher base block (base=10) arrives immediately at t=105 (< 45ms).
        feed(idr.subList(15, 16), 105)
        val reqs = receiver.pollNacks(105)
        assertTrue(reqs.any { it.number == 5 && it.base == 0 && it.indices == listOf(0) })
    }
}
