package ernest.ascrcpy.ui.main

import ernest.ascrcpy.ui.device.initialDeviceTab
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceEntryTest {
  @Test fun acceptsOnlyExistingTabsAndFallsBackToShell() {
    for (tab in 0..2) assertEquals(tab, initialDeviceTab(tab))
    for (tab in listOf(Int.MIN_VALUE, -1, 3, Int.MAX_VALUE)) {
      assertEquals(0, initialDeviceTab(tab))
    }
  }

  @Test fun fileTransferOpensFilesAndManagementStillOpensShellAfterClosing() {
    val shortcut = DeviceEntry.FileTransfer
    assertTrue(shortcut.managingDevice)
    assertEquals(2, initialDeviceTab(shortcut.initialTab))

    assertFalse(DeviceEntry.Closed.managingDevice)

    val management = DeviceEntry.Management
    assertTrue(management.managingDevice)
    assertEquals(0, initialDeviceTab(management.initialTab))
  }
}
