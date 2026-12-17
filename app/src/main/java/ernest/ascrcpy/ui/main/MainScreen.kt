package ernest.ascrcpy.ui.main

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.VectorConverter
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.systemGestureExclusion
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.keepScreenOn
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.Image
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import ernest.ascrcpy.R
import ernest.ascrcpy.adb.AdbConnectionState
import ernest.ascrcpy.scrcpy.ScrcpyState
import ernest.ascrcpy.scrcpy.VideoSize
import ernest.ascrcpy.theme.AScrcpyTheme
import ernest.ascrcpy.theme.WeChatBrand
import ernest.ascrcpy.theme.WeChatDanger
import ernest.ascrcpy.theme.WeChatOverlayBorder
import ernest.ascrcpy.theme.WeChatOverlayButton
import ernest.ascrcpy.theme.WeChatOverlayStrong
import kotlinx.coroutines.delay
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import ernest.ascrcpy.adb.AdbClient
import ernest.ascrcpy.ui.device.DeviceScreen
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun MainScreen(viewModel: MainViewModel, modifier: Modifier = Modifier) {
  val state by viewModel.uiState.collectAsStateWithLifecycle()
  val context = LocalContext.current
  val usbManager = remember(context) { context.getSystemService(Context.USB_SERVICE) as UsbManager }
  val usbAction = remember(context) { "${context.packageName}.USB_PERMISSION" }
  DisposableEffect(context) {
    val receiver = object : BroadcastReceiver() {
      override fun onReceive(receivedContext: Context, intent: Intent) {
        if (intent.action != usbAction) return
        @Suppress("DEPRECATION")
        val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE)
        if (device != null && intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
          viewModel.connectUsb(device)
        else viewModel.reportUsbError(context.getString(R.string.log_usb_denied))
      }
    }
    if (Build.VERSION.SDK_INT >= 33) context.registerReceiver(receiver, IntentFilter(usbAction), Context.RECEIVER_NOT_EXPORTED)
    else { @Suppress("DEPRECATION") context.registerReceiver(receiver, IntentFilter(usbAction)) }
    onDispose { context.unregisterReceiver(receiver) }
  }
  val connectUsb = {
    val devices = viewModel.usbDevices()
    if (devices.isEmpty()) viewModel.reportUsbError(context.getString(R.string.log_usb_missing))
    else {
      val device = devices.first()
      if (viewModel.hasUsbPermission(device)) viewModel.connectUsb(device)
      else usbManager.requestPermission(device, PendingIntent.getBroadcast(context, 0,
        Intent(usbAction).setPackage(context.packageName),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE))
    }
  }
  MainScreen(state, viewModel::setHost, viewModel::setPort, viewModel::connect,
    viewModel::disconnect, {}, viewModel::startMirroring,
    viewModel::stopMirroring, viewModel::attachSurface, viewModel::detachSurface, viewModel::injectTouch,
    viewModel::injectKey, viewModel::deleteHost, modifier,
    viewModel::setMethod, viewModel::setPairingHost, viewModel::setPairingPort,
    viewModel::setPairingCode, viewModel::pairWithCode, viewModel::startQrPairing,
    viewModel::stopQrPairing, connectUsb, viewModel::setTailcatAddress, viewModel::prepareWirelessPairing,
    viewModel::reconnectSavedWirelessDevice, viewModel::selectSavedWirelessDevice, viewModel.deviceClient,
    viewModel::selectConnectionHistory, viewModel::deleteConnectionHistory, viewModel::toggleDisplayPower,
    viewModel::setAllowInAppRotation,
    onOrientationModeChange = viewModel::setOrientationMode,
    onStreamQualityChange = viewModel::setStreamQuality,
    onStreamAudioChange = viewModel::setStreamAudioEnabled,
    onUdpGatewayChange = viewModel::setUdpGatewayEnabled,
    onSendText = viewModel::sendText,
    onPasteClipboard = viewModel::pasteClipboardText,
    onClearRemoteInput = viewModel::clearRemoteInput,
    onSwitchDevice = viewModel::switchDevice,
  )
}

internal enum class DeviceEntry(val initialTab: Int) {
  Closed(0), Management(0), FileTransfer(2);

  val managingDevice: Boolean get() = this != Closed
}

@Composable
internal fun MainScreen(
  state: MainUiState,
  onHostChange: (String) -> Unit,
  onPortChange: (String) -> Unit,
  onConnect: () -> Unit,
  onDisconnect: () -> Unit,
  @Suppress("UNUSED_PARAMETER") onProbe: () -> Unit,
  onStartMirroring: () -> Unit,
  onStopMirroring: () -> Unit,
  onSurfaceCreated: (Surface) -> Unit,
  onSurfaceDestroyed: (Surface) -> Unit,
  onTouch: (Int, Long, Int, Int, Float) -> Unit,
  onKey: (Int) -> Unit,
  onDeleteHost: (String) -> Unit,
  modifier: Modifier = Modifier,
  onMethodChange: (ConnectionMethod) -> Unit = {},
  onPairingHostChange: (String) -> Unit = {},
  onPairingPortChange: (String) -> Unit = {},
  onPairingCodeChange: (String) -> Unit = {},
  onPair: () -> Unit = {},
  onStartQr: () -> Unit = {},
  onStopQr: () -> Unit = {},
  onConnectUsb: () -> Unit = {},
  onTailcatAddressChange: (String) -> Unit = {},
  onPrepareWirelessPairing: () -> Unit = {},
  onReconnectSavedWireless: () -> Unit = {},
  onSelectSavedWireless: (String) -> Unit = {},
  deviceClient: AdbClient? = null,
  onSelectConnectionHistory: (String) -> Unit = {},
  onDeleteConnectionHistory: (String) -> Unit = {},
  onToggleDisplayPower: () -> Unit = {},
  onAllowInAppRotationChange: (Boolean) -> Unit = {},
  onStreamQualityChange: (StreamQuality) -> Unit = {},
  onStreamAudioChange: (Boolean) -> Unit = {},
  onUdpGatewayChange: (Boolean) -> Unit = {},
  onSendText: (String) -> Unit = {},
  onPasteClipboard: (String) -> Unit = {},
  onClearRemoteInput: () -> Unit = {},
  onSwitchDevice: (String) -> Unit = {},
  onOrientationModeChange: (OrientationMode) -> Unit = {},
) {
  var fullscreen by remember(state.connected) { mutableStateOf(state.connected) }
  var deviceEntry by rememberSaveable { mutableStateOf(DeviceEntry.Closed) }
  val managingDevice = deviceEntry.managingDevice
  var showTextInputDialog by rememberSaveable(state.connected) { mutableStateOf(false) }
  var showDevicePicker by rememberSaveable(state.connected) { mutableStateOf(false) }
  var textInputDraft by rememberSaveable { mutableStateOf("") }
  val remoteState = rememberSaveable(saver = FloatingRemoteStateSaver) { FloatingRemoteState() }
  BackHandler(managingDevice) { deviceEntry = DeviceEntry.Closed }
  ImmersiveMode(state.connected && fullscreen && !managingDevice)
  if (managingDevice && deviceClient != null) {
    DeviceScreen(deviceClient, onBack = { deviceEntry = DeviceEntry.Closed }, onDisconnect = {
      onDisconnect()
      deviceEntry = DeviceEntry.Closed
    }, initialTab = deviceEntry.initialTab)
    return
  }
  val videoSize = (state.scrcpyState as? ScrcpyState.Streaming)?.videoSize
  val screenModifier = if (shouldKeepScreenOn(state.connected, state.scrcpyState, managingDevice)) {
    modifier.keepScreenOn()
  } else {
    modifier
  }

  if (state.connected && fullscreen) {
    Box(screenModifier.fillMaxSize().background(Color.Black)) {
      AspectRatioRemoteSurface(videoSize, onSurfaceCreated, onSurfaceDestroyed, onTouch, Modifier.fillMaxSize())
      VideoStatsLabel(state.scrcpyState, Modifier.safeDrawingPadding())
      FloatingRemote(onKey, { fullscreen = false }, state.displayPower, onToggleDisplayPower,
        { showTextInputDialog = true }, { showDevicePicker = true }, remoteState,
        Modifier.fillMaxSize().safeDrawingPadding())
    }
  } else {
    NormalScreen(state, videoSize, onHostChange, onPortChange, onConnect, onDisconnect,
      onStartMirroring, onStopMirroring, onSurfaceCreated, onSurfaceDestroyed, onTouch, onDeleteHost, screenModifier,
      onMethodChange, onPairingHostChange, onPairingPortChange, onPairingCodeChange, onPair, onStartQr, onConnectUsb,
      onTailcatAddressChange, onPrepareWirelessPairing, onReconnectSavedWireless, onSelectSavedWireless,
      onSelectConnectionHistory, onDeleteConnectionHistory,
      onOpenDevice = { entry -> fullscreen = false; deviceEntry = entry },
      onAllowInAppRotationChange = onAllowInAppRotationChange,
      onOrientationModeChange = onOrientationModeChange,
      onStreamQualityChange = onStreamQualityChange,
      onStreamAudioChange = onStreamAudioChange,
      onUdpGatewayChange = onUdpGatewayChange,
      previewControls = {
        FloatingRemote(onKey, { fullscreen = true }, state.displayPower, onToggleDisplayPower,
          { showTextInputDialog = true }, { showDevicePicker = true }, remoteState, Modifier.fillMaxSize())
      })
  }
  if (showDevicePicker && state.connected) {
    SwitchDeviceDialog(
      entries = state.connectionHistory,
      activeKey = state.activeConnectionKey,
      busy = state.busy,
      onSelect = { key ->
        showDevicePicker = false
        onSwitchDevice(key)
      },
      onDismiss = { showDevicePicker = false },
    )
  }
  if (showTextInputDialog && state.connected) {
    RemoteTextInputDialog(
      text = textInputDraft,
      onTextChange = { textInputDraft = it },
      onSend = {
        val payload = textInputDraft
        if (payload.isNotEmpty()) {
          onSendText(payload)
          textInputDraft = ""
          showTextInputDialog = false
        }
      },
      onPasteClipboard = {
        val payload = textInputDraft
        if (payload.isNotEmpty()) {
          onPasteClipboard(payload)
          textInputDraft = ""
          showTextInputDialog = false
        }
      },
      onClearRemoteInput = onClearRemoteInput,
      onDismiss = { showTextInputDialog = false },
    )
  }
  val payload = state.qrPayload
  if (payload != null) {
    val bitmap = remember(payload) {
      val size = 640
      val bits = QRCodeWriter().encode(payload, BarcodeFormat.QR_CODE, size, size)
      val pixels = IntArray(size * size) { index -> if (bits[index % size, index / size]) android.graphics.Color.BLACK else android.graphics.Color.WHITE }
      Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888).asImageBitmap()
    }
    AlertDialog(onDismissRequest = onStopQr, title = { Text(stringResource(R.string.qr_title)) },
      text = { Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(stringResource(R.string.qr_description))
        Image(bitmap, contentDescription = stringResource(R.string.qr_image_description), modifier = Modifier.fillMaxWidth())
      } },
      confirmButton = { TextButton(onClick = onStopQr, shape = MaterialTheme.shapes.small, modifier = Modifier.width(IntrinsicSize.Max)) { Text(stringResource(R.string.stop), maxLines = 1, softWrap = false) } })
  }
}

