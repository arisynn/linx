package dev.linx.app.input

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min

enum class InputMode {
    TRACKPAD,
    DIRECT_TOUCH
}

enum class MouseButton {
    LEFT,
    RIGHT,
    MIDDLE
}

sealed class PointerEventOut {
    data class Move(val x: Float, val y: Float, val dx: Float, val dy: Float) : PointerEventOut()
    data class Click(val button: MouseButton, val x: Float, val y: Float) : PointerEventOut()
    data class ButtonDown(val button: MouseButton, val x: Float, val y: Float) : PointerEventOut()
    data class ButtonUp(val button: MouseButton, val x: Float, val y: Float) : PointerEventOut()
    data class Scroll(val dx: Float, val dy: Float) : PointerEventOut()
    data class PinchZoom(val delta: Float) : PointerEventOut()
}

data class TouchPoint(
    val id: Int,
    val x: Float,
    val y: Float
)

/**
 * Pure state-machine implementing a precision Laptop Trackpad on an Android touchscreen:
 * - 1-finger move: accelerated relative cursor movement
 * - 1-finger tap: Left Click
 * - 1-finger double-tap & drag: Left Button Hold + Drag (text selection / window drag)
 * - Hold 1st finger + tap 2nd finger: Instant Right Click (most reliable on phone!)
 * - 2-finger simultaneous tap: Right Click (with generous slop & scroll deadzone)
 * - 2-finger drag: Smooth vertical & horizontal scroll
 * - 2-finger pinch: Zoom (Ctrl + Scroll)
 * - 3-finger tap: Middle Click (open link in new tab)
 * Also supports toggling to DIRECT_TOUCH mode.
 */
