package nav.blind.guide

import kotlin.math.round

/** 播报文案。距离只说粗估，不报精确到米的小数。 */
object SpeechText {

    fun soften(text: String): String {
        val rough = Regex("(?<!不到 )(\\d+) 米(?!左右)").replace(text) { match ->
            "${match.groupValues[1]} 米左右"
        }
        return rough.replace("前方斑马线", "前方是斑马线")
    }

    fun distance(meters: Int): String {
        if (meters < 1000) return "$meters 米"
        val tenths = round(meters / 100.0).toInt()
        val whole = tenths / 10
        val frac = tenths % 10
        return if (frac == 0) "$whole 公里" else "$whole.$frac 公里"
    }

    fun minutes(seconds: Int): Int = ((seconds + 30) / 60).coerceAtLeast(1)

    fun overview(route: WalkingRoute): String {
        val dist = distance(route.distanceM)
        val min = minutes(route.durationSec)
        val first = route.steps.firstOrNull()
        val turn = first?.let { turnCue(it, it.distanceM) }
        return if (turn != null) {
            "全程 $dist，大约 $min 分钟，${turn.replace("前方", "前面")}"
        } else {
            "全程 $dist，大约 $min 分钟"
        }
    }

    fun turnCue(step: RouteStep, distM: Int): String? {
        val action = when {
            step.instruction.contains("左转") -> "左转"
            step.instruction.contains("右转") -> "右转"
            step.instruction.contains("掉头") -> "掉头"
            else -> null
        } ?: return null
        return "前方 ${distM.coerceAtLeast(10)} 米$action"
    }
}