@Composable
private fun NormalScreen(
  state: MainUiState,
  videoSize: VideoSize?,
  onHostChange: (String) -> Unit,
  onPortChange: (String) -> Unit,
  onConnect: () -> Unit,
  onDisconnect: () -> Unit,
  onStartMirroring: () -> Unit,
  onStopMirroring: () -> Unit,
  onSurfaceCreated: (Surface) -> Unit,
  onSurfaceDestroyed: (Surface) -> Unit,
  onTouch: (Int, Long, Int, Int, Float) -> Unit,
  onDeleteHost: (String) -> Unit,
  modifier: Modifier,
  onMethodChange: (ConnectionMethod) -> Unit,
  onPairingHostChange: (String) -> Unit,
  onPairingPortChange: (String) -> Unit,
  onPairingCodeChange: (String) -> Unit,
  onPair: () -> Unit,
  onStartQr: () -> Unit,
  onConnectUsb: () -> Unit,
  onTailcatAddressChange: (String) -> Unit,
  onPrepareWirelessPairing: () -> Unit,
  onReconnectSavedWireless: () -> Unit,
  onSelectSavedWireless: (String) -> Unit,
  onSelectConnectionHistory: (String) -> Unit,
  onDeleteConnectionHistory: (String) -> Unit,
  onOpenDevice: (DeviceEntry) -> Unit,
  onAllowInAppRotationChange: (Boolean) -> Unit,
  onOrientationModeChange: (OrientationMode) -> Unit,
  onStreamQualityChange: (StreamQuality) -> Unit,
  onStreamAudioChange: (Boolean) -> Unit,
  onUdpGatewayChange: (Boolean) -> Unit,
  previewControls: @Composable () -> Unit,
) {
  Scaffold(
    modifier = modifier.fillMaxSize(),
    containerColor = MaterialTheme.colorScheme.background,
  ) { padding ->
    Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState())
      .padding(horizontal = 16.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
      Column(Modifier.padding(horizontal = 4.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.Bold)
        Text(
          stringResource(R.string.app_tagline),
          style = MaterialTheme.typography.bodyMedium,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
          containerColor = MaterialTheme.colorScheme.surfaceVariant,
          contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
      ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
          Text(
            stringResource(R.string.preview_controls_title),
            style = MaterialTheme.typography.titleSmall,
            fontWeight = FontWeight.SemiBold,
          )
          Text(
            stringResource(R.string.preview_controls_description),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
      }
      Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
          containerColor = MaterialTheme.colorScheme.surface,
          contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
      ) {
        val canChangeAutoRotation = state.orientationMode == OrientationMode.FOLLOW_SYSTEM
        Row(
          modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(
              value = state.allowInAppRotation,
              enabled = canChangeAutoRotation,
              role = Role.Switch,
              onValueChange = onAllowInAppRotationChange,
            )
            .padding(16.dp),
          horizontalArrangement = Arrangement.spacedBy(12.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(stringResource(R.string.in_app_rotation_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
            Text(
              stringResource(
                if (canChangeAutoRotation) R.string.in_app_rotation_description
                else R.string.in_app_rotation_locked_description,
              ),
              style = MaterialTheme.typography.bodySmall,
              color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
          }
          Switch(
            checked = state.allowInAppRotation,
            onCheckedChange = null,
            enabled = canChangeAutoRotation,
          )
        }
        HorizontalDivider(Modifier.padding(horizontal = 16.dp), color = MaterialTheme.colorScheme.outlineVariant)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
          Text(stringResource(R.string.orientation_mode_title), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium)
          FlowRow(
            modifier = Modifier.fillMaxWidth().selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            OrientationMode.entries.forEach { mode ->
              val selected = state.orientationMode == mode
              Surface(
                modifier = Modifier
                  .heightIn(min = 44.dp)
                  .clip(MaterialTheme.shapes.medium)
                  .selectable(selected, role = Role.RadioButton, onClick = { onOrientationModeChange(mode) }),
                shape = MaterialTheme.shapes.medium,
                color = if (selected) {
                  MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                } else {
                  MaterialTheme.colorScheme.surfaceVariant
                },
                border = BorderStroke(
                  width = if (selected) 1.5.dp else 0.5.dp,
                  color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                ),
              ) {
                Box(Modifier.padding(horizontal = 14.dp, vertical = 10.dp), contentAlignment = Alignment.Center) {
                  Text(
                    stringResource(when (mode) {
                      OrientationMode.FOLLOW_SYSTEM -> R.string.orientation_follow_system
                      OrientationMode.LOCK_PORTRAIT -> R.string.orientation_lock_portrait
                      OrientationMode.LOCK_LANDSCAPE -> R.string.orientation_lock_landscape
                    }),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                  )
                }
              }
            }
          }
        }
      }
      Card(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(
          containerColor = MaterialTheme.colorScheme.surface,
          contentColor = MaterialTheme.colorScheme.onSurface,
        ),
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
      ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
          Text(stringResource(R.string.adb_device), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
          if (!state.connected) {
            FlowRow(
              modifier = Modifier.fillMaxWidth().selectableGroup(),
              horizontalArrangement = Arrangement.spacedBy(8.dp),
              verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
              ConnectionMethod.entries.forEach { method ->
                val selected = state.method == method
                Surface(
                  modifier = Modifier
                    .heightIn(min = 42.dp)
                    .clip(MaterialTheme.shapes.medium)
                    .selectable(
                      selected = selected,
                      enabled = !state.busy,
                      role = Role.RadioButton,
                      onClick = { onMethodChange(method) },
                    ),
                  shape = MaterialTheme.shapes.medium,
                  color = if (selected) {
                    MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                  } else {
                    MaterialTheme.colorScheme.surfaceVariant
                  },
                  border = BorderStroke(
                    width = if (selected) 1.5.dp else 0.5.dp,
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                  ),
                ) {
                  Box(Modifier.padding(horizontal = 14.dp, vertical = 9.dp), contentAlignment = Alignment.Center) {
                    Text(
                      stringResource(when (method) {
                        ConnectionMethod.TCP -> R.string.method_tcp
                        ConnectionMethod.TAILCAT -> R.string.method_tailcat
                        ConnectionMethod.TAILCAT_WIRELESS -> R.string.method_tailcat_wireless
                        ConnectionMethod.WIRELESS_CODE -> R.string.method_wireless_code
                        ConnectionMethod.WIRELESS_QR -> R.string.method_wireless_qr
                        ConnectionMethod.USB -> R.string.method_usb
                      }),
                      style = MaterialTheme.typography.bodyMedium,
                      fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                      color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                  }
                }
              }
            }
          }
          if (!state.connected && state.method in setOf(ConnectionMethod.TCP, ConnectionMethod.TAILCAT,
              ConnectionMethod.TAILCAT_WIRELESS)) {
            ConnectionHistoryList(
              entries = state.connectionHistory.filter { it.method == state.method },
              enabled = !state.busy,
              onSelect = onSelectConnectionHistory,
              onDelete = onDeleteConnectionHistory,
            )
          }
          if (state.method == ConnectionMethod.TAILCAT) {
            OutlinedTextField(state.tailcatAddress, onTailcatAddressChange, Modifier.fillMaxWidth(),
              label = { Text(stringResource(R.string.tailcat_address)) },
              singleLine = true, enabled = !state.busy && !state.connected)
            Text(stringResource(R.string.tailcat_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(state.port, onPortChange, Modifier.fillMaxWidth(),
              label = { Text(stringResource(R.string.tailcat_remote_port)) },
              singleLine = true, enabled = !state.busy && !state.connected)
          }
          if (state.method == ConnectionMethod.TAILCAT_WIRELESS && !state.connected) {
            Text(stringResource(R.string.tailcat_wireless_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(state.tailcatAddress, onTailcatAddressChange, Modifier.fillMaxWidth(),
              label = { Text(stringResource(R.string.tailcat_address)) }, singleLine = true, enabled = !state.busy)
            OutlinedTextField(state.pairingPort, onPairingPortChange, Modifier.fillMaxWidth(),
              label = { Text(stringResource(R.string.pairing_port)) }, singleLine = true, enabled = !state.busy)
            OutlinedTextField(state.port, onPortChange, Modifier.fillMaxWidth(),
              label = { Text(stringResource(R.string.wireless_connection_port)) }, singleLine = true, enabled = !state.busy)
            OutlinedTextField(state.pairingCode, onPairingCodeChange, Modifier.fillMaxWidth(),
              label = { Text(stringResource(R.string.pairing_code)) }, singleLine = true, enabled = !state.busy)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
              Button(onPair, enabled = !state.busy, shape = MaterialTheme.shapes.small,
                modifier = Modifier.width(IntrinsicSize.Max)) {
                Text(stringResource(R.string.tailcat_pair_connect), maxLines = 1, softWrap = false)
              }
              OutlinedButton(onConnect, enabled = !state.busy, shape = MaterialTheme.shapes.small,
                modifier = Modifier.width(IntrinsicSize.Max)) {
                Text(stringResource(R.string.tailcat_connect_paired), maxLines = 1, softWrap = false)
              }
            }
          }
          if (state.method == ConnectionMethod.TCP && !state.connected) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
              HostHistoryField(state, onHostChange, onDeleteHost, Modifier.fillMaxWidth())
              OutlinedTextField(
                state.port,
                onPortChange,
                Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.port)) },
                shape = MaterialTheme.shapes.medium,
                singleLine = true,
                enabled = !state.busy && !state.connected,
              )
            }
          }
          if (state.method == ConnectionMethod.WIRELESS_CODE && !state.connected &&
            state.savedWirelessDevices.isNotEmpty()) {
            Text(stringResource(R.string.saved_wireless_devices), style = MaterialTheme.typography.titleMedium)
            state.savedWirelessDevices.forEach { device ->
              Row(Modifier.fillMaxWidth().clickable(enabled = !state.busy) {
                onSelectSavedWireless(device.guid)
              }, verticalAlignment = Alignment.CenterVertically) {
                RadioButton(selected = state.selectedWirelessGuid == device.guid,
                  onClick = { onSelectSavedWireless(device.guid) }, enabled = !state.busy)
                Column(Modifier.weight(1f)) {
                  Text(device.name)
                  Text(device.routeHost, style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
              }
            }
          }
          if (state.method == ConnectionMethod.WIRELESS_CODE && !state.connected && !state.wirelessCodePaired) {
            Text(stringResource(R.string.pairing_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(state.pairingHost, onPairingHostChange, Modifier.fillMaxWidth(),
              label = { Text(stringResource(R.string.pairing_host)) }, singleLine = true, enabled = !state.busy)
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
              OutlinedTextField(state.pairingPort, onPairingPortChange, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.pairing_port)) }, singleLine = true, enabled = !state.busy)
              OutlinedTextField(state.pairingCode, onPairingCodeChange, Modifier.fillMaxWidth(),
                label = { Text(stringResource(R.string.pairing_code)) }, singleLine = true, enabled = !state.busy)
            }
            OutlinedButton(onPair, enabled = !state.busy, shape = MaterialTheme.shapes.small, modifier = Modifier.width(IntrinsicSize.Max)) { Text(stringResource(R.string.pair_wireless), maxLines = 1, softWrap = false) }
          }
          if (state.method == ConnectionMethod.WIRELESS_CODE && !state.connected && state.wirelessCodePaired) {
            Text(stringResource(R.string.wireless_connection_description, state.pairingHost),
              color = MaterialTheme.colorScheme.onSurfaceVariant)
            OutlinedTextField(state.port, onPortChange, Modifier.fillMaxWidth(),
              label = { Text(stringResource(R.string.wireless_connection_port)) },
              singleLine = true, enabled = !state.busy)
            OutlinedButton(onClick = onReconnectSavedWireless, enabled = !state.busy, shape = MaterialTheme.shapes.small, modifier = Modifier.width(IntrinsicSize.Max)) {
              Text(stringResource(R.string.connect_saved_wireless_device), maxLines = 1, softWrap = false)
            }
            TextButton(onClick = onPrepareWirelessPairing, enabled = !state.busy, shape = MaterialTheme.shapes.small, modifier = Modifier.width(IntrinsicSize.Max)) {
              Text(stringResource(R.string.pair_different_wireless_device), maxLines = 1, softWrap = false)
            }
          }
          if (state.method == ConnectionMethod.WIRELESS_QR && !state.connected) {
            Text(stringResource(R.string.qr_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onStartQr, enabled = !state.busy, shape = MaterialTheme.shapes.small, modifier = Modifier.width(IntrinsicSize.Max)) { Text(stringResource(R.string.pair_qr), maxLines = 1, softWrap = false) }
          }
          if (state.method == ConnectionMethod.USB && !state.connected) {
            Text(stringResource(R.string.usb_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onConnectUsb, enabled = !state.busy, shape = MaterialTheme.shapes.small, modifier = Modifier.width(IntrinsicSize.Max)) { Text(stringResource(R.string.connect_usb), maxLines = 1, softWrap = false) }
          }
          StatusPill(state.connectionState)
          FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (state.connected) {
              OutlinedButton({ onOpenDevice(DeviceEntry.Management) }, modifier = Modifier.width(IntrinsicSize.Max), enabled = !state.busy, shape = MaterialTheme.shapes.small) { Text(stringResource(R.string.device_management), maxLines = 1, softWrap = false) }
              val transferDescription = stringResource(R.string.file_transfer_description)
              OutlinedButton(
                onClick = { onOpenDevice(DeviceEntry.FileTransfer) },
                modifier = Modifier.width(IntrinsicSize.Max).semantics { contentDescription = transferDescription },
                enabled = !state.busy,
                shape = MaterialTheme.shapes.small,
              ) { Text(stringResource(R.string.file_transfer), maxLines = 1, softWrap = false) }
              Button(onStartMirroring, modifier = Modifier.width(IntrinsicSize.Max), enabled = !state.busy && state.scrcpyState !is ScrcpyState.Streaming, shape = MaterialTheme.shapes.small) { Text(stringResource(R.string.start_mirroring), maxLines = 1, softWrap = false) }
              OutlinedButton(onDisconnect, modifier = Modifier.width(IntrinsicSize.Max), enabled = !state.busy, shape = MaterialTheme.shapes.small) { Text(stringResource(R.string.disconnect), maxLines = 1, softWrap = false) }
            } else {
              if (state.method == ConnectionMethod.TCP || state.method == ConnectionMethod.TAILCAT ||
                (state.method == ConnectionMethod.WIRELESS_CODE && state.wirelessCodePaired))
              Button(onConnect, modifier = Modifier.width(IntrinsicSize.Max), enabled = !state.busy &&
                (if (state.method == ConnectionMethod.TAILCAT) state.tailcatAddress.isNotBlank() else state.host.isNotBlank()), shape = MaterialTheme.shapes.small) {
                if (state.busy) { CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp); Spacer(Modifier.width(8.dp)) }
                Text(stringResource(if (state.busy) R.string.connecting else R.string.connect), maxLines = 1, softWrap = false)
              }
            }
          }
        }
      }
      if (state.connected) {
        Card(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.large,
          colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
          ),
          border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
          elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
              Text(stringResource(R.string.remote_display), Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
              if (state.scrcpyState !is ScrcpyState.Idle) OutlinedButton(onStopMirroring, shape = MaterialTheme.shapes.small, modifier = Modifier.width(IntrinsicSize.Max)) { Text(stringResource(R.string.stop), maxLines = 1, softWrap = false) }
            }
            Box(Modifier.fillMaxWidth().height(420.dp).clip(MaterialTheme.shapes.medium).background(Color.Black)) {
              AspectRatioRemoteSurface(videoSize, onSurfaceCreated, onSurfaceDestroyed, onTouch, Modifier.fillMaxSize())
              VideoStatsLabel(state.scrcpyState)
              previewControls()
            }
            Text(scrcpyStatus(state.scrcpyState), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
          }
        }
      }
      StreamSettingsCard(state.streamSettings, onStreamQualityChange, onStreamAudioChange, onUdpGatewayChange)
      if (state.console.isNotBlank()) {
        Card(
          modifier = Modifier.fillMaxWidth(),
          shape = MaterialTheme.shapes.large,
          colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
          ),
          border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
          elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
        ) {
          Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.session_log), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Surface(
              modifier = Modifier.fillMaxWidth(),
              shape = MaterialTheme.shapes.medium,
              color = MaterialTheme.colorScheme.surfaceVariant,
              border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
              Text(
                state.console,
                modifier = Modifier.padding(12.dp),
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
              )
            }
          }
        }
      }
    }
  }
}

