package ernest.ascrcpy.scrcpy

import com.backblaze.erasure.ReedSolomon
import java.nio.ByteBuffer

private const val SHARD = 1100
private const val HEADER = 52
private const val MAX_FRAME = 2 * 1024 * 1024
private const val BASE_FRAME_TIMEOUT_MS = 250L
private const val BASE_RESET_COOLDOWN_MS = 900L
private const val MAX_RESET_COOLDOWN_MS = 3600L

internal data class AccessUnit(val number: Int, val size: VideoSize, val pts: Long, val config: ByteArray?, val data: ByteArray)

internal data class NackRequest(val number: Int, val base: Int, val indices: List<Int>)

private data class Meta(val size: VideoSize, val pts: Long, val total: Int, val config: Int) {
    val count = (total + SHARD - 1) / SHARD
    val parity = if (config == 0) 3 else 5
}

private class Block(val k: Int, val r: Int, val bytes: Int, val firstSeenAt: Long) {
    val shards = Array(k + r) { ByteArray(bytes) }
    val present = BooleanArray(k + r)
    var received = 0
    var nackCount = 0
    var lastNackAt = 0L
}

private class Frame(val meta: Meta, val since: Long) {
    val bytes = ByteArray(meta.total)
    val blocks = mutableMapOf<Int, Block>()
    val done = BooleanArray((meta.count + 9) / 10)
    var remaining = done.size
    val expires = since + BASE_FRAME_TIMEOUT_MS + meta.total / 1500
}

/** Single reader. Signed subtraction compares frame numbers within a half-range across wrap. */
internal class UdpReassembler(private val token: ByteArray, start: Long, private val meter: VideoMeter? = null) {
    private val frames = mutableMapOf<Int, Frame>()
    private val codecs = mutableMapOf<Pair<Int, Int>, ReedSolomon>()
    private var expected: Int? = null
    private var synced = false
    internal val isSynced: Boolean get() = synced
    private var nextReset = start + BASE_RESET_COOLDOWN_MS
    private var lastReset = start - BASE_RESET_COOLDOWN_MS
    private var resetCooldown = BASE_RESET_COOLDOWN_MS
    private var lastSize: VideoSize? = null
    private var reportedSize: VideoSize? = null
    private var pendingSize: VideoSize? = null

    fun pollSizeChange(): VideoSize? = pendingSize?.also { pendingSize = null }

    fun accept(packet: ByteArray, length: Int, now: Long, assemble: Boolean = true): Int? {
        if (length !in HEADER + 1..HEADER + SHARD || length > packet.size) {
            meter?.recordInvalidPacket()
            return null
        }
        val b = ByteBuffer.wrap(packet, 0, length)
        if (b.int != 0x41535631 || token.size != 16 || token.any { it != b.get() }) {
            meter?.recordInvalidPacket()
            return null
        }
        val seq = b.int
        val number = b.int
        val pts = b.long
        val total = b.int
        val size = VideoSize(b.short.toInt(), b.short.toInt())
        val config = b.int
        val base = b.short.toInt()
        val index = b.get().toInt()
        val flags = b.get().toInt()
        if (total !in 1..MAX_FRAME || config !in 0..minOf(total - 1, 65536) ||
            flags != (if (config > 0) 1 else 0) || pts !in 0 until (1L shl 61) ||
            size.width !in 1..8192 || size.height !in 1..8192 || b.remaining() != minOf(total, SHARD)) {
            meter?.recordInvalidPacket()
            return null
        }
        if (!assemble) return seq
        val meta = Meta(size, pts, total, config)
        val k = minOf(10, meta.count - base)
        if (base !in 0 until meta.count || base % 10 != 0 || index !in 0 until k + meta.parity) return null
        if (expected?.let { number - it < 0 } == true || (!synced && config == 0)) return seq
        if (lastSize != null && size != lastSize) {
            if (config == 0) {
                loseSync(now)
                return seq
            }
            if (size != reportedSize) {
                reportedSize = size
                pendingSize = size
            }
        }
        if (number !in frames && (frames.size >= 12 || frames.values.sumOf { it.meta.total } + total > 8 * 1024 * 1024)) {
            loseSync(now)
            if (config == 0) return seq
        }
        val frame = frames.getOrPut(number) { Frame(meta, now) }
        if (frame.meta != meta || frame.done[base / 10]) return seq
        val block = frame.blocks.getOrPut(base) { Block(k, meta.parity, b.remaining(), now) }
        if (block.present[index]) return seq
        b.get(block.shards[index])
        block.present[index] = true
        if (++block.received < k) return seq
        if ((0 until k).any { !block.present[it] }) {
            val rs = codecs.getOrPut(k to meta.parity) { ReedSolomon.create(k, meta.parity) }
            rs.decodeMissing(block.shards, block.present, 0, block.bytes)
            meter?.fecBlocks?.incrementAndGet()
        }
        for (i in 0 until k) {
            val offset = (base + i) * SHARD
            block.shards[i].copyInto(frame.bytes, offset, 0, minOf(block.bytes, total - offset))
        }
        frame.blocks.remove(base)
        frame.done[base / 10] = true
        frame.remaining--
        return seq
    }

