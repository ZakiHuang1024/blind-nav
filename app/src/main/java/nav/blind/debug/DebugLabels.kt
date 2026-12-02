package nav.blind.debug

import nav.blind.decision.Detection
import nav.blind.decision.ObjectLabels
import nav.blind.decision.estimatedDistanceFromBox
import java.util.Locale

/** 叠层显示框高估计和模型置信度，供现场采样。 */
object DebugLabels {
    /** 例如「车 0.85 约 3 米」。 */
    fun caption(detection: Detection): String {
        val meters = detection.estimatedDistanceFromBox()
        val distText = if (meters < 1f) "约不到 1 米" else "约 ${meters.toInt()} 米"
        val conf = String.format(Locale.US, "%.2f", detection.confidence)
        return "${ObjectLabels.zh(detection.label)} $conf $distText"
    }
}