@Composable
private fun ConnectionHistoryList(
  entries: List<ConnectionHistoryEntry>,
  enabled: Boolean,
  onSelect: (String) -> Unit,
  onDelete: (String) -> Unit,
) {
  if (entries.isEmpty()) return
  Text(stringResource(R.string.connection_history), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
  Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
    entries.forEach { entry ->
      Surface(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(min = 48.dp)
          .clip(MaterialTheme.shapes.medium)
          .clickable(enabled = enabled) { onSelect(entry.key) },
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Row(
          modifier = Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp),
          verticalAlignment = Alignment.CenterVertically,
        ) {
          Text(entry.summary, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
          val deleteDescription = stringResource(R.string.delete_connection_history, entry.summary)
          IconButton(
            onClick = { onDelete(entry.key) },
            enabled = enabled,
            modifier = Modifier.size(40.dp).semantics { contentDescription = deleteDescription },
          ) { DeleteIcon() }
        }
      }
    }
  }
}

@Composable
private fun HostHistoryField(
  state: MainUiState,
  onHostChange: (String) -> Unit,
  onDeleteHost: (String) -> Unit,
  modifier: Modifier = Modifier,
) {
  var focused by remember { mutableStateOf(false) }
  var dismissed by remember { mutableStateOf(false) }
  val candidates = state.hostHistory.filter { state.host.isBlank() || it.contains(state.host, ignoreCase = true) }
  Box(modifier) {
    OutlinedTextField(
      value = state.host,
      onValueChange = { dismissed = false; onHostChange(it) },
      modifier = Modifier.fillMaxWidth().onFocusChanged {
        focused = it.isFocused
        if (it.isFocused) dismissed = false
      },
      label = { Text(stringResource(R.string.ip_address_or_host)) },
      shape = MaterialTheme.shapes.medium,
      singleLine = true,
      enabled = !state.busy && !state.connected,
    )
    if (focused && !dismissed && candidates.isNotEmpty() && !state.connected) {
      HostSuggestions(candidates, onSelect = { onHostChange(it); dismissed = true },
        onDeleteHost = onDeleteHost, onDismissRequest = { dismissed = true })
    }
  }
}

