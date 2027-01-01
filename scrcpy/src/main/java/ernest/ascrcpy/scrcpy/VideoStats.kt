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
    val unsyncedSinceMs: Long? = null,
)

internal data class VideoSampleReport(
    val log: String,
    val abr: AbrSample,
)

internal class VideoMeter(
    udp: Boolean,
    private var start: Long = monotonicMs(),
    sessionNoOverride: Int? = null,
    private val onFirstRendered: (() -> Unit)? = null,
) {
    val sessionNo: Int? = if (udp) sessionNoOverride ?: nextSession.incrementAndGet() else null
    private var firstRenderedFired = false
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
        if (count > 0 && !firstRenderedFired) {
            firstRenderedFired = true
            onFirstRendered?.invoke()
        }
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

    @Synchronized fun sample(now: Long): String? = sampleDetailed(now)?.log

    @Synchronized fun sampleDetailed(now: Long): VideoSampleReport? {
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
        val receivedDelta = receivedPackets.getAndSet(0)
        val assembledDelta = assembledFrames.getAndSet(0)
        val nacksDelta = nacksSent.getAndSet(0)
        val timeoutsDelta = timeouts.getAndSet(0)
        val syncLossesDelta = syncLosses.getAndSet(0)
        val fecBlocksDelta = fecBlocks.getAndSet(0)
        val snapshot = link
        val packetAgeMs = snapshot?.let { now - it.lastPacketAtMs }
        val frameAgeMs = snapshot?.let { now - it.lastFrameAtMs }
        val recoveryAgeMs = snapshot?.recoveryStartedAtMs?.let { now - it }
        val synced = snapshot?.synced ?: false
        val unsyncedMs = if (synced || snapshot == null) 0L
        else snapshot.unsyncedSinceMs?.let { (now - it).coerceAtLeast(0L) } ?: (now - snapshot.lastFrameAtMs).coerceAtLeast(0L)
        val tsMs = System.currentTimeMillis()
        val log = """{"event":"videoStats","side":"phone","kind":"second","tsMs":$tsMs,"sessionNo":$sessionNo,"elapsedMs":$elapsed,"live":$live,""" +
            """"submittedBuffers":$submitted,"submittedBuffersPerSec":$fps,"maxSubmitGapMs":$gap,"lossBps":${stats.lossBps},"resets":$delta,"resetsTotal":$resetCount,""" +
            """"receivedPackets":$receivedDelta,"assembledFrames":$assembledDelta,"nacksSent":$nacksDelta,"invalidPackets":$invalid,""" +
            """"maxReceiveBlockMs":$receiveBlockMs,"maxNextLoopGapMs":$loopGapMs,""" +
            """"lastPacketAgeMs":$packetAgeMs,"lastFrameAgeMs":$frameAgeMs,""" +
            """"recoveryAgeMs":$recoveryAgeMs,"reassemblerSynced":${snapshot?.synced},""" +
            """"reassemblyTimeouts":$timeoutsDelta,"syncLosses":$syncLossesDelta,"fecRecoveredBlocks":$fecBlocksDelta}"""
        val abr = AbrSample(
            tsMs = now,
            live = live,
            lossBps = stats.lossBps,
            resetsDelta = delta,
            reassemblyTimeoutsDelta = timeoutsDelta,
            receivedPacketsDelta = receivedDelta,
            assembledFramesDelta = assembledDelta,
            synced = synced,
            unsyncedMs = unsyncedMs,
        )
        return VideoSampleReport(log = log, abr = abr)
    }

    private companion object {
        val nextSession = AtomicInteger()
    }
}
