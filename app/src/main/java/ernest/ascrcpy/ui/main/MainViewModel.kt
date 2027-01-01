package ernest.ascrcpy.ui.main

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import androidx.annotation.StringRes
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import ernest.ascrcpy.R
import ernest.ascrcpy.adb.AdbClient
import ernest.ascrcpy.adb.AdbConnectionState
import ernest.ascrcpy.adb.AdbEndpoint
import ernest.ascrcpy.adb.AdbDevice
import ernest.ascrcpy.adb.DefaultAdbClient
import ernest.ascrcpy.adb.transport.UsbAdbTransport
import ernest.ascrcpy.scrcpy.ScrcpyClient
import ernest.ascrcpy.scrcpy.ScrcpyState
import ernest.ascrcpy.service.MirroringSessionController
import ernest.ascrcpy.service.SessionConsoleEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

enum class ConnectionMethod { TCP, TAILCAT, TAILCAT_WIRELESS, WIRELESS_CODE, WIRELESS_QR, USB }

enum class OrientationMode(internal val preferenceValue: String) {
  FOLLOW_SYSTEM("follow_system"),
  LOCK_PORTRAIT("lock_portrait"),
  LOCK_LANDSCAPE("lock_landscape"),
}

private const val ORIENTATION_MODE_KEY = "orientation_mode_v1"
private const val ALLOW_IN_APP_ROTATION_KEY = "allow_in_app_rotation_v1"

internal fun loadInitialSettings(preferences: SharedPreferences, streamSettings: StreamSettings): MainUiState {
  val savedMode = preferences.getString(ORIENTATION_MODE_KEY, null)
  return MainUiState(
    orientationMode = OrientationMode.entries.firstOrNull { it.preferenceValue == savedMode }
      ?: OrientationMode.FOLLOW_SYSTEM,
    allowInAppRotation = preferences.getBoolean(ALLOW_IN_APP_ROTATION_KEY, false),
    streamSettings = streamSettings,
  )
}

internal fun SharedPreferences.saveOrientationMode(mode: OrientationMode) {
  edit().putString(ORIENTATION_MODE_KEY, mode.preferenceValue).apply()
}

data class SavedWirelessDevice(
  val guid: String,
  val name: String,
  val routeHost: String,
  val lastPort: String = "",
)

internal fun wirelessConnectionEndpoint(
  pairingHost: String,
  discoveredHost: String,
  discoveredPort: Int,
): AdbEndpoint = AdbEndpoint(
  if (pairingHost.isTailscaleAddress()) pairingHost else discoveredHost,
  discoveredPort,
)

data class MainUiState(
  val host: String = "192.168.68.59",
  val hostHistory: List<String> = emptyList(),
  val connectionHistory: List<ConnectionHistoryEntry> = emptyList(),
  val activeConnectionKey: String? = null,
  val port: String = "5555",
  val tailcatAddress: String = "",
  val method: ConnectionMethod = ConnectionMethod.TCP,
  val pairingHost: String = "",
  val pairingPort: String = "",
  val pairingCode: String = "",
  val wirelessCodePaired: Boolean = false,
  val savedWirelessDevices: List<SavedWirelessDevice> = emptyList(),
  val selectedWirelessGuid: String? = null,
  val qrPayload: String? = null,
  val connectionState: AdbConnectionState = AdbConnectionState.Disconnected,
  val console: String = "",
  val busy: Boolean = false,
  val displayPower: Boolean = true,
  val allowInAppRotation: Boolean = false,
  val scrcpyState: ScrcpyState = ScrcpyState.Idle,
  val streamSettings: StreamSettings = StreamSettings(),
  val orientationMode: OrientationMode = OrientationMode.FOLLOW_SYSTEM,
) {
  val connected: Boolean get() = connectionState is AdbConnectionState.Connected
}

class MainViewModel(application: Application) : AndroidViewModel(application) {
  private val preferences = application.getSharedPreferences("connection_history", Application.MODE_PRIVATE)
  private val streamSettingsStore = StreamSettingsStore(preferences)
  private val savedHosts = preferences.getString(HOST_HISTORY_KEY, null)
    ?.split('\n')?.filter(String::isNotBlank)?.distinct().orEmpty()
  private val savedWirelessDevices = loadSavedWirelessDevices()
  private val connectionHistory = loadConnectionHistory()
  private val initialSettings = loadInitialSettings(preferences, streamSettingsStore.load())
  private val sessionController = MirroringSessionController.get(application)
  private val client: AdbClient get() = sessionController.client
  internal val deviceClient: AdbClient get() = client
  private val scrcpy: ScrcpyClient get() = sessionController.scrcpy
  private val tailcat get() = sessionController.tailcat
  private val usbManager = application.getSystemService(Context.USB_SERVICE) as UsbManager
  private var qrDiscovery: WirelessAdbDiscovery? = null
  private var codeDiscovery: WirelessAdbDiscovery? = null
  private var savedDiscovery: WirelessAdbDiscovery? = null
  private var qrJob: Job? = null
  private var savedReconnectJob: Job? = null
  private val form = MutableStateFlow(initialSettings.copy(
    host = savedHosts.firstOrNull() ?: "192.168.68.59",
    hostHistory = savedHosts,
    connectionHistory = connectionHistory,
    savedWirelessDevices = savedWirelessDevices,
  ))
  private val touchDispatcher = SerialTouchDispatcher(viewModelScope) { action, pointerId, x, y, pressure ->
    scrcpy.injectTouch(action, pointerId, x, y, pressure)
  }

