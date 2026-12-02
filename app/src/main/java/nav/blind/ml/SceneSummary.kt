package nav.blind.ml

import nav.blind.decision.ObjectLabels
import nav.blind.decision.Detection

/** Only the most recent unblocked frame is retained. No images are stored. */
data class SceneSummary(val detections: List<Detection>, val capturedAtMs: Long) {
    val expiresAtMs: Long get() = capturedAtMs + 2_000L

    fun describe(nowMs: Long): String {
        if (nowMs !in capturedAtMs..expiresAtMs) return "画面已过时，请稳住手机再试"
        val items = detections.asSequence()
            .filter { it.confidence >= 0.5f }
            .sortedByDescending { it.confidence }
            .distinctBy { it.label }
            .take(3)
            .map {
                val side = when {
                    it.bbox.centerX < 0.33f -> "左边"
                    it.bbox.centerX > 0.67f -> "右边"
                    else -> "中间"
                }
                side + "有" + ObjectLabels.zh(it.label)
            }.toList()
        return if (items.isEmpty()) "这帧没有认出物品，请慢慢转动手机"
        else items.joinToString("，", prefix = "画面里，")
    }
}
