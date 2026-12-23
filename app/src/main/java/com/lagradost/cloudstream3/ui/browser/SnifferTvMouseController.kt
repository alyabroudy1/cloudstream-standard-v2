package com.lagradost.cloudstream3.ui.browser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.os.SystemClock
import android.view.Choreographer
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Hardware-accelerated, physics-based mouse cursor overlay for Android TV remotes.
 *
 * Ported from `omarC/shared/src/main/kotlin/com/cloudstream/shared/ui/TvMouseComponents.kt`
 * and enhanced to dispatch clicks to the full dialog root container so the user can operate
 * both the WebView page and the top browser toolbar / intercepted-videos list seamlessly
 * using a standard TV D-pad remote.
 */
class SnifferTvMouseController(
    private val context: Context,
    private val targetRoot: ViewGroup,
    private val webViewProvider: () -> WebView?,
    private val shouldScrollWebView: () -> Boolean = { true }
) : Choreographer.FrameCallback {

    private var overlay: SnifferTvMouseOverlay? = null
    private var container: FrameLayout? = null

    private val ACCELERATION = 0.35f
    private val MAX_VELOCITY = 12.0f
    private val FRICTION = 0.92f
    private val TAP_IMPULSE = 1.0f
    private val SCROLL_SPEED = 10
    private val EDGE_THRESHOLD = 40

    private var position = PointF(-1f, -1f)
    private var velocity = PointF(0f, 0f)
    var isAttached: Boolean = false
        private set
    private var isFrameLoopActive = false
    private var userMovedCursor = false

    private var holdFramesX = 0
    private var holdFramesY = 0

    private var isUpPressed = false
    private var isDownPressed = false
    private var isLeftPressed = false
    private var isRightPressed = false

    private val hasActiveMotion: Boolean
        get() = isUpPressed || isDownPressed || isLeftPressed || isRightPressed ||
            abs(velocity.x) >= 0.05f || abs(velocity.y) >= 0.05f

    private fun ensureFrameLoopRunning() {
        if (!isAttached || isFrameLoopActive) return
        isFrameLoopActive = true
        Choreographer.getInstance().postFrameCallback(this)
    }

    private fun stopFrameLoop() {
        if (!isFrameLoopActive) return
        isFrameLoopActive = false
        Choreographer.getInstance().removeFrameCallback(this)
    }

    fun attach(parentContainer: FrameLayout) {
        if (isAttached) return
        this.container = parentContainer
        userMovedCursor = false

        overlay = SnifferTvMouseOverlay(context) { w, h ->
            if (isAttached && !userMovedCursor && w > 0 && h > 0) {
                position.x = w / 2f
                position.y = h / 2f
                overlay?.setCursorPosition(position.x, position.y)
            }
        }.apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            elevation = 200f
            isClickable = false
            isFocusable = false
        }

        parentContainer.addView(overlay)
        isAttached = true

        val containerWidth = parentContainer.width.toFloat()
        val containerHeight = parentContainer.height.toFloat()
        if (containerWidth > 0 && containerHeight > 0) {
            position.x = containerWidth / 2f
            position.y = containerHeight / 2f
            overlay?.setCursorPosition(position.x, position.y)
        }
    }

    fun detach() {
        isAttached = false
        isUpPressed = false
        isDownPressed = false
        isLeftPressed = false
        isRightPressed = false
        holdFramesX = 0
        holdFramesY = 0
        velocity.set(0f, 0f)
        stopFrameLoop()
        overlay?.let { container?.removeView(it) }
        overlay = null
        container = null
    }

    fun onKeyEvent(event: KeyEvent): Boolean {
        if (!isAttached) return false

        val isDown = event.action == KeyEvent.ACTION_DOWN

        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> {
                if (isDown && !isUpPressed) {
                    userMovedCursor = true
                    velocity.y = min(velocity.y - TAP_IMPULSE, -TAP_IMPULSE)
                    holdFramesY = 0
                }
                isUpPressed = isDown
                if (isDown) ensureFrameLoopRunning()
                return true
            }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (isDown && !isDownPressed) {
                    userMovedCursor = true
                    velocity.y = max(velocity.y + TAP_IMPULSE, TAP_IMPULSE)
                    holdFramesY = 0
                }
                isDownPressed = isDown
                if (isDown) ensureFrameLoopRunning()
                return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> {
                if (isDown && !isLeftPressed) {
                    userMovedCursor = true
                    velocity.x = min(velocity.x - TAP_IMPULSE, -TAP_IMPULSE)
                    holdFramesX = 0
                }
                isLeftPressed = isDown
                if (isDown) ensureFrameLoopRunning()
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (isDown && !isRightPressed) {
                    userMovedCursor = true
                    velocity.x = max(velocity.x + TAP_IMPULSE, TAP_IMPULSE)
                    holdFramesX = 0
                }
                isRightPressed = isDown
                if (isDown) ensureFrameLoopRunning()
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A -> {
                if (!isDown) {
                    simulateClick()
                }
                return true
            }
        }
        return false
    }

    override fun doFrame(frameTimeNanos: Long) {
        if (!isAttached || overlay == null) {
            isFrameLoopActive = false
            return
        }

        if (position.x < 0 || position.y < 0) {
            val width = overlay!!.width.toFloat()
            val height = overlay!!.height.toFloat()
            if (width > 0 && height > 0) {
                position.x = width / 2f
                position.y = height / 2f
            } else {
                position.x = 500f
                position.y = 500f
            }
        }

        val heldX = isLeftPressed || isRightPressed
        if (heldX) {
            holdFramesX++
            val ramp = min(1.0f, holdFramesX / 60.0f)
            val accel = ACCELERATION * ramp
            if (isLeftPressed) velocity.x -= accel
            if (isRightPressed) velocity.x += accel
        } else {
            holdFramesX = 0
            velocity.x *= FRICTION
        }

        val heldY = isUpPressed || isDownPressed
        if (heldY) {
            holdFramesY++
            val ramp = min(1.0f, holdFramesY / 60.0f)
            val accel = ACCELERATION * ramp
            if (isUpPressed) velocity.y -= accel
            if (isDownPressed) velocity.y += accel
        } else {
            holdFramesY = 0
            velocity.y *= FRICTION
        }

        if (abs(velocity.x) < 0.05f) velocity.x = 0f
        if (abs(velocity.y) < 0.05f) velocity.y = 0f

        velocity.x = velocity.x.coerceIn(-MAX_VELOCITY, MAX_VELOCITY)
        velocity.y = velocity.y.coerceIn(-MAX_VELOCITY, MAX_VELOCITY)

        position.x += velocity.x
        position.y += velocity.y

        val width = overlay!!.width.toFloat()
        val height = overlay!!.height.toFloat()

        if (position.x < 0) position.x = 0f
        if (position.x > width) position.x = width
        if (position.y < 0) position.y = 0f
        if (position.y > height) position.y = height

        if (shouldScrollWebView()) {
            val wv = webViewProvider()
            if (wv != null) {
                if (position.x < EDGE_THRESHOLD) wv.scrollBy(-SCROLL_SPEED, 0)
                if (position.x > width - EDGE_THRESHOLD) wv.scrollBy(SCROLL_SPEED, 0)
                if (position.y > height - EDGE_THRESHOLD) wv.scrollBy(0, SCROLL_SPEED)
                // Only scroll up when near top of WebView, not when hovering toolbar
                if (position.y < EDGE_THRESHOLD) wv.scrollBy(0, -SCROLL_SPEED)
            }
        }

        overlay!!.setCursorPosition(position.x, position.y)

        if (hasActiveMotion) {
            Choreographer.getInstance().postFrameCallback(this)
        } else {
            isFrameLoopActive = false
        }
    }

    private fun simulateClick() {
        if (position.x < 0 || position.y < 0) {
            val w = overlay?.width?.toFloat() ?: 0f
            val h = overlay?.height?.toFloat() ?: 0f
            position.x = if (w > 0) w / 2f else 500f
            position.y = if (h > 0) h / 2f else 500f
        }
        val downTime = SystemClock.uptimeMillis()
        val eventTime = downTime + 50
        val x = position.x
        val y = position.y

        val motionEventDown = MotionEvent.obtain(
            downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0
        )
        val motionEventUp = MotionEvent.obtain(
            downTime, eventTime, MotionEvent.ACTION_UP, x, y, 0
        )

        targetRoot.dispatchTouchEvent(motionEventDown)
        targetRoot.postDelayed({
            targetRoot.dispatchTouchEvent(motionEventUp)
            motionEventDown.recycle()
            motionEventUp.recycle()
        }, 50)
    }
}