  init {
    restoreSavedWirelessPairing()
    viewModelScope.launch {
      sessionController.consoleEvents.collect { event ->
        when (event) {
          SessionConsoleEvent.StartingScrcpy ->
            form.update { copy(console = string(R.string.log_starting_scrcpy)) }
          is SessionConsoleEvent.Failure ->
            form.update { copy(console = event.stackTrace) }
          is SessionConsoleEvent.Disconnected -> {
            val text = event.failureMessage?.let {
              string(R.string.log_disconnect_failed, it)
            } ?: string(R.string.log_disconnected)
            form.update { copy(console = text) }
          }
        }
      }
    }
  }

  private val sessionFlow = combine(
    client.state,
    scrcpy.state,
    scrcpy.displayPower,
    sessionController.activeConnectionKey,
    sessionController.startingMirroring,
  ) { connection, scrcpyState, displayPower, activeKey, startingMirroring ->
    SessionUiSnapshot(connection, scrcpyState, displayPower, activeKey, startingMirroring)
  }

  val uiState: StateFlow<MainUiState> = combine(form, sessionFlow) { current, session ->
    val sessionMessage = scrcpySessionMessage(session.scrcpyState, string(R.string.unknown_error))
    current.copy(
      busy = current.busy || session.startingMirroring,
      activeConnectionKey = session.activeConnectionKey ?: current.activeConnectionKey.takeIf {
        session.connectionState is AdbConnectionState.Connected
      },
      connectionState = session.connectionState,
      scrcpyState = session.scrcpyState,
      displayPower = session.displayPower,
      console = sessionMessage?.let { string(it.resourceId, *it.arguments.toTypedArray()) } ?: current.console,
    )
  }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), initialSettings)

  fun setHost(value: String) = form.update { copy(host = value.trim()) }

  fun setPort(value: String) = form.update { copy(port = value.filter(Char::isDigit).take(5)) }
  fun setTailcatAddress(value: String) = form.update { copy(tailcatAddress = value.trim()) }
  fun setMethod(value: ConnectionMethod) {
    stopQrPairing()
    if (value != ConnectionMethod.WIRELESS_CODE) stopSavedReconnect()
    form.update { copy(method = value, port = when (value) {
      ConnectionMethod.TCP -> if (port.isBlank()) "5555" else port
      ConnectionMethod.TAILCAT -> if (method != value) "5555" else port
      ConnectionMethod.WIRELESS_CODE, ConnectionMethod.TAILCAT_WIRELESS -> if (method != value) "" else port
      else -> port
    }) }
  }
  fun setPairingHost(value: String) = form.update {
    copy(pairingHost = value.trim(), wirelessCodePaired = false)
  }
  fun setPairingPort(value: String) = form.update { copy(pairingPort = value.filter(Char::isDigit).take(5)) }
  fun setPairingCode(value: String) = form.update { copy(pairingCode = value.filter(Char::isDigit).take(6)) }
  fun setAllowInAppRotation(enabled: Boolean) {
    preferences.edit().putBoolean(ALLOW_IN_APP_ROTATION_KEY, enabled).apply()
    form.update { copy(allowInAppRotation = enabled) }
  }

  fun setOrientationMode(mode: OrientationMode) {
    preferences.saveOrientationMode(mode)
    form.update { copy(orientationMode = mode) }
  }

  fun setStreamQuality(quality: StreamQuality) {
    saveStreamSettings(form.value.streamSettings.copy(quality = quality))
  }

  fun setUdpGatewayEnabled(enabled: Boolean) {
    saveStreamSettings(form.value.streamSettings.copy(udpGatewayEnabled = enabled))
  }

  fun setStreamAudioEnabled(enabled: Boolean) {
    saveStreamSettings(form.value.streamSettings.copy(audioEnabled = enabled))
  }

  private fun saveStreamSettings(settings: StreamSettings) {
    streamSettingsStore.save(settings)
    form.update { copy(streamSettings = settings) }
  }

  fun usbDevices(): List<UsbDevice> = UsbAdbTransport.discover(usbManager)
  fun hasUsbPermission(device: UsbDevice): Boolean = usbManager.hasPermission(device)

  fun deleteHost(host: String) {
    val updated = form.value.hostHistory.filterNot { it == host }
    preferences.edit().putString(HOST_HISTORY_KEY, updated.joinToString("\n")).apply()
    form.update { copy(hostHistory = updated) }
  }

  fun selectConnectionHistory(key: String) {
    form.selectConnectionHistory(key)
  }

  fun switchDevice(key: String) {
    viewModelScope.launch {
      if (client.state.value !is AdbConnectionState.Connected) return@launch
      form.switchDevice(key, ::closeSession, ::connect)
    }
  }

  fun deleteConnectionHistory(key: String) {
    val updated = form.value.connectionHistory.filterNot { it.key == key }
    persistConnectionHistory(updated)
    form.update { copy(connectionHistory = updated) }
  }

  fun connect() {
    if (form.value.busy) return
    if (form.value.method == ConnectionMethod.TAILCAT_WIRELESS) {
      connectTailcatWireless(pair = false)
      return
    }
    val snapshot = form.value
    stopSavedReconnect()
    val port = snapshot.port.toIntOrNull()
    if (port == null || port !in 1..65535) {
      form.update { copy(console = string(R.string.log_invalid_port)) }
      return
    }
    if (snapshot.method == ConnectionMethod.TAILCAT &&
      (snapshot.tailcatAddress.isBlank() || snapshot.tailcatAddress.any(Char::isWhitespace))) {
      form.update { copy(console = string(R.string.log_invalid_tailcat_address)) }
      return
    }
    if (snapshot.method != ConnectionMethod.TAILCAT) rememberHost(snapshot.host)
    viewModelScope.launch {
      form.update { copy(busy = true, console = string(R.string.log_opening_connection)) }
      runCatching {
        when (snapshot.method) {
          ConnectionMethod.TAILCAT -> {
            form.update { copy(console = string(R.string.log_starting_tailcat)) }
            val localPort = tailcat.start(snapshot.tailcatAddress, port)
            client.connect(AdbEndpoint("127.0.0.1", localPort))
          }
          ConnectionMethod.WIRELESS_CODE, ConnectionMethod.WIRELESS_QR ->
            client.connectWireless(AdbEndpoint(snapshot.host, port))
          else -> client.connect(AdbEndpoint(snapshot.host, port))
        }
      }
        .onSuccess { device ->
          requestMirroring()
          rememberConnection(snapshot)
          if (snapshot.method == ConnectionMethod.WIRELESS_CODE) {
            snapshot.selectedWirelessGuid?.let { guid ->
              saveWirelessPairing(guid, snapshot.host, port, deviceName(device, snapshot.host))
            }
          }
          form.update { copy(console = string(R.string.log_connected, device.banner)) }
        }
        .onFailure { error ->
          tailcat.stop()
          form.update { copy(console = error.message ?: string(R.string.unknown_error)) }
        }
      form.update { copy(busy = false) }
      scheduleMirroring()
    }
  }

  private fun connectTailcatWireless(pair: Boolean) {
    if (form.value.busy) return
    val snapshot = form.value
    val connectionPort = snapshot.port.toIntOrNull()?.takeIf { it in 1..65535 }
    val ports = tailcatPairingPorts(snapshot.pairingPort, snapshot.port)
    if (!validTailcatAddress(snapshot.tailcatAddress)) {
      form.update { copy(console = string(R.string.log_invalid_tailcat_address)) }
      return
    }
    if (connectionPort == null || (pair && (ports == null || !snapshot.pairingCode.matches(Regex("[0-9]{6}"))))) {
      form.update { copy(console = string(R.string.log_invalid_tailcat_pairing)) }
      return
    }
    form.update { copy(busy = true, console = string(R.string.log_starting_tailcat)) }
    viewModelScope.launch {
      var keepForwarder = false
      try {
        val pairingPort = ports?.pairing
        val remotePorts = if (pair && pairingPort != null) listOf(pairingPort, connectionPort) else listOf(connectionPort)
        val mappings = try {
          tailcat.start(snapshot.tailcatAddress, remotePorts)
        } catch (error: CancellationException) {
          throw error
        } catch (error: Exception) {
          logTailcatFailure("forwarding", error)
          form.update { copy(console = string(R.string.log_tailcat_forwarding_failed)) }
          return@launch
        }
        var pairingConfirmed = false
        var pairingUnconfirmed = false
        if (pair && pairingPort != null) {
          form.update { copy(console = string(R.string.log_pairing)) }
          try {
            withTimeout(30_000) {
              client.pairWireless(AdbEndpoint("127.0.0.1", mappings.getValue(pairingPort)), snapshot.pairingCode)
            }
            pairingConfirmed = true
            form.update { copy(pairingCode = "") }
            android.util.Log.i(TAILCAT_LOG_TAG, "stage=pairing complete")
          } catch (error: CancellationException) {
            throw error
          } catch (error: Exception) {
            // Some targets commit the key before closing the pairing protocol. Try the TLS
            // connection before deciding that pairing failed.
            pairingUnconfirmed = true
            logTailcatFailure("pairing", error)
          }
        }
        val device = try {
          withTimeout(30_000) {
            client.connectWireless(AdbEndpoint("127.0.0.1", mappings.getValue(connectionPort)))
          }
        } catch (error: CancellationException) {
          throw error
        } catch (error: Exception) {
          logTailcatFailure("tls_connect", error)
          val message = tailcatConnectionFailureMessage(pairingConfirmed, pairingUnconfirmed)
          form.update { copy(console = string(message)) }
          return@launch
        }
        keepForwarder = true
        requestMirroring()
        rememberConnection(snapshot)
        form.update { copy(console = string(R.string.log_connected, device.banner),
          pairingCode = if (pair) "" else pairingCode) }
        android.util.Log.i(TAILCAT_LOG_TAG,
          "stage=tls_connect complete state=${client.state.value.javaClass.simpleName}" +
            if (pairingUnconfirmed) " pairing_recovered=true" else "")
        scheduleMirroring()
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        logTailcatFailure("unexpected", error)
        form.update { copy(console = string(R.string.log_tailcat_wireless_failed)) }
      } finally {
        if (!keepForwarder) tailcat.stop()
        form.update { copy(busy = false) }
      }
    }
  }

  fun connectUsb(device: UsbDevice) {
    if (!usbManager.hasPermission(device)) {
      form.update { copy(console = string(R.string.log_usb_denied)) }
      return
    }
    viewModelScope.launch {
      form.update { copy(busy = true, console = string(R.string.log_opening_connection)) }
      runCatching { client.connectUsb(device) }
        .onSuccess { target ->
          requestMirroring()
          form.update { copy(console = string(R.string.log_connected, target.banner)) }
          scheduleMirroring()
        }
        .onFailure { error -> form.update { copy(console = error.message ?: string(R.string.unknown_error)) } }
      form.update { copy(busy = false) }
    }
  }

  fun reportUsbError(message: String) = form.update { copy(console = message) }

  fun pairWithCode() {
    if (form.value.method == ConnectionMethod.TAILCAT_WIRELESS) {
      connectTailcatWireless(pair = true)
      return
    }
    stopSavedReconnect()
    val snapshot = form.value
    val port = snapshot.pairingPort.toIntOrNull()
    if (snapshot.pairingHost.isBlank() || port == null || port !in 1..65535 ||
      !snapshot.pairingCode.matches(Regex("[0-9]{6}"))) {
      form.update { copy(console = string(R.string.log_invalid_pairing)) }
      return
    }
    if (form.value.busy || codeDiscovery != null) return
    val connections = Channel<WirelessAdbDiscovery.ResolvedService>(Channel.UNLIMITED)
    val discovery = WirelessAdbDiscovery(getApplication(), pairingServiceName = null,
      onPairing = {},
      onConnection = { connections.trySend(it) },
      // Pairing can still succeed when mDNS is unavailable. In that case the timeout below exposes
      // the manual connection-port fallback instead of failing the pairing operation.
      onError = {})
    codeDiscovery = discovery
    val discoveryAvailable = try {
      discovery.start()
      true
    } catch (_: Exception) {
      discovery.stop()
      false
    }
    viewModelScope.launch {
      form.update { copy(busy = true, console = string(R.string.log_pairing)) }
      try {
        val guid = client.pairWireless(AdbEndpoint(snapshot.pairingHost, port), snapshot.pairingCode)
        saveWirelessPairing(guid, snapshot.pairingHost, null)
        form.update { copy(console = string(R.string.log_finding_connection, guid)) }
        val connection = if (discoveryAvailable) awaitConnectableConnection(
          connections, guid, snapshot.pairingHost, WIRELESS_DISCOVERY_TIMEOUT_MILLIS,
        ) else null
        if (connection == null) {
          showWirelessCodeFallback(snapshot.pairingHost, "", guid)
        } else {
          saveWirelessPairing(guid, snapshot.pairingHost, connection.port)
          // Preserve an explicitly entered Tailscale address to keep that route. For ordinary
          // Wi-Fi pairing, use the address resolved with the matching connection service.
          val endpoint = wirelessConnectionEndpoint(
            snapshot.pairingHost,
            connection.host,
            connection.port,
          )
          runCatching { client.connectWireless(endpoint) }
            .onSuccess { target ->
              requestMirroring()
              saveWirelessPairing(guid, snapshot.pairingHost, connection.port,
                deviceName(target, snapshot.pairingHost))
              form.update { copy(host = snapshot.pairingHost, port = connection.port.toString(),
                pairingCode = "", wirelessCodePaired = true,
                console = string(R.string.log_connected, target.banner)) }
              scheduleMirroring()
            }
            .onFailure { error ->
              showWirelessCodeFallback(snapshot.pairingHost, connection.port.toString(), guid,
                error.message ?: string(R.string.unknown_error))
            }
        }
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        form.update { copy(console = error.message ?: string(R.string.unknown_error)) }
      } finally {
        discovery.stop()
        if (codeDiscovery === discovery) codeDiscovery = null
        connections.close()
        form.update { copy(busy = false) }
      }
    }
  }

  private fun showWirelessCodeFallback(host: String, port: String, guid: String, reason: String? = null) {
    form.update { copy(host = host, port = port, pairingCode = "", wirelessCodePaired = true,
      console = if (reason == null) string(R.string.log_connection_not_found, guid)
      else string(R.string.log_auto_connection_failed, reason)) }
  }

  private fun restoreSavedWirelessPairing() {
    val selectedGuid = preferences.getString(SELECTED_WIRELESS_GUID_KEY, null)
    val selected = savedWirelessDevices.firstOrNull { it.guid == selectedGuid }
      ?: savedWirelessDevices.firstOrNull() ?: return
    persistSavedWirelessDevices(savedWirelessDevices, selected.guid)
    form.update { copy(method = ConnectionMethod.WIRELESS_CODE, pairingHost = selected.routeHost,
      host = selected.routeHost, port = selected.lastPort, pairingCode = "", wirelessCodePaired = true,
      selectedWirelessGuid = selected.guid,
      console = string(R.string.log_saved_wireless_available)) }
  }

  fun reconnectSavedWirelessDevice() {
    if (form.value.busy || savedDiscovery != null) return
    val selected = form.value.savedWirelessDevices.firstOrNull {
      it.guid == form.value.selectedWirelessGuid
    } ?: return
    val guid = selected.guid
    val pairingHost = selected.routeHost
    val connections = Channel<WirelessAdbDiscovery.ResolvedService>(Channel.UNLIMITED)
    val discovery = WirelessAdbDiscovery(getApplication(), pairingServiceName = null,
      onPairing = {}, onConnection = { connections.trySend(it) }, onError = {})
    savedDiscovery = discovery
    form.update { copy(busy = true, console = string(R.string.log_reconnecting_saved_wireless)) }
    val discoveryAvailable = try {
      discovery.start()
      true
    } catch (_: Exception) {
      discovery.stop()
      false
    }
    savedReconnectJob = viewModelScope.launch {
      try {
        val connection = if (discoveryAvailable) awaitConnectableConnection(
          connections, guid, pairingHost, WIRELESS_DISCOVERY_TIMEOUT_MILLIS,
        ) else null
        if (connection == null || form.value.method != ConnectionMethod.WIRELESS_CODE || form.value.connected) {
          if (connection == null && form.value.method == ConnectionMethod.WIRELESS_CODE) {
            form.update { copy(console = string(R.string.log_saved_wireless_not_found)) }
          }
          return@launch
        }
        saveWirelessPairing(guid, pairingHost, connection.port)
        form.update { copy(port = connection.port.toString(),
          console = string(R.string.log_connecting_saved_wireless)) }
        val endpoint = wirelessConnectionEndpoint(pairingHost, connection.host, connection.port)
        runCatching { client.connectWireless(endpoint) }
          .onSuccess { target ->
            requestMirroring()
            saveWirelessPairing(guid, pairingHost, connection.port, deviceName(target, selected.name))
            form.update { copy(console = string(R.string.log_connected, target.banner)) }
            scheduleMirroring()
          }
          .onFailure { error -> form.update {
            copy(console = string(R.string.log_auto_connection_failed,
              error.message ?: string(R.string.unknown_error)))
          } }
      } catch (error: CancellationException) {
        throw error
      } finally {
        if (savedDiscovery === discovery) savedDiscovery = null
        discovery.stop()
        connections.close()
        form.update { copy(busy = false) }
        savedReconnectJob = null
      }
    }
  }

  private fun stopSavedReconnect() {
    savedReconnectJob?.cancel(); savedReconnectJob = null
    savedDiscovery?.stop(); savedDiscovery = null
  }

  private suspend fun awaitConnectableConnection(
    connections: Channel<WirelessAdbDiscovery.ResolvedService>,
    guid: String,
    pairingHost: String,
    timeoutMillis: Long,
  ): WirelessAdbDiscovery.ResolvedService? = withTimeoutOrNull(timeoutMillis) {
    firstReachableWirelessService(
      connections,
      matches = { isConnectionServiceForGuid(it.name, guid) },
    ) { candidate ->
      probeWireless(wirelessConnectionEndpoint(pairingHost, candidate.host, candidate.port))
    }
  }

  private suspend fun probeWireless(endpoint: AdbEndpoint): Boolean {
    val probe = DefaultAdbClient.factory(getApplication()).create()
    return try {
      withTimeout(10_000) { probe.connectWireless(endpoint) }
      true
    } catch (_: Exception) {
      false
    } finally {
      probe.close()
    }
  }

  private fun saveWirelessPairing(guid: String, host: String, port: Int?, name: String? = null) {
    val current = form.value.savedWirelessDevices
    val previous = current.firstOrNull { it.guid == guid }
    val device = SavedWirelessDevice(guid, name?.takeIf(String::isNotBlank) ?: previous?.name ?: host,
      host, port?.toString() ?: previous?.lastPort.orEmpty())
    val updated = (listOf(device) + current.filterNot { it.guid == guid }).take(MAX_SAVED_WIRELESS_DEVICES)
    persistSavedWirelessDevices(updated, guid)
    form.update { copy(savedWirelessDevices = updated, selectedWirelessGuid = guid) }
  }

  fun prepareWirelessPairing() {
    stopSavedReconnect()
    form.update { copy(host = "", port = "", pairingHost = "", pairingPort = "",
      pairingCode = "", wirelessCodePaired = false, selectedWirelessGuid = null, console = "") }
  }

  fun selectSavedWirelessDevice(guid: String) {
    stopSavedReconnect()
    val selected = form.value.savedWirelessDevices.firstOrNull { it.guid == guid } ?: return
    preferences.edit().putString(SELECTED_WIRELESS_GUID_KEY, guid).apply()
    form.update { copy(pairingHost = selected.routeHost, host = selected.routeHost,
      port = selected.lastPort, pairingCode = "", wirelessCodePaired = true,
      selectedWirelessGuid = guid, console = string(R.string.log_saved_wireless_available)) }
  }

  fun startQrPairing() {
    if (form.value.busy || qrDiscovery != null) return
    val qr = QrPairing()
    val connections = Channel<WirelessAdbDiscovery.ResolvedService>(Channel.UNLIMITED)
    var pairingStarted = false
    val discovery = WirelessAdbDiscovery(getApplication(), qr.serviceName,
      onPairing = { service ->
        if (!pairingStarted) {
          pairingStarted = true
          qrJob = viewModelScope.launch {
            form.update { copy(busy = true, console = string(R.string.log_pairing)) }
            try {
              val guid = client.pairWireless(AdbEndpoint(service.host, service.port), qr.password)
              saveWirelessPairing(guid, service.host, null)
              form.update { copy(console = string(R.string.log_finding_connection, guid)) }
              val connection = awaitConnectableConnection(connections, guid, service.host, 30_000)
              if (connection == null) {
                form.update { copy(method = ConnectionMethod.WIRELESS_CODE, pairingHost = service.host,
                  host = service.host, port = "", pairingCode = "", wirelessCodePaired = true,
                  console = string(R.string.log_connection_not_found, guid)) }
              } else {
                saveWirelessPairing(guid, service.host, connection.port)
                val endpoint = wirelessConnectionEndpoint(service.host, connection.host, connection.port)
                val target = client.connectWireless(endpoint)
                requestMirroring()
                saveWirelessPairing(guid, service.host, connection.port, deviceName(target, service.host))
                form.update { copy(host = endpoint.host, port = connection.port.toString(),
                  console = string(R.string.log_connected, target.banner)) }
                scheduleMirroring()
              }
            } catch (error: CancellationException) {
              throw error
            } catch (error: Exception) {
              form.update { copy(console = error.message ?: string(R.string.unknown_error)) }
            } finally {
              form.update { copy(busy = false, qrPayload = null) }
              qrDiscovery?.stop(); qrDiscovery = null; qrJob = null; connections.close()
            }
          }
        }
      },
      onConnection = { connections.trySend(it) },
      onError = { code ->
        form.update { copy(console = string(R.string.log_discovery_failed, code?.toString() ?: "")) }
        stopQrPairing()
      })
    qrDiscovery = discovery
    form.update { copy(qrPayload = qr.payload, console = string(R.string.log_qr_waiting)) }
    try { discovery.start() } catch (error: Exception) {
      form.update { copy(console = error.message ?: string(R.string.unknown_error)) }
      stopQrPairing()
    }
  }

  fun stopQrPairing() {
    qrJob?.cancel(); qrJob = null
    qrDiscovery?.stop(); qrDiscovery = null
    form.update { copy(qrPayload = null) }
  }

  fun disconnect() {
    viewModelScope.launch { form.disconnectSession(::closeSession) }
  }

  private suspend fun closeSession(): Boolean = sessionController.closeSession()

  fun attachSurface(value: Surface) = sessionController.attachSurface(value)

  fun detachSurface(value: Surface) = sessionController.detachSurface(value)

  private fun currentStreamConfig() = with(form.value) {
    val gatewayHost = when (method) {
      ConnectionMethod.TAILCAT, ConnectionMethod.TAILCAT_WIRELESS -> tailcatAddress
      ConnectionMethod.USB -> ""
      else -> host
    }
    streamSettings.toScrcpyConfig(gatewayHost)
  }

  fun startMirroring() = sessionController.startMirroring(currentStreamConfig())

  private fun requestMirroring() = sessionController.requestMirroring(currentStreamConfig())

  private fun scheduleMirroring(delayMillis: Long = 0) = sessionController.scheduleMirroring(delayMillis)

  fun stopMirroring() = sessionController.stopMirroring()

  fun injectTouch(action: Int, pointerId: Long, x: Int, y: Int, pressure: Float) {
    touchDispatcher.enqueue(action, pointerId, x, y, pressure)
  }

  fun toggleDisplayPower() {
    viewModelScope.launch {
      try { scrcpy.toggleDisplayPower() }
      catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
      catch (_: Exception) { form.update { copy(console = string(R.string.display_power_failed)) } }
    }
  }

  fun injectKey(keyCode: Int) {
    viewModelScope.launch {
      scrcpy.injectKey(android.view.KeyEvent.ACTION_DOWN, keyCode)
      scrcpy.injectKey(android.view.KeyEvent.ACTION_UP, keyCode)
    }
  }

  fun sendText(text: String) {
    if (text.isEmpty()) return
    viewModelScope.launch {
      try {
        if (shouldUseClipboardForText(text)) {
          scrcpy.setClipboard(text, paste = true)
        } else {
          scrcpy.injectText(text)
        }
      } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        form.update { copy(console = string(R.string.send_text_failed)) }
      }
    }
  }

  fun pasteClipboardText(text: String) {
    if (text.isEmpty()) return
    viewModelScope.launch {
      try {
        scrcpy.setClipboard(text, paste = true)
      } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        form.update { copy(console = string(R.string.send_text_failed)) }
      }
    }
  }

  fun clearRemoteInput(count: Int = DEFAULT_CLEAR_INPUT_COUNT) {
    val safeCount = count.coerceAtLeast(1)
    viewModelScope.launch {
      try {
        scrcpy.injectKeyTap(android.view.KeyEvent.KEYCODE_DEL, safeCount)
        form.update { copy(console = string(R.string.clear_remote_input_sent, safeCount)) }
      } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
      } catch (_: Exception) {
        form.update { copy(console = string(R.string.clear_remote_input_failed)) }
      }
    }
  }

  override fun onCleared() {
    touchDispatcher.close()
    stopQrPairing()
    stopSavedReconnect()
    codeDiscovery?.stop(); codeDiscovery = null
    // Long-lived session ownership stays in MirroringSessionController so mirroring survives UI recreation.
  }

  private fun rememberHost(host: String) {
    if (host.isBlank()) return
    val updated = (listOf(host) + form.value.hostHistory.filterNot { it == host }).take(MAX_HOST_HISTORY)
    preferences.edit().putString(HOST_HISTORY_KEY, updated.joinToString("\n")).apply()
    form.update { copy(hostHistory = updated) }
  }

  private fun rememberConnection(state: MainUiState) {
    val entry = when (state.method) {
      ConnectionMethod.TCP -> ConnectionHistoryEntry(state.method, host = state.host, port = state.port)
      ConnectionMethod.TAILCAT -> ConnectionHistoryEntry(state.method, port = state.port,
        tailcatAddress = state.tailcatAddress)
      ConnectionMethod.TAILCAT_WIRELESS -> ConnectionHistoryEntry(state.method, port = state.port,
        tailcatAddress = state.tailcatAddress, pairingPort = state.pairingPort)
      else -> return
    }
    val updated = updateConnectionHistory(form.value.connectionHistory, entry, MAX_CONNECTION_HISTORY_PER_METHOD)
    persistConnectionHistory(updated)
    sessionController.setActiveConnectionKey(entry.key)
    form.update { copy(connectionHistory = updated, activeConnectionKey = entry.key) }
  }

  private fun loadConnectionHistory(): List<ConnectionHistoryEntry> = runCatching {
    val stored = preferences.getString(CONNECTION_HISTORY_KEY, null)
    if (stored == null) return@runCatching savedHosts.map {
      ConnectionHistoryEntry(ConnectionMethod.TCP, host = it, port = "5555")
    }.take(MAX_CONNECTION_HISTORY_PER_METHOD)
    val array = JSONArray(stored)
    buildList {
      for (index in 0 until array.length()) {
        val item = array.optJSONObject(index) ?: continue
        val method = runCatching { ConnectionMethod.valueOf(item.optString("method")) }.getOrNull()
          ?: continue
        if (method !in HISTORY_METHODS) continue
        add(ConnectionHistoryEntry(method, item.optString("host"), item.optString("port"),
          item.optString("tailcatAddress"), item.optString("pairingPort")))
      }
    }.distinctBy(ConnectionHistoryEntry::key).let {
      limitConnectionHistory(it, MAX_CONNECTION_HISTORY_PER_METHOD)
    }
  }.getOrDefault(emptyList())

  private fun persistConnectionHistory(history: List<ConnectionHistoryEntry>) {
    val array = JSONArray()
    history.forEach { entry -> array.put(JSONObject()
      .put("method", entry.method.name)
      .put("host", entry.host)
      .put("port", entry.port)
      .put("tailcatAddress", entry.tailcatAddress)
      .put("pairingPort", entry.pairingPort)) }
    preferences.edit().putString(CONNECTION_HISTORY_KEY, array.toString()).apply()
  }

  private fun loadSavedWirelessDevices(): List<SavedWirelessDevice> = runCatching {
    val array = JSONArray(preferences.getString(SAVED_WIRELESS_DEVICES_KEY, "[]"))
    buildList {
      for (index in 0 until array.length()) {
        val item = array.optJSONObject(index) ?: continue
        val guid = item.optString("guid").takeIf(String::isNotBlank) ?: continue
        val host = item.optString("host").takeIf(String::isNotBlank) ?: continue
        add(SavedWirelessDevice(guid, item.optString("name", host).ifBlank { host }, host,
          item.optString("port")))
      }
    }.distinctBy(SavedWirelessDevice::guid).take(MAX_SAVED_WIRELESS_DEVICES)
  }.getOrDefault(emptyList())

  private fun persistSavedWirelessDevices(devices: List<SavedWirelessDevice>, selectedGuid: String) {
    val array = JSONArray()
    devices.forEach { device -> array.put(JSONObject()
      .put("guid", device.guid)
      .put("name", device.name)
      .put("host", device.routeHost)
      .put("port", device.lastPort)) }
    preferences.edit()
      .putString(SAVED_WIRELESS_DEVICES_KEY, array.toString())
      .putString(SELECTED_WIRELESS_GUID_KEY, selectedGuid)
      .apply()
  }

  private fun deviceName(device: AdbDevice, fallback: String): String =
    sequenceOf(device.properties["model"], device.properties["ro.product.model"],
      device.properties["device"], device.properties["product"])
      .filterNotNull().firstOrNull(String::isNotBlank)?.replace('_', ' ') ?: fallback

  private fun string(@StringRes id: Int, vararg arguments: Any): String =
    getApplication<Application>().getString(id, *arguments)

  private companion object {
    const val TAILCAT_LOG_TAG = "TailcatSession"
    const val WIRELESS_DISCOVERY_TIMEOUT_MILLIS = 30_000L
    const val SAVED_WIRELESS_DEVICES_KEY = "saved_wireless_devices_v2"
    const val SELECTED_WIRELESS_GUID_KEY = "selected_wireless_guid_v2"
    const val MAX_SAVED_WIRELESS_DEVICES = 20
    const val HOST_HISTORY_KEY = "hosts"
    const val CONNECTION_HISTORY_KEY = "connection_history_v1"
    const val MAX_HOST_HISTORY = 20
    const val MAX_CONNECTION_HISTORY_PER_METHOD = 10
    val HISTORY_METHODS = setOf(ConnectionMethod.TCP, ConnectionMethod.TAILCAT,
      ConnectionMethod.TAILCAT_WIRELESS)
  }
}

