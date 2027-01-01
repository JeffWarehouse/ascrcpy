package ernest.ascrcpy.scrcpy

import android.util.Log
import android.view.Surface
import ernest.ascrcpy.adb.AdbChannel
import ernest.ascrcpy.adb.AdbClient
import java.io.Closeable
import java.io.InputStream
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
        try {
            mutableState.value = ScrcpyState.InstallingServer
            adb.push(server, SERVER_PATH, 0x1A4)
            val scid = Random.nextInt(1, Int.MAX_VALUE)
            mutableState.value = ScrcpyState.StartingServer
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
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            serverJob = scope!!.launch {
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
                        trace("server shell EOF")
                        failUnlessStopped(IllegalStateException("scrcpy server exited"))
                    }
                } catch (error: CancellationException) {
                    throw error
                } catch (error: Exception) {
                    if (generation == sessionGeneration && currentCoroutineContext().isActive) {
                        trace("server shell failed: ${error.javaClass.simpleName}")
                        failUnlessStopped(error)
                    }
                } finally {
                    channel?.close()
                    if (serverChannel === channel) serverChannel = null
                }
            }
            mutableState.value = ScrcpyState.ConnectingStreams
            val socketName = "scrcpy_${scid.toString(16).padStart(8, '0')}"
            val udp = if (gateway != null) {
                // READY confirms the gateway consumed the video slot and its dummy byte.
                val session = UdpGatewayProbe.handshake(
                    gateway, config.udpGatewayPort, socketName.removePrefix("scrcpy_"), gatewayLog,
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
            val meter = VideoMeter(udp != null)
            val resetRequests = if (udp != null) Channel<Unit>(Channel.CONFLATED) else null
            val resetJob = resetRequests?.let { requests ->
                scope!!.launch {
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
            videoJob = scope!!.launch {
                val decoder = VideoStreamDecoder(
                    source,
                    initialSurface = null,
                    onVideoSize = { videoSize ->
                        if (generation == sessionGeneration) {
                            trace("video size: $videoSize")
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
                        meter.sample(monotonicMs())?.let(::trace)
                    }
                }
                try {
                    runCatching {
                        decoder.run()
                    }.onFailure {
                        if (generation == sessionGeneration && it !is kotlinx.coroutines.CancellationException) {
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
                audioJob = scope!!.launch {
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
        } catch (error: Throwable) {
            if (generation == sessionGeneration) {
                stopChannels()
                if (error !is CancellationException) {
                    if (config.udpGatewayHost != null) Log.w("UdpGateway", "Startup failed: ${error.javaClass.simpleName}")
                    mutableState.value = ScrcpyState.Failed(error)
                }
            }
            throw error
        }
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
        stopChannels()
        mutableState.value = ScrcpyState.Idle
    }

    // A later UDP timeout must not mask a server exit, or vice versa.
    private fun failUnlessStopped(error: Throwable) {
        mutableState.update { state ->
            if (state is ScrcpyState.Failed || state is ScrcpyState.Idle) state else ScrcpyState.Failed(error)
        }
    }

    private fun stopChannels() {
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
        mutableDisplayPower.value = true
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