/**
 * Host history suggestions anchored under the host field.
 *
 * The menu lives in a deliberately non-focusable popup. A focusable popup takes window focus away
 * from the activity, so the host field loses focus and the IME is dismissed every time the filtered
 * suggestion list re-renders while the user is typing or deleting characters. The list still closes
 * when the field loses focus or when a suggestion is picked.
 */
@Composable
private fun HostSuggestions(
  candidates: List<String>,
  onSelect: (String) -> Unit,
  onDeleteHost: (String) -> Unit,
  onDismissRequest: () -> Unit,
) {
  val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
  Popup(
    onDismissRequest = onDismissRequest,
    popupPositionProvider = remember(gap) { BelowAnchorPositionProvider(gap) },
    properties = PopupProperties(focusable = false, dismissOnBackPress = false, dismissOnClickOutside = true),
  ) {
    Surface(shape = RoundedCornerShape(12.dp), tonalElevation = 3.dp, shadowElevation = 3.dp,
      modifier = Modifier.widthIn(min = 280.dp)) {
      Column(Modifier.padding(vertical = 4.dp)) {
        candidates.forEach { host ->
          val deleteDescription = stringResource(R.string.delete_host, host)
          DropdownMenuItem(
            text = { Text(host) },
            onClick = { onSelect(host) },
            trailingIcon = {
              IconButton(
                onClick = { onDeleteHost(host) },
                modifier = Modifier.size(40.dp).semantics { contentDescription = deleteDescription },
              ) {
                DeleteIcon()
              }
            },
          )
        }
      }
    }
  }
}

/** Places the suggestion popup directly below its anchor and keeps it inside the window. */
private class BelowAnchorPositionProvider(private val gap: Int) : PopupPositionProvider {
  override fun calculatePosition(
    anchorBounds: IntRect,
    windowSize: IntSize,
    layoutDirection: LayoutDirection,
    popupContentSize: IntSize,
  ): IntOffset {
    val maxX = (windowSize.width - popupContentSize.width).coerceAtLeast(0)
    val maxY = (windowSize.height - popupContentSize.height).coerceAtLeast(0)
    return IntOffset(anchorBounds.left.coerceIn(0, maxX), (anchorBounds.bottom + gap).coerceIn(0, maxY))
  }
}

@Composable
private fun DeleteIcon() {
  val color = MaterialTheme.colorScheme.onSurfaceVariant
  Canvas(Modifier.size(20.dp)) {
    val stroke = size.minDimension * .09f
    drawLine(color, Offset(size.width * .32f, size.height * .35f), Offset(size.width * .38f, size.height * .84f), stroke, StrokeCap.Round)
    drawLine(color, Offset(size.width * .68f, size.height * .35f), Offset(size.width * .62f, size.height * .84f), stroke, StrokeCap.Round)
    drawLine(color, Offset(size.width * .27f, size.height * .31f), Offset(size.width * .73f, size.height * .31f), stroke, StrokeCap.Round)
    drawLine(color, Offset(size.width * .4f, size.height * .2f), Offset(size.width * .6f, size.height * .2f), stroke, StrokeCap.Round)
    drawLine(color, Offset(size.width * .37f, size.height * .84f), Offset(size.width * .63f, size.height * .84f), stroke, StrokeCap.Round)
  }
}

@Composable
private fun ImmersiveMode(enabled: Boolean) {
  val activity = LocalContext.current.findActivity() ?: return
  DisposableEffect(activity, enabled) {
    WindowCompat.setDecorFitsSystemWindows(activity.window, !enabled)
    val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
    if (enabled) {
      controller.hide(WindowInsetsCompat.Type.systemBars())
      controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    } else controller.show(WindowInsetsCompat.Type.systemBars())
    onDispose {
      if (enabled) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, true)
        controller.show(WindowInsetsCompat.Type.systemBars())
      }
    }
  }
}

private fun Context.findActivity(): Activity? = when (this) {
  is Activity -> this
  is ContextWrapper -> baseContext.findActivity()
  else -> null
}

@Composable
private fun FloatingRemote(
  onKey: (Int) -> Unit,
  onToggleFullscreen: () -> Unit,
  displayPower: Boolean,
  onToggleDisplayPower: () -> Unit,
  onOpenTextInput: () -> Unit,
  onOpenDevicePicker: () -> Unit,
  state: FloatingRemoteState,
  modifier: Modifier = Modifier,
) {
  BoxWithConstraints(modifier) {
    val density = LocalDensity.current
    val areaWidth = with(density) { maxWidth.toPx() }
    val areaHeight = with(density) { maxHeight.toPx() }
    val icon = RemoteBounds(areaWidth, areaHeight,
      with(density) { RemoteLayout.IconSize.toPx() }, with(density) { RemoteLayout.IconSize.toPx() })
    val panelHeightPx = remotePanelHeight(density)
    val scale = remoteScale(areaHeight, panelHeightPx)
    val metrics = remember(scale) { RemoteLayout.metrics(scale) }
    val panel = RemoteBounds(areaWidth, areaHeight,
      with(density) { metrics.width.toPx() }, with(density) { metrics.height.toPx() })
    val bounds = if (state.collapsed) icon else panel
    val edgeThreshold = with(density) { RemoteLayout.EdgeThreshold.toPx() }

    // The remote is remembered by relative fractions and dock side, so orientation or container
    // size changes keep it docked or proportionally positioned without drifting.
    var dragged by remember { mutableStateOf<Offset?>(null) }
    var dragEndOffset by remember { mutableStateOf<Offset?>(null) }
    var dragOrigin by remember { mutableStateOf(Offset.Zero) }
    var totalDrag by remember { mutableStateOf(Offset.Zero) }
    var lastAreaSize by remember { mutableStateOf(Size.Zero) }
    val targetTopLeft = state.resolveTopLeft(bounds)
    val offsetAnim = remember { Animatable(targetTopLeft, Offset.VectorConverter) }
    LaunchedEffect(targetTopLeft, areaWidth, areaHeight, dragged == null) {
      if (dragged != null) return@LaunchedEffect
      val areaSize = Size(areaWidth, areaHeight)
      if (areaWidth <= 0f || areaHeight <= 0f) return@LaunchedEffect
      if (lastAreaSize != areaSize) {
        lastAreaSize = areaSize
        dragEndOffset = null
        offsetAnim.snapTo(targetTopLeft)
        return@LaunchedEffect
      }
      val startFrom = dragEndOffset
      if (startFrom != null) {
        offsetAnim.snapTo(startFrom)
        dragEndOffset = null
      }
      if (offsetAnim.value != targetTopLeft) {
        offsetAnim.animateTo(
          targetValue = targetTopLeft,
          animationSpec = spring(
            stiffness = Spring.StiffnessHigh,
            dampingRatio = Spring.DampingRatioNoBouncy,
          ),
        )
      }
    }
    val actual = resolveFloatingRemoteOffset(dragged, dragEndOffset, offsetAnim.value)

    var idleDimmed by remember { mutableStateOf(false) }
    LaunchedEffect(state.collapsed, state.dockSide, dragged) {
      idleDimmed = false
      if (state.collapsed && state.dockSide != RemoteDockSide.None && dragged == null) {
        delay(2_500)
        idleDimmed = true
      }
    }
    val collapsedAlpha by animateFloatAsState(
      targetValue = if (idleDimmed) 0.58f else 1f,
      animationSpec = tween(260),
      label = "remoteAlpha",
    )

    // The drag gesture outlives size changes, so it reads the live geometry instead of capturing
    // the values that were current when the gesture started.
    val liveTopLeft by rememberUpdatedState(actual)
    val liveBounds by rememberUpdatedState(bounds)
    val liveIcon by rememberUpdatedState(icon)
    val livePanel by rememberUpdatedState(panel)
    val liveThreshold by rememberUpdatedState(edgeThreshold)
    val liveCollapsed by rememberUpdatedState(state.collapsed)

    val dragModifier = Modifier
      .offset { IntOffset(actual.x.roundToInt(), actual.y.roundToInt()) }
      .size(if (state.collapsed) RemoteLayout.IconSize else metrics.width,
        if (state.collapsed) RemoteLayout.IconSize else metrics.height)
      .pointerInput(Unit) {
        detectDragGestures(
          onDragStart = {
            dragEndOffset = null
            dragOrigin = liveTopLeft
            totalDrag = Offset.Zero
            dragged = liveTopLeft
          },
          onDrag = { change, drag ->
            change.consume()
            totalDrag += drag
            dragged = liveBounds.clamp(dragOrigin.x + totalDrag.x, dragOrigin.y + totalDrag.y)
          },
          onDragEnd = {
            val dropped = dragged ?: liveTopLeft
            val placement = settleRemote(
              dropped, dragOrigin.x, liveBounds, liveIcon, livePanel, liveThreshold, liveCollapsed, totalDrag,
            )
            state.apply(placement, if (placement.collapsed) liveIcon else livePanel)
            dragEndOffset = dropped
            dragged = null
          },
          onDragCancel = {
            dragEndOffset = dragged ?: liveTopLeft
            dragged = null
          },
        )
      }

    val collapseRemote: () -> Unit = {
      val center = panel.centerOf(actual)
      val dockLeft = when (state.dockSide) {
        RemoteDockSide.Left -> true
        RemoteDockSide.Right -> false
        RemoteDockSide.None -> center.x < areaWidth / 2f
      }
      state.apply(dockRemote(actual, icon, nearLeft = dockLeft, nearRight = !dockLeft), icon)
    }

    AnimatedContent(
      targetState = state.collapsed,
      modifier = dragModifier,
      transitionSpec = {
        (fadeIn(tween(180)) + scaleIn(initialScale = 0.88f, animationSpec = tween(180))) togetherWith
          (fadeOut(tween(120)) + scaleOut(targetScale = 0.88f, animationSpec = tween(120)))
      },
      label = "floatingRemoteContent",
    ) { isCollapsed ->
      if (isCollapsed) {
        val remoteDescription = stringResource(R.string.floating_remote_control)
        Box(
          Modifier
            .fillMaxSize()
            .systemGestureExclusion()
            .alpha(collapsedAlpha)
            .shadow(6.dp, CircleShape, clip = false)
            .clip(CircleShape)
            .background(WeChatOverlayStrong, CircleShape)
            .border(1.dp, WeChatOverlayBorder, CircleShape)
            .semantics { contentDescription = remoteDescription }
            .combinedClickable(
              onClick = { state.apply(expandRemote(actual, icon, panel), panel) },
              onLongClick = onToggleFullscreen,
            ),
          contentAlignment = Alignment.Center,
        ) {
          RemoteGlyph(RemoteIcon.RemoteControl, RemoteLayout.IconTint, Modifier.size(24.dp))
        }
      } else {
        MiniRemote(
          onKey = onKey,
          onToggleFullscreen = onToggleFullscreen,
          displayPower = displayPower,
          onToggleDisplayPower = onToggleDisplayPower,
          onOpenTextInput = onOpenTextInput,
          onOpenDevicePicker = onOpenDevicePicker,
          onCollapse = collapseRemote,
          metrics = metrics,
          modifier = Modifier.fillMaxSize(),
        )
      }
    }
  }
}

