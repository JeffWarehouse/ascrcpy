package ernest.ascrcpy.service

import android.app.Application
import android.view.Surface
import ernest.ascrcpy.R
import ernest.ascrcpy.adb.AdbClient
import ernest.ascrcpy.adb.AdbConnectionState
import ernest.ascrcpy.adb.DefaultAdbClient
import ernest.ascrcpy.scrcpy.ScrcpyClient
import ernest.ascrcpy.scrcpy.ScrcpyConfig
import ernest.ascrcpy.scrcpy.ScrcpyState
import ernest.ascrcpy.ui.main.TailcatForwarder
import java.io.InputStream
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

internal interface MirroringServiceHost {
  fun startForegroundMirroring()
  fun stopForegroundMirroring()
}

internal interface TailcatHandle {
  suspend fun start(address: String, remotePort: Int): Int
  suspend fun start(address: String, remotePorts: List<Int>): Map<Int, Int>
  fun stop(): Deferred<Boolean>?
  fun close()
}

internal class TailcatForwarderHandle(private val forwarder: TailcatForwarder) : TailcatHandle {
  override suspend fun start(address: String, remotePort: Int): Int = forwarder.start(address, remotePort)
  override suspend fun start(address: String, remotePorts: List<Int>): Map<Int, Int> =
    forwarder.start(address, remotePorts)
  override fun stop(): Deferred<Boolean>? = forwarder.stop()
  override fun close() = forwarder.close()
}

internal sealed interface SessionConsoleEvent {
  data object StartingScrcpy : SessionConsoleEvent
  data class Failure(val stackTrace: String) : SessionConsoleEvent
  data class Disconnected(val failureMessage: String?) : SessionConsoleEvent
}

/**
 * Owns the long-lived ADB and scrcpy session across Activity/ViewModel recreation and coordinates
 * foreground service lifecycle plus seamless Surface rebinding.
 */
