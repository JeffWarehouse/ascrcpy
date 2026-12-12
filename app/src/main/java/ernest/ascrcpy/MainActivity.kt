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

internal fun targetScreenOrientation(allowInAppRotation: Boolean): Int =
  if (allowInAppRotation) ActivityInfo.SCREEN_ORIENTATION_SENSOR
  else ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    enableEdgeToEdge()
    setContent {
      AScrcpyTheme {
        val mainViewModel: MainViewModel = viewModel()
        val uiState by mainViewModel.uiState.collectAsStateWithLifecycle()
        LaunchedEffect(uiState.allowInAppRotation) {
          val target = targetScreenOrientation(uiState.allowInAppRotation)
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
