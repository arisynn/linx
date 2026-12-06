package dev.linx.app.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LinxTrackpadControllerTest {

    @Test
    fun oneFingerTapProducesLeftClick() {
        val ctrl = LinxTrackpadController(1920f, 1080f)
        ctrl.onDown(listOf(TouchPoint(0, 500f, 500f)), 100L)
        val out = ctrl.onUp(emptyList(), 180L)
        assertEquals(1, out.size)
        val click = out[0] as PointerEventOut.Click
        assertEquals(MouseButton.LEFT, click.button)
    }

    @Test
    fun twoFingerTapProducesRightClick() {
        val ctrl = LinxTrackpadController(1920f, 1080f)
        ctrl.onDown(listOf(TouchPoint(0, 400f, 400f)), 100L)
        ctrl.onDown(listOf(TouchPoint(0, 400f, 400f), TouchPoint(1, 520f, 410f)), 115L)
        ctrl.onUp(listOf(TouchPoint(1, 520f, 410f)), 170L)
        val out = ctrl.onUp(emptyList(), 180L)
        assertEquals(1, out.size)
        val click = out[0] as PointerEventOut.Click
        assertEquals(MouseButton.RIGHT, click.button)
    }

    @Test
    fun threeFingerTapProducesMiddleClick() {
        val ctrl = LinxTrackpadController(1920f, 1080f)
        val pts = listOf(
            TouchPoint(0, 300f, 400f),
            TouchPoint(1, 400f, 400f),
            TouchPoint(2, 500f, 400f)
        )
        ctrl.onDown(pts, 100L)
        val out = ctrl.onUp(emptyList(), 170L)
        assertEquals(1, out.size)
        val click = out[0] as PointerEventOut.Click
        assertEquals(MouseButton.MIDDLE, click.button)
    }

    @Test
    fun oneFingerMoveUpdatesRelativeCursor() {
        val ctrl = LinxTrackpadController(1920f, 1080f, sensitivity = 1.0f)
        val startX = ctrl.cursorX
        ctrl.onDown(listOf(TouchPoint(0, 100f, 100f)), 100L)
        val out = ctrl.onMove(listOf(TouchPoint(0, 120f, 100f)))
        assertEquals(1, out.size)
        assertTrue(out[0] is PointerEventOut.Move)
        assertTrue(ctrl.cursorX > startX)
    }

    @Test
    fun twoFingerMoveProducesScroll() {
        val ctrl = LinxTrackpadController(1920f, 1080f, naturalScroll = true)
        ctrl.onDown(listOf(TouchPoint(0, 300f, 500f), TouchPoint(1, 450f, 500f)), 100L)
        val out = ctrl.onMove(listOf(TouchPoint(0, 300f, 440f), TouchPoint(1, 450f, 440f)))
        assertEquals(1, out.size)
        val scroll = out[0] as PointerEventOut.Scroll
        assertTrue(scroll.dy < 0f)
    }

    @Test
    fun holdFirstFingerAndTapSecondFingerProducesInstantRightClick() {
        val ctrl = LinxTrackpadController(1920f, 1080f)
        // Hold 1st finger and aim cursor
        ctrl.onDown(listOf(TouchPoint(0, 200f, 200f)), 100L)
        ctrl.onMove(listOf(TouchPoint(0, 260f, 240f)))
        // Tap 2nd finger while 1st stays down
        ctrl.onDown(listOf(TouchPoint(0, 260f, 240f), TouchPoint(1, 500f, 500f)), 500L)
        val out = ctrl.onUp(listOf(TouchPoint(0, 260f, 240f)), 620L)
        assertEquals(1, out.size)
        val click = out[0] as PointerEventOut.Click
        assertEquals(MouseButton.RIGHT, click.button)
        // Lifting 1st finger afterwards must NOT emit a duplicate click
        val finalOut = ctrl.onUp(emptyList(), 700L)
        assertTrue(finalOut.isEmpty())
    }

    @Test
    fun doubleTapAndDragEmitsLeftButtonHold() {
        val ctrl = LinxTrackpadController(1920f, 1080f)
        ctrl.onDown(listOf(TouchPoint(0, 200f, 200f)), 100L)
        ctrl.onUp(emptyList(), 150L)

        val downOut = ctrl.onDown(listOf(TouchPoint(0, 200f, 200f)), 250L)
        assertTrue(downOut.any { it is PointerEventOut.ButtonDown && it.button == MouseButton.LEFT })

        val upOut = ctrl.onUp(emptyList(), 500L)
        assertTrue(upOut.any { it is PointerEventOut.ButtonUp && it.button == MouseButton.LEFT })
    }

    @Test
    fun stationaryHoldPressesBeforeReleaseAndSupportsDragging() {
        val ctrl = LinxTrackpadController()
        val point = TouchPoint(0, 100f, 100f)
        ctrl.onDown(listOf(point), 100L)
        assertTrue(ctrl.onHoldTimeout(519L).isEmpty())
        val press = ctrl.onHoldTimeout(520L).single() as PointerEventOut.ButtonDown
        assertEquals(MouseButton.LEFT, press.button)
        assertTrue(ctrl.onHoldTimeout(630L).isEmpty())
        assertTrue(ctrl.onMove(listOf(point.copy(x = 175f))).single() is PointerEventOut.Move)
        val release = ctrl.onUp(emptyList(), 800L).single() as PointerEventOut.ButtonUp
        assertEquals(MouseButton.LEFT, release.button)
    }

    @Test
    fun cancelReleasesHoldWithoutCreatingAnotherClick() {
        val ctrl = LinxTrackpadController()
        val points = listOf(TouchPoint(0, 100f, 100f))
        ctrl.onDown(points, 100L)
        ctrl.onHoldTimeout(600L)
        assertTrue(ctrl.onCancel().single() is PointerEventOut.ButtonUp)
        assertTrue(ctrl.onUp(emptyList(), 610L).isEmpty())
        assertTrue(ctrl.onDown(points, 620L).isEmpty())
        ctrl.onCancel()
        assertTrue(ctrl.onUp(emptyList(), 640L).isEmpty())
    }

    @Test
    fun liftingAfterShortScrollDoesNotRightClick() {
        val ctrl = LinxTrackpadController()
        val points = listOf(TouchPoint(0, 100f, 100f), TouchPoint(1, 220f, 100f))
        ctrl.onDown(points, 100L)
        val moved = points.map { it.copy(y = 130f) }
        assertTrue(ctrl.onMove(moved).single() is PointerEventOut.Scroll)
        assertTrue(ctrl.onUp(moved.take(1), 200L).isEmpty())
        assertTrue(ctrl.onUp(emptyList(), 220L).isEmpty())
    }
    @Test
    fun touchTapClicksInScaledX11Coordinates() {
        val controller = LinxTrackpadController(mode = InputMode.DIRECT_TOUCH, motionScaleX = 2f, motionScaleY = 1.5f)
        val move = controller.onDown(listOf(TouchPoint(1, 20f, 30f)), 100).single() as PointerEventOut.Move
        assertEquals(40f, move.x)
        assertEquals(45f, move.y)
        assertEquals(listOf(PointerEventOut.Click(MouseButton.LEFT, 40f, 45f)), controller.onUp(emptyList(), 170))
    }

    @Test
    fun touchHoldOpensContextMenuWithoutClickingFirst() {
        val controller = LinxTrackpadController(mode = InputMode.DIRECT_TOUCH)
        controller.onDown(listOf(TouchPoint(1, 70f, 80f)), 200)
        assertEquals(
            listOf(PointerEventOut.Click(MouseButton.RIGHT, 70f, 80f)),
            controller.onHoldTimeout(200 + LinxTrackpadController.HOLD_DURATION_MS)
        )
        assertTrue(controller.onUp(emptyList(), 750).isEmpty())
    }

    @Test
    fun touchDragPressesAtInitialPointAndReleasesAtDestination() {
        val controller = LinxTrackpadController(mode = InputMode.DIRECT_TOUCH)
        controller.onDown(listOf(TouchPoint(1, 20f, 45f)), 50)
        val moving = controller.onMove(listOf(TouchPoint(1, 70f, 60f)))
        assertEquals(PointerEventOut.ButtonDown(MouseButton.LEFT, 20f, 45f), moving[1])
        assertEquals(
            listOf(PointerEventOut.ButtonUp(MouseButton.LEFT, 70f, 60f)),
            controller.onUp(emptyList(), 300)
        )
    }
}
