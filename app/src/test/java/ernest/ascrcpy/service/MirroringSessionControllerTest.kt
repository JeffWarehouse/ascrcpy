package ernest.ascrcpy.service

import ernest.ascrcpy.adb.AdbChannel
import ernest.ascrcpy.adb.AdbClient
import ernest.ascrcpy.adb.AdbCommandResult
import ernest.ascrcpy.adb.AdbConnectionState
import ernest.ascrcpy.adb.AdbDevice
import ernest.ascrcpy.adb.AdbEndpoint
import ernest.ascrcpy.scrcpy.ScrcpyClient
import ernest.ascrcpy.scrcpy.ScrcpyConfig
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MirroringSessionControllerTest {
  @Test fun detachDoesNotStopMirroringAndReattachRebindsSurface(): Unit = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val adb = FakeAdbClient()
    adb.connect(AdbEndpoint("127.0.0.1", 5555))
    val scrcpy = ScrcpyClient(adb)
    val serviceHost = FakeServiceHost()
    val tailcat = FakeTailcatHandle()
    val assignedSurfaces = mutableListOf<Any?>()
    var startCount = 0
    var stopCount = 0
    val sessionGate = CompletableDeferred<Unit>()

    val controller = MirroringSessionController(
      client = adb,
      scrcpy = scrcpy,
      tailcat = tailcat,
      serviceHost = serviceHost,
      serverOpener = { ByteArrayInputStream(byteArrayOf(1, 2, 3)) },
      tailcatStopFailedMessage = "tailcat stop failed",
      scope = scope,
      surfaceValidator = { true },
      surfaceSetter = { assignedSurfaces.add(it) },
      scrcpyStarter = { _, _, _ ->
        startCount++
        sessionGate.await()
      },
      scrcpyStopper = {
        stopCount++
        sessionGate.complete(Unit)
      },
    )

    val surface1 = Any()
    val surface2 = Any()
    controller.setActiveConnectionKey("tcp:127.0.0.1:5555")
    controller.attachSurfaceToken(surface1)
    controller.startMirroring(ScrcpyConfig())
    delay(20)

    assertEquals(1, startCount)
    assertEquals(1, serviceHost.startCalls)
    assertTrue(controller.mirroringActive.value)
    assertEquals(listOf<Any?>(surface1), assignedSurfaces)

    // Detach surface1 (simulate moving to background): must NOT stop mirroring or foreground service.
    controller.detachSurfaceToken(surface1)
    assertEquals(0, stopCount)
    assertEquals(0, serviceHost.stopCalls)
    assertTrue(controller.mirroringActive.value)
    assertEquals(listOf<Any?>(surface1, null), assignedSurfaces)

    // Reattach surface2 (simulate returning to foreground): rebinds without restarting scrcpy.
    controller.attachSurfaceToken(surface2)
    delay(350)
    assertEquals(1, startCount)
    assertEquals(listOf<Any?>(surface1, null, surface2), assignedSurfaces)

    // Explicit closeSession stops mirroring, disconnects ADB, stops tailcat and foreground service.
    assertTrue(controller.closeSession())
    assertEquals(1, stopCount)
    assertEquals(1, serviceHost.stopCalls)
    assertEquals(1, tailcat.stopCalls)
    assertFalse(controller.mirroringActive.value)
    assertNull(controller.activeConnectionKey.value)
    assertEquals(AdbConnectionState.Disconnected, adb.state.value)
    scope.cancel()
  }

  @Test fun disconnectFromNotificationClearsActiveSession(): Unit = runBlocking {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    val adb = FakeAdbClient()
    adb.connect(AdbEndpoint("127.0.0.1", 5555))
    val scrcpy = ScrcpyClient(adb)
    val serviceHost = FakeServiceHost()
    val tailcat = FakeTailcatHandle()

    val controller = MirroringSessionController(
      client = adb,
      scrcpy = scrcpy,
      tailcat = tailcat,
      serviceHost = serviceHost,
      serverOpener = { ByteArrayInputStream(byteArrayOf()) },
      tailcatStopFailedMessage = "tailcat stop failed",
      scope = scope,
      surfaceValidator = { true },
      surfaceSetter = {},
      scrcpyStarter = { _, _, _ -> },
      scrcpyStopper = {},
    )

    controller.setActiveConnectionKey("tcp:127.0.0.1:5555")
    controller.attachSurfaceToken(Any())
    controller.startMirroring(ScrcpyConfig())
    delay(20)
    assertTrue(controller.shouldKeepForeground())

    controller.stopMirroring()
    assertFalse(controller.shouldKeepForeground())
    assertEquals(1, serviceHost.stopCalls)
    scope.cancel()
  }

  private class FakeServiceHost : MirroringServiceHost {
    var startCalls = 0
    var stopCalls = 0
    override fun startForegroundMirroring() { startCalls++ }
    override fun stopForegroundMirroring() { stopCalls++ }
  }

  private class FakeTailcatHandle : TailcatHandle {
    var stopCalls = 0
    override suspend fun start(address: String, remotePort: Int): Int = 10000
    override suspend fun start(address: String, remotePorts: List<Int>): Map<Int, Int> = emptyMap()
    override fun stop(): Deferred<Boolean> {
      stopCalls++
      return CompletableDeferred(true)
    }
    override fun close() = Unit
  }

  private class FakeAdbClient : AdbClient {
    private val mutableState = MutableStateFlow<AdbConnectionState>(AdbConnectionState.Disconnected)
    override val state: StateFlow<AdbConnectionState> = mutableState

    override suspend fun connect(endpoint: AdbEndpoint): AdbDevice {
      val device = AdbDevice(endpoint, "device::", emptyMap())
      mutableState.value = AdbConnectionState.Connected(device)
      return device
    }

    override suspend fun disconnect() {
      mutableState.value = AdbConnectionState.Disconnected
    }

    override suspend fun shell(command: String): AdbCommandResult =
      AdbCommandResult(ByteArray(0), 0)

    override suspend fun push(source: InputStream, remotePath: String, mode: Int) = Unit

    override suspend fun pull(remotePath: String, destination: OutputStream) = Unit

    override suspend fun open(service: String): AdbChannel =
      throw UnsupportedOperationException("Not needed in unit test")

    override fun close() {
      mutableState.value = AdbConnectionState.Disconnected
    }
  }
}
