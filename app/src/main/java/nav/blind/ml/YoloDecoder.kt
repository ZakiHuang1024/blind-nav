package nav.blind.ml

import nav.blind.decision.Bbox
import nav.blind.decision.Detection

/**
 * YOLO11（Ultralytics）输出解码。
 *
 * YOLO11n 导出后输出张量形如 [1, 4 + numClasses, numAnchors]（无 objectness 分支），
 * 例如 COCO 80 类为 [1, 84, 8400]。坐标是相对输入尺寸（如 640x640）的像素，这里除以 inputSize 归一化到 0..1。
 *
 * 流程：找每个 anchor 的最大类别分 > conf 的候选 -> NMS -> 归一化框。
 */
object YoloDecoder {

    /**
     * @param output 扁平输出，长度 = rows * cols
     * @param rows   通道数（4 + numClasses）
     * @param cols   anchor 数（如 8400）
     * @param confThreshold 置信度阈值
     * @param iouThreshold  NMS IoU 阈值
     */
    fun decode(
        output: FloatArray,
        rows: Int,
        cols: Int,
        confThreshold: Float = 0.35f,
        iouThreshold: Float = 0.45f,
        inputSize: Float = 640f
    ): List<Detection> {
        val numClasses = rows - 4
        if (numClasses <= 0 || cols <= 0) return emptyList()

        // 像素坐标（大约 0..inputSize）要除掉输入边长；这版 TFLite 已经是 0..1，再除就会缩成一个点。
        val scale = if (coordScale(output, cols) > 2f) inputSize else 1f

        val candidates = ArrayList<Detection>()
        for (a in 0 until cols) {
            // 找该 anchor 的最大类别分
            var bestScore = 0f
            var bestClass = -1
            for (c in 0 until numClasses) {
                val score = output[(4 + c) * cols + a]
                if (score > bestScore) {
                    bestScore = score
                    bestClass = c
                }
            }
            if (bestScore < confThreshold || bestClass < 0) continue

            // cx, cy, w, h：像素或已经归一化，上面的 scale 二选一
            val cx = output[0 * cols + a] / scale
            val cy = output[1 * cols + a] / scale
            val w = output[2 * cols + a] / scale
            val h = output[3 * cols + a] / scale

            val left = ((cx - w / 2f)).coerceIn(0f, 1f)
            val top = ((cy - h / 2f)).coerceIn(0f, 1f)
            val right = ((cx + w / 2f)).coerceIn(0f, 1f)
            val bottom = ((cy + h / 2f)).coerceIn(0f, 1f)
            if (right <= left || bottom <= top) continue

            val label = CocoClasses.LABELS.getOrElse(bestClass) { "class_$bestClass" }
            candidates.add(
                Detection(
                    label = label,
                    confidence = bestScore,
                    bbox = Bbox(left, top, right, bottom)
                )
            )
        }
        return nms(candidates, iouThreshold)
    }

    private fun coordScale(output: FloatArray, cols: Int): Float {
        var maxCoord = 0f
        val step = (cols / 64).coerceAtLeast(1)
        var a = 0
        while (a < cols) {
            for (r in 0 until 4) {
                val v = output[r * cols + a]
                if (v > maxCoord) maxCoord = v
            }
            a += step
        }
        return maxCoord
    }

    private fun nms(input: List<Detection>, iouThreshold: Float): List<Detection> {
        if (input.isEmpty()) return input
        val sorted = input.sortedByDescending { it.confidence }.toMutableList()
        val result = ArrayList<Detection>()
        while (sorted.isNotEmpty()) {
            val best = sorted.removeAt(0)
            result.add(best)
            sorted.removeAll { it.label == best.label && iou(best.bbox, it.bbox) > iouThreshold }
        }
        return result
    }

    private fun iou(a: Bbox, b: Bbox): Float {
        val interLeft = maxOf(a.left, b.left)
        val interTop = maxOf(a.top, b.top)
        val interRight = minOf(a.right, b.right)
        val interBottom = minOf(a.bottom, b.bottom)
        val interW = (interRight - interLeft).coerceAtLeast(0f)
        val interH = (interBottom - interTop).coerceAtLeast(0f)
        val inter = interW * interH
        val union = a.width * a.height + b.width * b.height - inter
        return if (union <= 0f) 0f else inter / union
    }
}
