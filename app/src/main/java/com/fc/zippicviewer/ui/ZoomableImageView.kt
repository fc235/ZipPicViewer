package com.fc.zippicviewer.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.animation.DecelerateInterpolator
import android.widget.OverScroller
import androidx.appcompat.widget.AppCompatImageView
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

class ZoomableImageView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : AppCompatImageView(context, attrs, defStyleAttr) {

    var onSingleTapListener: (() -> Unit)? = null

    private val drawMatrix = Matrix()
    private val baseMatrix = Matrix()
    private val matrixValues = FloatArray(9)
    private val displayRect = RectF()

    private var minScale = 1f
    private var midScale = 2.5f
    private var maxScale = 5f
    private var baseScale = 1f

    private var zoomAnimator: ValueAnimator? = null
    private val scroller = OverScroller(context)
    private var lastFlingX = 0
    private var lastFlingY = 0
    private var isFlinging = false

    private val scaleDetector = ScaleGestureDetector(context, ScaleListener())
    private val gestureDetector = GestureDetector(context, GestureListener())

    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDragging = false

    init {
        scaleType = ScaleType.MATRIX
        isClickable = true
    }

    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        resetZoom()
    }

    override fun setImageDrawable(drawable: Drawable?) {
        super.setImageDrawable(drawable)
        resetZoom()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (w > 0 && h > 0) {
            configureBaseMatrix()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        resetZoom()
    }

    fun resetZoom() {
        cancelAnimations()
        configureBaseMatrix()
    }

    fun getCurrentZoomFactor(): Float {
        if (baseScale <= 0f) return 1f
        return getMatrixScale() / baseScale
    }

    private fun configureBaseMatrix() {
        val d = drawable ?: return
        val viewW = (width - paddingLeft - paddingRight).toFloat()
        val viewH = (height - paddingTop - paddingBottom).toFloat()
        val imgW = d.intrinsicWidth.toFloat()
        val imgH = d.intrinsicHeight.toFloat()
        if (viewW <= 0f || viewH <= 0f || imgW <= 0f || imgH <= 0f) return

        val scale = min(viewW / imgW, viewH / imgH)
        baseScale = scale
        val dx = (viewW - imgW * scale) * 0.5f
        val dy = (viewH - imgH * scale) * 0.5f

        baseMatrix.reset()
        baseMatrix.postScale(scale, scale)
        baseMatrix.postTranslate(dx, dy)

        drawMatrix.set(baseMatrix)
        imageMatrix = drawMatrix
    }

    private fun getMatrixScale(): Float {
        drawMatrix.getValues(matrixValues)
        return matrixValues[Matrix.MSCALE_X]
    }

    private fun updateDisplayRect(): RectF? {
        val d = drawable ?: return null
        displayRect.set(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        drawMatrix.mapRect(displayRect)
        return displayRect
    }

    private fun checkMatrixBounds() {
        val rect = updateDisplayRect() ?: return
        val viewW = width.toFloat()
        val viewH = height.toFloat()

        var deltaX = 0f
        var deltaY = 0f

        if (rect.width() <= viewW) {
            deltaX = (viewW - rect.width()) * 0.5f - rect.left
        } else if (rect.left > 0f) {
            deltaX = -rect.left
        } else if (rect.right < viewW) {
            deltaX = viewW - rect.right
        }

        if (rect.height() <= viewH) {
            deltaY = (viewH - rect.height()) * 0.5f - rect.top
        } else if (rect.top > 0f) {
            deltaY = -rect.top
        } else if (rect.bottom < viewH) {
            deltaY = viewH - rect.bottom
        }

        if (deltaX != 0f || deltaY != 0f) {
            drawMatrix.postTranslate(deltaX, deltaY)
        }
        imageMatrix = drawMatrix
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (drawable == null) {
            if (event.actionMasked == MotionEvent.ACTION_UP) {
                onSingleTapListener?.invoke()
            }
            return true
        }

        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                stopFling()
                lastTouchX = event.x
                lastTouchY = event.y
                isDragging = false
                // If already zoomed in, ask ViewPager2 not to steal gestures immediately
                if (getCurrentZoomFactor() > 1.02f) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
            }

            MotionEvent.ACTION_MOVE -> {
                if (event.pointerCount > 1 || scaleDetector.isInProgress) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                } else if (getCurrentZoomFactor() > 1.02f) {
                    val dx = event.x - lastTouchX
                    val dy = event.y - lastTouchY
                    lastTouchX = event.x
                    lastTouchY = event.y

                    val rect = updateDisplayRect()
                    if (rect != null) {
                        val viewW = width.toFloat()
                        val atLeftEdge = rect.left >= -1f
                        val atRightEdge = rect.right <= viewW + 1f
                        val horizontalIntent = abs(dx) > abs(dy) * 1.2f

                        if (horizontalIntent && ((dx > 0f && atLeftEdge) || (dx < 0f && atRightEdge))) {
                            // Release to ViewPager2 so user can swipe to adjacent page naturally
                            parent?.requestDisallowInterceptTouchEvent(false)
                        } else {
                            parent?.requestDisallowInterceptTouchEvent(true)
                            isDragging = true
                            drawMatrix.postTranslate(dx, dy)
                            checkMatrixBounds()
                        }
                    }
                } else {
                    parent?.requestDisallowInterceptTouchEvent(false)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
                if (getCurrentZoomFactor() < minScale) {
                    animateZoomTo(minScale, width * 0.5f, height * 0.5f)
                }
            }
        }
        return true
    }

    private fun animateZoomTo(targetZoom: Float, focusX: Float, focusY: Float) {
        cancelAnimations()
        val startZoom = getCurrentZoomFactor()
        val clampedTarget = targetZoom.coerceIn(minScale, maxScale)

        zoomAnimator = ValueAnimator.ofFloat(startZoom, clampedTarget).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            var prevZoom = startZoom
            addUpdateListener { anim ->
                val cur = anim.animatedValue as Float
                val factor = cur / prevZoom
                prevZoom = cur
                drawMatrix.postScale(factor, factor, focusX, focusY)
                checkMatrixBounds()
            }
            start()
        }
    }

    private fun startFling(velocityX: Int, velocityY: Int) {
        val rect = updateDisplayRect() ?: return
        val viewW = width
        val viewH = height

        val startX = (-rect.left).roundToInt()
        val minX = 0
        val maxX = if (rect.width() > viewW) (rect.width() - viewW).roundToInt() else 0

        val startY = (-rect.top).roundToInt()
        val minY = 0
        val maxY = if (rect.height() > viewH) (rect.height() - viewH).roundToInt() else 0

        if (maxX == 0 && maxY == 0) return

        lastFlingX = startX
        lastFlingY = startY
        isFlinging = true
        scroller.fling(startX, startY, -velocityX, -velocityY, minX, maxX, minY, maxY)
        postOnAnimation(flingRunnable)
    }

    private val flingRunnable = object : Runnable {
        override fun run() {
            if (!isFlinging) return
            if (scroller.computeScrollOffset()) {
                val curX = scroller.currX
                val curY = scroller.currY
                val dx = (lastFlingX - curX).toFloat()
                val dy = (lastFlingY - curY).toFloat()
                lastFlingX = curX
                lastFlingY = curY
                drawMatrix.postTranslate(dx, dy)
                checkMatrixBounds()
                postOnAnimation(this)
            } else {
                isFlinging = false
            }
        }
    }

    private fun stopFling() {
        isFlinging = false
        scroller.forceFinished(true)
        removeCallbacks(flingRunnable)
    }

    private fun cancelAnimations() {
        zoomAnimator?.cancel()
        zoomAnimator = null
        stopFling()
    }

    private inner class ScaleListener : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val currentZoom = getCurrentZoomFactor()
            var scaleFactor = detector.scaleFactor
            if (scaleFactor.isNaN() || scaleFactor.isInfinite()) return false

            val nextZoom = currentZoom * scaleFactor
            if (nextZoom > maxScale) {
                scaleFactor = maxScale / currentZoom
            } else if (nextZoom < minScale * 0.85f) {
                scaleFactor = (minScale * 0.85f) / currentZoom
            }

            drawMatrix.postScale(scaleFactor, scaleFactor, detector.focusX, detector.focusY)
            checkMatrixBounds()
            return true
        }
    }

    private inner class GestureListener : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            onSingleTapListener?.invoke()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            val currentZoom = getCurrentZoomFactor()
            val target = if (currentZoom < midScale - 0.2f) midScale else minScale
            animateZoomTo(target, e.x, e.y)
            return true
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float
        ): Boolean {
            if (getCurrentZoomFactor() > 1.02f) {
                startFling(velocityX.roundToInt(), velocityY.roundToInt())
                return true
            }
            return false
        }
    }
}
