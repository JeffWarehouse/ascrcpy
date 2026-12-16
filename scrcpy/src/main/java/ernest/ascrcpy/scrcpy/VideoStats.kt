package ernest.ascrcpy.scrcpy

import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Output buffers submitted for rendering per second. Loss is the UDP REPORT value in basis points. */
data class VideoStats(val fps: Int, val lossBps: Int?, val resets: Int?)

internal class VideoMeter(udp: Boolean, private var start: Long = monotonicMs()) {
    private val rendered = AtomicInteger()
    @Volatile var lossBps: Int? = null
    @Volatile var resets = if (udp) 0 else null
    private val current = MutableStateFlow(VideoStats(0, null, resets))
    val stats = current.asStateFlow()

    fun rendered(count: Int) { rendered.addAndGet(count) }

    fun sample(now: Long) {
        val elapsed = now - start
        if (elapsed <= 0) return
        val fps = ((rendered.getAndSet(0) * 1000L + elapsed / 2) / elapsed).toInt()
        current.value = VideoStats(fps, lossBps, resets)
        start = now
    }
}