/**
 * Sizes of the floating remote at one scale.
 *
 * There is a single layout: the portrait column of [MiniRemote]. A scale below one shrinks every
 * token proportionally, so the very same arrangement also fits a short area such as landscape instead
 * of needing a layout of its own. [width] and [height] are derived from [contentHeight] and
 * [contentWidth] so the fixed panel box can never clip the column at any scale.
 */
internal data class RemoteMetrics(
  val scale: Float,
  val width: Dp,
  val height: Dp,
  val padding: Dp,
  val keySpacing: Dp,
  val navSpacing: Dp,
  val handleHeight: Dp,
  val keySize: Dp,
  val keyIconSize: Dp,
  val powerSize: Dp,
  val powerIconSize: Dp,
  val volumeSize: Dp,
  val volumeIconSize: Dp,
) {
  val contentHeight: Dp get() = padding * 2 + handleHeight + powerSize + keySize * 4 + keySpacing * 5
  val contentWidth: Dp get() = padding * 2 + keySize * 3 + navSpacing * 2
}

internal object RemoteLayout {
  /** Full-size reference metrics; [metrics] derives every other scale from these. */
  val Padding = 12.dp
  val KeySpacing = 6.dp
  val NavSpacing = 12.dp
  val HandleHeight = 14.dp
  val KeySize = 48.dp
  val KeyIconSize = 22.dp
  val PowerSize = 38.dp
  val PowerIconSize = 19.dp
  val VolumeSize = 48.dp
  val VolumeIconSize = 22.dp

  /** The docked icon and the docking gesture keep their size at every scale. */
  val IconSize = 48.dp
  val EdgeThreshold = 24.dp
  val IconTint = Color.White.copy(.94f)

  /**
   * Share of the available height a shrunk panel may take. The remainder is the room left to drag it,
   * so a panel can never grow to the height that would pin it to the top edge.
   */
  const val UsableHeight = 0.92f
  const val MaxScale = 1f

  /** Frame left around the column so the rounded background is not flush with the keys. */
  private val WidthSlack = 8.dp
  private val HeightSlack = 2.dp

  fun metrics(scale: Float): RemoteMetrics {
    fun Dp.scaled() = (value * scale).roundToInt().dp
    val column = RemoteMetrics(
      scale = scale,
      width = 0.dp,
      height = 0.dp,
      padding = Padding.scaled(),
      keySpacing = KeySpacing.scaled(),
      navSpacing = NavSpacing.scaled(),
      handleHeight = HandleHeight.scaled(),
      keySize = KeySize.scaled(),
      keyIconSize = KeyIconSize.scaled(),
      powerSize = PowerSize.scaled(),
      powerIconSize = PowerIconSize.scaled(),
      volumeSize = VolumeSize.scaled(),
      volumeIconSize = VolumeIconSize.scaled(),
    )
    return column.copy(width = column.contentWidth + WidthSlack, height = column.contentHeight + HeightSlack)
  }
}

/**
 * Scale that makes the panel fit [areaHeight] pixels without needing a different layout.
 *
 * There is deliberately no lower bound: clamping the scale upwards is what would make the panel
 * taller than the area again and collapse its vertical drag range to nothing. Keys are already only
 * 42-52dp at full size, so a short area trades a little key size for a remote that still fits and
 * still moves.
 */
internal fun remoteScale(areaHeight: Float, panelHeight: Float): Float = when {
  areaHeight <= 0f || panelHeight <= 0f -> RemoteLayout.MaxScale
  else -> (areaHeight * RemoteLayout.UsableHeight / panelHeight).coerceAtMost(RemoteLayout.MaxScale)
}

/** Height of the full-size panel in pixels, the reference the scale is computed against. */
internal fun remotePanelHeight(density: Density): Float = with(density) {
  RemoteLayout.metrics(RemoteLayout.MaxScale).height.toPx()
}


/**
 * Pixel-space area the floating remote may occupy together with the size of the item inside it.
 *
 * Both the docked icon and the expanded panel are clamped against their own size, so a placement
 * computed for one size never silently gets re-clamped by the other.
 */
internal data class RemoteBounds(val width: Float, val height: Float, val itemWidth: Float, val itemHeight: Float) {
  val maxX: Float get() = (width - itemWidth).coerceAtLeast(0f)
  val maxY: Float get() = (height - itemHeight).coerceAtLeast(0f)

  fun clamp(x: Float, y: Float): Offset = Offset(x.coerceIn(0f, maxX), y.coerceIn(0f, maxY))

  /** Top-left corner for a remote centred on [center], kept fully inside the area. */
  fun topLeft(center: Offset): Offset = clamp(center.x - itemWidth / 2f, center.y - itemHeight / 2f)

  /** Centre of a remote whose top-left corner is [topLeft]. */
  fun centerOf(topLeft: Offset): Offset = Offset(topLeft.x + itemWidth / 2f, topLeft.y + itemHeight / 2f)
}

/** Resting placement of the floating remote: whether it is docked and where its centre sits. */
internal data class RemotePlacement(val collapsed: Boolean, val center: Offset)

/** Grows the docked icon into the full panel around the point the icon occupied. */
internal fun expandRemote(dropped: Offset, icon: RemoteBounds, panel: RemoteBounds): RemotePlacement {
  val topLeft = panel.topLeft(icon.centerOf(dropped))
  return RemotePlacement(collapsed = false, center = panel.centerOf(topLeft))
}

/** Shrinks the panel back to its icon and snaps it against the edge it was dropped on. */
internal fun dockRemote(dropped: Offset, icon: RemoteBounds, nearLeft: Boolean, nearRight: Boolean): RemotePlacement {
  val x = when {
    nearLeft -> 0f
    nearRight -> icon.maxX
    else -> dropped.x
  }
  val topLeft = icon.clamp(x, dropped.y)
  return RemotePlacement(collapsed = true, center = icon.centerOf(topLeft))
}

/** Leaves a plain drop exactly where the user put it. */
internal fun keepRemote(dropped: Offset, bounds: RemoteBounds, collapsed: Boolean): RemotePlacement =
  RemotePlacement(collapsed, bounds.centerOf(bounds.clamp(dropped.x, dropped.y)))

internal fun resolveFloatingRemoteOffset(
  dragged: Offset?,
  dragEndOffset: Offset?,
  animatedOffset: Offset,
): Offset = dragged ?: dragEndOffset ?: animatedOffset

/**
 * Resolves the resting placement for a drag that ended on [dropped] having started at [dragStartX].
 *
 * A collapsed ball always snaps to the nearest horizontal edge and stays collapsed; expansion is
 * triggered only by an explicit click. Docking an expanded panel needs deliberate horizontal intent
 * so dragging a flush panel vertically does not collapse it.
 */
internal fun settleRemote(
  dropped: Offset,
  dragStartX: Float,
  bounds: RemoteBounds,
  icon: RemoteBounds,
  panel: RemoteBounds,
  edgeThreshold: Float,
  collapsed: Boolean,
  dragDelta: Offset = Offset.Zero,
): RemotePlacement {
  if (collapsed) {
    val snapLeft = icon.centerOf(dropped).x <= icon.width / 2f
    return dockRemote(dropped, icon, nearLeft = snapLeft, nearRight = !snapLeft)
  }
  val nearLeft = dropped.x <= edgeThreshold
  val nearRight = dropped.x >= bounds.maxX - edgeThreshold
  val intentThreshold = edgeThreshold * 0.25f
  val pushedLeft = nearLeft && (dragStartX - dropped.x >= edgeThreshold || dragDelta.x <= -intentThreshold)
  val pushedRight = nearRight && (dropped.x - dragStartX >= edgeThreshold || dragDelta.x >= intentThreshold)
  return when {
    pushedLeft || pushedRight -> dockRemote(dropped, icon, nearLeft, nearRight)
    else -> keepRemote(dropped, bounds, collapsed = false)
  }
}

