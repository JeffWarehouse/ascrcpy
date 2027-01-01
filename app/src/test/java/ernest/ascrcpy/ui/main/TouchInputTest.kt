package ernest.ascrcpy.ui.main

import android.view.MotionEvent
import ernest.ascrcpy.scrcpy.VideoSize
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TouchInputTest {
  private val remote = VideoSize(1080, 1920)

  @Test
  fun letterboxTouchReturnsNullForDownAndMoveWhenNotClamping() {
    // 1000x1000 view fits 1080x1920 at scale = 1000/1920, width = 562.5, left = 218.75.
    assertNull(mapPoint(10f, 500f, 1000, 1000, remote, clampToEdge = false))
    assertNull(mapPoint(990f, 500f, 1000, 1000, remote, clampToEdge = false))
  }

  @Test
  fun releaseOrCancelOutsideVideoClampsToNearestVideoEdge() {
    // Left letterbox clamps to x = 0, right letterbox clamps to x = remote.width - 1.
    assertEquals(0 to 960, mapPoint(10f, 500f, 1000, 1000, remote, clampToEdge = true))
    assertEquals(1079 to 960, mapPoint(990f, 500f, 1000, 1000, remote, clampToEdge = true))

    // Top/bottom letterbox in a tall view (1000x3000 -> scale = 1000/1080, h = 1777.78, top = 611.11).
    assertEquals(540 to 0, mapPoint(500f, 10f, 1000, 3000, remote, clampToEdge = true))
    assertEquals(540 to 1919, mapPoint(500f, 2990f, 1000, 3000, remote, clampToEdge = true))
  }

  @Test
  fun invalidDimensionsReturnNullEvenWhenClamping() {
    assertNull(mapPoint(100f, 100f, 0, 1000, remote, clampToEdge = true))
    assertNull(mapPoint(100f, 100f, 1000, 1000, VideoSize(0, 1920), clampToEdge = true))
  }

  @Test
  fun serialTouchDispatcherCoalescesConsecutiveMovesInOrderAndSurvivesErrors() = runBlocking {
    var now = 100L
    val logs = mutableListOf<String>()
    val delivered = mutableListOf<Triple<Int, Long, Int>>()
    val dispatcher = SerialTouchDispatcher(
      scope = this,
      capacity = 64,
      clockMs = { now },
      logIntervalMs = 5_000L,
      slowWriteThresholdMs = 50L,
      logger = logs::add,
    ) { action, pointerId, x, _, _ ->
      if (action == MotionEvent.ACTION_DOWN) error("transient write failure")
      delivered += Triple(action, pointerId, x)
      if (action == MotionEvent.ACTION_MOVE) delay(5)
    }

    dispatcher.enqueue(MotionEvent.ACTION_DOWN, 0L, 0, 0, 1f)
    for (step in 1..10) {
      dispatcher.enqueue(MotionEvent.ACTION_MOVE, 0L, step, step, 1f)
    }
    dispatcher.enqueue(MotionEvent.ACTION_UP, 0L, 11, 11, 0f)
    now += 5_100L
    dispatcher.enqueue(MotionEvent.ACTION_DOWN, 0L, 12, 12, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_UP, 0L, 13, 13, 0f)
    dispatcher.close()

    while (delivered.size < 3) {
      delay(5)
    }

    // Transient error on the first DOWN did not kill the consumer; consecutive MOVE events
    // for pointer 0 coalesced to the final coordinate (10) strictly before UP (11).
    assertEquals(
      listOf(
        Triple(MotionEvent.ACTION_MOVE, 0L, 10),
        Triple(MotionEvent.ACTION_UP, 0L, 11),
        Triple(MotionEvent.ACTION_UP, 0L, 13),
      ),
      delivered,
    )
    assertEquals(true, logs.any { it.contains("coalesced=9") })
  }

  @Test
  fun serialTouchDispatcherPreservesIndependentMultiTouchMoves() = runBlocking {
    val delivered = mutableListOf<Triple<Int, Long, Int>>()
    val dispatcher = SerialTouchDispatcher(this, capacity = 64) { action, pointerId, x, _, _ ->
      delivered += Triple(action, pointerId, x)
    }

    dispatcher.enqueue(MotionEvent.ACTION_DOWN, 0L, 0, 0, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_POINTER_DOWN, 1L, 100, 100, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_MOVE, 0L, 1, 1, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_MOVE, 1L, 101, 101, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_MOVE, 0L, 2, 2, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_MOVE, 1L, 102, 102, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_POINTER_UP, 1L, 102, 102, 0f)
    dispatcher.enqueue(MotionEvent.ACTION_UP, 0L, 2, 2, 0f)
    dispatcher.close()

    while (delivered.size < 6) {
      delay(5)
    }

    assertEquals(
      listOf(
        Triple(MotionEvent.ACTION_DOWN, 0L, 0),
        Triple(MotionEvent.ACTION_POINTER_DOWN, 1L, 100),
        Triple(MotionEvent.ACTION_MOVE, 0L, 2),
        Triple(MotionEvent.ACTION_MOVE, 1L, 102),
        Triple(MotionEvent.ACTION_POINTER_UP, 1L, 102),
        Triple(MotionEvent.ACTION_UP, 0L, 2),
      ),
      delivered,
    )
  }

  @Test
  fun serialTouchDispatcherNeverDropsDiscreteEventsUnderFullQueue() = runBlocking {
    val delivered = mutableListOf<Pair<Int, Long>>()
    val dispatcher = SerialTouchDispatcher(this, capacity = 2, logger = {}) { action, pointerId, _, _, _ ->
      delivered += action to pointerId
    }

    // Fill queue beyond capacity with discrete events + MOVE events; none of the discrete events may drop.
    dispatcher.enqueue(MotionEvent.ACTION_MOVE, 0L, 1, 1, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_MOVE, 1L, 2, 2, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_DOWN, 2L, 3, 3, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_POINTER_DOWN, 3L, 4, 4, 1f)
    dispatcher.enqueue(MotionEvent.ACTION_POINTER_UP, 3L, 4, 4, 0f)
    dispatcher.enqueue(MotionEvent.ACTION_UP, 2L, 3, 3, 0f)
    dispatcher.enqueue(MotionEvent.ACTION_CANCEL, 0L, 0, 0, 0f)
    dispatcher.close()

    while (delivered.count { it.first != MotionEvent.ACTION_MOVE } < 5) {
      delay(5)
    }

    val discrete = delivered.filter { it.first != MotionEvent.ACTION_MOVE }
    assertEquals(
      listOf(
        MotionEvent.ACTION_DOWN to 2L,
        MotionEvent.ACTION_POINTER_DOWN to 3L,
        MotionEvent.ACTION_POINTER_UP to 3L,
        MotionEvent.ACTION_UP to 2L,
        MotionEvent.ACTION_CANCEL to 0L,
      ),
      discrete,
    )
  }

  @Test
  fun serialTouchDispatcherLogsDropSlowWriteCoalescedAndPeriodicStats() = runBlocking {
    var now = 100L
    val logs = mutableListOf<String>()
    val dispatcher = SerialTouchDispatcher(
      scope = this,
      capacity = 1,
      clockMs = { now },
      logIntervalMs = 5_000L,
      slowWriteThresholdMs = 50L,
      logger = logs::add,
    ) { _, _, x, _, _ ->
      if (x == 1) now += 60L
    }

    dispatcher.enqueue(MotionEvent.ACTION_DOWN, 0L, 1, 1, 1f)
    // Use distinct pointerIds so trailing MOVE coalescing cannot absorb them into 1 slot, forcing drop.
    repeat(10) { i -> dispatcher.enqueue(MotionEvent.ACTION_MOVE, i.toLong(), 10 + i, 10, 1f) }
    while (logs.none { it.contains("reason=slow") }) {
      delay(5)
    }
    now += 5_100L
    dispatcher.enqueue(MotionEvent.ACTION_UP, 0L, 2, 2, 0f)
    while (logs.none { it.contains("reason=interval") }) {
      delay(5)
    }
    dispatcher.close()

    assertEquals(true, logs.any { it.contains("reason=drop") && it.contains("dropped=") && it.contains("coalesced=") })
    assertEquals(true, logs.any { it.contains("reason=slow") && it.contains("maxWriteMs=60") && it.contains("coalesced=") })
    assertEquals(true, logs.any { it.contains("reason=interval") && it.contains("maxQueueDepth=") && it.contains("coalesced=") })
  }
}
