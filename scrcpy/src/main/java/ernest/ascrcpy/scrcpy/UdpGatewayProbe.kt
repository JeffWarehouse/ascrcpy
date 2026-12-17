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

/** READY means the gateway has consumed scrcpy's dummy byte. */
internal object UdpGatewayProbe {
    suspend fun handshake(host: String, port: Int, id: String, log: (String) -> Unit): UdpSession {
        var pending: DatagramSocket? = null
        try {
            return withContext(Dispatchers.IO) {
                require(id.matches(Regex("[0-7][0-9a-f]{7}")))
                val socket = DatagramSocket().also { pending = it }
                socket.receiveBufferSize = 4 * 1024 * 1024
                val token = ByteArray(16).also { java.security.SecureRandom().nextBytes(it) }
                val key = token.joinToString("") { "%02x".format(it) }
                socket.connect(InetSocketAddress(host, port))
                val buffer = ByteArray(1201)
                fun send(text: String) {
                    val bytes = text.toByteArray()
                    socket.send(DatagramPacket(bytes, bytes.size))
                }
                suspend fun receive(deadline: Long): String? {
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
                    send("$prefix$seq".padEnd(1168))
                    val deadline = sent[seq] + 10_000_000L
                    while (true) record(receive(deadline) ?: break)
                }
                val end = System.nanoTime() + 1_100_000_000L
                while (System.nanoTime() < end) receive(end)?.let(::record)
                val rtt = replies.values.sorted()
                fun percentile(p: Int) = rtt.getOrNull(rtt.size * p / 100)
                log("echo=${rtt.size}/100 (${rtt.size}%) RTTms p50=${percentile(50)} " +
                    "p95=${percentile(95)} max=${rtt.lastOrNull()} gaps=${sent.indices.filterNot(replies::containsKey)}")
                repeat(200) {
                    currentCoroutineContext().ensureActive()
                    send("HELLO $id $key")
                    if (receive(System.nanoTime() + 150_000_000L) == "READY $key") {
                        log("READY after ${it + 1} HELLO")
                        return@withContext UdpSession(socket, token, key)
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
}