    fun poll(now: Long): AccessUnit? {
        // A complete IDR may jump over a lost frame. Never queue an incomplete access unit.
        val key = frames.entries.firstOrNull { it.value.meta.config > 0 && it.value.remaining == 0 }
        val number = key?.key ?: expected
        val frame = frames[number]
        if (frame == null || frame.remaining > 0) {
            if (!synced) {
                val before = frames.size
                frames.entries.removeAll { (_, f) -> now >= f.expires }
                meter?.timeouts?.addAndGet(before - frames.size)
            } else {
                val deadline = frame?.expires ?: frames.values.minOfOrNull { it.since + BASE_FRAME_TIMEOUT_MS }
                if (deadline != null && now >= deadline) {
                    meter?.timeouts?.incrementAndGet()
                    loseSync(now)
                }
            }
            return null
        }
        val m = frame.meta
        if (m.config == 0 && (!synced || m.size != lastSize)) {
            loseSync(now)
            return null
        }
        val id = checkNotNull(number)
        expected = id + 1
        frames.keys.removeAll { it - id <= 0 }
        synced = true
        resetCooldown = BASE_RESET_COOLDOWN_MS
        lastSize = m.size
        reportedSize = m.size
        if (pendingSize == m.size) pendingSize = null
        val cfg = if (m.config > 0) frame.bytes.copyOf(m.config) else null
        return AccessUnit(id, m.size, m.pts, cfg, if (cfg == null) frame.bytes else frame.bytes.copyOfRange(m.config, m.total))
    }

    fun pollNacks(now: Long): List<NackRequest> {
        val requests = mutableListOf<NackRequest>()
        for ((number, frame) in frames) {
            if (frame.meta.config <= 0 || frame.expires - now < 60) continue
            val hasHigherFrame = frames.keys.any { it - number > 0 }
            for ((base, block) in frame.blocks) {
                if (frame.done[base / 10]) continue
                if (block.received !in 1 until block.k) continue
                val missing = block.k - block.received
                if (missing > 6 || block.nackCount >= 2) continue
                val hasHigherBase = frame.blocks.keys.any { it > base } ||
                    ((base / 10 + 1) until frame.done.size).any { frame.done[it] }
                val due = when (block.nackCount) {
                    0 -> now - block.firstSeenAt >= 45 || hasHigherBase || hasHigherFrame
                    1 -> now - block.lastNackAt >= 75
                    else -> false
                }
                if (!due) continue
                val indices = mutableListOf<Int>()
                for (i in 0 until block.k + block.r) {
                    if (!block.present[i]) {
                        indices.add(i)
                        if (indices.size == missing) break
                    }
                }
                if (indices.isEmpty()) continue
                block.nackCount++
                block.lastNackAt = now
                requests.add(NackRequest(number, base, indices))
            }
        }
        return requests
    }

    fun loseSync(now: Long) {
        if (synced) meter?.syncLosses?.incrementAndGet()
        frames.clear()
        if (synced) nextReset = maxOf(lastReset + BASE_RESET_COOLDOWN_MS, now)
        synced = false
    }

    fun restart(now: Long) {
        loseSync(now)
        pendingSize = null
        reportedSize = lastSize
        resetCooldown = BASE_RESET_COOLDOWN_MS
        nextReset = now
    }

    fun requestReset(now: Long): Boolean {
        if (synced || now < nextReset) return false
        lastReset = now
        nextReset = now + resetCooldown
        resetCooldown = minOf(resetCooldown * 2, MAX_RESET_COOLDOWN_MS)
        return true
    }
}
