package ernest.ascrcpy.scrcpy

import java.io.Closeable
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

internal fun monotonicMs() = System.nanoTime() / 1_000_000L

internal class UdpSession(val socket: DatagramSocket, val token: ByteArray, val key: String) : Closeable {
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
    private val reset: suspend () -> Unit,
) : VideoSource {
    private val packet = DatagramPacket(ByteArray(1201), 1201)
    private var lastPacket = clockMs()
    private val buffer = UdpReassembler(session.token, lastPacket)
    private var lastFrame = lastPacket
    private var reportTime = lastPacket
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
    }

    fun surfaceChanged(attached: Boolean): Boolean {
        if (attached) mode.compareAndSet(Mode.WAIT_SURFACE, Mode.DISCARD)
        else {
            mode.compareAndSet(Mode.DISCARD, Mode.WAIT_SURFACE)
            mode.compareAndSet(Mode.DRAIN, Mode.WAIT_SURFACE)
        }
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
            if (mode.compareAndSet(Mode.DISCARD, Mode.DRAIN)) return VideoEvent.DiscardDecoder
            if (mode.get() == Mode.DRAIN) {
                discardBacklog()
                if (!mode.compareAndSet(Mode.DRAIN, Mode.LIVE)) continue
                lastPacket = clockMs()
                lastFrame = lastPacket
                reportTime = lastPacket
                base = null
                span = 0
                received.clear()
                meter.lossBps = null
                buffer.restart(lastPacket)
            }
            val now = clockMs()
            if (invalidated.getAndSet(false)) buffer.loseSync(now)
            check(now - lastPacket < 6000) { "UDP video timeout" }
            check(!live || now - lastFrame < 15000) { "UDP keyframe recovery timeout" }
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
                lastFrame = now
                return VideoEvent.Frame(it)
            }
            if (live && buffer.requestReset(now)) {
                reset()
                meter.resets = (meter.resets ?: 0) + 1
            }
            packet.length = packet.data.size
            try {
                session.socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            val arrival = clockMs()
            buffer.accept(packet.data, packet.length, arrival, assemble = live)?.let {
                lastPacket = arrival
                record(it)
            }
        }
    }
}
