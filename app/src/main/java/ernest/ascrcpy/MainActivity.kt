package ernest.ascrcpy

import android.content.pm.ActivityInfo
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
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
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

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
}
