package ernest.ascrcpy.scrcpy

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel

/** UDP mode only. A best observed arrival maps remote PTS onto the local monotonic clock.
 * This measures excess delay, not the unknown fixed network or speaker latency. */
internal class AudioTimeline {
    private var previousPts: Long? = null
    private var bestOffset = 0L
    private var lateSince: Long? = null

    fun map(ptsUs: Long, arrivalUs: Long): Long {
        val offset = arrivalUs - ptsUs
        val previous = previousPts
        previousPts = ptsUs
        if (previous == null || ptsUs < previous || ptsUs - previous > 5_000_000L) {
            bestOffset = offset
            lateSince = null
        } else {
            // Allow slow clock drift. Do not re-anchor on the first packet after a stall.
            bestOffset = minOf(offset, bestOffset + (ptsUs - previous) / 1000)
            if (offset - bestOffset < MAX_AGE_US) {
                lateSince = null
            } else {
                val start = lateSince ?: arrivalUs.also { lateSince = it }
                if (arrivalUs - start >= 1_500_000L) {
                    // A lasting path/clock change must not mute the session indefinitely.
                    bestOffset = offset
                    lateSince = null
                }
            }
        }
        return ptsUs + bestOffset
    }

    companion object {
        const val MAX_AGE_US = 150_000L
    }
}

internal data class TimedAac(val packet: AudioStreamReader.Packet, val arrivalUs: Long, val mappedUs: Long) {
    fun stale(nowUs: Long) = !packet.isConfig && nowUs - mappedUs >= AudioTimeline.MAX_AGE_US
}

internal fun audioQueue(onDrop: () -> Unit) = Channel<TimedAac>(
    capacity = 5,
    onBufferOverflow = BufferOverflow.DROP_OLDEST,
    onUndeliveredElement = { onDrop() },
)

/** Frame counts are per channel group. AudioTrack exposes an unsigned wrapping 32-bit head. */
internal class PcmBacklog(private val sampleRate: Int, private val bytesPerFrame: Int) {
    private var written = 0L
    private var played = 0L

    fun wrote(bytes: Int) { written += bytes }

    fun queuedUs(head: Int): Long {
        val delta = (head.toLong() - played) and 0xffffffffL
        // Ignore a stale head while the device processes a flush.
        if (played + delta <= written / bytesPerFrame) played += delta
        return (written / bytesPerFrame - played) * 1_000_000L / sampleRate
    }

    fun flushed() {
        written = 0
        played = 0
    }

    companion object {
        fun overloaded(ageUs: Long, queuedUs: Long) =
            queuedUs >= 120_000L || (queuedUs >= 40_000L && ageUs + queuedUs >= 180_000L)
    }
}
