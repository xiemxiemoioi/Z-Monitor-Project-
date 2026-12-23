package com.example.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.PointF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.widget.ImageView
import kotlin.math.min

/**
 * Lightweight pinch-to-zoom, double-tap zoom, and pan [ImageView] for inspecting
 * full-resolution photos streamed from the Nikon Z camera SD card.
 */
class ZoomablePhotoView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : ImageView(context, attrs, defStyleAttr) {

    private val drawMatrix = Matrix()
    private val matrixValues = FloatArray(9)
    private var baseScale = 1f
    private var currentZoom = 1f
    private var imageW = 0f
    private var imageH = 0f

    private val lastTouch = PointF()
    private var isDragging = false

    private val scaleDetector = ScaleGestureDetector(
        context,
        object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val factor = detector.scaleFactor
                val targetZoom = (currentZoom * factor).coerceIn(MIN_ZOOM, MAX_ZOOM)
                val applied = targetZoom / currentZoom
                currentZoom = targetZoom
                drawMatrix.postScale(applied, applied, detector.focusX, detector.focusY)
                clampTranslation()
                imageMatrix = drawMatrix
                return true
            }
        }
    )

    private val gestureDetector = GestureDetector(
        context,
        object : GestureDetector.SimpleOnGestureListener() {
            override fun onDoubleTap(e: MotionEvent): Boolean {
                if (currentZoom > 1.25f) {
                    resetToFit()
                } else {
                    val target = 2.75f
                    val applied = target / currentZoom
                    currentZoom = target
                    drawMatrix.postScale(applied, applied, e.x, e.y)
                    clampTranslation()
                    imageMatrix = drawMatrix
                }
                return true
            }
        }
    )

    init {
        scaleType = ScaleType.MATRIX
    }

    override fun setImageBitmap(bm: Bitmap?) {
        super.setImageBitmap(bm)
        if (bm != null) {
            imageW = bm.width.toFloat()
            imageH = bm.height.toFloat()
            post { resetToFit() }
        } else {
            imageW = 0f
            imageH = 0f
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        if (imageW > 0f && imageH > 0f) {
            resetToFit()
        }
    }

    fun resetToFit() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || imageW <= 0f || imageH <= 0f) return

        baseScale = min(vw / imageW, vh / imageH)
        currentZoom = 1f
        val dx = (vw - imageW * baseScale) * 0.5f
        val dy = (vh - imageH * baseScale) * 0.5f

        drawMatrix.reset()
        drawMatrix.postScale(baseScale, baseScale)
        drawMatrix.postTranslate(dx, dy)
        imageMatrix = drawMatrix
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouch.set(event.x, event.y)
                isDragging = true
            }

            MotionEvent.ACTION_MOVE -> {
                if (isDragging && !scaleDetector.isInProgress && currentZoom > 1.01f) {
                    val dx = event.x - lastTouch.x
                    val dy = event.y - lastTouch.y
                    drawMatrix.postTranslate(dx, dy)
                    clampTranslation()
                    imageMatrix = drawMatrix
                    lastTouch.set(event.x, event.y)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                isDragging = false
            }
        }
        return true
    }

    private fun clampTranslation() {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (vw <= 0f || vh <= 0f || imageW <= 0f || imageH <= 0f) return

        drawMatrix.getValues(matrixValues)
        val transX = matrixValues[Matrix.MTRANS_X]
        val transY = matrixValues[Matrix.MTRANS_Y]
        val scaledW = imageW * matrixValues[Matrix.MSCALE_X]
        val scaledH = imageH * matrixValues[Matrix.MSCALE_Y]

        val fixX = when {
            scaledW <= vw -> (vw - scaledW) * 0.5f - transX
            transX > 0f -> -transX
            transX + scaledW < vw -> (vw - scaledW) - transX
            else -> 0f
        }
        val fixY = when {
            scaledH <= vh -> (vh - scaledH) * 0.5f - transY
            transY > 0f -> -transY
            transY + scaledH < vh -> (vh - scaledH) - transY
            else -> 0f
        }
        if (fixX != 0f || fixY != 0f) {
            drawMatrix.postTranslate(fixX, fixY)
        }
    }

    companion object {
        private const val MIN_ZOOM = 1.0f
        private const val MAX_ZOOM = 6.0f
    }
}
