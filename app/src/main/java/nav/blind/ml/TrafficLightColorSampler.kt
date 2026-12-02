package nav.blind.ml

import android.graphics.Bitmap
import android.graphics.Color
import nav.blind.decision.Bbox
import nav.blind.decision.LightColor

/**
 * 红绿灯颜色判定：COCO 只给 "traffic light" 框，
 * 灯壳是黑的，不取整框平均。在框里数高饱和的红/黄/绿像素，哪边够多算哪边。
 *
 * 已知局限：夜间/逆光/远处小框不准。属原型能力，后续用自定义分类头替换。
 */
object TrafficLightColorSampler {

    fun sample(bitmap: Bitmap, box: Bbox): LightColor {
        val w = bitmap.width
        val h = bitmap.height
        val l = (box.left * w).toInt().coerceIn(0, w - 1)
        val t = (box.top * h).toInt().coerceIn(0, h - 1)
        val r = (box.right * w).toInt().coerceIn(l + 1, w)
        val b = (box.bottom * h).toInt().coerceIn(t + 1, h)

        // 灯壳是黑的，整框平均会被拉暗。改成数灯珠那种高饱和像素。
        var red = 0
        var yellow = 0
        var green = 0
        var count = 0
        val xStep = ((r - l) / 24).coerceAtLeast(1)
        val yStep = ((b - t) / 24).coerceAtLeast(1)
        for (y in t until b step yStep) {
            for (x in l until r step xStep) {
                val p = bitmap.getPixel(x, y)
                val pr = Color.red(p)
                val pg = Color.green(p)
                val pb = Color.blue(p)
                count++
                when {
                    pr > 150 && pr > pg * 1.35f && pr > pb * 1.45f -> red++
                    pr > 150 && pg > 120 && pb < 110 && pr > pb * 1.2f -> yellow++
                    pg > 130 && pg > pr * 1.15f && pg >= pb -> green++
                }
            }
        }
        if (count == 0) return LightColor.UNKNOWN
        val need = (count / 10).coerceAtLeast(4)
        return when {
            red >= need && red >= yellow && red >= green -> LightColor.RED
            yellow >= need && yellow > red && yellow >= green -> LightColor.YELLOW
            green >= need && green > red && green >= yellow -> LightColor.GREEN
            else -> LightColor.UNKNOWN
        }
    }
}
