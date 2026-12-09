package ernest.ascrcpy.ui.main

import android.content.pm.ActivityInfo
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import ernest.ascrcpy.targetScreenOrientation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Covers the placement maths that keeps the floating remote where the user dropped it. A remote
 * that is remembered by a size-specific top-left corner gets re-clamped as soon as the docked icon
 * grows into the panel, which is what used to snap it back to a screen edge.
 */
class FloatingRemotePlacementTest {
  private val width = 1000f
  private val height = 2000f
  private val iconSize = 48f
  private val panelWidth = 200f
  private val panelHeight = 300f
  private val edgeThreshold = 24f

  private val icon = RemoteBounds(width, height, iconSize, iconSize)
  private val panel = RemoteBounds(width, height, panelWidth, panelHeight)

  @Test
  fun topLeftIsDerivedFromCentreAndKeptOnScreen() {
    assertEquals(Offset(480f, 980f), panel.topLeft(Offset(580f, 1130f)))
    assertEquals(Offset(792f, 976f), icon.topLeft(Offset(816f, 1000f)))
  }

  @Test
  fun centreSurvivesARoundTripThroughTopLeft() {
    val centre = Offset(582f, 1154f)
    assertEquals(centre, panel.centerOf(panel.topLeft(centre)))
  }

  @Test
  fun panelIsNeverPushedPastTheRightEdge() {
    assertEquals(panel.maxX, panel.topLeft(Offset(width, height / 2f)).x)
    assertEquals(0f, panel.topLeft(Offset(0f, height / 2f)).x)
  }

  @Test
  fun plainDragKeepsTheDroppedPosition() {
    val dropped = Offset(300f, 900f)
    val placement = keepRemote(dropped, icon, collapsed = true)

    assertEquals(true, placement.collapsed)
    assertEquals(dropped, icon.topLeft(placement.center))
  }

  @Test
  fun droppingTheIconInTheMiddleSnapsToNearestEdgeAndStaysCollapsed() {
    val leftHalfDrop = Offset(300f, 900f)
    val leftPlacement = settleRemote(leftHalfDrop, 0f, icon, icon, panel, edgeThreshold, collapsed = true)

    assertEquals(true, leftPlacement.collapsed)
    assertEquals(0f, icon.topLeft(leftPlacement.center).x)
    assertEquals(900f, icon.topLeft(leftPlacement.center).y)

    val rightHalfDrop = Offset(700f, 900f)
    val rightPlacement = settleRemote(rightHalfDrop, 0f, icon, icon, panel, edgeThreshold, collapsed = true)

    assertEquals(true, rightPlacement.collapsed)
    assertEquals(icon.maxX, icon.topLeft(rightPlacement.center).x)
    assertEquals(900f, icon.topLeft(rightPlacement.center).y)
  }

  @Test
  fun resolveFloatingRemoteOffsetFollowsDragThenDropPointBeforeAnimation() {
    val preDrag = Offset(952f, 1000f)
    val dragging = Offset(420f, 640f)
    val dropped = Offset(380f, 620f)

    assertEquals(dragging, resolveFloatingRemoteOffset(dragging, dragEndOffset = null, animatedOffset = preDrag))
    assertEquals(dropped, resolveFloatingRemoteOffset(dragged = null, dragEndOffset = dropped, animatedOffset = preDrag))
    assertEquals(preDrag, resolveFloatingRemoteOffset(dragged = null, dragEndOffset = null, animatedOffset = preDrag))
  }

  @Test
  fun expandingADockedIconKeepsItFullyVisible() {
    val placement = expandRemote(Offset(icon.maxX, 500f), icon, panel)
    val topLeft = panel.topLeft(placement.center)

    assertEquals(panel.maxX, topLeft.x)
    assertEquals(500f - (panelHeight - iconSize) / 2f, topLeft.y)
  }

  @Test
  fun droppingThePanelAgainstAnEdgeDocksItToThatEdge() {
    val left = dockRemote(Offset(10f, 900f), icon, nearLeft = true, nearRight = false)
    assertEquals(true, left.collapsed)
    assertEquals(0f, icon.topLeft(left.center).x)

    val right = dockRemote(Offset(panel.maxX - 10f, 900f), icon, nearLeft = false, nearRight = true)
    assertEquals(true, right.collapsed)
    assertEquals(icon.maxX, icon.topLeft(right.center).x)
  }

  @Test
  fun panelDraggedToTheEdgeCollapsesWithoutJumpingToTheOppositeEdge() {
    val placement = settleRemote(Offset(0f, 700f), 400f, panel, icon, panel, edgeThreshold, collapsed = false)

    assertEquals(true, placement.collapsed)
    assertEquals(0f, icon.topLeft(placement.center).x)
    assertEquals(700f, icon.topLeft(placement.center).y)
  }

