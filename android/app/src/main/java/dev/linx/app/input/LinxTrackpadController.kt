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
    var naturalScroll: Boolean = true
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

    // Secondary-finger quick-tap tracking (Hold 1 finger + Tap 2nd finger = Right Click!)
    private var secondaryTapPointerId: Int? = null
    private var secondaryTapDownTimeMs = 0L
    private var secondaryTapMoveDist = 0f
    private var twoFingerScrollActive = false
    private var twoFingerAccumMove = 0f
    private var handledClickDuringGesture = false

    companion object {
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
        surfaceWidth = width
        surfaceHeight = height
        cursorX = cursorX.coerceIn(0f, surfaceWidth)
        cursorY = cursorY.coerceIn(0f, surfaceHeight)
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
            twoFingerAccumMove = 0f
            handledClickDuringGesture = false

            if (mode == InputMode.TRACKPAD &&
                points.size == 1 &&
                lastSingleTapTimeMs >= 0L &&
                (timeMs - lastSingleTapTimeMs) <= DOUBLE_TAP_WINDOW_MS
            ) {
                isTapDragging = true
                events.add(PointerEventOut.ButtonDown(MouseButton.LEFT, cursorX, cursorY))
            } else if (mode == InputMode.DIRECT_TOUCH && points.size == 1) {
                val p = points[0]
                cursorX = p.x.coerceIn(0f, surfaceWidth)
                cursorY = p.y.coerceIn(0f, surfaceHeight)
                events.add(PointerEventOut.Move(cursorX, cursorY, 0f, 0f))
                events.add(PointerEventOut.ButtonDown(MouseButton.LEFT, cursorX, cursorY))
            }
        } else {
            if (points.size > maxPointersInGesture) {
                maxPointersInGesture = points.size
            }
            if (isTapDragging && points.size > 1) {
                isTapDragging = false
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
        }

        syncPoints(points)
        return events
    }

    fun onMove(points: List<TouchPoint>): List<PointerEventOut> {
        if (points.isEmpty()) return emptyList()
        val events = mutableListOf<PointerEventOut>()

        if (mode == InputMode.DIRECT_TOUCH && points.size == 1) {
            val p = points[0]
            val dx = p.x - cursorX
            val dy = p.y - cursorY
            cursorX = p.x.coerceIn(0f, surfaceWidth)
            cursorY = p.y.coerceIn(0f, surfaceHeight)
            totalMoveDist += hypot(dx, dy)
            events.add(PointerEventOut.Move(cursorX, cursorY, dx, dy))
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
                        val accel = 1f + min(step * 0.035f, 1.35f)
                        val scaledDx = rawDx * sensitivity * accel
                        val scaledDy = rawDy * sensitivity * accel
                        cursorX = (cursorX + scaledDx).coerceIn(0f, surfaceWidth)
                        cursorY = (cursorY + scaledDy).coerceIn(0f, surfaceHeight)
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

                    if (abs(pinchDelta) > PINCH_DEADZONE_PX) {
                        twoFingerScrollActive = true
                        secondaryTapPointerId = null
                        events.add(PointerEventOut.PinchZoom(pinchDelta / 120f))
                        lastTwoFingerDist = currDist
                    } else if (twoFingerScrollActive || twoFingerAccumMove > SCROLL_START_DEADZONE_PX) {
                        // Only enter scroll once both fingers actually moved beyond deadzone
                        val bothMoved = d0 > 1.2f && d1 > 1.2f
                        if (twoFingerScrollActive || bothMoved) {
                            twoFingerScrollActive = true
                            secondaryTapPointerId = null
                            if (avgStep > 0.5f) {
                                val sign = if (naturalScroll) 1f else -1f
                                events.add(PointerEventOut.Scroll(avgDx * sign, avgDy * sign))
                            }
                        }
                    }
                }
            }
        }

        syncPoints(points)
        return events
    }

    fun onUp(remainingPoints: List<TouchPoint>, timeMs: Long): List<PointerEventOut> {
        val events = mutableListOf<PointerEventOut>()

        // Hold 1st finger + quick-tap 2nd finger = Instant Right Click!
        if (mode == InputMode.TRACKPAD &&
            remainingPoints.size == 1 &&
            secondaryTapPointerId != null &&
            !twoFingerScrollActive
        ) {
            val secId = secondaryTapPointerId!!
            val secLifted = remainingPoints.none { it.id == secId }
            val secDuration = timeMs - secondaryTapDownTimeMs
            if (secLifted &&
                secDuration <= SECONDARY_TAP_MAX_DURATION_MS &&
                secondaryTapMoveDist <= SECONDARY_TAP_MAX_SLOP_PX
            ) {
                events.add(PointerEventOut.Click(MouseButton.RIGHT, cursorX, cursorY))
                handledClickDuringGesture = true
            }
            secondaryTapPointerId = null
            secondaryTapMoveDist = 0f
        }

        if (remainingPoints.isEmpty()) {
            if (mode == InputMode.DIRECT_TOUCH) {
                events.add(PointerEventOut.ButtonUp(MouseButton.LEFT, cursorX, cursorY))
            } else {
                val duration = timeMs - gestureStartTimeMs

                if (isTapDragging) {
                    isTapDragging = false
                    events.add(PointerEventOut.ButtonUp(MouseButton.LEFT, cursorX, cursorY))
                } else if (!handledClickDuringGesture && !twoFingerScrollActive) {
                    when (maxPointersInGesture) {
                        1 -> if (duration <= TAP_MAX_DURATION_MS && totalMoveDist <= TAP_MAX_SLOP_PX) {
                            lastSingleTapTimeMs = timeMs
                            events.add(PointerEventOut.Click(MouseButton.LEFT, cursorX, cursorY))
                        }
                        2 -> if (duration <= TWO_FINGER_TAP_MAX_DURATION_MS && totalMoveDist <= TWO_FINGER_TAP_SLOP_PX) {
                            events.add(PointerEventOut.Click(MouseButton.RIGHT, cursorX, cursorY))
                        }
                        3 -> if (duration <= TWO_FINGER_TAP_MAX_DURATION_MS && totalMoveDist <= TWO_FINGER_TAP_SLOP_PX) {
                            events.add(PointerEventOut.Click(MouseButton.MIDDLE, cursorX, cursorY))
                        }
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

    private fun syncPoints(points: List<TouchPoint>) {
        lastPoints.clear()
        for (p in points) {
            lastPoints[p.id] = p
        }
    }

    private fun distance(a: TouchPoint, b: TouchPoint): Float = hypot(a.x - b.x, a.y - b.y)
}
