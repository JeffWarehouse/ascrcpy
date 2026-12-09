package ernest.ascrcpy.ui.main

import ernest.ascrcpy.scrcpy.ScrcpyState
import ernest.ascrcpy.scrcpy.VideoSize
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeepScreenOnTest {
  @Test fun keepsScreenOnOnlyDuringActiveMirroringSession() {
    assertTrue(shouldKeepScreenOn(connected = true, scrcpyState = ScrcpyState.InstallingServer))
    assertTrue(shouldKeepScreenOn(connected = true, scrcpyState = ScrcpyState.StartingServer))
    assertTrue(shouldKeepScreenOn(connected = true, scrcpyState = ScrcpyState.ConnectingStreams))
    assertTrue(shouldKeepScreenOn(connected = true, scrcpyState = ScrcpyState.Streaming(VideoSize(1080, 2400))))
  }

  @Test fun restoresDefaultScreenTimeoutWhenIdleFailedDisconnectedOrManagingDevice() {
    assertFalse(shouldKeepScreenOn(connected = true, scrcpyState = ScrcpyState.Idle))
    assertFalse(shouldKeepScreenOn(connected = true, scrcpyState = ScrcpyState.Failed(IllegalStateException("stopped"))))
    assertFalse(shouldKeepScreenOn(connected = false, scrcpyState = ScrcpyState.Streaming(VideoSize(1080, 2400))))
    assertFalse(shouldKeepScreenOn(connected = true, scrcpyState = ScrcpyState.Streaming(VideoSize(1080, 2400)), managingDevice = true))
  }
}
