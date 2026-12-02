package nav.blind.debug

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** 调试用检测框。不接收触摸，正式使用时由界面关掉。 */
class DetectionOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    init {
        setBackgroundColor(Color.TRANSPARENT)
        setWillNotDraw(false)
    }

    data class Box(
        val rect: RectF,
        val text: String,
        val color: Int
    )

    private val boxes = ArrayList<Box>()
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 4f * resources.displayMetrics.density
    }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 16f * resources.displayMetrics.scaledDensity
    }
    private val textBg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCC000000.toInt()
        style = Paint.Style.FILL
    }
    private val textPad = 4f * resources.displayMetrics.density

    fun setBoxes(next: List<Box>) {
        boxes.clear()
        boxes.addAll(next)
        invalidate()
    }

    override fun onTouchEvent(event: android.view.MotionEvent): Boolean = false

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val fm = textPaint.fontMetrics
        val textH = fm.descent - fm.ascent
        val placed = ArrayList<RectF>()
        for (box in boxes) {
            stroke.color = box.color
            canvas.drawRect(box.rect, stroke)

            val textW = textPaint.measureText(box.text)
            val labelW = textW + textPad * 2f
            val labelH = textH + textPad * 2f
            var left = box.rect.left
            if (left + labelW > width) left = (width - labelW).coerceAtLeast(0f)
            var top = box.rect.top - labelH
            if (top < 0f) top = box.rect.top + textPad
            val label = RectF(left, top, left + labelW, top + labelH)
            nudgeApart(label, labelH, placed)
            placed.add(RectF(label))

            canvas.drawRect(label, textBg)
            canvas.drawText(box.text, label.left + textPad, label.top + textPad - fm.ascent, textPaint)
        }
    }

    /** 标签和已画出的标签重叠时，先下移，放不下再右移。 */
    private fun nudgeApart(label: RectF, labelH: Float, placed: List<RectF>) {
        val gap = 2f * resources.displayMetrics.density
        var guard = 0
        while (guard < 12 && placed.any { RectF.intersects(it, label) }) {
            label.offset(0f, labelH + gap)
            if (label.bottom > height) {
                label.offset(label.width() * 0.45f, -(label.bottom - (height - labelH).coerceAtLeast(0f)))
            }
            if (label.right > width) {
                label.offset(width - label.right, 0f)
            }
            if (label.left < 0f) label.offset(-label.left, 0f)
            guard++
        }
    }
}
