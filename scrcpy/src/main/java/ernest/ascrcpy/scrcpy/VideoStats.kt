package ernest.ascrcpy.scrcpy

import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Output buffers submitted for rendering per second. Loss is the UDP REPORT value in basis points. */
data class VideoStats(val fps: Int, val lossBps: Int?, val resets: Int?)

internal data class UdpLinkSnapshot(
    val lastPacketAtMs: Long,
    val lastFrameAtMs: Long,
    val recoveryStartedAtMs: Long?,
    val synced: Boolean,
)

internal class VideoMeter(udp: Boolean, private var start: Long = monotonicMs()) {
    private val sessionNo = if (udp) nextSession.incrementAndGet() else null
    val timeouts = AtomicInteger()
    val syncLosses = AtomicInteger()
    val fecBlocks = AtomicInteger()
    val assembledFrames = AtomicInteger()
    val receivedPackets = AtomicInteger()
    val nacksSent = AtomicInteger()
    private val invalidPackets = AtomicInteger()
    private val maxReceiveBlockMs = AtomicLong()
    private val maxLoopGapMs = AtomicLong()
    @Volatile private var link: UdpLinkSnapshot? = null
    private var previousResets = 0
    private var lastSubmit: Long? = null
    private var maxGap = 0L
    private var live = true
    private val rendered = AtomicInteger()
    @Volatile var lossBps: Int? = null
    @Volatile var resets = if (udp) 0 else null
    private val current = MutableStateFlow(VideoStats(0, null, resets))
    val stats = current.asStateFlow()

    // Measure gaps between nonempty output drains, including an ongoing stall.
    // Never bridge a background pause or count startup as a stalled frame.
    @Synchronized fun setLive(value: Boolean) {
        if (!value) lastSubmit = null
        live = value
    }

    @Synchronized fun rendered(count: Int, now: Long = monotonicMs()) {
        rendered.addAndGet(count)
        if (sessionNo == null || !live || count <= 0) return
        lastSubmit?.let { maxGap = maxOf(maxGap, now - it) }
        lastSubmit = now
    }

    fun recordInvalidPacket() {
        invalidPackets.incrementAndGet()
    }

    fun recordReceiveBlock(blockedMs: Long) {
        maxReceiveBlockMs.accumulateAndGet(blockedMs) { current, candidate -> maxOf(current, candidate) }
    }

    fun recordLoopGap(gapMs: Long) {
        maxLoopGapMs.accumulateAndGet(gapMs) { current, candidate -> maxOf(current, candidate) }
    }

    fun updateLink(snapshot: UdpLinkSnapshot) {
        link = snapshot
    }

    @Synchronized fun sample(now: Long): String? {
        val elapsed = now - start
        if (elapsed <= 0) return null
        val submitted = rendered.getAndSet(0)
        val fps = ((submitted * 1000L + elapsed / 2) / elapsed).toInt()
        current.value = VideoStats(fps, lossBps, resets)
        start = now
        if (sessionNo == null) return null
        val stats = current.value
        val resetCount = stats.resets ?: 0
        val delta = resetCount - previousResets
        previousResets = resetCount
        val gap = lastSubmit?.let { maxOf(maxGap, now - it) } ?: maxGap
        maxGap = 0
        val receiveBlockMs = maxReceiveBlockMs.getAndSet(0)
        val loopGapMs = maxLoopGapMs.getAndSet(0)
        val invalid = invalidPackets.getAndSet(0)
        val snapshot = link
        val packetAgeMs = snapshot?.let { now - it.lastPacketAtMs }
        val frameAgeMs = snapshot?.let { now - it.lastFrameAtMs }
        val recoveryAgeMs = snapshot?.recoveryStartedAtMs?.let { now - it }
        return """{"event":"videoStats","side":"phone","kind":"second","tsMs":${System.currentTimeMillis()},"sessionNo":$sessionNo,"elapsedMs":$elapsed,"live":$live,""" +
            """"submittedBuffers":$submitted,"submittedBuffersPerSec":$fps,"maxSubmitGapMs":$gap,"lossBps":${stats.lossBps},"resets":$delta,"resetsTotal":$resetCount,""" +
            """"receivedPackets":${receivedPackets.getAndSet(0)},"assembledFrames":${assembledFrames.getAndSet(0)},"nacksSent":${nacksSent.getAndSet(0)},"invalidPackets":$invalid,""" +
            """"maxReceiveBlockMs":$receiveBlockMs,"maxNextLoopGapMs":$loopGapMs,""" +
            """"lastPacketAgeMs":$packetAgeMs,"lastFrameAgeMs":$frameAgeMs,""" +
            """"recoveryAgeMs":$recoveryAgeMs,"reassemblerSynced":${snapshot?.synced},""" +
            """"reassemblyTimeouts":${timeouts.getAndSet(0)},"syncLosses":${syncLosses.getAndSet(0)},"fecRecoveredBlocks":${fecBlocks.getAndSet(0)}}"""
    }

    private companion object {
        val nextSession = AtomicInteger()
    }
}