private data class SessionUiSnapshot(
  val connectionState: AdbConnectionState,
  val scrcpyState: ScrcpyState,
  val displayPower: Boolean,
  val activeConnectionKey: String?,
  val startingMirroring: Boolean,
)

private fun logTailcatFailure(stage: String, error: Exception) {
  // Exception messages may contain endpoint details, so log only the failure class.
  android.util.Log.w("TailcatSession", "stage=$stage failed type=${error.javaClass.simpleName}")
}

@StringRes
internal fun tailcatConnectionFailureMessage(
  pairingConfirmed: Boolean,
  pairingUnconfirmed: Boolean,
): Int = when {
  pairingConfirmed -> R.string.log_tailcat_paired_connection_failed
  pairingUnconfirmed -> R.string.log_tailcat_pairing_unconfirmed
  else -> R.string.log_tailcat_connection_failed
}

internal data class SessionMessage(
  @param:StringRes val resourceId: Int,
  val arguments: List<Any> = emptyList(),
)

internal fun scrcpySessionMessage(state: ScrcpyState, unknownError: String): SessionMessage? = when (state) {
  ScrcpyState.Idle -> null
  ScrcpyState.InstallingServer -> SessionMessage(R.string.scrcpy_installing)
  ScrcpyState.StartingServer -> SessionMessage(R.string.scrcpy_starting)
  ScrcpyState.ConnectingStreams -> SessionMessage(R.string.scrcpy_connecting_streams)
  is ScrcpyState.Streaming -> SessionMessage(R.string.scrcpy_streaming,
    listOf(state.videoSize.width, state.videoSize.height))
  is ScrcpyState.Failed -> SessionMessage(R.string.scrcpy_failed,
    listOf(state.cause.message ?: unknownError))
}

