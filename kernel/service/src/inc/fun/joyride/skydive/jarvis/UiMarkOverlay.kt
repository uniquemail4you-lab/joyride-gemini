package inc.`fun`.joyride.skydive.jarvis

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.View

/**
 * Non-touchable HUD overlay that renders numbered Set-of-Mark bounding boxes ([1], [2], ...)
 * over interactive Accessibility elements so both the user and Gemini Vision see exact IDs.
 */
internal class UiMarkOverlay(context: Context) : View(context) {
    private val d = resources.displayMetrics.density
    private var elements: List<UiTreeIndexer.IndexedElement> = emptyList()

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.5f * d
        color = 0xcc00e5ff.toInt()
    }
    private val editBoxPaint = Paint(boxPaint).apply {
        color = 0xccffb300.toInt()
    }
    private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0xdd08141c.toInt()
    }
    private val badgeStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1f * d
        color = 0xff00e5ff.toInt()
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 10.5f * d
        typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
    }

    fun show(list: List<UiTreeIndexer.IndexedElement>) {
        elements = list.take(80)
        visibility = if (elements.isEmpty()) GONE else VISIBLE
        invalidate()
    }

    fun clear() {
        if (elements.isEmpty()) return
        elements = emptyList()
        visibility = GONE
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (elements.isEmpty()) return
        val rect = RectF()
        val badgeRect = RectF()
        for (el in elements) {
            rect.set(
                el.bounds.left.toFloat(),
                el.bounds.top.toFloat(),
                el.bounds.right.toFloat(),
                el.bounds.bottom.toFloat()
            )
            if (rect.width() < 4f || rect.height() < 4f) continue
            val stroke = if (el.editable) editBoxPaint else boxPaint
            canvas.drawRoundRect(rect, 4f * d, 4f * d, stroke)

            val label = el.index.toString()
            val tw = textPaint.measureText(label)
            val padH = 4f * d
            val h = 15f * d
            val bx = rect.left.coerceAtLeast(1f * d)
            val by = (rect.top - h * 0.4f).coerceAtLeast(1f * d)
            badgeRect.set(bx, by, bx + tw + padH * 2f, by + h)
            canvas.drawRoundRect(badgeRect, 3f * d, 3f * d, badgePaint)
            badgeStroke.color = if (el.editable) 0xffffb300.toInt() else 0xff00e5ff.toInt()
            canvas.drawRoundRect(badgeRect, 3f * d, 3f * d, badgeStroke)
            canvas.drawText(label, bx + padH, by + h - 4f * d, textPaint)
        }
    }
}
