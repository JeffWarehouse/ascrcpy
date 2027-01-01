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
  fun serialTouchDispatcherPreservesEventOrderUnderSlowConsumer() = runBlocking {
    val delivered = mutableListOf<Pair<Int, Int>>()
    val dispatcher = SerialTouchDispatcher(this, capacity = 64) { action, _, x, _, _ ->
      if (action == MotionEvent.ACTION_MOVE) delay(5)
      if (x == 1) error("transient write failure")
      delivered += action to x
    }

    dispatcher.enqueue(MotionEvent.ACTION_DOWN, 0L, 0, 0, 1f)
    for (step in 1..10) {
      dispatcher.enqueue(MotionEvent.ACTION_MOVE, 0L, step, step, 1f)
    }
    dispatcher.enqueue(MotionEvent.ACTION_UP, 0L, 11, 11, 0f)
    dispatcher.close()

    // Wait for the consumer coroutine inside runBlocking to drain after close().
    while (delivered.size < 11) {
      delay(5)
    }

    val expected = listOf(MotionEvent.ACTION_DOWN to 0) +
      (2..10).map { MotionEvent.ACTION_MOVE to it } +
      listOf(MotionEvent.ACTION_UP to 11)
    assertEquals(expected, delivered)
  }

  @Test
  fun serialTouchDispatcherLogsDropSlowWriteAndPeriodicStats() = runBlocking {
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
    // Flood MOVE events while capacity=1 so at least one non-release event is dropped.
    repeat(10) { i -> dispatcher.enqueue(MotionEvent.ACTION_MOVE, 0L, 10 + i, 10, 1f) }
    while (logs.none { it.contains("reason=slow") }) {
      delay(5)
    }
    now += 5_100L
    dispatcher.enqueue(MotionEvent.ACTION_UP, 0L, 2, 2, 0f)
    while (logs.none { it.contains("reason=interval") }) {
      delay(5)
    }
    dispatcher.close()

    assertEquals(true, logs.any { it.contains("reason=drop") && it.contains("dropped=") })
    assertEquals(true, logs.any { it.contains("reason=slow") && it.contains("maxWriteMs=60") })
    assertEquals(true, logs.any { it.contains("reason=interval") && it.contains("maxQueueDepth=") })
  }
}
