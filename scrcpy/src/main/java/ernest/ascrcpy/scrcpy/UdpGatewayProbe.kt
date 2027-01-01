package ernest.ascrcpy.scrcpy

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.SocketTimeoutException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class UdpProbeResult(
    val received: Int,
    val total: Int,
    val rttP95Ms: Double,
)

/** Holds a probed UDP socket so initial HELLO reuses the same local source port. */
internal class ProbedUdpSocket(
    val socket: DatagramSocket,
    val result: UdpProbeResult,
) : java.io.Closeable {
    override fun close() = socket.close()
}

/** READY means the gateway has consumed scrcpy's dummy byte. */
internal object UdpGatewayProbe {
    suspend fun probe(host: String, port: Int, id: String, log: (String) -> Unit): ProbedUdpSocket {
        var pending: DatagramSocket? = null
        try {
            return withContext(Dispatchers.IO) {
                require(id.matches(Regex("[0-7][0-9a-f]{7}")))
                val socket = DatagramSocket().also { pending = it }
                socket.receiveBufferSize = 4 * 1024 * 1024
                socket.connect(InetSocketAddress(host, port))
                val result = runEchoProbe(socket, host, port, id, log)
                ProbedUdpSocket(socket, result)
            }
        } catch (error: Throwable) {
            pending?.close()
            throw error
        }
    }

    suspend fun handshake(
        host: String,
        port: Int,
        id: String,
        skipProbe: Boolean = false,
        probed: ProbedUdpSocket? = null,
        log: (String) -> Unit,
    ): UdpSession {
        var pending: DatagramSocket? = null
        try {
            return withContext(Dispatchers.IO) {
                require(id.matches(Regex("[0-7][0-9a-f]{7}")))
                val socket = (probed?.socket ?: DatagramSocket()).also { pending = it }
                if (probed == null) {
                    socket.receiveBufferSize = 4 * 1024 * 1024
                    socket.connect(InetSocketAddress(host, port))
                }
                val token = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
                val key = token.joinToString("") { "%02x".format(it) }
                val probeResult = probed?.result ?: if (skipProbe) null else runEchoProbe(socket, host, port, id, log)
                val handshakeDeadline = System.nanoTime() + HANDSHAKE_TIMEOUT_MS * 1_000_000L
                val receiveBuffer = ByteArray(1201)
                var attempts = 0
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val now = System.nanoTime()
                    if (now >= handshakeDeadline) break
                    attempts++
                    sendText(socket, "HELLO $id $key")
                    val roundDeadline = minOf(now + HELLO_INTERVAL_MS * 1_000_000L, handshakeDeadline)
                    while (System.nanoTime() < roundDeadline) {
                        val reply = receiveText(socket, host, port, roundDeadline, receiveBuffer) ?: break
                        if (reply == "READY $key") {
                            log("READY after $attempts HELLO")
                            return@withContext UdpSession(socket, token, key, probeResult)
                        }
                        // Ignore stale packets from prior sessions without consuming HELLO retries.
                    }
                }
                error("UDP gateway READY timeout")
            }
        } catch (error: Throwable) {
            // Cancellation may also win while withContext dispatches its result.
            pending?.close()
            throw error
        }
    }

    private const val HANDSHAKE_TIMEOUT_MS = 30_000L
    private const val HELLO_INTERVAL_MS = 150L

    private fun sendText(socket: DatagramSocket, text: String) {
        val bytes = text.toByteArray()
        socket.send(DatagramPacket(bytes, bytes.size))
    }

    private suspend fun receiveText(
        socket: DatagramSocket,
        host: String,
        port: Int,
        deadline: Long,
        buffer: ByteArray = ByteArray(1201),
    ): String? {
        currentCoroutineContext().ensureActive()
        val remaining = deadline - System.nanoTime()
        if (remaining <= 0) return null
        socket.soTimeout = ((remaining + 999999) / 1000000).toInt().coerceIn(1, 150)
        val packet = DatagramPacket(buffer, buffer.size)
        return try {
            socket.receive(packet)
            String(buffer, 0, packet.length, Charsets.US_ASCII)
        } catch (_: SocketTimeoutException) {
            null
        } catch (error: PortUnreachableException) {
            throw PortUnreachableException("UDP gateway unreachable at $host:$port (ICMP Port Unreachable)").apply {
                initCause(error)
            }
        }
    }

    private suspend fun runEchoProbe(
        socket: DatagramSocket,
        host: String,
        port: Int,
        id: String,
        log: (String) -> Unit,
    ): UdpProbeResult {
        val buffer = ByteArray(1201)
        val sent = LongArray(100)
        val replies = mutableMapOf<Int, Double>()
        val prefix = "PROBE $id "
        fun record(text: String) {
            if (text.length != 1168 || !text.startsWith(prefix)) return
            val seq = text.substring(prefix.length).trimEnd().toIntOrNull() ?: return
            if (seq in sent.indices && sent[seq] != 0L && seq !in replies) {
                replies[seq] = (System.nanoTime() - sent[seq]) / 1e6
            }
        }
        for (seq in sent.indices) {
            currentCoroutineContext().ensureActive()
            sent[seq] = System.nanoTime()
            sendText(socket, "$prefix$seq".padEnd(1168))
            val deadline = sent[seq] + 10_000_000L
            while (true) record(receiveText(socket, host, port, deadline, buffer) ?: break)
        }
        val end = System.nanoTime() + 1_100_000_000L
        while (System.nanoTime() < end) receiveText(socket, host, port, end, buffer)?.let(::record)
        val rtt = replies.values.sorted()
        fun percentile(p: Int) = rtt.getOrNull(rtt.size * p / 100)
        val p95 = percentile(95)
        log("echo=${rtt.size}/100 (${rtt.size}%) RTTms p50=${percentile(50)} " +
            "p95=$p95 max=${rtt.lastOrNull()} gaps=${sent.indices.filterNot(replies::containsKey)}")
        return UdpProbeResult(
            received = rtt.size,
            total = sent.size,
            rttP95Ms = p95 ?: Double.POSITIVE_INFINITY,
        )
    }
}
