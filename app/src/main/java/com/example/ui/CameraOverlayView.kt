package com.example.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import com.example.ptp.NikonLiveViewHeader
import kotlin.math.min

/**
 * Hardware-accelerated Viewfinder Overlay drawn directly over [android.opengl.GLSurfaceView].
 *
 * Projects normalized Nikon Z Live View coordinates onto the exact aspect-ratio-fitted video rect:
 * - Active Primary AF Point Reticle (Nikon Green on Focus Lock, Red while Searching/Active)
 * - Multi-Subject Face / Head / Animal / Vehicle Tracking Boxes (Yellow primary + White secondary)
 * - Nested Eye Detection Lock Square with corner ticks & micro-tag
 * - Optional Rule-of-Thirds composition grid
 * - Tap callback to toggle/restore HUD visibility without interfering with camera controls
 */
class CameraOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    @Volatile
    private var header: NikonLiveViewHeader? = null

    @Volatile
    private var frameWidth: Int = 0

    @Volatile
    private var frameHeight: Int = 0

    var showAfBoxes: Boolean = true
        set(value) {
            field = value
            postInvalidate()
        }

    var showGrid: Boolean = false
        set(value) {
            field = value
            postInvalidate()
        }

    private val dp = resources.displayMetrics.density
    private val imageRect = RectF()
    private val tempRect = RectF()
    private val trianglePath = Path()

    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * dp
        color = 0xAA000000.toInt()
    }

    private val afPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * dp
        color = COLOR_AF_RED
    }

    private val subjectPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f * dp
        color = COLOR_NIKON_YELLOW
    }

    private val subjectFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_NIKON_YELLOW
    }

    private val eyeTagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xCC0B0E14.toInt()
    }

    private val eyeTagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = COLOR_NIKON_YELLOW
        textSize = 9.5f * dp
        isFakeBoldText = true
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.0f * dp
        color = 0x44FFFFFF
    }

    fun updateFrameMetadata(width: Int, height: Int, liveViewHeader: NikonLiveViewHeader?) {
        val prevHeader = header
        val dimsChanged = (frameWidth != width || frameHeight != height)
        val overlayChanged = dimsChanged ||
            prevHeader?.focusState != liveViewHeader?.focusState ||
            prevHeader?.primaryAfBox != liveViewHeader?.primaryAfBox ||
            prevHeader?.subjectBoxes != liveViewHeader?.subjectBoxes

        frameWidth = width
        frameHeight = height
        header = liveViewHeader
        if (overlayChanged && (showAfBoxes || showGrid || dimsChanged)) {
            postInvalidate()
        }
    }

    fun clearOverlay() {
        header = null
        frameWidth = 0
        frameHeight = 0
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (frameWidth <= 0 || frameHeight <= 0) return

        computeFittedImageRect(imageRect)
        if (imageRect.width() <= 1f || imageRect.height() <= 1f) return

        // 1. Optional Rule-of-Thirds Grid (fitted strictly to Live View frame)
        if (showGrid) {
            drawRuleOfThirdsGrid(canvas, imageRect)
        }

        // 2. Nikon Z AF Point, Face, Eye, Animal & Subject Tracking Boxes
        val hdr = header
        if (showAfBoxes && hdr != null) {
            val hasMultipleSubjects = hdr.subjectBoxes.size > 1
            // Draw secondary subjects first, then primary tracked subject, then eye locks on top
            for (box in hdr.subjectBoxes) {
                if (!box.isSelected && box.kind != NikonLiveViewHeader.BoxKind.EYE) {
                    drawSubjectBox(canvas, imageRect, box, hdr.focusState, hasMultipleSubjects)
                }
            }
            for (box in hdr.subjectBoxes) {
                if (box.isSelected && box.kind != NikonLiveViewHeader.BoxKind.EYE) {
                    drawSubjectBox(canvas, imageRect, box, hdr.focusState, hasMultipleSubjects)
                }
            }
            for (box in hdr.subjectBoxes) {
                if (box.kind == NikonLiveViewHeader.BoxKind.EYE) {
                    drawEyeBox(canvas, imageRect, box, hdr.focusState)
                }
            }

            // Draw Primary AF Reticle
            val primary = hdr.primaryAfBox
            if (primary != null) {
                drawPrimaryAfReticle(canvas, imageRect, primary, hdr.focusState, hdr.subjectBoxes.isNotEmpty())
            }
        }
    }

    private fun computeFittedImageRect(out: RectF) {
        val vw = width.toFloat().coerceAtLeast(1f)
        val vh = height.toFloat().coerceAtLeast(1f)
        val viewAspect = vw / vh
        val frameAspect = frameWidth.toFloat() / frameHeight.toFloat()

        val drawW: Float
        val drawH: Float
        if (frameAspect > viewAspect) {
            drawW = vw
            drawH = vw / frameAspect
        } else {
            drawH = vh
            drawW = vh * frameAspect
        }
        val left = (vw - drawW) * 0.5f
        val top = (vh - drawH) * 0.5f
        out.set(left, top, left + drawW, top + drawH)
    }

    private fun mapBox(img: RectF, box: NikonLiveViewHeader.AfBox, out: RectF) {
        val l = img.left + box.leftNorm * img.width()
        val t = img.top + box.topNorm * img.height()
        val r = img.left + box.rightNorm * img.width()
        val b = img.top + box.bottomNorm * img.height()
        // Enforce minimum visible reticle size (22dp) so pinpoint AF stays clearly visible
        val minDim = 22f * dp
        val cx = (l + r) * 0.5f
        val cy = (t + b) * 0.5f
        val halfW = ((r - l) * 0.5f).coerceAtLeast(minDim * 0.5f)
        val halfH = ((b - t) * 0.5f).coerceAtLeast(minDim * 0.5f)
        out.set(cx - halfW, cy - halfH, cx + halfW, cy + halfH)
    }

    private fun drawPrimaryAfReticle(
        canvas: Canvas,
        img: RectF,
        box: NikonLiveViewHeader.AfBox,
        focusState: NikonLiveViewHeader.FocusState,
        hasSubjects: Boolean
    ) {
        mapBox(img, box, tempRect)

        val color = when (focusState) {
            NikonLiveViewHeader.FocusState.IN_FOCUS -> COLOR_AF_GREEN
            NikonLiveViewHeader.FocusState.SEARCHING -> COLOR_AF_RED
            NikonLiveViewHeader.FocusState.IDLE -> if (hasSubjects) COLOR_NIKON_YELLOW else COLOR_AF_RED
        }
        afPaint.color = color
        afPaint.strokeWidth = 2.0f * dp

        // Subtle dark halo behind rectangle for high contrast over skies/highlights
        canvas.drawRect(tempRect, shadowPaint)
        canvas.drawRect(tempRect, afPaint)

        // Authentic Nikon Z inward midpoint ticks on each edge
        val tick = min(tempRect.width(), tempRect.height()) * 0.16f
        val cx = tempRect.centerX()
        val cy = tempRect.centerY()
        canvas.drawLine(cx, tempRect.top, cx, tempRect.top + tick, afPaint)
        canvas.drawLine(cx, tempRect.bottom, cx, tempRect.bottom - tick, afPaint)
        canvas.drawLine(tempRect.left, cy, tempRect.left + tick, cy, afPaint)
        canvas.drawLine(tempRect.right, cy, tempRect.right - tick, cy, afPaint)
    }

    private fun drawSubjectBox(
        canvas: Canvas,
        img: RectF,
        box: NikonLiveViewHeader.AfBox,
        focusState: NikonLiveViewHeader.FocusState,
        hasMultipleSubjects: Boolean
    ) {
        mapBox(img, box, tempRect)

        val color = when {
            box.isSelected && focusState == NikonLiveViewHeader.FocusState.IN_FOCUS -> COLOR_AF_GREEN
            box.isSelected -> COLOR_NIKON_YELLOW
            else -> COLOR_SUBJECT_WHITE
        }
        subjectPaint.color = color
        subjectPaint.strokeWidth = (if (box.isSelected) 2.2f else 1.6f) * dp

        val cornerLen = (min(tempRect.width(), tempRect.height()) * 0.26f).coerceIn(8f * dp, 24f * dp)
        drawCornerBrackets(canvas, tempRect, cornerLen, shadowPaint)
        drawCornerBrackets(canvas, tempRect, cornerLen, subjectPaint)

        // Authentic Nikon Z left/right tiny yellow triangles when multiple faces/subjects are detected
        if (box.isSelected && hasMultipleSubjects) {
            subjectFillPaint.color = color
            val arrowSize = 5f * dp
            val cy = tempRect.centerY()
            val gap = 4f * dp
            // Left arrow
            trianglePath.reset()
            trianglePath.moveTo(tempRect.left - gap - arrowSize, cy)
            trianglePath.lineTo(tempRect.left - gap, cy - arrowSize * 0.7f)
            trianglePath.lineTo(tempRect.left - gap, cy + arrowSize * 0.7f)
            trianglePath.close()
            canvas.drawPath(trianglePath, subjectFillPaint)
            // Right arrow
            trianglePath.reset()
            trianglePath.moveTo(tempRect.right + gap + arrowSize, cy)
            trianglePath.lineTo(tempRect.right + gap, cy - arrowSize * 0.7f)
            trianglePath.lineTo(tempRect.right + gap, cy + arrowSize * 0.7f)
            trianglePath.close()
            canvas.drawPath(trianglePath, subjectFillPaint)
        }
    }

    private fun drawEyeBox(
        canvas: Canvas,
        img: RectF,
        box: NikonLiveViewHeader.AfBox,
        focusState: NikonLiveViewHeader.FocusState
    ) {
        mapBox(img, box, tempRect)
        val color = if (focusState == NikonLiveViewHeader.FocusState.IN_FOCUS) {
            COLOR_AF_GREEN
        } else {
            COLOR_NIKON_YELLOW
        }
        subjectPaint.color = color
        subjectPaint.strokeWidth = 2.0f * dp

        canvas.drawRect(tempRect, shadowPaint)
        canvas.drawRect(tempRect, subjectPaint)

        // Small EYE micro-badge above the eye lock box
        val label = "EYE"
        val tw = eyeTagTextPaint.measureText(label)
        val padH = 4f * dp
        val tagH = 13f * dp
        val tagTop = (tempRect.top - tagH - 2f * dp).coerceAtLeast(img.top + 2f * dp)
        eyeTagTextPaint.color = color
        canvas.drawRoundRect(
            tempRect.left,
            tagTop,
            tempRect.left + tw + padH * 2f,
            tagTop + tagH,
            3f * dp,
            3f * dp,
            eyeTagBgPaint
        )
        canvas.drawText(label, tempRect.left + padH, tagTop + tagH - 3f * dp, eyeTagTextPaint)
    }

    private fun drawCornerBrackets(canvas: Canvas, r: RectF, len: Float, paint: Paint) {
        // Top-Left
        canvas.drawLine(r.left, r.top, r.left + len, r.top, paint)
        canvas.drawLine(r.left, r.top, r.left, r.top + len, paint)
        // Top-Right
        canvas.drawLine(r.right, r.top, r.right - len, r.top, paint)
        canvas.drawLine(r.right, r.top, r.right, r.top + len, paint)
        // Bottom-Left
        canvas.drawLine(r.left, r.bottom, r.left + len, r.bottom, paint)
        canvas.drawLine(r.left, r.bottom, r.left, r.bottom - len, paint)
        // Bottom-Right
        canvas.drawLine(r.right, r.bottom, r.right - len, r.bottom, paint)
        canvas.drawLine(r.right, r.bottom, r.right, r.bottom - len, paint)
    }

    private fun drawRuleOfThirdsGrid(canvas: Canvas, r: RectF) {
        val x1 = r.left + r.width() / 3f
        val x2 = r.left + r.width() * 2f / 3f
        val y1 = r.top + r.height() / 3f
        val y2 = r.top + r.height() * 2f / 3f
        canvas.drawLine(x1, r.top, x1, r.bottom, gridPaint)
        canvas.drawLine(x2, r.top, x2, r.bottom, gridPaint)
        canvas.drawLine(r.left, y1, r.right, y1, gridPaint)
        canvas.drawLine(r.left, y2, r.right, y2, gridPaint)
    }

    companion object {
        private const val COLOR_AF_GREEN = 0xFF22E584.toInt()
        private const val COLOR_AF_RED = 0xFFFF3B30.toInt()
        private const val COLOR_NIKON_YELLOW = 0xFFF5B800.toInt()
        private const val COLOR_SUBJECT_WHITE = 0xE6FFFFFF.toInt()
    }
}
