package ernest.ascrcpy

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import ernest.ascrcpy.service.MirroringSessionController
import ernest.ascrcpy.service.MirroringService
import ernest.ascrcpy.theme.AScrcpyTheme
import ernest.ascrcpy.ui.main.MainScreen
import ernest.ascrcpy.ui.main.MainViewModel
import ernest.ascrcpy.ui.main.OrientationMode

internal fun targetScreenOrientation(orientationMode: OrientationMode, allowInAppRotation: Boolean): Int =
  when (orientationMode) {
    OrientationMode.FOLLOW_SYSTEM -> if (allowInAppRotation) ActivityInfo.SCREEN_ORIENTATION_SENSOR
      else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
    OrientationMode.LOCK_PORTRAIT -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
    OrientationMode.LOCK_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
  }

class MainActivity : ComponentActivity() {
  private val notificationPermissionLauncher = registerForActivityResult(
    ActivityResultContracts.RequestPermission(),
  ) { }

  private var serviceBound = false
  private val serviceConnection = object : ServiceConnection {
    override fun onServiceConnected(name: ComponentName?, service: IBinder?) = Unit
    override fun onServiceDisconnected(name: ComponentName?) = Unit
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    requestNotificationPermissionIfNeeded()
    enableEdgeToEdge()
    setContent {
      AScrcpyTheme {
        val mainViewModel: MainViewModel = viewModel()
        val uiState by mainViewModel.uiState.collectAsStateWithLifecycle()
        LaunchedEffect(uiState.orientationMode, uiState.allowInAppRotation) {
          val target = targetScreenOrientation(uiState.orientationMode, uiState.allowInAppRotation)
          if (requestedOrientation != target) {
            requestedOrientation = target
          }
        }
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
          MainScreen(viewModel = mainViewModel)
        }
      }
    }
  }

  override fun onStart() {
    super.onStart()
    MirroringSessionController.get(application).scrcpy.setVideoVisible(true)
    serviceBound = bindService(Intent(this, MirroringService::class.java), serviceConnection, 0)
  }

  override fun onStop() {
    if (!isChangingConfigurations) MirroringSessionController.get(application).scrcpy.setVideoVisible(false)
    if (serviceBound) {
      runCatching { unbindService(serviceConnection) }
      serviceBound = false
    }
    super.onStop()
  }

  private fun requestNotificationPermissionIfNeeded() {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
    if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
      PackageManager.PERMISSION_GRANTED
    ) return
    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
  }
}