class SnifferTvMouseOverlay(
    context: Context,
    private val onLayoutReady: ((Int, Int) -> Unit)? = null
) : View(context) {

    private val cursorPaint = Paint().apply {
        color = Color.WHITE
        style = Paint.Style.FILL
        isAntiAlias = true
    }

    private val outlinePaint = Paint().apply {
        color = Color.BLACK
        style = Paint.Style.STROKE
        strokeWidth = 2f
        isAntiAlias = true
    }

    private val cursorPath = Path().apply {
        moveTo(0f, 0f)
        lineTo(0f, 28f)
        lineTo(8f, 22f)
        lineTo(14f, 34f)
        lineTo(18f, 32f)
        lineTo(12f, 20f)
        lineTo(20f, 20f)
        close()
    }

    private val scale = 1.5f
    private var cx = -1f
    private var cy = -1f

    fun setCursorPosition(x: Float, y: Float) {
        if (abs(x - cx) < 0.01f && abs(y - cy) < 0.01f) return
        cx = x
        cy = y
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            onLayoutReady?.invoke(w, h)
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (cx < 0 || cy < 0) return
        canvas.save()
        canvas.translate(cx, cy)
        canvas.scale(scale, scale)
        canvas.drawPath(cursorPath, outlinePaint)
        canvas.drawPath(cursorPath, cursorPaint)
        canvas.restore()
    }
}
