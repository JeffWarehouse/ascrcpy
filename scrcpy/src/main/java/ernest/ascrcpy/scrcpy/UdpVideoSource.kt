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
            val now = clockMs()
            if (invalidated.getAndSet(false)) buffer.loseSync(now)
            check(now - lastPacket < 6000) { "UDP video timeout" }
            check(now - lastFrame < 15000) { "UDP keyframe recovery timeout" }
            if (now - reportTime >= 1000) {
                val loss = if (span == 0) 0 else 10000 * (span - received.size).coerceAtLeast(0) / span
                session.send("REPORT ${session.key} $loss")
                reportTime = now
                if (span > 0) {
                    base = base?.plus(span)
                    span = 0
                    received.clear()
                }
            }
            buffer.pollSizeChange()?.let { return VideoEvent.Size(it) }
            buffer.poll(now)?.let {
                lastFrame = now
                return VideoEvent.Frame(it)
            }
            if (buffer.requestReset(now)) reset()
            packet.length = packet.data.size
            try {
                session.socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            val arrival = clockMs()
            buffer.accept(packet.data, packet.length, arrival)?.let {
                lastPacket = arrival
                record(it)
            }
        }
    }
}
