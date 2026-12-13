package ernest.ascrcpy.ui.main

import android.content.pm.ActivityInfo
import ernest.ascrcpy.targetScreenOrientation
import ernest.ascrcpy.ui.main.StreamSettingsTest.TestPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrientationModeTest {
  @Test
  fun followSystemHonorsTheInAppRotationToggle() {
    assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, targetScreenOrientation(OrientationMode.FOLLOW_SYSTEM, false))
    assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR, targetScreenOrientation(OrientationMode.FOLLOW_SYSTEM, true))
  }

  @Test
  fun manualLocksOverrideBothToggleValues() {
    for (enabled in listOf(false, true)) {
      assertEquals(ActivityInfo.SCREEN_ORIENTATION_PORTRAIT, targetScreenOrientation(OrientationMode.LOCK_PORTRAIT, enabled))
      assertEquals(ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE, targetScreenOrientation(OrientationMode.LOCK_LANDSCAPE, enabled))
    }
  }

  @Test
  fun missingPreferencesUseTheOriginalDefaults() {
    val state = loadInitialSettings(TestPreferences(), StreamSettings())
    assertEquals(OrientationMode.FOLLOW_SYSTEM, MainUiState().orientationMode)
    assertEquals(OrientationMode.FOLLOW_SYSTEM, state.orientationMode)
    assertFalse(state.allowInAppRotation)
  }

  @Test
  fun legacyToggleSurvivesBothLocksAndUnlocking() {
    val preferences = TestPreferences()
    preferences.edit().putBoolean("allow_in_app_rotation_v1", true).apply()
    val legacy = loadInitialSettings(preferences, StreamSettings())
    assertEquals(OrientationMode.FOLLOW_SYSTEM, legacy.orientationMode)
    assertTrue(legacy.allowInAppRotation)

    for (mode in listOf(OrientationMode.LOCK_PORTRAIT, OrientationMode.LOCK_LANDSCAPE, OrientationMode.FOLLOW_SYSTEM)) {
      preferences.saveOrientationMode(mode)
      val restored = loadInitialSettings(preferences, StreamSettings())
      assertEquals(mode, restored.orientationMode)
      assertTrue(restored.allowInAppRotation)
    }
  }

  @Test
  fun unknownModeFallsBackToFollowSystem() {
    val preferences = TestPreferences()
    preferences.edit().putString("orientation_mode_v1", "future_mode").apply()
    assertEquals(OrientationMode.FOLLOW_SYSTEM, loadInitialSettings(preferences, StreamSettings()).orientationMode)
  }
}