internal enum class RemoteDockSide { Left, Right, None }

/**
 * Placement of the floating remote.
 *
 * It is hoisted into [MainScreen] and saved as relative fractions plus dock side so switching
 * between the full-screen preview and the main screen, or rotating the device, keeps the remote
 * docked or proportionally placed without pixel-coordinate drift.
 */
internal class FloatingRemoteState(
  collapsed: Boolean = true,
  dockSide: RemoteDockSide = RemoteDockSide.Right,
  xFraction: Float = 1f,
  yFraction: Float = 0.5f,
) {
  var collapsed by mutableStateOf(collapsed)
  var dockSide by mutableStateOf(dockSide)
  var xFraction by mutableStateOf(xFraction)
  var yFraction by mutableStateOf(yFraction)

  fun resolveTopLeft(bounds: RemoteBounds): Offset {
    val x = when (dockSide) {
      RemoteDockSide.Left -> 0f
      RemoteDockSide.Right -> bounds.maxX
      RemoteDockSide.None -> xFraction.coerceIn(0f, 1f) * bounds.maxX
    }
    val y = yFraction.coerceIn(0f, 1f) * bounds.maxY
    return bounds.clamp(x, y)
  }

  fun apply(placement: RemotePlacement, bounds: RemoteBounds) {
    collapsed = placement.collapsed
    val topLeft = bounds.topLeft(placement.center)
    dockSide = when {
      topLeft.x <= 0.5f -> RemoteDockSide.Left
      bounds.maxX - topLeft.x <= 0.5f -> RemoteDockSide.Right
      else -> RemoteDockSide.None
    }
    xFraction = if (bounds.maxX > 0f) (topLeft.x / bounds.maxX).coerceIn(0f, 1f) else 0.5f
    yFraction = if (bounds.maxY > 0f) (topLeft.y / bounds.maxY).coerceIn(0f, 1f) else 0.5f
  }
}

private val FloatingRemoteStateSaver = listSaver<FloatingRemoteState, Any>(
  save = { listOf(it.collapsed, it.dockSide.name, it.xFraction, it.yFraction) },
  restore = {
    FloatingRemoteState(
      collapsed = it[0] as Boolean,
      dockSide = RemoteDockSide.valueOf(it[1] as String),
      xFraction = it[2] as Float,
      yFraction = it[3] as Float,
    )
  },
)

/**
 * The floating remote: one portrait column of keys, rendered at [metrics] scale.
 *
 * Landscape and other short areas pass a smaller scale rather than a different arrangement, so the
 * remote always looks and behaves the same and only its proportions shrink to fit.
 */
@Composable
private fun MiniRemote(
  onKey: (Int) -> Unit,
  onToggleFullscreen: () -> Unit,
  displayPower: Boolean,
  onToggleDisplayPower: () -> Unit,
  onOpenTextInput: () -> Unit,
  onOpenDevicePicker: () -> Unit,
  onCollapse: () -> Unit,
  metrics: RemoteMetrics,
  modifier: Modifier = Modifier,
) {
  val panelShape = RoundedCornerShape(20.dp)
  val dragHandleDescription = stringResource(R.string.drag_remote_handle)
  val screenOffActive = !displayPower
  Column(
    modifier
      .shadow(10.dp, panelShape, clip = false)
      .clip(panelShape)
      .background(WeChatOverlayStrong, panelShape)
      .border(1.dp, WeChatOverlayBorder, panelShape)
      .padding(metrics.padding),
    horizontalAlignment = Alignment.CenterHorizontally,
    verticalArrangement = Arrangement.spacedBy(metrics.keySpacing),
  ) {
    Box(
      Modifier
        .fillMaxWidth()
        .height(metrics.handleHeight)
        .semantics { contentDescription = dragHandleDescription },
      contentAlignment = Alignment.Center,
    ) {
      Box(
        Modifier
          .width((32f * metrics.scale).roundToInt().coerceAtLeast(16).dp)
          .height((4f * metrics.scale).roundToInt().coerceAtLeast(2).dp)
          .clip(CircleShape)
          .background(WeChatOverlayBorder),
      )
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
      RemoteButton(
        icon = RemoteIcon.Fullscreen,
        description = stringResource(R.string.toggle_fullscreen),
        buttonSize = metrics.powerSize,
        iconSize = metrics.powerIconSize,
        onClick = onToggleFullscreen,
      )
      RemoteButton(
        icon = if (displayPower) RemoteIcon.ScreenOff else RemoteIcon.ScreenOn,
        description = stringResource(if (displayPower) R.string.turn_screen_off else R.string.turn_screen_on),
        buttonSize = metrics.powerSize,
        iconSize = metrics.powerIconSize,
        tint = if (screenOffActive) MaterialTheme.colorScheme.tertiary else RemoteLayout.IconTint,
        containerColor = if (screenOffActive) MaterialTheme.colorScheme.tertiary.copy(alpha = 0.24f) else WeChatOverlayButton,
        borderColor = if (screenOffActive) MaterialTheme.colorScheme.tertiary.copy(alpha = 0.7f) else null,
        onClick = onToggleDisplayPower,
      )
      RemoteKey(
        icon = RemoteIcon.Power,
        labelRes = R.string.power,
        keyCode = KeyEvent.KEYCODE_POWER,
        onKey = onKey,
        metrics = metrics,
        buttonSize = metrics.powerSize,
        iconSize = metrics.powerIconSize,
        tint = MaterialTheme.colorScheme.error,
        containerColor = MaterialTheme.colorScheme.error.copy(alpha = 0.2f),
      )
      RemoteButton(
        icon = RemoteIcon.Collapse,
        description = stringResource(R.string.collapse_remote),
        buttonSize = metrics.powerSize,
        iconSize = metrics.powerIconSize,
        onClick = onCollapse,
      )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(metrics.navSpacing), verticalAlignment = Alignment.CenterVertically) {
      RemoteButton(
        icon = RemoteIcon.SwitchDevice,
        description = stringResource(R.string.switch_device),
        buttonSize = metrics.keySize,
        iconSize = metrics.keyIconSize,
        onClick = onOpenDevicePicker,
      )
      RemoteKey(RemoteIcon.Up, R.string.direction_up, KeyEvent.KEYCODE_DPAD_UP, onKey, metrics)
      RemoteButton(
        icon = RemoteIcon.TextInput,
        description = stringResource(R.string.text_input),
        buttonSize = metrics.keySize,
        iconSize = metrics.keyIconSize,
        onClick = onOpenTextInput,
      )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(metrics.navSpacing), verticalAlignment = Alignment.CenterVertically) {
      RemoteKey(RemoteIcon.Left, R.string.direction_left, KeyEvent.KEYCODE_DPAD_LEFT, onKey, metrics)
      RemoteKey(
        icon = RemoteIcon.Confirm,
        labelRes = R.string.confirm,
        keyCode = KeyEvent.KEYCODE_DPAD_CENTER,
        onKey = onKey,
        metrics = metrics,
        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.24f),
        borderColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.72f),
      )
      RemoteKey(RemoteIcon.Right, R.string.direction_right, KeyEvent.KEYCODE_DPAD_RIGHT, onKey, metrics)
    }
    Row(horizontalArrangement = Arrangement.spacedBy(metrics.navSpacing), verticalAlignment = Alignment.CenterVertically) {
      RemoteKey(
        icon = RemoteIcon.VolumeDown,
        labelRes = R.string.volume_down,
        keyCode = KeyEvent.KEYCODE_VOLUME_DOWN,
        onKey = onKey,
        metrics = metrics,
        buttonSize = metrics.volumeSize,
        iconSize = metrics.volumeIconSize,
      )
      RemoteKey(RemoteIcon.Down, R.string.direction_down, KeyEvent.KEYCODE_DPAD_DOWN, onKey, metrics)
      RemoteKey(
        icon = RemoteIcon.VolumeUp,
        labelRes = R.string.volume_up,
        keyCode = KeyEvent.KEYCODE_VOLUME_UP,
        onKey = onKey,
        metrics = metrics,
        buttonSize = metrics.volumeSize,
        iconSize = metrics.volumeIconSize,
      )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(metrics.navSpacing)) {
      RemoteKey(RemoteIcon.Back, R.string.back, KeyEvent.KEYCODE_BACK, onKey, metrics)
      RemoteKey(RemoteIcon.Home, R.string.home, KeyEvent.KEYCODE_HOME, onKey, metrics)
      RemoteKey(RemoteIcon.Menu, R.string.menu, KeyEvent.KEYCODE_MENU, onKey, metrics)
    }
  }
}

private enum class RemoteIcon { Up, Down, Left, Right, Confirm, Back, Home, Menu, Power, ScreenOff, ScreenOn, VolumeDown, VolumeUp, RemoteControl, Fullscreen, Collapse, SwitchDevice, TextInput }

/** A remote key wired to a single Android key code, sized from [metrics]. */
@Composable
private fun RemoteKey(
  icon: RemoteIcon,
  @StringRes labelRes: Int,
  keyCode: Int,
  onKey: (Int) -> Unit,
  metrics: RemoteMetrics,
  buttonSize: Dp = metrics.keySize,
  iconSize: Dp = metrics.keyIconSize,
  tint: Color = RemoteLayout.IconTint,
  containerColor: Color = WeChatOverlayButton,
  borderColor: Color? = null,
) {
  RemoteButton(icon, stringResource(labelRes), buttonSize, iconSize, tint, containerColor, borderColor) { onKey(keyCode) }
}

