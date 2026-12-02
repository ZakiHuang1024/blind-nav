package nav.blind.debug

import androidx.annotation.OptIn
import androidx.camera.view.TransformExperimental
import android.graphics.Color
import android.graphics.RectF
import androidx.camera.view.transform.CoordinateTransform
import androidx.camera.view.transform.OutputTransform
import nav.blind.decision.Detection
import kotlin.math.max

/**
 * 把归一化检测框（相对旋转后的分析帧）映到预览 View。
 * 优先用 CameraX 的坐标变换，和当前预览裁切对齐；变换不可用时按 FILL_CENTER 回退。
 */
@OptIn(TransformExperimental::class)
object DebugProjector {

    fun project(
        detections: List<Detection>,
        source: OutputTransform?,
        target: OutputTransform?,
        rotW: Int,
        rotH: Int,
        viewW: Int,
        viewH: Int
    ): List<DetectionOverlayView.Box> {
        if (detections.isEmpty() || rotW <= 0 || rotH <= 0 || viewW <= 0 || viewH <= 0) {
            return emptyList()
        }
        val transform = if (source != null && target != null) {
            try {
                CoordinateTransform(source, target)
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
        val transformed = ArrayList<DetectionOverlayView.Box>()
        val fallback = ArrayList<DetectionOverlayView.Box>()
        for (detection in detections) {
            val caption = DebugLabels.caption(detection)
            val color = colorOf(detection.label)
            if (transform != null) {
                val rect = mapWithTransform(transform, detection, rotW, rotH)
                if (onScreen(rect, viewW, viewH)) {
                    transformed.add(DetectionOverlayView.Box(rect, caption, color))
                }
            }
            val fitted = mapFillCenter(detection, rotW, rotH, viewW, viewH)
            if (onScreen(fitted, viewW, viewH)) {
                fallback.add(DetectionOverlayView.Box(fitted, caption, color))
            }
        }
        // 分析帧和预览都按 FILL_CENTER 铺满。坐标变换在这台机器上会把框映飞，调试框用同一套铺法。
        return if (fallback.isNotEmpty()) fallback else transformed
    }

    private fun onScreen(rect: RectF, viewW: Int, viewH: Int): Boolean {
        if (rect.width() < 2f || rect.height() < 2f) return false
        if (rect.right < 0f || rect.bottom < 0f || rect.left > viewW || rect.top > viewH) return false
        return true
    }

    private fun mapWithTransform(
        transform: CoordinateTransform,
        detection: Detection,
        rotW: Int,
        rotH: Int
    ): RectF {
        val pts = floatArrayOf(
            detection.bbox.left * rotW,
            detection.bbox.top * rotH,
            detection.bbox.right * rotW,
            detection.bbox.bottom * rotH
        )
        transform.mapPoints(pts)
        return RectF(
            minOf(pts[0], pts[2]),
            minOf(pts[1], pts[3]),
            maxOf(pts[0], pts[2]),
            maxOf(pts[1], pts[3])
        )
    }

    private fun mapFillCenter(
        detection: Detection,
        rotW: Int,
        rotH: Int,
        viewW: Int,
        viewH: Int
    ): RectF {
        val scale = max(viewW.toFloat() / rotW, viewH.toFloat() / rotH)
        val dispW = rotW * scale
        val dispH = rotH * scale
        val ox = (viewW - dispW) / 2f
        val oy = (viewH - dispH) / 2f
        val b = detection.bbox
        return RectF(
            ox + b.left * dispW,
            oy + b.top * dispH,
            ox + b.right * dispW,
            oy + b.bottom * dispH
        )
    }

    private fun colorOf(label: String): Int = when (label) {
        "person" -> Color.rgb(0, 220, 80)
        "car", "bus", "truck", "motorcycle", "bicycle" -> Color.rgb(60, 160, 255)
        "traffic light" -> Color.rgb(255, 60, 60)
        else -> Color.rgb(255, 210, 40)
    }
}
