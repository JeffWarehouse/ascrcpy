package ernest.ascrcpy.scrcpy

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun monotonicMs() = System.nanoTime() / 1_000_000L

internal class UdpSession(
    val socket: DatagramSocket,
    val token: ByteArray,
    val key: String,
    val probeResult: UdpProbeResult? = null,
) : Closeable {
    fun send(text: String) {
        val bytes = text.toByteArray()
        socket.send(DatagramPacket(bytes, bytes.size))
    }
    override fun close() = socket.close()
}

internal class UdpVideoSource(
    private val session: UdpSession,
    private val meter: VideoMeter = VideoMeter(true),
    private val clockMs: () -> Long = ::monotonicMs,
    private val trace: (String) -> Unit = {},
    private val reset: suspend () -> Unit,
) : VideoSource {
    private val packet = DatagramPacket(ByteArray(1201), 1201)
    private val alivePacket = "ALIVE ${session.key}".toByteArray(Charsets.US_ASCII)
    private var lastPacket = clockMs()
    private var lastLoopAt = lastPacket
    private val buffer = UdpReassembler(session.token, lastPacket, meter)
    private var lastFrame = lastPacket
    private var unsyncedSince: Long? = lastPacket
    private var reportTime = lastPacket
    private var recoveryStarted: Long? = null
    private var base: Int? = null
    private var span = 0
    private val received = mutableSetOf<Int>()

    init { session.socket.soTimeout = 20 }

    // Surface replacement can fail on the UI thread. Confine buffer mutation to next().
    private val invalidated = java.util.concurrent.atomic.AtomicBoolean()
    override fun lostReference() = invalidated.set(true)

    private enum class Mode { LIVE, HIDDEN, WAIT_SURFACE, DISCARD, DRAIN }
    private val mode = java.util.concurrent.atomic.AtomicReference(Mode.LIVE)
    val live get() = mode.get() == Mode.LIVE

    fun setVisible(visible: Boolean, attached: Boolean) {
        if (!visible) mode.set(Mode.HIDDEN)
        else mode.compareAndSet(Mode.HIDDEN, if (attached) Mode.DISCARD else Mode.WAIT_SURFACE)
        meter.setLive(live)
    }

    fun surfaceChanged(attached: Boolean): Boolean {
        if (attached) mode.compareAndSet(Mode.WAIT_SURFACE, Mode.DISCARD)
        else {
            mode.compareAndSet(Mode.DISCARD, Mode.WAIT_SURFACE)
            mode.compareAndSet(Mode.DRAIN, Mode.WAIT_SURFACE)
        }
        meter.setLive(live)
        return !live
    }

    // Single socket reader. Bound the drain even if incoming traffic never stops.
    private suspend fun discardBacklog() {
        val until = monotonicMs() + 40
        session.socket.soTimeout = 1
        try {
            while (monotonicMs() < until && mode.get() == Mode.DRAIN) {
                currentCoroutineContext().ensureActive()
                packet.length = packet.data.size
                session.socket.receive(packet)
            }
        } catch (_: SocketTimeoutException) {
            // Queue empty.
        } finally {
            session.socket.soTimeout = 20
        }
    }

    private fun record(seq: Int) {
        val start = base ?: seq.also { base = it }
        val delta = seq - start
        if (delta < 0) {
            if (delta <= -65536) {
                base = seq
                received.clear()
                span = 1
                received.add(seq)
            }
            return
        }
        if (delta >= 65536) {
            base = seq
            received.clear()
            span = 1
        } else span = maxOf(span, delta + 1)
        received.add(seq)
    }

    override suspend fun next(): VideoEvent {
        while (true) {
            currentCoroutineContext().ensureActive()
            val loopStarted = clockMs()
            meter.recordLoopGap(loopStarted - lastLoopAt)
            lastLoopAt = loopStarted
            if (mode.compareAndSet(Mode.DISCARD, Mode.DRAIN)) return VideoEvent.DiscardDecoder
            if (mode.get() == Mode.DRAIN) {
                discardBacklog()
                if (!mode.compareAndSet(Mode.DRAIN, Mode.LIVE)) continue
                meter.setLive(live)
                lastPacket = clockMs()
                lastFrame = lastPacket
                unsyncedSince = lastPacket
                recoveryStarted = null
                reportTime = lastPacket
                base = null
                span = 0
                received.clear()
                meter.lossBps = null
                buffer.restart(lastPacket)
            }
            val now = clockMs()
            if (invalidated.getAndSet(false)) buffer.loseSync(now)
            // A completely silent stream has no later sequence number to reveal the gap.
            // Do not tear down audio/control just because the reader was descheduled.
            if (live && now - lastPacket >= 2000 && recoveryStarted == null) {
                trace("no valid UDP packet for ${now - lastPacket}ms; requesting fresh IDR")
                recoveryStarted = now
                buffer.loseSync(now)
            }
            if (live) {
                if (buffer.isSynced) unsyncedSince = null
                else if (unsyncedSince == null) unsyncedSince = now
            }
            val recovery = recoveryStarted
            val unsynced = unsyncedSince
            check(!live || recovery == null || now - recovery < 6000) { "UDP video timeout" }
            check(live || now - lastPacket < 120000) { "UDP background timeout" }
            check(!live || unsynced == null || now - unsynced < 15000) { "UDP keyframe recovery timeout" }
            meter.updateLink(
                UdpLinkSnapshot(
                    lastPacketAtMs = lastPacket,
                    lastFrameAtMs = lastFrame,
                    recoveryStartedAtMs = recoveryStarted,
                    synced = buffer.isSynced,
                    unsyncedSinceMs = unsyncedSince,
                ),
            )
            if (now - reportTime >= 1000) {
                val loss = if (span == 0) 0 else 10000 * (span - received.size).coerceAtLeast(0) / span
                meter.lossBps = loss
                session.send("REPORT ${session.key} $loss")
                reportTime = now
                if (span > 0) {
                    base = base?.plus(span)
                    span = 0
                    received.clear()
                }
            }
            if (live) buffer.pollSizeChange()?.let { return VideoEvent.Size(it) }
            if (live) buffer.poll(now)?.let {
                meter.assembledFrames.incrementAndGet()
                lastFrame = now
                unsyncedSince = null
                return VideoEvent.Frame(it)
            }
            if (live) {
                for (req in buffer.pollNacks(now)) {
                    try {
                        session.send("NACK ${session.key} ${req.number.toUInt()} ${req.base} ${req.indices.joinToString(",")}")
                        meter.nacksSent.incrementAndGet()
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        // Best-effort NACK; do not tear down the video loop on transient send failures.
                    }
                }
            }
            if (live && buffer.requestReset(now)) {
                reset()
                meter.resets = (meter.resets ?: 0) + 1
            }
            packet.length = packet.data.size
            val receiveStarted = clockMs()
            try {
                session.socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                meter.recordReceiveBlock(clockMs() - receiveStarted)
                continue
            }
            val arrival = clockMs()
            meter.recordReceiveBlock(arrival - receiveStarted)
            if (isAlivePacket(packet.data, packet.length)) {
                if (recoveryStarted != null) trace("UDP packets resumed after ${arrival - lastPacket}ms")
                recoveryStarted = null
                lastPacket = arrival
                continue
            }
            buffer.accept(packet.data, packet.length, arrival, assemble = live)?.let {
                if (recoveryStarted != null) trace("UDP packets resumed after ${arrival - lastPacket}ms")
                recoveryStarted = null
                lastPacket = arrival
                meter.receivedPackets.incrementAndGet()
                record(it)
            }
        }
    }

    private fun isAlivePacket(data: ByteArray, length: Int): Boolean {
        if (length != alivePacket.size) return false
        for (i in 0 until length) {
            if (data[i] != alivePacket[i]) return false
        }
        return true
    }
}