@Composable
private fun RemoteButton(
  icon: RemoteIcon,
  description: String,
  buttonSize: Dp = RemoteLayout.KeySize,
  iconSize: Dp = RemoteLayout.KeyIconSize,
  tint: Color = RemoteLayout.IconTint,
  containerColor: Color = WeChatOverlayButton,
  borderColor: Color? = null,
  onClick: () -> Unit,
) {
  val haptics = LocalHapticFeedback.current
  // A plain clickable Box rather than IconButton: IconButton enforces a 48dp minimum touch target on
  // top of whatever size it is handed, which shrinks its reported layout box while still drawing the
  // larger circle. The panel is sized from these metrics, so a key must be exactly what it claims.
  Box(
    modifier = Modifier
      .size(buttonSize)
      .clip(CircleShape)
      .background(containerColor)
      .then(if (borderColor != null) Modifier.border(1.dp, borderColor, CircleShape) else Modifier)
      .clickable(role = Role.Button) {
        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onClick()
      }
      .semantics { contentDescription = description },
    contentAlignment = Alignment.Center,
  ) {
    RemoteGlyph(icon, tint, Modifier.size(iconSize))
  }
}

@Composable
private fun RemoteGlyph(icon: RemoteIcon, tint: Color, modifier: Modifier = Modifier) {
  Canvas(modifier) {
    val w = size.width
    val h = size.height
    val stroke = size.minDimension * .095f
    val strokeStyle = Stroke(stroke, cap = StrokeCap.Round, join = StrokeJoin.Round)
    when (icon) {
      RemoteIcon.Up, RemoteIcon.Down, RemoteIcon.Left, RemoteIcon.Right -> {
        val p = Path()
        when (icon) {
          RemoteIcon.Up -> {
            p.moveTo(w * .24f, h * .62f)
            p.lineTo(w * .5f, h * .34f)
            p.lineTo(w * .76f, h * .62f)
          }
          RemoteIcon.Down -> {
            p.moveTo(w * .24f, h * .38f)
            p.lineTo(w * .5f, h * .66f)
            p.lineTo(w * .76f, h * .38f)
          }
          RemoteIcon.Left -> {
            p.moveTo(w * .62f, h * .24f)
            p.lineTo(w * .34f, h * .5f)
            p.lineTo(w * .62f, h * .76f)
          }
          RemoteIcon.Right -> {
            p.moveTo(w * .38f, h * .24f)
            p.lineTo(w * .66f, h * .5f)
            p.lineTo(w * .38f, h * .76f)
          }
        }
        drawPath(p, tint, style = strokeStyle)
      }
      RemoteIcon.Confirm -> {
        drawCircle(tint, size.minDimension * .31f, style = strokeStyle)
        drawCircle(tint, size.minDimension * .11f)
      }
      RemoteIcon.Back -> {
        val p = Path().apply {
          moveTo(w * .44f, h * .24f)
          lineTo(w * .2f, h * .5f)
          lineTo(w * .44f, h * .76f)
        }
        drawPath(p, tint, style = strokeStyle)
        drawLine(tint, Offset(w * .22f, h * .5f), Offset(w * .8f, h * .5f), stroke, StrokeCap.Round)
      }
      RemoteIcon.Home -> {
        val roof = Path().apply {
          moveTo(w * .16f, h * .48f)
          lineTo(w * .5f, h * .18f)
          lineTo(w * .84f, h * .48f)
        }
        drawPath(roof, tint, style = strokeStyle)
        val body = Path().apply {
          moveTo(w * .25f, h * .44f)
          lineTo(w * .25f, h * .8f)
          lineTo(w * .75f, h * .8f)
          lineTo(w * .75f, h * .44f)
        }
        drawPath(body, tint, style = strokeStyle)
      }
      RemoteIcon.Menu -> repeat(3) { i ->
        val y = h * (.28f + i * .22f)
        drawLine(tint, Offset(w * .22f, y), Offset(w * .78f, y), stroke, StrokeCap.Round)
      }
      RemoteIcon.ScreenOff, RemoteIcon.ScreenOn -> {
        drawRoundRect(
          color = tint,
          topLeft = Offset(w * .24f, h * .14f),
          size = androidx.compose.ui.geometry.Size(w * .52f, h * .72f),
          cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .09f),
          style = strokeStyle,
        )
        if (icon == RemoteIcon.ScreenOff) {
          drawLine(tint, Offset(w * .14f, h * .16f), Offset(w * .86f, h * .84f), stroke, StrokeCap.Round)
        } else {
          drawCircle(tint, size.minDimension * .09f, Offset(w * .5f, h * .5f))
        }
      }
      RemoteIcon.Power -> {
        drawArc(
          color = tint,
          startAngle = -50f,
          sweepAngle = 280f,
          useCenter = false,
          topLeft = Offset(w * .18f, h * .2f),
          size = androidx.compose.ui.geometry.Size(w * .64f, h * .64f),
          style = strokeStyle,
        )
        drawLine(tint, Offset(w * .5f, h * .12f), Offset(w * .5f, h * .48f), stroke, StrokeCap.Round)
      }
      RemoteIcon.VolumeDown, RemoteIcon.VolumeUp -> {
        val speaker = Path().apply {
          moveTo(w * .16f, h * .39f)
          lineTo(w * .32f, h * .39f)
          lineTo(w * .5f, h * .23f)
          lineTo(w * .5f, h * .77f)
          lineTo(w * .32f, h * .61f)
          lineTo(w * .16f, h * .61f)
          close()
        }
        drawPath(speaker, tint, style = strokeStyle)
        drawLine(tint, Offset(w * .64f, h * .5f), Offset(w * .86f, h * .5f), stroke, StrokeCap.Round)
        if (icon == RemoteIcon.VolumeUp) {
          drawLine(tint, Offset(w * .75f, h * .39f), Offset(w * .75f, h * .61f), stroke, StrokeCap.Round)
        }
      }
      RemoteIcon.Fullscreen -> {
        val edge = size.minDimension * .2f
        val length = size.minDimension * .22f
        listOf(
          Offset(edge, edge),
          Offset(w - edge, edge),
          Offset(edge, h - edge),
          Offset(w - edge, h - edge),
        ).forEach { corner ->
          val dx = if (corner.x < w / 2f) length else -length
          val dy = if (corner.y < h / 2f) length else -length
          drawLine(tint, corner, Offset(corner.x + dx, corner.y), stroke, StrokeCap.Round)
          drawLine(tint, corner, Offset(corner.x, corner.y + dy), stroke, StrokeCap.Round)
        }
      }
      RemoteIcon.Collapse -> {
        val chevron = Path().apply {
          moveTo(w * .24f, h * .38f)
          lineTo(w * .5f, h * .62f)
          lineTo(w * .76f, h * .38f)
        }
        drawPath(chevron, tint, style = strokeStyle)
        drawLine(tint, Offset(w * .26f, h * .76f), Offset(w * .74f, h * .76f), stroke, StrokeCap.Round)
      }
      RemoteIcon.RemoteControl -> {
        drawRoundRect(
          color = tint,
          topLeft = Offset(w * .24f, h * .12f),
          size = androidx.compose.ui.geometry.Size(w * .52f, h * .76f),
          cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .14f),
          style = strokeStyle,
        )
        drawCircle(tint, size.minDimension * .09f, Offset(w * .5f, h * .35f))
        repeat(3) { i ->
          drawCircle(tint, size.minDimension * .05f, Offset(w * (.36f + i * .14f), h * .66f))
        }
      }
      RemoteIcon.SwitchDevice -> {
        val arrows = Path().apply {
          moveTo(w * .14f, h * .34f)
          lineTo(w * .86f, h * .34f)
          lineTo(w * .66f, h * .14f)
          moveTo(w * .86f, h * .66f)
          lineTo(w * .14f, h * .66f)
          lineTo(w * .34f, h * .86f)
        }
        drawPath(arrows, tint, style = strokeStyle)
      }
      RemoteIcon.TextInput -> {
        drawRoundRect(
          color = tint,
          topLeft = Offset(w * .14f, h * .2f),
          size = androidx.compose.ui.geometry.Size(w * .72f, h * .6f),
          cornerRadius = androidx.compose.ui.geometry.CornerRadius(w * .12f),
          style = strokeStyle,
        )
        drawLine(tint, Offset(w * .34f, h * .38f), Offset(w * .66f, h * .38f), stroke, StrokeCap.Round)
        drawLine(tint, Offset(w * .5f, h * .38f), Offset(w * .5f, h * .64f), stroke, StrokeCap.Round)
      }
    }
  }
}

@Composable
private fun SwitchDeviceDialog(
  entries: List<ConnectionHistoryEntry>,
  activeKey: String?,
  busy: Boolean,
  onSelect: (String) -> Unit,
  onDismiss: () -> Unit,
) {
  AlertDialog(
    onDismissRequest = onDismiss,
    shape = MaterialTheme.shapes.large,
    containerColor = MaterialTheme.colorScheme.surface,
    title = { Text(stringResource(R.string.switch_device), style = MaterialTheme.typography.titleLarge) },
    text = {
      Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
        if (entries.isEmpty()) {
          Text(stringResource(R.string.switch_device_empty), style = MaterialTheme.typography.bodyMedium)
        }
        entries.forEachIndexed { index, entry ->
          val current = entry.key == activeKey
          val enabled = !busy && !current
          if (index > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
          Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
              .clickable(enabled = enabled, role = Role.Button) { onSelect(entry.key) }
              .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Text(entry.summary, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
              color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            if (current) {
              Text(stringResource(R.string.current_device), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.primary)
            }
          }
        }
      }
    },
    confirmButton = {
      TextButton(onClick = onDismiss) {
        Text(stringResource(R.string.cancel), color = MaterialTheme.colorScheme.secondary, maxLines = 1)
      }
    },
  )
}

