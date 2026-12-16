package ernest.ascrcpy.scrcpy

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaFormat
import ernest.ascrcpy.adb.AdbChannel
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive

internal class AudioStreamDecoder(
    channel: AdbChannel,
    private val lowLatency: Boolean = false,
    private val trace: (String) -> Unit = {},
) {
    private val stream = AudioStreamReader(channel)
    private var track: AudioTrack? = null

    private var packets = 0L
    private var pcmBytes = 0L
    private var backlog: PcmBacklog? = null
    private data class Submission(val mappedUs: Long, val submittedUs: Long)
    private val submitted = linkedMapOf<Long, Submission>()
    private var unmatched = 0L
    private val overflow = AtomicLong()
    private var skipped = 0L
    private var latePcm = 0L
    private var flushes = 0L
    private var lastLog = 0L
    private var peakArrival = 0L
    private var peakLocal = 0L
    private var peakTrack = 0L
    private var peakCodec = 0L

    private fun nowUs() = System.nanoTime() / 1000L

    suspend fun run() {
        trace("job started")
        if (!stream.readAacHeader()) {
            trace("capture unavailable (codec=0)")
            return
        }
        trace("AAC header received")

        val config = stream.readPacket()
        check(config.isConfig) { "Missing scrcpy AAC AudioSpecificConfig" }
        trace("AAC config received")
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, SAMPLE_RATE, CHANNEL_COUNT)
        format.setByteBuffer("csd-0", ByteBuffer.wrap(config.data))

        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            val info = MediaCodec.BufferInfo()
            if (lowLatency) {
                playLive(decoder, info)
                return
            }
            while (true) {
                val packet = stream.readPacket()
                if (!packet.isConfig) {
                    packets++
                    if (packets == 1L || packets % 500 == 0L) trace("AAC packets=$packets pcmBytes=$pcmBytes")
                }
                queue(decoder, info, packet)
                drain(decoder, info)
            }
        } finally {
            try {
                track?.release()
            } finally {
                runCatching { decoder.stop() }
                decoder.release()
            }
        }
    }

    private suspend fun playLive(decoder: MediaCodec, info: MediaCodec.BufferInfo) = coroutineScope {
        val pending = audioQueue { overflow.incrementAndGet() }
        val reader = launch {
            val timeline = AudioTimeline()
            try {
                while (true) {
                    val packet = stream.readPacket()
                    val arrival = nowUs()
                    val mapped = if (packet.isConfig) arrival else timeline.map(packet.presentationTimeUs, arrival)
                    pending.send(TimedAac(packet, arrival, mapped))
                }
            } finally {
                pending.close()
            }
        }
        try {
            for (item in pending) {
                val now = nowUs()
                if (!item.packet.isConfig) {
                    packets++
                    if (packets == 1L) trace("AAC packets=1 pcmBytes=0")
                    peakArrival = maxOf(peakArrival, item.arrivalUs - item.mappedUs)
                    peakLocal = maxOf(peakLocal, now - item.arrivalUs)
                    if (now - lastLog >= 2_000_000L) {
                        trace("AAC packets=$packets pcmBytes=$pcmBytes arrivalExtraMs=${peakArrival / 1000} " +
                            "queueMs=${peakLocal / 1000} codecMs=${peakCodec / 1000} trackMs=${peakTrack / 1000} " +
                            "overflow=${overflow.get()} stale=$skipped pcmDrop=$latePcm flush=$flushes unmatched=$unmatched")
                        lastLog = now
                        peakArrival = 0
                        peakLocal = 0
                        peakTrack = 0
                        peakCodec = 0
                    }
                }
                queue(decoder, info, item.packet, item)
                drain(decoder, info)
            }
        } finally {
            reader.cancel()
            pending.cancel()
        }
    }

    private suspend fun queue(
        decoder: MediaCodec,
        info: MediaCodec.BufferInfo,
        packet: AudioStreamReader.Packet,
        timed: TimedAac? = null,
    ) {
        while (true) {
            currentCoroutineContext().ensureActive()
            if (timed != null && timed.stale(nowUs())) {
                skipped++
                return
            }
            val index = decoder.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (index < 0) {
                drain(decoder, info)
                continue
            }
            val input = checkNotNull(decoder.getInputBuffer(index))
            check(packet.data.size <= input.remaining()) { "scrcpy AAC packet exceeds decoder input buffer" }
            input.put(packet.data)
            val flags = if (packet.isConfig) MediaCodec.BUFFER_FLAG_CODEC_CONFIG else 0
            decoder.queueInputBuffer(index, 0, packet.data.size, packet.presentationTimeUs, flags)
            if (timed != null && !packet.isConfig) {
                submitted[packet.presentationTimeUs] = Submission(timed.mappedUs, nowUs())
                if (submitted.size > 64) submitted.remove(submitted.keys.first())
            }
            return
        }
    }

    private suspend fun drain(decoder: MediaCodec, info: MediaCodec.BufferInfo) {
        while (true) {
            currentCoroutineContext().ensureActive()
            when (val index = decoder.dequeueOutputBuffer(info, 0)) {
                MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    track?.release()
                    track = null
                    val output = createTrack(decoder.outputFormat)
                    track = output
                    output.play()
                }
                else -> {
                    if (index < 0) return
                    try {
                        if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                            val pcm = checkNotNull(decoder.getOutputBuffer(index))
                            pcm.limit(info.offset + info.size)
                            pcm.position(info.offset)
                            val timed = submitted.remove(info.presentationTimeUs)
                            writePcm(checkNotNull(track), pcm, timed)
                        }
                    } finally {
                        decoder.releaseOutputBuffer(index, false)
                    }
                }
            }
        }
    }

    private fun createTrack(format: MediaFormat): AudioTrack {
        val sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channelMask = when (format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)) {
            1 -> AudioFormat.CHANNEL_OUT_MONO
            2 -> AudioFormat.CHANNEL_OUT_STEREO
            else -> error("Unsupported scrcpy PCM channel count")
        }
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            format.getInteger(MediaFormat.KEY_PCM_ENCODING)
        } else {
            AudioFormat.ENCODING_PCM_16BIT
        }
        val bufferSize = AudioTrack.getMinBufferSize(sampleRate, channelMask, encoding)
        check(bufferSize > 0) { "Unsupported scrcpy PCM output format" }

        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
            .setAudioFormat(AudioFormat.Builder()
                .setSampleRate(sampleRate)
                .setChannelMask(channelMask)
                .setEncoding(encoding)
                .build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferSize)
            .build().also { output ->
                if (lowLatency) {
                    val bytes = when (encoding) {
                        AudioFormat.ENCODING_PCM_16BIT -> 2
                        AudioFormat.ENCODING_PCM_FLOAT, AudioFormat.ENCODING_PCM_32BIT -> 4
                        AudioFormat.ENCODING_PCM_8BIT -> 1
                        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
                        else -> 0
                    }
                    backlog = if (bytes > 0) PcmBacklog(sampleRate, output.channelCount * bytes) else null
                    val original = output.bufferSizeInFrames
                    val target = sampleRate * 80 / 1000
                    if (original > target) output.setBufferSizeInFrames(target)
                    trace("track rate=$sampleRate frames=$original active=${output.bufferSizeInFrames}")
                }
            }
    }

    private fun flushTrack(track: AudioTrack) {
        track.pause()
        track.flush()
        backlog?.flushed()
        track.play()
        flushes++
    }

    private suspend fun writePcm(track: AudioTrack, pcm: ByteBuffer, timed: Submission?) {
        val start = nowUs()
        if (lowLatency) {
            val age = timed?.let { start - it.mappedUs } ?: 0L
            if (timed != null) peakCodec = maxOf(peakCodec, start - timed.submittedUs) else unmatched++
            val queued = backlog?.queuedUs(track.playbackHeadPosition) ?: 0L
            peakTrack = maxOf(peakTrack, queued)
            if (PcmBacklog.overloaded(age, queued)) flushTrack(track)
            if (age >= AudioTimeline.MAX_AGE_US) {
                latePcm++
                return
            }
        }
        while (pcm.hasRemaining()) {
            currentCoroutineContext().ensureActive()
            if (lowLatency && nowUs() - start >= 45_000L) {
                flushTrack(track)
                latePcm++
                return
            }
            val written = track.write(pcm, pcm.remaining(), AudioTrack.WRITE_NON_BLOCKING)
            check(written >= 0) { "scrcpy AudioTrack write failed: $written" }
            if (written == 0) delay(5)
            else {
                if (pcmBytes == 0L) trace("first PCM write bytes=$written")
                pcmBytes += written
                backlog?.wrote(written)
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val CHANNEL_COUNT = 2
        const val INPUT_TIMEOUT_US = 10_000L
    }
}