private inline fun MutableStateFlow<MainUiState>.update(transform: MainUiState.() -> MainUiState) {
  value = value.transform()
}

private suspend fun MutableStateFlow<MainUiState>.disconnectSession(closeSession: suspend () -> Boolean): Boolean {
  update { copy(busy = true) }
  return try {
    closeSession()
  } finally {
    update { copy(busy = false) }
  }
}

internal suspend fun MutableStateFlow<MainUiState>.switchDevice(
  key: String,
  disconnect: suspend () -> Boolean,
  connect: () -> Unit,
) {
  if (value.busy || key == value.activeConnectionKey || !selectConnectionHistory(key)) return
  if (!disconnectSession(disconnect)) return
  // Keep this handoff on the main thread without suspending. connect() checks busy and snapshots the form.
  currentCoroutineContext().ensureActive()
  connect()
}

internal data class TouchCommand(
  val action: Int,
  val pointerId: Long,
  val x: Int,
  val y: Int,
  val pressure: Float,
)

/**
 * Serializes touch control messages on a single consumer coroutine over a lock-protected bounded
 * queue and coalesces consecutive ACTION_MOVE events per pointerId while never silently dropping
 * discrete touch events (DOWN/POINTER_DOWN/UP/POINTER_UP/CANCEL).
 */