@Composable
private fun RemoteTextInputDialog(
  text: String,
  onTextChange: (String) -> Unit,
  onSend: () -> Unit,
  onPasteClipboard: () -> Unit,
  onClearRemoteInput: () -> Unit,
  onDismiss: () -> Unit,
) {
  var clearFeedback by remember { mutableStateOf<String?>(null) }
  val clearSentMessage = stringResource(R.string.clear_remote_input_sent, DEFAULT_CLEAR_INPUT_COUNT)
  AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.text_input_title)) },
    text = {
      Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        OutlinedTextField(
          value = text,
          onValueChange = onTextChange,
          modifier = Modifier.fillMaxWidth(),
          label = { Text(stringResource(R.string.text_input_hint)) },
          maxLines = 4,
          keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
          keyboardActions = KeyboardActions(onSend = { if (text.isNotEmpty()) onSend() }),
        )
        Text(
          stringResource(R.string.text_input_description),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (clearFeedback != null) {
          Text(
            clearFeedback!!,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
          )
        }
        FlowRow(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
          verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
          TextButton(
            onClick = {
              onClearRemoteInput()
              clearFeedback = clearSentMessage
            },
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.width(IntrinsicSize.Max),
          ) {
            Text(
              stringResource(R.string.clear_remote_input),
              color = MaterialTheme.colorScheme.error,
              maxLines = 1,
              softWrap = false,
            )
          }
          TextButton(
            onClick = onPasteClipboard,
            enabled = text.isNotEmpty(),
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.width(IntrinsicSize.Max),
          ) {
            Text(stringResource(R.string.paste_via_clipboard), maxLines = 1, softWrap = false)
          }
        }
      }
    },
    confirmButton = {
      Button(
        onClick = onSend,
        enabled = text.isNotEmpty(),
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.width(IntrinsicSize.Max),
      ) {
        Text(stringResource(R.string.send_text), maxLines = 1, softWrap = false)
      }
    },
    dismissButton = {
      TextButton(
        onClick = onDismiss,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.width(IntrinsicSize.Max),
      ) {
        Text(stringResource(R.string.cancel), maxLines = 1, softWrap = false)
      }
    },
  )
}

@Composable
private fun VideoStatsLabel(state: ScrcpyState, modifier: Modifier = Modifier) {
  val stream = state as? ScrcpyState.Streaming ?: return
  val stats by (stream.stats ?: return).collectAsStateWithLifecycle()
  val size = stream.videoSize
  val label = if (stats.resets == null) {
    stringResource(R.string.video_stats_tcp, stats.fps, size.width, size.height)
  } else {
    val loss = stats.lossBps?.let {
      java.text.NumberFormat.getPercentInstance().apply { maximumFractionDigits = 2 }.format(it / 10000.0)
    } ?: stringResource(R.string.video_stats_pending)
    stringResource(R.string.video_stats_udp, stats.fps, size.width, size.height, loss, checkNotNull(stats.resets))
  }
  Text(label, modifier.padding(4.dp).background(MaterialTheme.colorScheme.surface.copy(alpha = .78f),
    RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 4.dp),
    color = MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.labelSmall)
}

@Composable
private fun AspectRatioRemoteSurface(
  videoSize: VideoSize?,
  onSurfaceCreated: (Surface) -> Unit,
  onSurfaceDestroyed: (Surface) -> Unit,
  onTouch: (Int, Long, Int, Int, Float) -> Unit,
  modifier: Modifier,
) {
  Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
    val surfaceModifier = if (videoSize != null && videoSize.width > 0 && videoSize.height > 0) {
      Modifier.aspectRatio(videoSize.width.toFloat() / videoSize.height).fillMaxSize()
    } else {
      Modifier.fillMaxSize()
    }
    RemoteSurface(videoSize, onSurfaceCreated, onSurfaceDestroyed, onTouch, surfaceModifier)
  }
}

@Composable
private fun RemoteSurface(videoSize: VideoSize?, onSurfaceCreated: (Surface) -> Unit,
  onSurfaceDestroyed: (Surface) -> Unit,
  onTouch: (Int, Long, Int, Int, Float) -> Unit, modifier: Modifier) {
  val currentVideoSize by rememberUpdatedState(videoSize)
  val currentOnSurfaceCreated by rememberUpdatedState(onSurfaceCreated)
  val currentOnSurfaceDestroyed by rememberUpdatedState(onSurfaceDestroyed)
  val currentOnTouch by rememberUpdatedState(onTouch)

  AndroidView(modifier = modifier.background(Color.Black, RoundedCornerShape(12.dp)), factory = { context ->
    SurfaceView(context).apply {
      holder.addCallback(object : SurfaceHolder.Callback {
        private var attachedSurface: Surface? = null
        override fun surfaceCreated(holder: SurfaceHolder) {
          attachedSurface = holder.surface
          currentOnSurfaceCreated(holder.surface)
        }
        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
        override fun surfaceDestroyed(holder: SurfaceHolder) {
          attachedSurface?.let(currentOnSurfaceDestroyed)
          attachedSurface = null
        }
      })
      setOnTouchListener { touched, event ->
        val remote = currentVideoSize ?: return@setOnTouchListener false
        val clampToEdge = event.actionMasked == MotionEvent.ACTION_UP ||
          event.actionMasked == MotionEvent.ACTION_POINTER_UP ||
          event.actionMasked == MotionEvent.ACTION_CANCEL
        val indices = if (event.actionMasked == MotionEvent.ACTION_MOVE) 0 until event.pointerCount else listOf(event.actionIndex)
        indices.forEach { i ->
          mapPoint(event.getX(i), event.getY(i), touched.width, touched.height, remote, clampToEdge)?.let { point ->
            currentOnTouch(event.actionMasked, event.getPointerId(i).toLong(), point.first, point.second, event.getPressure(i))
          }
        }
        true
      }
    }
  })
}

internal fun mapPoint(
  x: Float,
  y: Float,
  viewWidth: Int,
  viewHeight: Int,
  remote: VideoSize,
  clampToEdge: Boolean = false,
): Pair<Int, Int>? {
  if (viewWidth <= 0 || viewHeight <= 0 || remote.width <= 0 || remote.height <= 0) return null
  val scale = minOf(viewWidth.toFloat() / remote.width, viewHeight.toFloat() / remote.height)
  val w = remote.width * scale
  val h = remote.height * scale
  val left = (viewWidth - w) / 2f
  val top = (viewHeight - h) / 2f
  if (!clampToEdge && (x !in left..left + w || y !in top..top + h)) return null
  val mappedX = ((x - left) / scale).toInt().coerceIn(0, remote.width - 1)
  val mappedY = ((y - top) / scale).toInt().coerceIn(0, remote.height - 1)
  return mappedX to mappedY
}

@Composable
private fun scrcpyStatus(state: ScrcpyState): String = when (state) {
  ScrcpyState.Idle -> stringResource(R.string.scrcpy_ready)
  ScrcpyState.InstallingServer -> stringResource(R.string.scrcpy_installing)
  ScrcpyState.StartingServer -> stringResource(R.string.scrcpy_starting)
  ScrcpyState.ConnectingStreams -> stringResource(R.string.scrcpy_connecting_streams)
  is ScrcpyState.Streaming -> stringResource(R.string.scrcpy_streaming, state.videoSize.width, state.videoSize.height)
  is ScrcpyState.Failed -> stringResource(R.string.scrcpy_failed, state.cause.message ?: stringResource(R.string.unknown_error))
}

@Composable
private fun StatusPill(state: AdbConnectionState) {
  val (label, color) = when (state) {
    AdbConnectionState.Disconnected -> stringResource(R.string.adb_disconnected) to MaterialTheme.colorScheme.outline
    is AdbConnectionState.Connecting -> stringResource(R.string.adb_connecting, state.endpoint.serial) to MaterialTheme.colorScheme.primary
    is AdbConnectionState.Authorizing -> stringResource(R.string.adb_authorizing) to MaterialTheme.colorScheme.tertiary
    is AdbConnectionState.Connected -> stringResource(R.string.adb_connected, state.device.endpoint.serial) to WeChatBrand
    is AdbConnectionState.Failed -> stringResource(R.string.adb_failed, state.cause.message ?: stringResource(R.string.unknown_error)) to MaterialTheme.colorScheme.error
  }
  Box(Modifier.background(color.copy(.12f), RoundedCornerShape(100)).padding(horizontal = 12.dp, vertical = 7.dp)) {
    Text(label, color = color, style = MaterialTheme.typography.labelLarge)
  }
}

internal fun shouldKeepScreenOn(
  connected: Boolean,
  scrcpyState: ScrcpyState,
  managingDevice: Boolean = false,
): Boolean {
  if (!connected || managingDevice) return false
  return when (scrcpyState) {
    ScrcpyState.InstallingServer,
    ScrcpyState.StartingServer,
    ScrcpyState.ConnectingStreams,
    is ScrcpyState.Streaming -> true
    ScrcpyState.Idle,
    is ScrcpyState.Failed -> false
  }
}

@Preview(showBackground = true, widthDp = 700, heightDp = 600)
@Composable
private fun MainScreenPreview() {
  AScrcpyTheme {
    MainScreen(
      state = MainUiState(), onHostChange = {}, onPortChange = {}, onConnect = {}, onDisconnect = {},
      onProbe = {}, onStartMirroring = {}, onStopMirroring = {}, onSurfaceCreated = {},
      onSurfaceDestroyed = {}, onTouch = { _, _, _, _, _ -> }, onKey = {}, onDeleteHost = {},
    )
  }
}
