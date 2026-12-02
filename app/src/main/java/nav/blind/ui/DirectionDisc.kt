package nav.blind.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/** 圆形指路标识。箭头朝向 = 路线方位 − 手机朝向。 */
class DirectionDisc @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private var rotationDeg = 0f
    private var meters = 0
    private var alert = false
    private var pulse = 0f
    private val density = resources.displayMetrics.density

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCC1A1A1F.toInt() }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f * density
        color = Color.WHITE
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
        color = 0x99FFFFFF.toInt()
    }
    private val arrow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.FILL
    }
    private val number = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 54f * density
        isFakeBoldText = true
    }
    private val unit = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        textSize = 18f * density
    }

    fun show(distanceM: Int, arrowDeg: Float) {
        meters = distanceM
        rotationDeg = arrowDeg
        contentDescription = "前方 $distanceM 米"
        invalidate()
    }

    fun pulseOnce() {
        alert = true
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 700
            addUpdateListener {
                pulse = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val radius = min(cx, cy) - 4f * density
        val scale = 1f + 0.06f * sin(pulse * Math.PI).toFloat()
        canvas.save()
        canvas.scale(scale, scale, cx, cy)
        fill.color = if (alert && pulse > 0f) 0xCCEB0029.toInt() else 0xCC1A1A1F.toInt()
        canvas.drawCircle(cx, cy, radius, fill)
        ring.color = if (alert && pulse > 0f) Color.WHITE else 0x66FFFFFF
        canvas.drawCircle(cx, cy, radius, ring)
        val ticks = 48
        for (i in 0 until ticks) {
            val a = Math.toRadians((i * 360.0 / ticks) - 90.0)
            val inner = radius - if (i % 4 == 0) 12f * density else 7f * density
            canvas.drawLine(
                cx + cos(a).toFloat() * inner,
                cy + sin(a).toFloat() * inner,
                cx + cos(a).toFloat() * (radius - 3f * density),
                cy + sin(a).toFloat() * (radius - 3f * density),
                tick
            )
        }
        canvas.save()
        canvas.rotate(rotationDeg, cx, cy)
        val path = Path()
        val top = cy - radius * 0.62f
        path.moveTo(cx, top)
        path.lineTo(cx - 16f * density, cy - radius * 0.22f)
        path.lineTo(cx + 16f * density, cy - radius * 0.22f)
        path.close()
        canvas.drawPath(path, arrow)
        canvas.restore()
        val label = meters.toString()
        canvas.drawText(label, cx - 10f * density, cy + 22f * density, number)
        canvas.drawText("米", cx + number.measureText(label) / 2f + 8f * density, cy + 22f * density, unit)
        canvas.restore()
    }
}