internal class SerialTouchDispatcher(
  private val scope: CoroutineScope,
  private val capacity: Int = 256,
  private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
  private val logIntervalMs: Long = 5_000L,
  private val slowWriteThresholdMs: Long = 50L,
  private val logger: (String) -> Unit = { Log.i("UdpGateway", it) },
  private val send: suspend (Int, Long, Int, Int, Float) -> Unit,
) {
  private val lock = Any()
  private val queue = ArrayDeque<TouchCommand>()
  private var closed = false
  private val signal = Channel<Unit>(Channel.CONFLATED)
  private val maxQueueDepth = AtomicInteger()
  private val enqueued = AtomicLong()
  private val coalesced = AtomicLong()
  private val dropped = AtomicLong()
  private val maxWriteMs = AtomicLong()
  private val lastLogAtMs = AtomicLong(clockMs())
  private val lastLoggedEnqueued = AtomicLong()

  init {
    scope.launch {
      while (true) {
        val cmd = nextCommand()
        if (cmd == null) {
          val received = signal.receiveCatching()
          if (received.isClosed && isEmpty()) break
          continue
        }
        val started = clockMs()
        try {
          send(cmd.action, cmd.pointerId, cmd.x, cmd.y, cmd.pressure)
        } catch (cancelled: CancellationException) {
          throw cancelled
        } catch (_: Exception) {
          // Keep the consumer alive if a transient write fails.
        } finally {
          val writeMs = maxOf(0L, clockMs() - started)
          maxWriteMs.accumulateAndGet(writeMs, ::maxOf)
          maybeLog(force = writeMs > slowWriteThresholdMs, reason = if (writeMs > slowWriteThresholdMs) "slow" else "interval")
        }
      }
    }
  }

  private fun nextCommand(): TouchCommand? = synchronized(lock) { queue.removeFirstOrNull() }

  private fun isEmpty(): Boolean = synchronized(lock) { queue.isEmpty() }

  fun enqueue(action: Int, pointerId: Long, x: Int, y: Int, pressure: Float) {
    val cmd = TouchCommand(action, pointerId, x, y, pressure)
    var didDrop = false
    val accepted = synchronized(lock) {
      if (closed) return@synchronized false
      if (action == MotionEvent.ACTION_MOVE) {
        // Coalesce into the trailing contiguous MOVE run for the same pointerId to preserve
        // causal order across multi-touch and discrete events.
        for (i in queue.size - 1 downTo 0) {
          val existing = queue[i]
          if (existing.action != MotionEvent.ACTION_MOVE) break
          if (existing.pointerId == pointerId) {
            queue[i] = cmd
            coalesced.incrementAndGet()
            enqueued.incrementAndGet()
            return@synchronized true
          }
        }
        if (queue.size >= capacity) {
          didDrop = true
          dropped.incrementAndGet()
          return@synchronized false
        }
        queue.addLast(cmd)
        enqueued.incrementAndGet()
        maxQueueDepth.accumulateAndGet(queue.size, ::maxOf)
        return@synchronized true
      }
      // Never silently drop discrete events (DOWN, POINTER_DOWN, UP, POINTER_UP, CANCEL).
      if (queue.size >= capacity) {
        val oldestMoveIdx = queue.indexOfFirst { it.action == MotionEvent.ACTION_MOVE }
        if (oldestMoveIdx >= 0) {
          queue.removeAt(oldestMoveIdx)
          dropped.incrementAndGet()
          didDrop = true
        }
      }
      queue.addLast(cmd)
      enqueued.incrementAndGet()
      maxQueueDepth.accumulateAndGet(queue.size, ::maxOf)
      true
    }
    if (accepted) {
      signal.trySend(Unit)
    }
    if (didDrop) {
      maybeLog(force = true, reason = "drop")
    }
  }

  private fun maybeLog(force: Boolean, reason: String) {
    val now = clockMs()
    val totalEnqueued = enqueued.get()
    if (!force) {
      val prev = lastLogAtMs.get()
      if (now - prev < logIntervalMs || totalEnqueued == lastLoggedEnqueued.get()) return
      if (!lastLogAtMs.compareAndSet(prev, now)) return
    } else if (reason == "drop" && dropped.get() > 1L && now - lastLogAtMs.get() < 1_000L) {
      return
    } else {
      lastLogAtMs.set(now)
    }
    lastLoggedEnqueued.set(totalEnqueued)
    val currentDepth = synchronized(lock) { queue.size }
    val depthMax = maxQueueDepth.getAndSet(currentDepth)
    val writeMax = maxWriteMs.getAndSet(0L)
    logger(
      "touchStats reason=$reason enqueued=$totalEnqueued coalesced=${coalesced.get()} dropped=${dropped.get()} " +
        "maxQueueDepth=$depthMax maxWriteMs=$writeMax",
    )
  }

  fun close() {
    synchronized(lock) { closed = true }
    signal.close()
  }
}

internal const val DEFAULT_CLEAR_INPUT_COUNT = 40

internal fun shouldUseClipboardForText(text: String): Boolean = text.any { it.code > 0x7F }
