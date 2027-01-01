package ernest.ascrcpy.scrcpy

import android.util.Log
import android.view.Surface
import ernest.ascrcpy.adb.AdbChannel
import ernest.ascrcpy.adb.AdbClient
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.InputStream
import java.util.Locale
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

class ScrcpyClient internal constructor(
    private val adb: AdbClient,
    private val gatewayLog: (String) -> Unit,
) : Closeable {
    constructor(adb: AdbClient) : this(adb, { Log.i("UdpGateway", it) })

    private val mutableState = MutableStateFlow<ScrcpyState>(ScrcpyState.Idle)
    val state: StateFlow<ScrcpyState> = mutableState.asStateFlow()

    private val mutableDisplayPower = MutableStateFlow(true)
    /** Last requested display power; the server does not acknowledge physical display state. */
    val displayPower: StateFlow<Boolean> = mutableDisplayPower.asStateFlow()
    private val displayPowerMutex = kotlinx.coroutines.sync.Mutex()

    private var scope: CoroutineScope? = null
    private var abrScope: CoroutineScope? = null
    private var abrSwitchJob: Job? = null
    private var abrController: AdaptiveBitrateController? = null
    private var abrBaseConfig: ScrcpyConfig? = null
    private var abrServerBytes: ByteArray? = null
    private var currentUdpSessionNo: Int? = null
    private val abrSwitchLock = Any()
    @Volatile private var abrSwitching = false
    @Volatile private var pendingAbrSwitch: PendingAbrSwitch? = null

    private data class PendingAbrSwitch(
        val fromLevel: AbrLevel,
        val toLevel: AbrLevel,
        val startedMs: Long,
        var targetGeneration: Long = -1L,
        var videoSize: VideoSize? = null,
        var firstSizeMs: Long? = null,
        var firstRenderedMs: Long? = null,
        var reported: Boolean = false,
    )

    private var udpSession: UdpSession? = null
    private var videoChannel: AdbChannel? = null
    private var audioChannel: AdbChannel? = null
    private var controlChannel: AdbChannel? = null
    private var videoJob: Job? = null
    private var audioJob: Job? = null
    private var serverJob: Job? = null
    @Volatile private var serverChannel: AdbChannel? = null
    private var controller: ControlMessageWriter? = null
    @Volatile private var currentSurface: Surface? = null
    @Volatile private var videoDecoder: VideoStreamDecoder? = null
    @Volatile private var sessionGeneration = 0L

    private val outputLock = Any()
    private var videoVisible = true

    /** Only a stopped UDP session needs a fresh reference when visible again. */
    fun setVideoVisible(visible: Boolean) {
        synchronized(outputLock) {
            videoVisible = visible
            videoDecoder?.setVisible(visible)
        }
    }

    fun setSurface(surface: Surface?) {
        synchronized(outputLock) {
            currentSurface = surface
            videoDecoder?.setSurface(surface?.let(::AndroidVideoSurfaceTarget))
        }
    }

    suspend fun start(server: InputStream, surface: Surface?, config: ScrcpyConfig = ScrcpyConfig()) {
        stop()
        currentSurface = surface
        val generation = ++sessionGeneration
        val gateway = config.udpGatewayHost
        val abrEnabled = config.adaptiveBitrate && gateway != null
        try {
            mutableState.value = ScrcpyState.InstallingServer
            val initialConfig: ScrcpyConfig
            val initialLevel: AbrLevel?
            var probedSocket: ProbedUdpSocket? = null
            if (abrEnabled) {
                val bytes = server.readBytes()
                abrServerBytes = bytes
                abrBaseConfig = config
                adb.push(ByteArrayInputStream(bytes), SERVER_PATH, 0x1A4)
                val probeId = Random.nextInt(1, Int.MAX_VALUE).toString(16).padStart(8, '0')
                val probed = UdpGatewayProbe.probe(gateway, config.udpGatewayPort, probeId, gatewayLog)
                probedSocket = probed
                if (generation != sessionGeneration) {
                    probed.close()
                    return
                }
                val probeResult = probed.result
                val level = AdaptiveBitrateController.selectInitialLevel(probeResult)
                initialLevel = level
                initialConfig = level.applyTo(config)
                abrController = AdaptiveBitrateController(level)
                abrScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
                val p95 = if (probeResult.rttP95Ms.isFinite()) {
                    "%.2f".format(Locale.US, probeResult.rttP95Ms)
                } else {
                    "null"
                }
                gatewayLog(
                    """{"event":"abrInit","level":"${level.name}","maxSize":${level.maxSize},"videoBitRate":${level.videoBitRate},"maxFps":${level.maxFps},"probeReceived":${probeResult.received},"probeTotal":${probeResult.total},"probeRttP95Ms":$p95,"tsMs":${System.currentTimeMillis()}}""",
                )
            } else {
                adb.push(server, SERVER_PATH, 0x1A4)
                initialLevel = null
                initialConfig = config
            }
            val handedOff = probedSocket
            probedSocket = null
            try {
                startSessionInternal(
                    config = initialConfig,
                    generation = generation,
                    skipProbe = abrEnabled,
                    isHotSwitch = false,
                    level = initialLevel,
                    allowPushFallback = false,
                    probedSocket = handedOff,
                )
            } catch (error: Throwable) {
                handedOff?.close()
                throw error
            }
        } catch (error: Throwable) {
            if (generation == sessionGeneration) {
                stopChannels()
                clearAbrState()
                if (error !is CancellationException) {
                    if (config.udpGatewayHost != null) Log.w("UdpGateway", "Startup failed: ${error.javaClass.simpleName}")
                    mutableState.value = ScrcpyState.Failed(error)
                }
            }
            throw error
        }
    }

    private suspend fun startSessionInternal(
        config: ScrcpyConfig,
        generation: Long,
        skipProbe: Boolean,
        isHotSwitch: Boolean,
        level: AbrLevel?,
        allowPushFallback: Boolean,
        probedSocket: ProbedUdpSocket? = null,
    ) {
        val scid = Random.nextInt(1, Int.MAX_VALUE)
        if (!isHotSwitch) mutableState.value = ScrcpyState.StartingServer
        val gateway = config.udpGatewayHost
        val audio = config.audioEnabled
        val command = buildString {
            append("CLASSPATH=$SERVER_PATH app_process / com.genymobile.scrcpy.Server $SERVER_VERSION ")
            append("scid=${scid.toString(16).padStart(8, '0')} tunnel_forward=true ")
            append("audio=$audio ")
            if (audio) append("audio_codec=aac audio_source=output ")
            append("video_codec=h264 max_size=${config.maxSize} ")
            append("video_bit_rate=${config.videoBitRate} max_fps=${config.maxFps} ")
            if (gateway != null) append("video_codec_options=i-frame-interval=1 ")
            append("send_device_meta=false send_dummy_byte=${gateway != null} cleanup=false")
        }
        fun trace(message: String) {
            if (gateway != null && generation == sessionGeneration) gatewayLog(message)
        }
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = sessionScope
        val switchCompleted = java.util.concurrent.atomic.AtomicBoolean(false)
        serverJob = sessionScope.launch {
            var channel: AdbChannel? = null
            try {
                // A long-lived shell() holds the facade's operation mutex, preventing
                // diagnostics and device-management shell commands during mirroring.
                // Own a raw public channel instead, and drain output without logging it.
                channel = adb.open("shell:$command")
                if (generation != sessionGeneration) return@launch
                serverChannel = channel
                drainServerOutput(channel)
                if (generation == sessionGeneration && currentCoroutineContext().isActive) {
                    if (isHotSwitch && allowPushFallback && !switchCompleted.get() && abrServerBytes != null && level != null) {
                        trace("abr server exited early before first frame; retrying with adb push")
                        triggerPushFallback(level, generation)
                        return@launch
                    }
                    trace("server shell EOF")
                    failUnlessStopped(IllegalStateException("scrcpy server exited"))
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (generation == sessionGeneration && currentCoroutineContext().isActive) {
                    if (isHotSwitch && allowPushFallback && !switchCompleted.get() && abrServerBytes != null && level != null) {
                        trace("abr server failed early (${error.javaClass.simpleName}); retrying with adb push")
                        triggerPushFallback(level, generation)
                        return@launch
                    }
                    trace("server shell failed: ${error.javaClass.simpleName}")
                    failUnlessStopped(error)
                }
            } finally {
                channel?.close()
                if (serverChannel === channel) serverChannel = null
            }
        }
        if (!isHotSwitch) mutableState.value = ScrcpyState.ConnectingStreams
        val socketName = "scrcpy_${scid.toString(16).padStart(8, '0')}"
        val udp = if (gateway != null) {
            // READY confirms the gateway consumed the video slot and its dummy byte.
            val session = UdpGatewayProbe.handshake(
                gateway,
                config.udpGatewayPort,
                socketName.removePrefix("scrcpy_"),
                skipProbe = skipProbe,
                probed = probedSocket,
                log = gatewayLog,
            )
            if (generation != sessionGeneration) {
                session.close()
                return
            }
            udpSession = session
            session
        } else {
            videoChannel = openWithRetry("localabstract:$socketName")
            null
        }
        // Both video paths now own the first slot. scrcpy accepts optional audio before control.
        if (audio) {
            val channel = openWithRetry("localabstract:$socketName")
            if (generation != sessionGeneration) {
                channel.close()
                return
            }
            audioChannel = channel
        }
        val control = openWithRetry("localabstract:$socketName")
        if (generation != sessionGeneration) {
            control.close()
            return
        }
        controlChannel = control
        trace("control connected audio=$audio")
        val writer = ControlMessageWriter(control)
        controller = writer
        val meter = VideoMeter(
            udp = udp != null,
            sessionNoOverride = if (udp != null) currentUdpSessionNo else null,
            onFirstRendered = {
                if (generation == sessionGeneration) {
                    switchCompleted.set(true)
                    recordAbrSwitchRendered(generation, ::trace)
                }
            },
        )
        if (udp != null && currentUdpSessionNo == null) {
            currentUdpSessionNo = meter.sessionNo
        }
        val resetRequests = if (udp != null) Channel<Unit>(Channel.CONFLATED) else null
        val resetJob = resetRequests?.let { requests ->
            sessionScope.launch {
                for (ignored in requests) {
                    if (generation != sessionGeneration) break
                    trace("Requesting video reset")
                    val started = monotonicMs()
                    try {
                        writer.resetVideo()
                        trace("Requesting video reset done resetMs=${monotonicMs() - started}")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        if (generation == sessionGeneration) {
                            trace("Requesting video reset failed: ${error.javaClass.simpleName}")
                        }
                    }
                }
            }
        }
        val source = if (udp == null) {
            TcpVideoSource(checkNotNull(videoChannel))
        } else {
            UdpVideoSource(udp, meter, trace = ::trace) {
                resetRequests?.trySend(Unit)
            }
        }
        videoJob = sessionScope.launch {
            val decoder = VideoStreamDecoder(
                source,
                initialSurface = null,
                onVideoSize = { videoSize ->
                    if (generation == sessionGeneration) {
                        trace("video size: $videoSize")
                        recordAbrSwitchSize(generation, videoSize, ::trace)
                        mutableState.update { state ->
                            if (state is ScrcpyState.Failed || state is ScrcpyState.Idle) state
                            else ScrcpyState.Streaming(videoSize, meter.stats)
                        }
                    }
                },
            )
            decoder.meter = meter
            synchronized(outputLock) {
                if (generation != sessionGeneration) return@launch
                decoder.setVisible(videoVisible)
                decoder.setSurface(currentSurface?.let(::AndroidVideoSurfaceTarget))
                videoDecoder = decoder
            }
            val sampler = launch {
                while (isActive) {
                    delay(1000)
                    val report = meter.sampleDetailed(monotonicMs()) ?: continue
                    trace(report.log)
                    val abr = abrController
                    if (abr != null && !abrSwitching && generation == sessionGeneration) {
                        when (val action = abr.onSample(report.abr)) {
                            is AbrAction.SetBitRate -> applyAbrBitRate(action, generation, ::trace)
                            is AbrAction.RestartLevel -> scheduleAbrSwitch(action, generation)
                            null -> Unit
                        }
                    }
                }
            }
            try {
                runCatching {
                    decoder.run()
                }.onFailure {
                    if (generation == sessionGeneration && it !is CancellationException) {
                        val reason = when (it.message) {
                            "UDP video timeout", "UDP keyframe recovery timeout", "UDP background timeout" -> it.message
                            else -> it.javaClass.simpleName
                        }
                        trace("video failed: $reason; closing channels")
                        failUnlessStopped(it)
                        if (udp != null) stopChannels()
                    }
                }
            } finally {
                sampler.cancel()
                resetRequests?.close()
                resetJob?.cancel()
                if (videoDecoder === decoder) {
                    videoDecoder = null
                }
            }
        }
        audioChannel?.let { channel ->
            audioJob = sessionScope.launch {
                try {
                    AudioStreamDecoder(channel, lowLatency = udp != null) { trace("audio: $it") }.run()
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (generation == sessionGeneration && currentCoroutineContext().isActive) {
                        if (udp != null) trace("audio failed: ${error.javaClass.simpleName}")
                        else Log.w("ScrcpyAudio", "Audio forwarding stopped (${error.javaClass.simpleName})")
                    }
                } finally {
                    trace("audio job ending; closing audio channel")
                    channel.close()
                }
            }
        }
    }

    private fun recordAbrSwitchSize(generation: Long, size: VideoSize, trace: (String) -> Unit) {
        val log = synchronized(abrSwitchLock) {
            if (generation != sessionGeneration) return
            val pending = pendingAbrSwitch ?: return
            if (pending.reported || generation != pending.targetGeneration) return
            if (pending.videoSize == null) {
                pending.videoSize = size
                pending.firstSizeMs = (monotonicMs() - pending.startedMs).coerceAtLeast(0L)
            }
            formatAbrSwitchDoneLocked(pending)
        }
        if (log != null) trace(log)
    }

    private fun recordAbrSwitchRendered(generation: Long, trace: (String) -> Unit) {
        val log = synchronized(abrSwitchLock) {
            if (generation != sessionGeneration) return
            val pending = pendingAbrSwitch ?: return
            if (pending.reported || generation != pending.targetGeneration) return
            if (pending.firstRenderedMs == null) {
                pending.firstRenderedMs = (monotonicMs() - pending.startedMs).coerceAtLeast(0L)
            }
            formatAbrSwitchDoneLocked(pending)
        }
        if (log != null) trace(log)
    }

    private fun formatAbrSwitchDoneLocked(pending: PendingAbrSwitch): String? {
        val size = pending.videoSize ?: return null
        val renderedMs = pending.firstRenderedMs ?: return null
        pending.reported = true
        pendingAbrSwitch = null
        val firstSizeMs = pending.firstSizeMs ?: renderedMs
        return """{"event":"abrSwitchDone","fromLevel":"${pending.fromLevel.name}","toLevel":"${pending.toLevel.name}","switchMs":$renderedMs,"firstSizeMs":$firstSizeMs,"width":${size.width},"height":${size.height},"tsMs":${System.currentTimeMillis()}}"""
    }

    private fun applyAbrBitRate(action: AbrAction.SetBitRate, triggerGeneration: Long, trace: (String) -> Unit) {
        val switchScope = abrScope ?: return
        val writer = controller ?: return
        if (triggerGeneration != sessionGeneration) return
        switchScope.launch {
            val started = monotonicMs()
            try {
                writer.setVideoBitRate(action.toBps)
                if (triggerGeneration == sessionGeneration) {
                    val applyMs = (monotonicMs() - started).coerceAtLeast(0L)
                    trace(
                        """{"event":"abrBitrate","fromBps":${action.fromBps},"toBps":${action.toBps},"reason":"${action.reason}","applyMs":$applyMs,"tsMs":${System.currentTimeMillis()}}""",
                    )
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (triggerGeneration == sessionGeneration) {
                    trace("abrBitrate failed: ${error.javaClass.simpleName}")
                }
            }
        }
    }

    private fun scheduleAbrSwitch(decision: AbrAction.RestartLevel, triggerGeneration: Long) {
        val switchScope = abrScope ?: return
        val base = abrBaseConfig ?: return
        synchronized(abrSwitchLock) {
            if (triggerGeneration != sessionGeneration || abrSwitching) return
            abrSwitching = true
            pendingAbrSwitch = PendingAbrSwitch(decision.fromLevel, decision.toLevel, monotonicMs())
        }
        gatewayLog(
            """{"event":"abrSwitch","fromLevel":"${decision.fromLevel.name}","toLevel":"${decision.toLevel.name}","reason":"${decision.reason}","tsMs":${System.currentTimeMillis()}}""",
        )
        abrSwitchJob = switchScope.launch {
            val oldSession = udpSession
            if (oldSession != null) {
                // Send STOP a few times to guard against transient uplink packet loss.
                repeat(3) { attempt ->
                    runCatching { oldSession.send("STOP ${oldSession.key}") }
                    if (attempt < 2) delay(5)
                }
            }
            val nextGeneration = ++sessionGeneration
            synchronized(abrSwitchLock) {
                pendingAbrSwitch?.targetGeneration = nextGeneration
            }
            stopChannels(resetDisplayPower = false)
            delay(60)
            try {
                if (nextGeneration != sessionGeneration) return@launch
                startSessionInternal(
                    config = decision.toLevel.applyTo(base),
                    generation = nextGeneration,
                    skipProbe = true,
                    isHotSwitch = true,
                    level = decision.toLevel,
                    allowPushFallback = true,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (nextGeneration == sessionGeneration) {
                    gatewayLog("abrSwitch failed: ${error.javaClass.simpleName}")
                    stopChannels()
                    clearAbrState()
                    mutableState.value = ScrcpyState.Failed(error)
                }
            } finally {
                synchronized(abrSwitchLock) {
                    if (nextGeneration == sessionGeneration) abrSwitching = false
                }
            }
        }
    }

    private fun triggerPushFallback(level: AbrLevel, triggerGeneration: Long) {
        val switchScope = abrScope ?: return
        val base = abrBaseConfig ?: return
        val bytes = abrServerBytes ?: return
        val priorJob = synchronized(abrSwitchLock) {
            if (triggerGeneration != sessionGeneration) return
            abrSwitching = true
            abrSwitchJob
        }
        abrSwitchJob = switchScope.launch {
            priorJob?.cancel()
            val oldSession = udpSession
            if (oldSession != null) {
                repeat(3) { attempt ->
                    runCatching { oldSession.send("STOP ${oldSession.key}") }
                    if (attempt < 2) delay(5)
                }
            }
            val nextGeneration = ++sessionGeneration
            synchronized(abrSwitchLock) {
                pendingAbrSwitch?.targetGeneration = nextGeneration
            }
            stopChannels(resetDisplayPower = false)
            try {
                adb.push(ByteArrayInputStream(bytes), SERVER_PATH, 0x1A4)
                if (nextGeneration != sessionGeneration) return@launch
                startSessionInternal(
                    config = level.applyTo(base),
                    generation = nextGeneration,
                    skipProbe = true,
                    isHotSwitch = true,
                    level = level,
                    allowPushFallback = false,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: Throwable) {
                if (nextGeneration == sessionGeneration) {
                    gatewayLog("abr push fallback failed: ${error.javaClass.simpleName}")
                    stopChannels()
                    clearAbrState()
                    mutableState.value = ScrcpyState.Failed(error)
                }
            } finally {
                synchronized(abrSwitchLock) {
                    if (nextGeneration == sessionGeneration) abrSwitching = false
                }
            }
        }
    }

    private fun clearAbrState() {
        synchronized(abrSwitchLock) {
            abrSwitching = false
            pendingAbrSwitch = null
        }
        abrSwitchJob?.cancel()
        abrSwitchJob = null
        abrScope?.cancel()
        abrScope = null
        abrController = null
        abrBaseConfig = null
        abrServerBytes = null
        currentUdpSessionNo = null
    }

    suspend fun injectTouch(action: Int, pointerId: Long, x: Int, y: Int, pressure: Float) {
        val videoSize = (state.value as? ScrcpyState.Streaming)?.videoSize ?: return
        controller?.injectTouch(action, pointerId, x, y, videoSize, pressure)
    }

    suspend fun injectKey(action: Int, keyCode: Int) {
        controller?.injectKey(action, keyCode)
    }

    suspend fun injectKeyTap(keyCode: Int, count: Int = 1) {
        controller?.injectKeyTap(keyCode, count)
    }

    suspend fun injectText(text: String) {
        controller?.injectText(text)
    }

    suspend fun setClipboard(text: String, paste: Boolean = false, sequence: Long = 0L) {
        controller?.setClipboard(text, paste, sequence)
    }

    suspend fun toggleDisplayPower() {
        displayPowerMutex.lock()
        try {
            if (state.value !is ScrcpyState.Streaming) return
            val writer = controller ?: return
            val generation = sessionGeneration
            val on = !mutableDisplayPower.value
            writer.setDisplayPower(on)
            if (generation == sessionGeneration) mutableDisplayPower.value = on
        } finally {
            displayPowerMutex.unlock()
        }
    }

    fun stop() {
        sessionGeneration++
        clearAbrState()
        stopChannels(resetDisplayPower = true)
        mutableState.value = ScrcpyState.Idle
    }

    // A later UDP timeout must not mask a server exit, or vice versa.
    private fun failUnlessStopped(error: Throwable) {
        mutableState.update { state ->
            if (state is ScrcpyState.Failed || state is ScrcpyState.Idle) state else ScrcpyState.Failed(error)
        }
    }

    private fun stopChannels(resetDisplayPower: Boolean = true) {
        udpSession?.close()
        udpSession = null
        videoJob?.cancel()
        videoJob = null
        videoDecoder = null
        audioJob?.cancel()
        audioJob = null
        serverJob?.cancel()
        serverJob = null
        serverChannel?.close()
        serverChannel = null
        scope?.cancel()
        scope = null
        videoChannel?.close()
        videoChannel = null
        audioChannel?.close()
        audioChannel = null
        controlChannel?.close()
        controlChannel = null
        controller = null
        if (resetDisplayPower) mutableDisplayPower.value = true
    }

    private suspend fun openWithRetry(service: String): AdbChannel {
        var lastError: Throwable? = null
        repeat(40) {
            try {
                return adb.open(service)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                lastError = error
                delay(100)
            }
        }
        throw IllegalStateException("Timed out opening $service", lastError)
    }

    override fun close() = stop()

    private companion object {
        const val SERVER_VERSION = "4.0"
        const val SERVER_PATH = "/data/local/tmp/ascrcpy-server.jar"
    }
}