  @Test
  fun panelKeptAwayFromTheEdgesStaysWhereItWasDropped() {
    val dropped = Offset(120f, 700f)
    val placement = settleRemote(dropped, dropped.x, panel, icon, panel, edgeThreshold, collapsed = false)

    assertEquals(false, placement.collapsed)
    assertEquals(dropped, panel.topLeft(placement.center))
  }

  @Test
  fun draggingAPanelThatOnlyHappensToSitOnAnEdgeKeepsItOpen() {
    // A wide panel expands from a docked icon into a position that is already flush with the edge.
    // A vertical drag from there must not collapse it.
    val placement = settleRemote(Offset(panel.maxX, 900f), panel.maxX, panel, icon, panel, edgeThreshold,
      collapsed = false)

    assertEquals(false, placement.collapsed)
    assertEquals(panel.maxX, panel.topLeft(placement.center).x)
    assertEquals(900f, panel.topLeft(placement.center).y)
  }

  @Test
  fun nudgingAFlushPanelAwayFromTheEdgeKeepsItOpen() {
    val dropped = Offset(panel.maxX - 30f, 900f)
    val placement = settleRemote(dropped, panel.maxX, panel, icon, panel, edgeThreshold, collapsed = false)

    assertEquals(false, placement.collapsed)
    assertEquals(dropped, panel.topLeft(placement.center))
  }

  @Test
  fun rightExpandedPanelDraggedRightCollapsesToRightEdge() {
    val placement = settleRemote(
      dropped = Offset(panel.maxX, 900f),
      dragStartX = panel.maxX,
      bounds = panel,
      icon = icon,
      panel = panel,
      edgeThreshold = edgeThreshold,
      collapsed = false,
      dragDelta = Offset(edgeThreshold, 0f),
    )

    assertEquals(true, placement.collapsed)
    assertEquals(icon.maxX, icon.topLeft(placement.center).x)
    assertEquals(900f, icon.topLeft(placement.center).y)
  }

  @Test
  fun leftExpandedPanelDraggedLeftCollapsesToLeftEdge() {
    val placement = settleRemote(
      dropped = Offset(0f, 700f),
      dragStartX = 0f,
      bounds = panel,
      icon = icon,
      panel = panel,
      edgeThreshold = edgeThreshold,
      collapsed = false,
      dragDelta = Offset(-edgeThreshold, 0f),
    )

    assertEquals(true, placement.collapsed)
    assertEquals(0f, icon.topLeft(placement.center).x)
    assertEquals(700f, icon.topLeft(placement.center).y)
  }

  @Test
  fun anAreaSmallerThanTheItemDoesNotProduceNegativeBounds() {
    val tiny = RemoteBounds(10f, 10f, panelWidth, panelHeight)

    assertEquals(0f, tiny.maxX)
    assertEquals(0f, tiny.maxY)
    assertEquals(Offset(0f, 0f), tiny.topLeft(Offset(5f, 5f)))
  }
}

/**
 * The remote keeps a single portrait layout and is shrunk to fit short areas. These tests pin the
 * two properties that make that safe: the panel never overflows its own box, and a landscape-sized
 * area really does get a smaller panel with room left to drag it.
 */
class RemoteScalingTest {
  private val density = 3f
  private val fullPanelHeightPx = RemoteLayout.metrics(RemoteLayout.MaxScale).height.value * density

  @Test
  fun aTallAreaKeepsTheFullSizePanel() {
    assertEquals(RemoteLayout.MaxScale, remoteScale(700f * density, fullPanelHeightPx))
    assertEquals(300.dp, RemoteLayout.metrics(RemoteLayout.MaxScale).height)
    assertEquals(200.dp, RemoteLayout.metrics(RemoteLayout.MaxScale).width)
  }

  @Test
  fun aLandscapeAreaShrinksThePanelAndLeavesDragRoom() {
    // Landscape full screen leaves about 280dp of height on a typical phone.
    val landscapeHeightPx = 280f * density
    val scale = remoteScale(landscapeHeightPx, fullPanelHeightPx)

    assertTrue("landscape should shrink the panel, scale=$scale", scale < RemoteLayout.MaxScale)
    val panelHeightPx = RemoteLayout.metrics(scale).height.value * density
    assertTrue("panel ${panelHeightPx}px must fit ${landscapeHeightPx}px", panelHeightPx < landscapeHeightPx)
    assertTrue("no drag room left", landscapeHeightPx - panelHeightPx >= 8f * density)
  }

  @Test
  fun everyAreaHeightKeepsThePanelDragable() {
    // A panel taller than the area would have a zero vertical drag range and sit glued to an edge.
    for (heightDp in 100..1000 step 5) {
      val areaHeightPx = heightDp * density
      val panelHeightPx = RemoteLayout.metrics(remoteScale(areaHeightPx, fullPanelHeightPx)).height.value * density
      assertTrue("panel ${panelHeightPx}px overflows ${areaHeightPx}px", panelHeightPx < areaHeightPx)
    }
  }

