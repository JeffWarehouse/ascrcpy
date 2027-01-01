package ernest.ascrcpy.scrcpy

import kotlin.math.abs
import kotlin.math.min

/** Ordered ABR resolution/fps profiles used in UDP gateway mode when auto quality is enabled. */
internal enum class AbrLevel(
    val maxSize: Int,
    val videoBitRate: Int,
    val maxFps: Int,
) {
    L0(maxSize = 960, videoBitRate = 1_500_000, maxFps = 20),
    L1(maxSize = 1600, videoBitRate = 2_400_000, maxFps = 24),
    L2(maxSize = 1920, videoBitRate = 3_500_000, maxFps = 30),
    L3(maxSize = 0, videoBitRate = 5_000_000, maxFps = 60);

    fun applyTo(base: ScrcpyConfig): ScrcpyConfig = base.copy(
        maxSize = maxSize,
        videoBitRate = videoBitRate,
        maxFps = maxFps,
    )
}

internal data class AbrSample(
    val tsMs: Long,
    val live: Boolean,
    val lossBps: Int?,
    val resetsDelta: Int,
    val reassemblyTimeoutsDelta: Int,
    val receivedPacketsDelta: Int,
    val assembledFramesDelta: Int,
    val synced: Boolean,
    val unsyncedMs: Long,
)

internal sealed class AbrAction {
    /** Zero-restart dynamic encoder bitrate change via TYPE_SET_VIDEO_BITRATE. */
    data class SetBitRate(
        val fromBps: Int,
        val toBps: Int,
        val reason: String,
    ) : AbrAction()

    /** Fallback server restart when resolution tier itself must change. */
    data class RestartLevel(
        val fromLevel: AbrLevel,
        val toLevel: AbrLevel,
        val reason: String,
    ) : AbrAction()
}

/**
 * Dual-layer hybrid ABR state machine:
 * - Inner layer: 0ms in-place bitrate stepping via [AbrAction.SetBitRate] (preferred).
 * - Outer layer: resolution/fps restart via [AbrAction.RestartLevel] only at ladder boundaries.
 *
 * Uses a sliding average loss window for upgrades so single-second jitter does not reset progress,
 * and higher loss tolerance at/below 2.4 Mbps so inherent relay loss does not force bottom tier.
 */
