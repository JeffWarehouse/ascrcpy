package ernest.ascrcpy.scrcpy

import org.junit.Assert.*
import org.junit.Test

class AudioLatencyTest {
    private fun sample(mapped: Long, config: Boolean = false) =
        TimedAac(AudioStreamReader.Packet(byteArrayOf(), 0, config), mapped, mapped)

    @Test fun burstAfterStallDropsOldAudioAcrossDifferentClocks() {
        val timeline = AudioTimeline()
        val remote = 9_000_000_000L
        timeline.map(remote, 0)
        val dropped = (1..42).count {
            sample(timeline.map(remote + it * 21_333L, 900_000)).stale(900_000)
        }
        assertEquals(35, dropped)
        assertFalse(sample(timeline.map(remote + 920_000, 920_000)).stale(920_000))
    }

    @Test fun backwardPtsAndLargeJumpResetBaseline() {
        val timeline = AudioTimeline()
        timeline.map(100, 100)
        assertEquals(800_000L, timeline.map(10, 800_000))
        assertEquals(9_000_000L, timeline.map(6_000_000, 9_000_000))
    }

    @Test fun persistentPathChangeDoesNotMuteForever() {
        val timeline = AudioTimeline()
        timeline.map(0, 0)
        assertTrue(sample(timeline.map(20_000, 320_000)).stale(320_000))
        assertEquals(1_820_000L, timeline.map(1_520_000, 1_820_000))
    }

    @Test fun ageLimitExemptsConfiguration() {
        assertFalse(sample(0).stale(149_999))
        assertTrue(sample(0).stale(150_000))
        assertFalse(sample(0, true).stale(900_000))
    }

    @Test fun slowConsumerRetainsLatestFive() {
        var drops = 0
        val pending = audioQueue { drops++ }
        repeat(12) { assertTrue(pending.trySend(sample(it.toLong())).isSuccess) }
        assertEquals(7, drops)
        assertEquals((7L..11L).toList(), List(5) { pending.tryReceive().getOrThrow().mappedUs })
        pending.close()
    }

    @Test fun stereoHeadAndFlush() {
        val pcm = PcmBacklog(48_000, 4)
        pcm.wrote(19_200)
        assertEquals(50_000L, pcm.queuedUs(2400))
        pcm.flushed()
        pcm.wrote(1920)
        assertEquals(10_000L, pcm.queuedUs(2400))
        assertEquals(5_000L, pcm.queuedUs(240))
    }

    @Test fun unsignedHeadWrap() {
        val pcm = PcmBacklog(48_000, 4)
        repeat(16) { pcm.wrote(1 shl 30) }
        assertEquals(1000L, pcm.queuedUs(-48))
        pcm.wrote(384)
        assertEquals(1000L, pcm.queuedUs(48))
    }

    @Test fun backlogLimitIncludesPriorDelay() {
        assertTrue(PcmBacklog.overloaded(0, 120_000))
        assertTrue(PcmBacklog.overloaded(130_000, 50_000))
        assertFalse(PcmBacklog.overloaded(120_000, 50_000))
        assertFalse(PcmBacklog.overloaded(200_000, 0))
    }
}
