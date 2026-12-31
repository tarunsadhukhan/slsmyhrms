package com.example.slsHrms.face

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * Corner-bracket boxes + name labels drawn over the camera preview.
 * Face rects are in analysed-frame space; scaled here with the same fit-center
 * maths PreviewView (scaleType=fitCenter) uses.
 */
class FaceOverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(context, attrs, defStyle) {

    data class Box(val rect: Rect, val label: String, val known: Boolean)

    private var frameWidth = 1
    private var frameHeight = 1
    private var boxes: List<Box> = emptyList()

    /** PreviewView mirrors the selfie camera; the analysed frame is not. Flip x to match. */
    @Volatile var mirrored = false

    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 8f; strokeCap = Paint.Cap.SQUARE
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 40f; isFakeBoldText = true }

    fun setResults(frameW: Int, frameH: Int, newBoxes: List<Box>) {
        frameWidth = if (frameW > 0) frameW else 1
        frameHeight = if (frameH > 0) frameH else 1
        boxes = newBoxes
        postInvalidate()
    }

    fun clear() {
        boxes = emptyList()
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (boxes.isEmpty()) return

        val scale = min(width.toFloat() / frameWidth, height.toFloat() / frameHeight)
        val offsetX = (width - frameWidth * scale) / 2f
        val offsetY = (height - frameHeight * scale) / 2f

        for (box in boxes) {
            val left = if (mirrored) frameWidth - box.rect.right else box.rect.left
            val right = if (mirrored) frameWidth - box.rect.left else box.rect.right
            val r = RectF(
                left * scale + offsetX, box.rect.top * scale + offsetY,
                right * scale + offsetX, box.rect.bottom * scale + offsetY
            )
            val color = if (box.known) GREEN else AMBER
            stroke.color = color

            val armX = r.width() * 0.25f
            val armY = r.height() * 0.2f
            canvas.drawLine(r.left, r.top, r.left + armX, r.top, stroke)
            canvas.drawLine(r.left, r.top, r.left, r.top + armY, stroke)
            canvas.drawLine(r.right, r.top, r.right - armX, r.top, stroke)
            canvas.drawLine(r.right, r.top, r.right, r.top + armY, stroke)
            canvas.drawLine(r.left, r.bottom, r.left + armX, r.bottom, stroke)
            canvas.drawLine(r.left, r.bottom, r.left, r.bottom - armY, stroke)
            canvas.drawLine(r.right, r.bottom, r.right - armX, r.bottom, stroke)
            canvas.drawLine(r.right, r.bottom, r.right, r.bottom - armY, stroke)

            if (box.label.isNotEmpty()) {
                val textWidth = text.measureText(box.label)
                val padding = 14f
                val labelHeight = 54f
                val labelTop = (r.top - labelHeight).coerceAtLeast(0f)
                fill.color = color
                canvas.drawRect(r.left, labelTop, r.left + textWidth + padding * 2, labelTop + labelHeight, fill)
                text.color = Color.BLACK
                canvas.drawText(box.label, r.left + padding, labelTop + labelHeight - 15f, text)
            }
        }
    }

    companion object {
        private val GREEN = Color.parseColor("#00E676")
        private val AMBER = Color.parseColor("#FFC107")
    }
}