internal class AdaptiveBitrateController(
    initialLevel: AbrLevel,
    private val bitrateDownCooldownMs: Long = DEFAULT_BITRATE_DOWN_COOLDOWN_MS,
    private val restartDownCooldownMs: Long = DEFAULT_RESTART_DOWN_COOLDOWN_MS,
) {
    var currentLevel: AbrLevel = initialLevel
        private set

    var currentBitRate: Int = nearestBitRate(initialLevel, initialLevel.videoBitRate)
        private set

    private var lastSampleTsMs: Long? = null
    private var highLossStreakSec = 0
    private val recentEvents = ArrayDeque<EventCount>()
    private val upgradeSamples = ArrayDeque<UpgradeSample>()
    private var lastDowngradeAtMs: Long? = null
    private var lastUpgradeAtMs: Long? = null
    private var lastUpgradeKey: String? = null
    private var lastLevelUpgradeAtMs: Long? = null
    private var lastLevelUpgradeKey: String? = null
    private val upgradeWindowMs = mutableMapOf<String, Long>()

    private data class EventCount(val tsMs: Long, val resets: Int, val timeouts: Int)
    private data class UpgradeSample(val tsMs: Long, val elapsedMs: Long, val lossBps: Int)

    fun resetForLevel(level: AbrLevel, nowMs: Long? = null) {
        currentLevel = level
        currentBitRate = nearestBitRate(level, level.videoBitRate)
        highLossStreakSec = 0
        recentEvents.clear()
        upgradeSamples.clear()
        lastSampleTsMs = nowMs
    }

    fun upgradeWindowFor(targetLevel: AbrLevel): Long =
        upgradeWindowMs[levelKey(targetLevel)] ?: BASE_UPGRADE_WINDOW_MS

    fun upgradeWindowForBitRate(maxSize: Int, bitRate: Int): Long =
        upgradeWindowMs[bitrateKey(maxSize, bitRate)] ?: BASE_UPGRADE_WINDOW_MS

    fun onSample(sample: AbrSample): AbrAction? {
        val elapsedMs = lastSampleTsMs?.let { (sample.tsMs - it).coerceIn(0L, MAX_SAMPLE_STEP_MS) } ?: DEFAULT_SAMPLE_STEP_MS
        lastSampleTsMs = sample.tsMs

        if (!sample.live) {
            highLossStreakSec = 0
            upgradeSamples.clear()
            return null
        }

        // Maintain sliding 10s window of resets and reassembly timeouts.
        if (sample.resetsDelta > 0 || sample.reassemblyTimeoutsDelta > 0) {
            recentEvents.addLast(
                EventCount(
                    tsMs = sample.tsMs,
                    resets = sample.resetsDelta.coerceAtLeast(0),
                    timeouts = sample.reassemblyTimeoutsDelta.coerceAtLeast(0),
                ),
            )
        }
        val windowStart = sample.tsMs - EVENT_WINDOW_MS
        while (recentEvents.isNotEmpty() && recentEvents.first().tsMs < windowStart) {
            recentEvents.removeFirst()
        }
        val recentResets = recentEvents.sumOf { it.resets }
        val recentTimeouts = recentEvents.sumOf { it.timeouts }

        val lossThreshold = if (currentBitRate > MID_BITRATE_THRESHOLD) {
            HIGH_LOSS_BPS
        } else {
            LOW_BITRATE_HIGH_LOSS_BPS
        }
        if (sample.lossBps != null && sample.lossBps >= lossThreshold) {
            highLossStreakSec++
        } else {
            highLossStreakSec = 0
        }

        // 1. Fast downgrade check: step bitrate down first, restart resolution only at the floor.
        val downgradeReason = when {
            highLossStreakSec >= HIGH_LOSS_STREAK_SECONDS -> "loss_high_${highLossStreakSec}s"
            recentResets >= RESET_THRESHOLD -> "resets_${recentResets}_10s"
            recentTimeouts >= TIMEOUT_THRESHOLD -> "timeouts_${recentTimeouts}_10s"
            !sample.synced && sample.unsyncedMs >= UNSYNCED_RESCUE_MS -> "unsynced_${sample.unsyncedMs}ms"
            else -> null
        }
        if (downgradeReason != null) {
            val ladder = ladderFor(currentLevel)
            val idx = ladder.indexOf(currentBitRate).coerceAtLeast(0)
            val elapsedSinceDown = lastDowngradeAtMs?.let { sample.tsMs - it } ?: Long.MAX_VALUE
            if (idx > 0 && elapsedSinceDown >= bitrateDownCooldownMs) {
                val fromBps = currentBitRate
                val toBps = ladder[idx - 1]
                recordPingPongIfRecent(bitrateKey(currentLevel, fromBps), sample.tsMs)
                lastDowngradeAtMs = sample.tsMs
                currentBitRate = toBps
                highLossStreakSec = 0
                recentEvents.clear()
                upgradeSamples.clear()
                return AbrAction.SetBitRate(fromBps = fromBps, toBps = toBps, reason = downgradeReason)
            }
            val downgradeTarget = nextDowngradeLevel(currentLevel)
            if (idx == 0 && downgradeTarget != null && elapsedSinceDown >= restartDownCooldownMs) {
                val from = currentLevel
                recordLevelPingPongIfRecent(levelKey(from), sample.tsMs)
                lastDowngradeAtMs = sample.tsMs
                resetForLevel(downgradeTarget, sample.tsMs)
                return AbrAction.RestartLevel(fromLevel = from, toLevel = downgradeTarget, reason = downgradeReason)
            }
        }

        // 2. Conservative upgrade check using a sliding average window over active synced traffic.
        val ladder = ladderFor(currentLevel)
        val idx = ladder.indexOf(currentBitRate).coerceAtLeast(0)
        val nextBitRate = ladder.getOrNull(idx + 1)
        val upgradeTarget = if (nextBitRate == null) nextUpgradeLevel(currentLevel) else null
        if (nextBitRate == null && upgradeTarget == null) {
            upgradeSamples.clear()
            return null
        }

        val isActiveSample = sample.receivedPacketsDelta >= MIN_ACTIVE_PACKETS &&
            sample.assembledFramesDelta > 0 &&
            sample.lossBps != null &&
            sample.synced &&
            sample.resetsDelta == 0 &&
            sample.reassemblyTimeoutsDelta == 0

        if (!isActiveSample) {
            upgradeSamples.clear()
            return null
        }

        val targetKey = if (nextBitRate != null) {
            bitrateKey(currentLevel, nextBitRate)
        } else {
            levelKey(upgradeTarget!!)
        }
        val requiredMs = upgradeWindowMs[targetKey] ?: BASE_UPGRADE_WINDOW_MS

        upgradeSamples.addLast(UpgradeSample(sample.tsMs, elapsedMs, sample.lossBps))
        var totalMs = upgradeSamples.sumOf { it.elapsedMs }
        while (upgradeSamples.size > 1 && totalMs - upgradeSamples.first().elapsedMs >= requiredMs) {
            totalMs -= upgradeSamples.removeFirst().elapsedMs
        }

        val elapsedSinceDown = lastDowngradeAtMs?.let { sample.tsMs - it } ?: Long.MAX_VALUE
        if (totalMs >= requiredMs &&
            recentResets == 0 &&
            recentTimeouts == 0 &&
            elapsedSinceDown >= requiredMs
        ) {
            val weightedLoss = upgradeSamples.sumOf { it.lossBps.toLong() * it.elapsedMs }
            val avgLossBps = (weightedLoss / totalMs).toInt()
            if (avgLossBps <= UPGRADE_AVG_LOSS_BPS) {
                upgradeSamples.clear()
                return if (nextBitRate != null) {
                    lastUpgradeAtMs = sample.tsMs
                    lastUpgradeKey = targetKey
                    val fromBps = currentBitRate
                    currentBitRate = nextBitRate
                    AbrAction.SetBitRate(
                        fromBps = fromBps,
                        toBps = nextBitRate,
                        reason = "stable_${requiredMs / 1000L}s_avg${avgLossBps}",
                    )
                } else {
                    lastLevelUpgradeAtMs = sample.tsMs
                    lastLevelUpgradeKey = targetKey
                    val from = currentLevel
                    val to = upgradeTarget!!
                    resetForLevel(to, sample.tsMs)
                    AbrAction.RestartLevel(
                        fromLevel = from,
                        toLevel = to,
                        reason = "stable_${requiredMs / 1000L}s_avg${avgLossBps}",
                    )
                }
            }
        }

        return null
    }

    private fun recordPingPongIfRecent(fromKey: String, nowMs: Long) {
        if (lastUpgradeAtMs != null && lastUpgradeKey == fromKey &&
            nowMs - lastUpgradeAtMs!! <= PING_PONG_WINDOW_MS
        ) {
            val current = upgradeWindowMs[fromKey] ?: BASE_UPGRADE_WINDOW_MS
            upgradeWindowMs[fromKey] = min(current * 2L, MAX_UPGRADE_WINDOW_MS)
        }
    }

    private fun recordLevelPingPongIfRecent(fromKey: String, nowMs: Long) {
        if (lastLevelUpgradeAtMs != null && lastLevelUpgradeKey == fromKey &&
            nowMs - lastLevelUpgradeAtMs!! <= LEVEL_PING_PONG_WINDOW_MS
        ) {
            val current = upgradeWindowMs[fromKey] ?: BASE_UPGRADE_WINDOW_MS
            upgradeWindowMs[fromKey] = min(current * 2L, MAX_UPGRADE_WINDOW_MS)
        }
    }

    companion object {
        const val DEFAULT_BITRATE_DOWN_COOLDOWN_MS = 4_000L
        const val DEFAULT_RESTART_DOWN_COOLDOWN_MS = 8_000L
        const val BASE_UPGRADE_WINDOW_MS = 20_000L
        const val MAX_UPGRADE_WINDOW_MS = 160_000L
        const val PING_PONG_WINDOW_MS = 15_000L
        const val LEVEL_PING_PONG_WINDOW_MS = 45_000L
        const val EVENT_WINDOW_MS = 10_000L
        const val MID_BITRATE_THRESHOLD = 2_400_000
        const val HIGH_LOSS_BPS = 1200
        const val LOW_BITRATE_HIGH_LOSS_BPS = 1800
        const val HIGH_LOSS_STREAK_SECONDS = 4
        const val RESET_THRESHOLD = 3
        const val TIMEOUT_THRESHOLD = 2
        const val UNSYNCED_RESCUE_MS = 6_000L
        const val UPGRADE_AVG_LOSS_BPS = 150
        const val MIN_ACTIVE_PACKETS = 40
        private const val DEFAULT_SAMPLE_STEP_MS = 1_000L
        private const val MAX_SAMPLE_STEP_MS = 2_000L

        val ULTRA_RES_BITRATES = intArrayOf(3_500_000, 5_000_000, 8_000_000, 12_000_000)
        val HIGH_RES_BITRATES = intArrayOf(2_400_000, 3_500_000, 4_500_000, 6_000_000, 8_000_000)
        val MID_RES_BITRATES = intArrayOf(1_200_000, 1_800_000, 2_400_000, 3_500_000)
        val LOW_RES_BITRATES = intArrayOf(1_000_000, 1_500_000, 2_000_000)

        private fun tierKey(level: AbrLevel): String = when (level) {
            AbrLevel.L0 -> "960"
            AbrLevel.L1 -> "1600"
            AbrLevel.L2 -> "1920"
            AbrLevel.L3 -> "orig"
        }

        private fun tierKeyForMaxSize(maxSize: Int): String = when {
            maxSize == 0 -> "orig"
            maxSize <= AbrLevel.L0.maxSize -> "960"
            maxSize <= AbrLevel.L1.maxSize -> "1600"
            else -> "1920"
        }

        private fun ladderFor(level: AbrLevel): IntArray = when (level) {
            AbrLevel.L0 -> LOW_RES_BITRATES
            AbrLevel.L1 -> MID_RES_BITRATES
            AbrLevel.L2 -> HIGH_RES_BITRATES
            AbrLevel.L3 -> ULTRA_RES_BITRATES
        }

        private fun nextDowngradeLevel(level: AbrLevel): AbrLevel? = when (level) {
            AbrLevel.L3 -> AbrLevel.L2
            AbrLevel.L2 -> AbrLevel.L1
            AbrLevel.L1 -> AbrLevel.L0
            AbrLevel.L0 -> null
        }

        private fun nextUpgradeLevel(level: AbrLevel): AbrLevel? = when (level) {
            AbrLevel.L0 -> AbrLevel.L1
            AbrLevel.L1 -> AbrLevel.L2
            AbrLevel.L2 -> AbrLevel.L3
            AbrLevel.L3 -> null
        }

        private fun nearestBitRate(level: AbrLevel, targetBps: Int): Int =
            ladderFor(level).minByOrNull { abs(it - targetBps) } ?: targetBps

        private fun bitrateKey(level: AbrLevel, bitRate: Int): String =
            "br:${tierKey(level)}:$bitRate"

        private fun bitrateKey(maxSize: Int, bitRate: Int): String =
            "br:${tierKeyForMaxSize(maxSize)}:$bitRate"

        private fun levelKey(level: AbrLevel): String = "lv:${level.name}"

        fun selectInitialLevel(probe: UdpProbeResult?): AbrLevel {
            if (probe == null) return AbrLevel.L2
            return when {
                probe.received == probe.total && probe.rttP95Ms < 25.0 -> AbrLevel.L3
                probe.received >= 98 && probe.rttP95Ms < 100.0 -> AbrLevel.L2
                probe.received >= 95 && probe.rttP95Ms < 160.0 -> AbrLevel.L1
                else -> AbrLevel.L0
            }
        }
    }
}
