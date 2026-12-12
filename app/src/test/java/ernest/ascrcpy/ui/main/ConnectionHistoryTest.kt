package ernest.ascrcpy.ui.main

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConnectionHistoryTest {
  private val current = ConnectionHistoryEntry(ConnectionMethod.TCP, host = "phone", port = "5555")
  private val target = ConnectionHistoryEntry(ConnectionMethod.TAILCAT_WIRELESS,
    port = "42817", tailcatAddress = "cloud", pairingPort = "37123")
  private val initial = MainUiState(
    connectionHistory = listOf(current, target, current.copy(port = "5556")),
    activeConnectionKey = current.key,
    host = current.host,
    pairingCode = "123456",
    streamSettings = StreamSettings(StreamQuality.SMOOTH, audioEnabled = false),
  )

  @Test fun selectionUsesTheFullKeyAndClearsUnrelatedFieldsWithoutChangingTheSession() {
    val form = MutableStateFlow(initial)
    assertTrue(form.selectConnectionHistory(target.key))
    assertEquals(initial.copy(method = target.method, host = "", port = target.port,
      tailcatAddress = target.tailcatAddress, pairingPort = target.pairingPort, pairingCode = ""), form.value)
    assertTrue(form.selectConnectionHistory(current.copy(port = "5556").key))
    assertEquals(initial.copy(port = "5556", pairingCode = ""), form.value)
  }

  @Test fun switchWaitsForCleanupBeforeConnectingTheSelectedDeviceOnce() = runTest {
    val form = MutableStateFlow(initial)
    val started = CompletableDeferred<Unit>()
    val cleanedUp = CompletableDeferred<Unit>()
    val connections = mutableListOf<MainUiState>()
    val job = launch {
      form.switchDevice(target.key, disconnect = {
        assertEquals(target.tailcatAddress, form.value.tailcatAddress)
        assertTrue(form.value.busy)
        started.complete(Unit)
        cleanedUp.await()
        form.value = form.value.copy(activeConnectionKey = null)
        true
      }, connect = { connections.add(form.value) })
    }
    started.await()
    form.switchDevice(current.copy(port = "5556").key, { error("duplicate disconnect") }, { error("early connect") })
    assertTrue(connections.isEmpty())
    cleanedUp.complete(Unit)
    job.join()
    assertEquals(initial.copy(method = target.method, host = "", port = target.port,
      tailcatAddress = target.tailcatAddress, pairingPort = target.pairingPort, pairingCode = "",
      activeConnectionKey = null), connections.single())
  }

  @Test fun missingAndCurrentKeysLeaveTheConnectionAlone() = runTest {
    val form = MutableStateFlow(initial)
    for (key in listOf("deleted", current.key)) {
      form.switchDevice(key, { error("unexpected disconnect") }, { error("unexpected connect") })
      assertEquals(initial, form.value)
    }
  }

  @Test fun failedOrCancelledCleanupNeverStartsAnotherConnection() = runTest {
    val form = MutableStateFlow(initial)
    form.switchDevice(target.key, { false }, { error("connected after failure") })
    assertFalse(form.value.busy)
    val started = CompletableDeferred<Unit>()
    val job = launch {
      form.switchDevice(target.key, {
        started.complete(Unit)
        kotlinx.coroutines.awaitCancellation()
      }, { error("connected after cancellation") })
    }
    started.await()
    job.cancelAndJoin()
    assertFalse(form.value.busy)
  }

  @Test fun historiesAreDeduplicatedByMethodAndReusableParameters() {
    val tcp = ConnectionHistoryEntry(ConnectionMethod.TCP, host = "192.168.1.20", port = "5555")
    val otherPort = tcp.copy(port = "43210")
    val tailcat = ConnectionHistoryEntry(ConnectionMethod.TAILCAT, port = "5555",
      tailcatAddress = "example.tailcat")

    val updated = updateConnectionHistory(listOf(tcp, otherPort), tailcat, limitPerMethod = 20)
    val repeated = updateConnectionHistory(updated, tcp, limitPerMethod = 20)

    assertEquals(listOf(tcp, tailcat, otherPort), repeated)
  }

  @Test fun tailcatWirelessHistoryNeverContainsPairingCode() {
    val entry = ConnectionHistoryEntry(ConnectionMethod.TAILCAT_WIRELESS, port = "42817",
      tailcatAddress = "example.tailcat", pairingPort = "37123")

    assertEquals("example.tailcat · 37123 / 42817", entry.summary)
    assertFalse(entry.key.contains("123456"))
  }

  @Test fun historyHonorsLimit() {
    val entries = (1..25).map {
      ConnectionHistoryEntry(ConnectionMethod.TCP, host = "192.168.1.$it", port = "5555")
    }
    val updated = updateConnectionHistory(entries, entries.last(), limitPerMethod = 20)

    assertEquals(20, updated.size)
    assertEquals(entries.last(), updated.first())
  }

  @Test fun limitsEachConnectionMethodIndependently() {
    val tcp = (1..4).map {
      ConnectionHistoryEntry(ConnectionMethod.TCP, host = "192.168.1.$it", port = "5555")
    }
    val tailcat = (1..4).map {
      ConnectionHistoryEntry(ConnectionMethod.TAILCAT, port = "5555", tailcatAddress = "node-$it")
    }

    val limited = limitConnectionHistory(tcp + tailcat, limitPerMethod = 2)

    assertEquals(2, limited.count { it.method == ConnectionMethod.TCP })
    assertEquals(2, limited.count { it.method == ConnectionMethod.TAILCAT })
  }
}