internal class MirroringSessionController(
  val client: AdbClient,
  val scrcpy: ScrcpyClient,
  val tailcat: TailcatHandle,
  private val serviceHost: MirroringServiceHost,
  private val serverOpener: () -> InputStream,
  private val tailcatStopFailedMessage: String,
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate),
  private val surfaceValidator: (Any) -> Boolean = { (it as Surface).isValid },
  private val surfaceSetter: (Any?) -> Unit = { scrcpy.setSurface(it as Surface?) },
  private val scrcpyStarter: suspend (InputStream, Any?, ScrcpyConfig) -> Unit = { server, output, config ->
    scrcpy.start(server, output as Surface?, config)
  },
  private val scrcpyStopper: () -> Unit = { scrcpy.stop() },
) {
  private val mutableActiveConnectionKey = MutableStateFlow<String?>(null)
  val activeConnectionKey: StateFlow<String?> = mutableActiveConnectionKey.asStateFlow()

  private val mutableMirroringActive = MutableStateFlow(false)
  val mirroringActive: StateFlow<Boolean> = mutableMirroringActive.asStateFlow()

  private val mutableStartingMirroring = MutableStateFlow(false)
  val startingMirroring: StateFlow<Boolean> = mutableStartingMirroring.asStateFlow()

  private val mutableConsoleEvents = MutableSharedFlow<SessionConsoleEvent>(extraBufferCapacity = 8)
  val consoleEvents: SharedFlow<SessionConsoleEvent> = mutableConsoleEvents.asSharedFlow()

  private var surface: Any? = null
  private var mirrorJob: Job? = null
  private var surfaceStartJob: Job? = null
  private var requestedStreamConfig: ScrcpyConfig? = null

  init {
    scope.launch {
      combine(scrcpy.state, client.state) { streamState, connectionState ->
        streamState to connectionState
      }.collect { (streamState, connectionState) ->
        if (connectionState !is AdbConnectionState.Connected && mutableActiveConnectionKey.value != null) {
          mutableActiveConnectionKey.value = null
        }
        val active = mutableMirroringActive.value
        val starting = mirrorJob?.isActive == true
        if (active && !starting && (streamState is ScrcpyState.Idle || streamState is ScrcpyState.Failed)) {
          if (streamState is ScrcpyState.Failed) {
            requestedStreamConfig = null
          }
          mutableMirroringActive.value = false
          serviceHost.stopForegroundMirroring()
        }
      }
    }
  }

  fun setActiveConnectionKey(key: String?) {
    mutableActiveConnectionKey.value = key
  }

  fun attachSurface(value: Surface) = attachSurfaceToken(value)

  fun detachSurface(value: Surface) = detachSurfaceToken(value)

  internal fun attachSurfaceToken(value: Any) {
    surface = value
    surfaceSetter(value)
    val streamState = scrcpy.state.value
    if (streamState is ScrcpyState.Idle || streamState is ScrcpyState.Failed) {
      scheduleMirroring(SURFACE_SETTLE_DELAY_MILLIS)
    }
  }

  internal fun detachSurfaceToken(value: Any) {
    if (surface !== value) return
    surface = null
    surfaceSetter(null)
    val streamState = scrcpy.state.value
    if (mirrorJob?.isActive != true && (streamState is ScrcpyState.Idle || streamState is ScrcpyState.Failed)) {
      surfaceStartJob?.cancel()
    }
  }

  fun requestMirroring(config: ScrcpyConfig) {
    requestedStreamConfig = config
  }

  fun startMirroring(config: ScrcpyConfig) {
    requestMirroring(config)
    scheduleMirroring()
  }

  fun scheduleMirroring(delayMillis: Long = 0) {
    surfaceStartJob?.cancel()
    surfaceStartJob = scope.launch {
      if (delayMillis > 0) delay(delayMillis)
      startMirroringIfReady()
    }
  }

  private fun startMirroringIfReady() {
    val config = requestedStreamConfig ?: return
    val output = surface
    val streamState = scrcpy.state.value
    if (client.state.value !is AdbConnectionState.Connected || output == null || !surfaceValidator(output) ||
      mirrorJob?.isActive == true || (streamState !is ScrcpyState.Idle && streamState !is ScrcpyState.Failed)
    ) return
    mutableMirroringActive.value = true
    serviceHost.startForegroundMirroring()
    mirrorJob = scope.launch {
      mutableStartingMirroring.value = true
      mutableConsoleEvents.tryEmit(SessionConsoleEvent.StartingScrcpy)
      runCatching {
        serverOpener().use { server ->
          scrcpyStarter(server, output, config)
        }
      }.onFailure { error ->
        if (error !is CancellationException) {
          mutableConsoleEvents.tryEmit(SessionConsoleEvent.Failure(error.stackTraceToString()))
          val state = scrcpy.state.value
          if (state is ScrcpyState.Idle || state is ScrcpyState.Failed) {
            mutableMirroringActive.value = false
            serviceHost.stopForegroundMirroring()
          }
        }
      }
      mutableStartingMirroring.value = false
    }
  }

  fun stopMirroring() {
    requestedStreamConfig = null
    mutableMirroringActive.value = false
    surfaceStartJob?.cancel()
    mirrorJob?.cancel()
    scrcpyStopper()
    serviceHost.stopForegroundMirroring()
  }

  suspend fun closeSession(): Boolean {
    requestedStreamConfig = null
    mutableMirroringActive.value = false
    val failure = try {
      try {
        surfaceStartJob?.cancelAndJoin()
        mirrorJob?.cancelAndJoin()
        scrcpyStopper()
        client.disconnect()
      } finally {
        check(tailcat.stop()?.await() != false) { tailcatStopFailedMessage }
      }
      null
    } catch (error: CancellationException) {
      throw error
    } catch (error: Exception) {
      error
    } finally {
      serviceHost.stopForegroundMirroring()
    }
    mutableActiveConnectionKey.value =
      activeConnectionKey.value.takeIf { client.state.value is AdbConnectionState.Connected }
    mutableConsoleEvents.tryEmit(SessionConsoleEvent.Disconnected(failure?.message))
    return failure == null && client.state.value == AdbConnectionState.Disconnected
  }

  fun shouldKeepForeground(): Boolean {
    val state = scrcpy.state.value
    return mutableMirroringActive.value ||
      mirrorJob?.isActive == true ||
      state is ScrcpyState.InstallingServer ||
      state is ScrcpyState.StartingServer ||
      state is ScrcpyState.ConnectingStreams ||
      state is ScrcpyState.Streaming
  }

  companion object {
    const val SURFACE_SETTLE_DELAY_MILLIS = 300L

    @Volatile private var instance: MirroringSessionController? = null

    fun get(application: Application): MirroringSessionController =
      instance ?: synchronized(this) {
        instance ?: create(application).also { instance = it }
      }

    private fun create(application: Application): MirroringSessionController {
      val client = DefaultAdbClient.factory(application).create()
      val scrcpy = ScrcpyClient(client)
      val tailcat = TailcatForwarderHandle(TailcatForwarder(application))
      val serviceHost = object : MirroringServiceHost {
        override fun startForegroundMirroring() = MirroringService.start(application)
        override fun stopForegroundMirroring() = MirroringService.stop(application)
      }
      return MirroringSessionController(
        client = client,
        scrcpy = scrcpy,
        tailcat = tailcat,
        serviceHost = serviceHost,
        serverOpener = { application.assets.open("scrcpy-server-v4.0") },
        tailcatStopFailedMessage = application.getString(R.string.tailcat_stop_failed),
      )
    }
  }
}