  @Test
  fun everyScaleKeepsThePanelBoxFromClippingItsContent() {
    for (step in 0..100) {
      val metrics = RemoteLayout.metrics(step / 100f)
      assertTrue("height clipped at scale ${metrics.scale}", metrics.contentHeight <= metrics.height)
      assertTrue("width clipped at scale ${metrics.scale}", metrics.contentWidth <= metrics.width)
    }
  }

  @Test
  fun shrinkingIsProportionalAcrossEveryToken() {
    val full = RemoteLayout.metrics(1f)
    val half = RemoteLayout.metrics(0.5f)

    assertEquals(full.keySize.value * 0.5f, half.keySize.value, 1f)
    assertEquals(full.keyIconSize.value * 0.5f, half.keyIconSize.value, 1f)
    assertEquals(full.powerSize.value * 0.5f, half.powerSize.value, 1f)
    assertEquals(full.powerIconSize.value * 0.5f, half.powerIconSize.value, 1f)
    assertEquals(full.volumeSize.value * 0.5f, half.volumeSize.value, 1f)
    assertEquals(full.volumeIconSize.value * 0.5f, half.volumeIconSize.value, 1f)
    assertEquals(full.padding.value * 0.5f, half.padding.value, 1f)
    assertEquals(full.keySpacing.value * 0.5f, half.keySpacing.value, 1f)
    assertEquals(full.navSpacing.value * 0.5f, half.navSpacing.value, 1f)
    assertEquals(full.handleHeight.value * 0.5f, half.handleHeight.value, 1f)
  }

  @Test
  fun anUnknownAreaFallsBackToTheFullSizePanel() {
    assertEquals(RemoteLayout.MaxScale, remoteScale(0f, fullPanelHeightPx))
    assertEquals(RemoteLayout.MaxScale, remoteScale(700f * density, 0f))
  }
}

class FloatingRemoteStateRotationTest {
  private val iconSize = 48f
  private val panelWidth = 200f
  private val panelHeight = 300f
  private val portraitIcon = RemoteBounds(1080f, 2400f, iconSize, iconSize)
  private val landscapeIcon = RemoteBounds(2400f, 1080f, iconSize, iconSize)
  private val portraitPanel = RemoteBounds(1080f, 2400f, panelWidth, panelHeight)
  private val landscapePanel = RemoteBounds(2400f, 1080f, panelWidth, panelHeight)

  @Test
  fun rightDockedIconStaysDockedOnRightEdgeAcrossRotation() {
    val state = FloatingRemoteState()
    val portraitTopLeft = state.resolveTopLeft(portraitIcon)
    assertEquals(portraitIcon.maxX, portraitTopLeft.x, 0.5f)

    val landscapeTopLeft = state.resolveTopLeft(landscapeIcon)
    assertEquals(RemoteDockSide.Right, state.dockSide)
    assertEquals(landscapeIcon.maxX, landscapeTopLeft.x, 0.5f)
    assertEquals(landscapeIcon.maxY * 0.5f, landscapeTopLeft.y, 0.5f)
  }

  @Test
  fun leftDockedIconPreservesDockSideAndRelativeHeightAcrossRotation() {
    val state = FloatingRemoteState()
    val placement = dockRemote(Offset(0f, portraitIcon.maxY * 0.25f), portraitIcon, nearLeft = true, nearRight = false)
    state.apply(placement, portraitIcon)

    assertEquals(RemoteDockSide.Left, state.dockSide)
    val landscapeTopLeft = state.resolveTopLeft(landscapeIcon)
    assertEquals(0f, landscapeTopLeft.x, 0.5f)
    assertEquals(landscapeIcon.maxY * 0.25f, landscapeTopLeft.y, 0.5f)
  }

  @Test
  fun freeFloatingPanelPreservesRelativePositionAcrossPortraitLandscapeRoundTrip() {
    val state = FloatingRemoteState()
    val dropped = Offset(portraitPanel.maxX * 0.4f, portraitPanel.maxY * 0.8f)
    val placement = keepRemote(dropped, portraitPanel, collapsed = false)
    state.apply(placement, portraitPanel)

    assertEquals(RemoteDockSide.None, state.dockSide)
    val landscapeTopLeft = state.resolveTopLeft(landscapePanel)
    assertEquals(landscapePanel.maxX * 0.4f, landscapeTopLeft.x, 1f)
    assertEquals(landscapePanel.maxY * 0.8f, landscapeTopLeft.y, 1f)

    val restoredPortraitTopLeft = state.resolveTopLeft(portraitPanel)
    assertEquals(dropped.x, restoredPortraitTopLeft.x, 1f)
    assertEquals(dropped.y, restoredPortraitTopLeft.y, 1f)
  }

  @Test
  fun targetScreenOrientationMapsInAppRotationToggle() {
    assertEquals(ActivityInfo.SCREEN_ORIENTATION_SENSOR, targetScreenOrientation(allowInAppRotation = true))
    assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, targetScreenOrientation(allowInAppRotation = false))
  }
}
