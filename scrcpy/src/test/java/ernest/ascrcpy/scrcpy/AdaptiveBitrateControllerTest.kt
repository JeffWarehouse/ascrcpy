package ernest.ascrcpy.scrcpy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveBitrateControllerTest {
    private fun sample(
        tsMs: Long,
        live: Boolean = true,
        lossBps: Int? = 0,
        resetsDelta: Int = 0,
        reassemblyTimeoutsDelta: Int = 0,
        receivedPacketsDelta: Int = 100,
        assembledFramesDelta: Int = 20,
        synced: Boolean = true,
        unsyncedMs: Long = 0L,
    ) = AbrSample(
        tsMs = tsMs,
        live = live,
        lossBps = lossBps,
        resetsDelta = resetsDelta,
        reassemblyTimeoutsDelta = reassemblyTimeoutsDelta,
        receivedPacketsDelta = receivedPacketsDelta,
        assembledFramesDelta = assembledFramesDelta,
        synced = synced,
        unsyncedMs = unsyncedMs,
    )

    @Test
    fun selectsInitialLevelFromProbeResult() {
        assertEquals(AbrLevel.L3, AdaptiveBitrateController.selectInitialLevel(UdpProbeResult(100, 100, 12.0)))
        assertEquals(AbrLevel.L2, AdaptiveBitrateController.selectInitialLevel(UdpProbeResult(100, 100, 25.0)))
        assertEquals(AbrLevel.L2, AdaptiveBitrateController.selectInitialLevel(UdpProbeResult(98, 100, 99.9)))
        assertEquals(AbrLevel.L1, AdaptiveBitrateController.selectInitialLevel(UdpProbeResult(97, 100, 50.0)))
        assertEquals(AbrLevel.L1, AdaptiveBitrateController.selectInitialLevel(UdpProbeResult(100, 100, 100.0)))
        assertEquals(AbrLevel.L1, AdaptiveBitrateController.selectInitialLevel(UdpProbeResult(95, 100, 159.9)))
        assertEquals(AbrLevel.L0, AdaptiveBitrateController.selectInitialLevel(UdpProbeResult(94, 100, 20.0)))
        assertEquals(AbrLevel.L0, AdaptiveBitrateController.selectInitialLevel(UdpProbeResult(98, 100, 160.0)))
        assertEquals(AbrLevel.L0, AdaptiveBitrateController.selectInitialLevel(UdpProbeResult(0, 100, Double.POSITIVE_INFINITY)))
        assertEquals(AbrLevel.L2, AdaptiveBitrateController.selectInitialLevel(null))
    }

    @Test
    fun stepsBitRateDownWithZeroRestartAndFourSecondCooldown() {
        val abr = AdaptiveBitrateController(AbrLevel.L3)
        assertEquals(0, abr.currentLevel.maxSize)
        assertEquals(5_000_000, abr.currentBitRate)
        assertEquals(60, abr.currentLevel.maxFps)
        assertNull(abr.onSample(sample(1_000, lossBps = 1200)))
        assertNull(abr.onSample(sample(2_000, lossBps = 1500)))
        assertNull(abr.onSample(sample(3_000, lossBps = 2000)))
        val down1 = abr.onSample(sample(4_000, lossBps = 1200))
        assertEquals(AbrAction.SetBitRate(5_000_000, 3_500_000, "loss_high_4s"), down1)
        assertEquals(AbrLevel.L3, abr.currentLevel)
        assertEquals(3_500_000, abr.currentBitRate)

        // 4s cooldown blocks until ts=8_000, then at L3 floor restarts to L2 (1920p / 3.5M).
        for (sec in 5..11) {
            assertNull(abr.onSample(sample(sec * 1_000L, lossBps = 2500)))
        }
        val restart = abr.onSample(sample(12_000L, lossBps = 2500))
        assertEquals(AbrAction.RestartLevel(AbrLevel.L3, AbrLevel.L2, "loss_high_8s"), restart)
        assertEquals(AbrLevel.L2, abr.currentLevel)
        assertEquals(3_500_000, abr.currentBitRate)
    }

    @Test
    fun lowAndMidBitRateIgnoresInherentTenPercentLossButRespondsToSevereLossOrStalls() {
        val abr = AdaptiveBitrateController(AbrLevel.L1)
        assertEquals(2_400_000, abr.currentBitRate)
        // 10% (1000 bps) and even 17% (1700 bps) do not trigger downgrade at <= 2.4 Mbps.
        for (sec in 1..20) {
            assertNull(abr.onSample(sample(sec * 1_000L, lossBps = 1000)))
        }
        for (sec in 21..30) {
            assertNull(abr.onSample(sample(sec * 1_000L, lossBps = 1700)))
        }
        assertEquals(2_400_000, abr.currentBitRate)

        // Sustained >= 1800 bps for 4s triggers bitrate step down.
        assertNull(abr.onSample(sample(31_000, lossBps = 1800)))
        assertNull(abr.onSample(sample(32_000, lossBps = 1800)))
        assertNull(abr.onSample(sample(33_000, lossBps = 1800)))
        assertEquals(
            AbrAction.SetBitRate(2_400_000, 1_800_000, "loss_high_4s"),
            abr.onSample(sample(34_000, lossBps = 1800)),
        )

        // Real stalls (2 timeouts in 10s) also downgrade even with 0 loss.
        assertNull(abr.onSample(sample(36_000, lossBps = 0, reassemblyTimeoutsDelta = 1)))
        val stallDown = abr.onSample(sample(38_000, lossBps = 0, reassemblyTimeoutsDelta = 1))
        assertEquals(AbrAction.SetBitRate(1_800_000, 1_200_000, "timeouts_2_10s"), stallDown)
    }

    @Test
    fun restartsToLowResolutionOnlyAfterReachingHighResMinimumBitRate() {
        val abr = AdaptiveBitrateController(AbrLevel.L1) // 2.4M
        // 2.4M -> 1.8M
        assertEquals(AbrAction.SetBitRate(2_400_000, 1_800_000, "timeouts_2_10s"), abr.onSample(sample(1_000, reassemblyTimeoutsDelta = 2)))
        // 1.8M -> 1.2M (4s cooldown)
        assertNull(abr.onSample(sample(4_000, reassemblyTimeoutsDelta = 2)))
        assertEquals(AbrAction.SetBitRate(1_800_000, 1_200_000, "timeouts_4_10s"), abr.onSample(sample(5_000, reassemblyTimeoutsDelta = 2)))
        // Already at 1.2M floor; restart cooldown is 8s from last downgrade (ts=5_000 -> ts=13_000).
        for (sec in 6..12) {
            assertNull(abr.onSample(sample(sec * 1_000L, lossBps = 2500)))
        }
        val restart = abr.onSample(sample(13_000L, lossBps = 2500))
        assertEquals(AbrAction.RestartLevel(AbrLevel.L1, AbrLevel.L0, "loss_high_8s"), restart)
        assertEquals(AbrLevel.L0, abr.currentLevel)
        assertEquals(1_500_000, abr.currentBitRate)

        // From L0 1.5M can still drop to 1.0M, then never below L0 1.0M.
        assertEquals(
            AbrAction.SetBitRate(1_500_000, 1_000_000, "timeouts_2_10s"),
            abr.onSample(sample(22_000L, reassemblyTimeoutsDelta = 2)),
        )
        for (sec in 23..50) {
            assertNull(
                abr.onSample(
                    sample(sec * 1_000L, lossBps = 5000, resetsDelta = 5, reassemblyTimeoutsDelta = 5, synced = false, unsyncedMs = 10_000),
                ),
            )
        }
        assertEquals(AbrLevel.L0, abr.currentLevel)
        assertEquals(1_000_000, abr.currentBitRate)
    }

    @Test
    fun upgradesOnTwentySecondAverageWithoutResettingOnSingleJitterSecond() {
        val abr = AdaptiveBitrateController(AbrLevel.L1) // 2.4M
        for (sec in 1..19) {
            // One noisy second at 800 bps should not wipe the window; avg = 800/20 = 40 <= 150.
            val loss = if (sec == 10) 800 else 0
            assertNull(abr.onSample(sample(sec * 1_000L, lossBps = loss)))
        }
        val up = abr.onSample(sample(20_000L, lossBps = 0))
        assertEquals(AbrAction.SetBitRate(2_400_000, 3_500_000, "stable_20s_avg40"), up)
        assertEquals(3_500_000, abr.currentBitRate)
    }

    @Test
    fun upgradesResolutionFromLowTierAfterReachingMaxLowResBitRate() {
        val abr = AdaptiveBitrateController(AbrLevel.L0) // 960p, 1.5M
        for (sec in 1..19) assertNull(abr.onSample(sample(sec * 1_000L, lossBps = 0)))
        assertEquals(
            AbrAction.SetBitRate(1_500_000, 2_000_000, "stable_20s_avg0"),
            abr.onSample(sample(20_000L, lossBps = 0)),
        )
        for (sec in 21..39) assertNull(abr.onSample(sample(sec * 1_000L, lossBps = 0)))
        val restartUp = abr.onSample(sample(40_000L, lossBps = 0))
        assertEquals(AbrAction.RestartLevel(AbrLevel.L0, AbrLevel.L1, "stable_20s_avg0"), restartUp)
        assertEquals(AbrLevel.L1, abr.currentLevel)
        assertEquals(2_400_000, abr.currentBitRate)
    }

    @Test
    fun doesNotUpgradeOnStaticLowTrafficFrames() {
        val abr = AdaptiveBitrateController(AbrLevel.L1)
        for (sec in 1..60) {
            assertNull(abr.onSample(sample(sec * 1_000L, lossBps = 0, receivedPacketsDelta = 0, assembledFramesDelta = 0)))
        }
        for (sec in 61..100) {
            assertNull(abr.onSample(sample(sec * 1_000L, lossBps = 0, receivedPacketsDelta = 39, assembledFramesDelta = 1)))
        }
        assertEquals(2_400_000, abr.currentBitRate)
    }

    @Test
    fun downgradesOnRecentResetsAndUnsyncedRescue() {
        val byResets = AdaptiveBitrateController(AbrLevel.L2)
        assertNull(byResets.onSample(sample(1_000, resetsDelta = 1)))
        assertNull(byResets.onSample(sample(5_000, resetsDelta = 1)))
        val resetAction = byResets.onSample(sample(11_000, resetsDelta = 1)) as AbrAction.SetBitRate
        assertEquals(2_400_000, resetAction.toBps)
        assertTrue(resetAction.reason.startsWith("resets_"))

        val oldReset = AdaptiveBitrateController(AbrLevel.L2)
        assertNull(oldReset.onSample(sample(1_000, resetsDelta = 2)))
        assertNull(oldReset.onSample(sample(12_000, resetsDelta = 1)))

        val unsynced = AdaptiveBitrateController(AbrLevel.L2)
        assertNull(unsynced.onSample(sample(5_000, synced = false, unsyncedMs = 5_999)))
        assertEquals(
            AbrAction.SetBitRate(3_500_000, 2_400_000, "unsynced_6000ms"),
            unsynced.onSample(sample(6_000, synced = false, unsyncedMs = 6_000)),
        )
    }

    @Test
    fun pingPongBackoffDoublesBitRateUpgradeWindowUpTo160Seconds() {
        val abr = AdaptiveBitrateController(AbrLevel.L1) // 2.4M
        for (sec in 1..20) abr.onSample(sample(sec * 1_000L))
        assertEquals(3_500_000, abr.currentBitRate)

        // Downgrade within 15s (ts=25s) -> 3.5M window doubles to 40s.
        assertEquals(2_400_000, (abr.onSample(sample(25_000L, reassemblyTimeoutsDelta = 2)) as AbrAction.SetBitRate).toBps)
        assertEquals(40_000L, abr.upgradeWindowForBitRate(AbrLevel.L1.maxSize, 3_500_000))

        // Wait 40s clean active traffic (ts=26..65).
        for (sec in 26..64) assertNull(abr.onSample(sample(sec * 1_000L)))
        assertEquals(3_500_000, (abr.onSample(sample(65_000L)) as AbrAction.SetBitRate).toBps)

        // Downgrade again -> 80s.
        assertEquals(2_400_000, (abr.onSample(sample(70_000L, reassemblyTimeoutsDelta = 2)) as AbrAction.SetBitRate).toBps)
        assertEquals(80_000L, abr.upgradeWindowForBitRate(AbrLevel.L1.maxSize, 3_500_000))

        for (sec in 71..150) abr.onSample(sample(sec * 1_000L))
        assertEquals(3_500_000, abr.currentBitRate)
        assertEquals(2_400_000, (abr.onSample(sample(155_000L, reassemblyTimeoutsDelta = 2)) as AbrAction.SetBitRate).toBps)
        assertEquals(160_000L, abr.upgradeWindowForBitRate(AbrLevel.L1.maxSize, 3_500_000))

        for (sec in 156..315) abr.onSample(sample(sec * 1_000L))
        assertEquals(3_500_000, abr.currentBitRate)
        assertEquals(2_400_000, (abr.onSample(sample(320_000L, reassemblyTimeoutsDelta = 2)) as AbrAction.SetBitRate).toBps)
        assertEquals(160_000L, abr.upgradeWindowForBitRate(AbrLevel.L1.maxSize, 3_500_000))
    }

    @Test
    fun resetsHighLossStreakWhenLossDropsBelowThreshold() {
        val abr = AdaptiveBitrateController(AbrLevel.L3)
        assertNull(abr.onSample(sample(1_000, lossBps = 1500)))
        assertNull(abr.onSample(sample(2_000, lossBps = 1500)))
        assertNull(abr.onSample(sample(3_000, lossBps = 1500)))
        assertNull(abr.onSample(sample(4_000, lossBps = 1199)))
        assertNull(abr.onSample(sample(5_000, lossBps = 1500)))
        assertNull(abr.onSample(sample(6_000, lossBps = 1500)))
        assertNull(abr.onSample(sample(7_000, lossBps = 1500)))
        assertEquals(3_500_000, (abr.onSample(sample(8_000, lossBps = 1500)) as AbrAction.SetBitRate).toBps)
    }

    @Test
    fun upgradesFromL1ToL2ThenThroughOriginalToTwelveMbpsCeiling() {
        val abr = AdaptiveBitrateController(AbrLevel.L1) // 1600p / 2.4M
        var ts = 0L
        fun advanceClean(seconds: Long): AbrAction? {
            var last: AbrAction? = null
            repeat(seconds.toInt()) {
                ts += 1_000L
                last = abr.onSample(sample(ts, lossBps = 0))
            }
            return last
        }

        // L1: 2.4M -> 3.5M -> RestartLevel(L1, L2) (1920p / 3.5M / 30fps)
        assertEquals(AbrAction.SetBitRate(2_400_000, 3_500_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.RestartLevel(AbrLevel.L1, AbrLevel.L2, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrLevel.L2, abr.currentLevel)
        assertEquals(1920, abr.currentLevel.maxSize)
        assertEquals(3_500_000, abr.currentBitRate)
        assertEquals(30, abr.currentLevel.maxFps)

        // L2: 3.5M -> 4.5M -> 6M -> 8M -> RestartLevel(L2, L3)
        assertEquals(AbrAction.SetBitRate(3_500_000, 4_500_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.SetBitRate(4_500_000, 6_000_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.SetBitRate(6_000_000, 8_000_000, "stable_20s_avg0"), advanceClean(20))
        val toL3 = advanceClean(20)
        assertEquals(AbrAction.RestartLevel(AbrLevel.L2, AbrLevel.L3, "stable_20s_avg0"), toL3)
        assertEquals(AbrLevel.L3, abr.currentLevel)
        assertEquals(0, abr.currentLevel.maxSize)
        assertEquals(5_000_000, abr.currentBitRate)
        assertEquals(60, abr.currentLevel.maxFps)

        // L3 (maxSize=0 must NOT be misclassified as L0): 5M -> 8M -> 12M, then capped at 12M.
        assertEquals(AbrAction.SetBitRate(5_000_000, 8_000_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.SetBitRate(8_000_000, 12_000_000, "stable_20s_avg0"), advanceClean(20))
        assertNull(advanceClean(40))
        assertEquals(AbrLevel.L3, abr.currentLevel)
        assertEquals(12_000_000, abr.currentBitRate)
    }

    @Test
    fun l2AtFloorIgnoresBackgroundLossAndDropsToL1OnSevereLossOrTimeouts() {
        val abr = AdaptiveBitrateController(AbrLevel.L2) // 1920p / 3.5M
        assertEquals(
            AbrAction.SetBitRate(3_500_000, 2_400_000, "timeouts_2_10s"),
            abr.onSample(sample(1_000, reassemblyTimeoutsDelta = 2)),
        )
        // 10-17% background loss is tolerated at 2.4 Mbps on 1920p.
        for (sec in 2..20) {
            assertNull(abr.onSample(sample(sec * 1_000L, lossBps = 1000)))
        }
        for (sec in 21..30) {
            assertNull(abr.onSample(sample(sec * 1_000L, lossBps = 1700)))
        }
        assertEquals(AbrLevel.L2, abr.currentLevel)
        assertEquals(2_400_000, abr.currentBitRate)

        // Sustained >= 1800 bps drops L2 -> L1 (1600p / 2.4M / 24fps).
        assertNull(abr.onSample(sample(31_000, lossBps = 1800)))
        assertNull(abr.onSample(sample(32_000, lossBps = 1800)))
        assertNull(abr.onSample(sample(33_000, lossBps = 1800)))
        assertEquals(
            AbrAction.RestartLevel(AbrLevel.L2, AbrLevel.L1, "loss_high_4s"),
            abr.onSample(sample(34_000, lossBps = 1800)),
        )
        assertEquals(AbrLevel.L1, abr.currentLevel)
        assertEquals(2_400_000, abr.currentBitRate)
    }

    @Test
    fun downgradesL3ToL2AndDoublesLevelUpgradeWindowOnRollbackWithin45Seconds() {
        val abr = AdaptiveBitrateController(AbrLevel.L2) // 1920p / 3.5M
        var ts = 0L
        fun advanceClean(seconds: Long): AbrAction? {
            var last: AbrAction? = null
            repeat(seconds.toInt()) {
                ts += 1_000L
                val action = abr.onSample(sample(ts, lossBps = 0))
                if (action != null) last = action
            }
            return last
        }

        fun failDownL3ToL2(): AbrAction.RestartLevel {
            // 5M -> 3.5M (ts + 1s)
            ts += 1_000L
            assertEquals(
                AbrAction.SetBitRate(5_000_000, 3_500_000, "timeouts_2_10s"),
                abr.onSample(sample(ts, reassemblyTimeoutsDelta = 2)),
            )
            // 3.5M -> RestartLevel(L3, L2) (8s cooldown; total 9s <= 45s)
            repeat(7) {
                ts += 1_000L
                assertNull(abr.onSample(sample(ts, lossBps = 2500)))
            }
            ts += 1_000L
            return abr.onSample(sample(ts, lossBps = 2500)) as AbrAction.RestartLevel
        }

        // Reach L3 from L2: 3.5M -> 4.5M -> 6M -> 8M -> L3
        assertEquals(AbrAction.SetBitRate(3_500_000, 4_500_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.SetBitRate(4_500_000, 6_000_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.SetBitRate(6_000_000, 8_000_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.RestartLevel(AbrLevel.L2, AbrLevel.L3, "stable_20s_avg0"), advanceClean(20))

        // First rollback within 45s doubles L3 window: 20s -> 40s.
        assertEquals(AbrAction.RestartLevel(AbrLevel.L3, AbrLevel.L2, "loss_high_8s"), failDownL3ToL2())
        assertEquals(AbrLevel.L2, abr.currentLevel)
        assertEquals(3_500_000, abr.currentBitRate)
        assertEquals(40_000L, abr.upgradeWindowFor(AbrLevel.L3))

        // Second cycle -> 80s.
        assertEquals(AbrAction.SetBitRate(3_500_000, 4_500_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.SetBitRate(4_500_000, 6_000_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.SetBitRate(6_000_000, 8_000_000, "stable_20s_avg0"), advanceClean(20))
        assertNull(advanceClean(39))
        assertEquals(AbrAction.RestartLevel(AbrLevel.L2, AbrLevel.L3, "stable_40s_avg0"), advanceClean(1))
        assertEquals(AbrAction.RestartLevel(AbrLevel.L3, AbrLevel.L2, "loss_high_8s"), failDownL3ToL2())
        assertEquals(80_000L, abr.upgradeWindowFor(AbrLevel.L3))

        // Third cycle -> 160s.
        assertEquals(AbrAction.SetBitRate(3_500_000, 4_500_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.SetBitRate(4_500_000, 6_000_000, "stable_20s_avg0"), advanceClean(20))
        assertEquals(AbrAction.SetBitRate(6_000_000, 8_000_000, "stable_20s_avg0"), advanceClean(20))
        assertNull(advanceClean(79))
        assertEquals(AbrAction.RestartLevel(AbrLevel.L2, AbrLevel.L3, "stable_80s_avg0"), advanceClean(1))
        assertEquals(AbrAction.RestartLevel(AbrLevel.L3, AbrLevel.L2, "loss_high_8s"), failDownL3ToL2())
        assertEquals(160_000L, abr.upgradeWindowFor(AbrLevel.L3))
    }
}