class LinxTrackpadController(
    var surfaceWidth: Float = 1920f,
    var surfaceHeight: Float = 1080f,
    var mode: InputMode = InputMode.TRACKPAD,
    var sensitivity: Float = 1.35f,
    var naturalScroll: Boolean = true,
    var motionScaleX: Float = 1f,
    var motionScaleY: Float = 1f,
    var touchScale: Float = 1f
) {
    var cursorX: Float = surfaceWidth / 2f
        private set
    var cursorY: Float = surfaceHeight / 2f
        private set

    private var maxPointersInGesture = 0
    private var gestureStartTimeMs = 0L
    private var totalMoveDist = 0f
    private var lastPoints = mutableMapOf<Int, TouchPoint>()
    private var lastTwoFingerDist: Float? = null

    private var lastSingleTapTimeMs = -10_000L
    private var isTapDragging = false
    private var directStart: TouchPoint? = null
    private var pinchActive = false
    private var usedMultitouchMotion = false

    // Secondary-finger quick-tap tracking (Hold 1 finger + Tap 2nd finger = Right Click!)
    private var secondaryTapPointerId: Int? = null
    private var secondaryTapDownTimeMs = 0L
    private var secondaryTapMoveDist = 0f
    private var twoFingerScrollActive = false
    private var twoFingerAccumMove = 0f
    private var handledClickDuringGesture = false

    companion object {
        const val HOLD_DURATION_MS = 420L
        private const val HOLD_SLOP_PX = 9f
        private const val TAP_MAX_DURATION_MS = 260L
        private const val TWO_FINGER_TAP_MAX_DURATION_MS = 340L
        private const val TAP_MAX_SLOP_PX = 28f
        private const val TWO_FINGER_TAP_SLOP_PX = 64f
        private const val DOUBLE_TAP_WINDOW_MS = 280L
        private const val SECONDARY_TAP_MAX_DURATION_MS = 320L
        private const val SECONDARY_TAP_MAX_SLOP_PX = 54f
        private const val SCROLL_START_DEADZONE_PX = 18f
        private const val PINCH_DEADZONE_PX = 14f
    }

    fun updateSurfaceSize(width: Float, height: Float) {
        if (width <= 0f || height <= 0f) return
        cursorX = (cursorX / surfaceWidth * width).coerceIn(0f, width - 1f)
        cursorY = (cursorY / surfaceHeight * height).coerceIn(0f, height - 1f)
        surfaceWidth = width
        surfaceHeight = height
    }

    fun onDown(points: List<TouchPoint>, timeMs: Long): List<PointerEventOut> {
        val events = mutableListOf<PointerEventOut>()
        if (lastPoints.isEmpty()) {
            gestureStartTimeMs = timeMs
            maxPointersInGesture = points.size
            totalMoveDist = 0f
            lastTwoFingerDist = null
            secondaryTapPointerId = null
            secondaryTapMoveDist = 0f
            twoFingerScrollActive = false
            pinchActive = false
            usedMultitouchMotion = false
            twoFingerAccumMove = 0f
            handledClickDuringGesture = false
            directStart = null

            if (mode == InputMode.TRACKPAD &&
                points.size == 1 &&
                lastSingleTapTimeMs >= 0L &&
                (timeMs - lastSingleTapTimeMs) <= DOUBLE_TAP_WINDOW_MS
            ) {
                isTapDragging = true
                lastSingleTapTimeMs = -10_000L
                events.add(PointerEventOut.ButtonDown(MouseButton.LEFT, cursorX, cursorY))
            } else if (mode == InputMode.DIRECT_TOUCH && points.size == 1) {
                directStart = points[0]
                events.add(moveDirect(points[0]))
            }
        } else {
            if (points.size > maxPointersInGesture) {
                maxPointersInGesture = points.size
            }
            if (isTapDragging && points.size > 1) {
                isTapDragging = false
                handledClickDuringGesture = true
                events.add(PointerEventOut.ButtonUp(MouseButton.LEFT, cursorX, cursorY))
            }
            // Track newly landed 2nd finger for Hold-1 + Tap-2 Right Click
            if (mode == InputMode.TRACKPAD && points.size == 2) {
                val newPointer = points.firstOrNull { !lastPoints.containsKey(it.id) }
                if (newPointer != null) {
                    secondaryTapPointerId = newPointer.id
                    secondaryTapDownTimeMs = timeMs
                    secondaryTapMoveDist = 0f
                    twoFingerScrollActive = false
                    twoFingerAccumMove = 0f
                }
            } else if (points.size >= 3) {
                secondaryTapPointerId = null
            }
        }

        if (points.size == 2) {
            lastTwoFingerDist = distance(points[0], points[1])
            pinchActive = false
        }

        syncPoints(points)
        return events
    }

    fun onHoldTimeout(timeMs: Long): List<PointerEventOut> {
        if (lastPoints.size != 1 || maxPointersInGesture != 1 ||
            isTapDragging || handledClickDuringGesture || totalMoveDist > HOLD_SLOP_PX * touchScale ||
            timeMs - gestureStartTimeMs < HOLD_DURATION_MS
        ) return emptyList()

        if (mode == InputMode.DIRECT_TOUCH) {
            handledClickDuringGesture = true
            return listOf(PointerEventOut.Click(MouseButton.RIGHT, cursorX, cursorY))
        }
        isTapDragging = true
        lastSingleTapTimeMs = -10_000L
        return listOf(PointerEventOut.ButtonDown(MouseButton.LEFT, cursorX, cursorY))
    }

    fun onCancel(): List<PointerEventOut> {
        val release = isTapDragging
        lastPoints.clear()
        isTapDragging = false
        lastSingleTapTimeMs = -10_000L
        return if (release) listOf(PointerEventOut.ButtonUp(MouseButton.LEFT, cursorX, cursorY)) else emptyList()
    }

    fun onMove(points: List<TouchPoint>): List<PointerEventOut> {
        if (points.isEmpty()) return emptyList()
        val events = mutableListOf<PointerEventOut>()

        if (mode == InputMode.DIRECT_TOUCH && points.size == 1) {
            val point = points[0]
            directStart?.let { start ->
                totalMoveDist = distance(start, point)
                if (!isTapDragging && maxPointersInGesture == 1 && !handledClickDuringGesture &&
                    totalMoveDist > HOLD_SLOP_PX * touchScale
                ) {
                    events.add(moveDirect(start))
                    events.add(PointerEventOut.ButtonDown(MouseButton.LEFT, cursorX, cursorY))
                    isTapDragging = true
                }
            }
            events.add(moveDirect(point))
            syncPoints(points)
            return events
        }

        when (points.size) {
            1 -> {
                val curr = points[0]
                val prev = lastPoints[curr.id]
                if (prev != null) {
                    val rawDx = curr.x - prev.x
                    val rawDy = curr.y - prev.y
                    val step = hypot(rawDx, rawDy)
                    totalMoveDist += step
                    if (step > 0.25f) {
                        val accel = 1f + min(step / touchScale * 0.035f, 1.35f)
                        val scaledDx = rawDx * motionScaleX * sensitivity * accel
                        val scaledDy = rawDy * motionScaleY * sensitivity * accel
                        cursorX = (cursorX + scaledDx).coerceIn(0f, surfaceWidth - 1f)
                        cursorY = (cursorY + scaledDy).coerceIn(0f, surfaceHeight - 1f)
                        events.add(PointerEventOut.Move(cursorX, cursorY, scaledDx, scaledDy))
                    }
                }
            }
            2 -> {
                val p0 = points[0]
                val p1 = points[1]
                val prev0 = lastPoints[p0.id]
                val prev1 = lastPoints[p1.id]
                if (prev0 != null && prev1 != null) {
                    val d0 = hypot(p0.x - prev0.x, p0.y - prev0.y)
                    val d1 = hypot(p1.x - prev1.x, p1.y - prev1.y)

                    if (secondaryTapPointerId == p0.id) secondaryTapMoveDist += d0
                    if (secondaryTapPointerId == p1.id) secondaryTapMoveDist += d1

                    val avgDx = ((p0.x - prev0.x) + (p1.x - prev1.x)) * 0.5f
                    val avgDy = ((p0.y - prev0.y) + (p1.y - prev1.y)) * 0.5f
                    val avgStep = hypot(avgDx, avgDy)
                    totalMoveDist += avgStep
                    twoFingerAccumMove += avgStep

                    val currDist = distance(p0, p1)
                    val prevDist = lastTwoFingerDist ?: currDist
                    val pinchDelta = currDist - prevDist

                    val bothMoved = d0 > 0.8f * touchScale && d1 > 0.8f * touchScale
                    if (!twoFingerScrollActive && (pinchActive || abs(pinchDelta) > PINCH_DEADZONE_PX * touchScale)) {
                        pinchActive = true
                        usedMultitouchMotion = true
                        secondaryTapPointerId = null
                        events.add(PointerEventOut.PinchZoom(pinchDelta / (120f * touchScale)))
                        lastTwoFingerDist = currDist
                    } else if (twoFingerScrollActive || (bothMoved && twoFingerAccumMove > SCROLL_START_DEADZONE_PX * touchScale)) {
                        twoFingerScrollActive = true
                        usedMultitouchMotion = true
                        secondaryTapPointerId = null
                        val sign = if (naturalScroll) 1f else -1f
                        events.add(PointerEventOut.Scroll(avgDx * sign / touchScale, avgDy * sign / touchScale))
                    }

                }
            }
            else -> {
                for (point in points) {
                    val prev = lastPoints[point.id] ?: continue
                    totalMoveDist += hypot(point.x - prev.x, point.y - prev.y) / points.size
                }
            }
        }

        syncPoints(points)
        return events
    }

    fun onUp(remainingPoints: List<TouchPoint>, timeMs: Long): List<PointerEventOut> {
        if (lastPoints.isEmpty()) return emptyList()
        val events = mutableListOf<PointerEventOut>()

        // Hold 1st finger + quick-tap 2nd finger = Instant Right Click!
        if (mode == InputMode.TRACKPAD &&
            remainingPoints.size == 1 &&
            secondaryTapPointerId != null &&
            !usedMultitouchMotion
        ) {
            val secId = secondaryTapPointerId
            val secLifted = remainingPoints.none { it.id == secId }
            val secDuration = timeMs - secondaryTapDownTimeMs
            if (secLifted &&
                secDuration <= SECONDARY_TAP_MAX_DURATION_MS &&
                secondaryTapMoveDist <= SECONDARY_TAP_MAX_SLOP_PX * touchScale
            ) {
                events.add(PointerEventOut.Click(MouseButton.RIGHT, cursorX, cursorY))
                handledClickDuringGesture = true
            }
            secondaryTapPointerId = null
            secondaryTapMoveDist = 0f
        }

        if (remainingPoints.isEmpty()) {
            val duration = timeMs - gestureStartTimeMs

            if (isTapDragging) {
                isTapDragging = false
                events.add(PointerEventOut.ButtonUp(MouseButton.LEFT, cursorX, cursorY))
            } else if (!handledClickDuringGesture && !usedMultitouchMotion) {
                when (maxPointersInGesture) {
                    1 -> if (mode == InputMode.DIRECT_TOUCH ||
                        duration in 0..TAP_MAX_DURATION_MS && totalMoveDist <= TAP_MAX_SLOP_PX * touchScale
                    ) {
                        lastSingleTapTimeMs = timeMs
                        events.add(PointerEventOut.Click(MouseButton.LEFT, cursorX, cursorY))
                    }
                    2 -> if (duration <= TWO_FINGER_TAP_MAX_DURATION_MS && totalMoveDist <= TWO_FINGER_TAP_SLOP_PX * touchScale) {
                        events.add(PointerEventOut.Click(MouseButton.RIGHT, cursorX, cursorY))
                    }
                    3 -> if (duration <= TWO_FINGER_TAP_MAX_DURATION_MS && totalMoveDist <= TWO_FINGER_TAP_SLOP_PX * touchScale) {
                        events.add(PointerEventOut.Click(MouseButton.MIDDLE, cursorX, cursorY))
                    }
                }
            }

            lastPoints.clear()
            maxPointersInGesture = 0
            totalMoveDist = 0f
            lastTwoFingerDist = null
            secondaryTapPointerId = null
            secondaryTapMoveDist = 0f
            twoFingerScrollActive = false
            twoFingerAccumMove = 0f
            handledClickDuringGesture = false
        } else {
            syncPoints(remainingPoints)
            if (remainingPoints.size < 2) {
                lastTwoFingerDist = null
                twoFingerScrollActive = false
            }
        }

        return events
    }

    private fun moveDirect(point: TouchPoint): PointerEventOut.Move {
        val x = (point.x * motionScaleX).coerceIn(0f, surfaceWidth - 1f)
        val y = (point.y * motionScaleY).coerceIn(0f, surfaceHeight - 1f)
        val output = PointerEventOut.Move(x, y, x - cursorX, y - cursorY)
        cursorX = x
        cursorY = y
        return output
    }

    private fun syncPoints(points: List<TouchPoint>) {
        lastPoints.clear()
        for (p in points) {
            lastPoints[p.id] = p
        }
    }

    private fun distance(a: TouchPoint, b: TouchPoint): Float = hypot(a.x - b.x, a.y - b.y)
}
